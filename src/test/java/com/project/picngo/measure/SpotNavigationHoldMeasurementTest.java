package com.project.picngo.measure;

import com.project.picngo.spot.domain.Spot;
import com.project.picngo.spot.domain.enums.SpotSource;
import com.project.picngo.spot.domain.enums.SpotStatus;
import com.project.picngo.spot.repository.SpotRepository;
import com.project.picngo.spot.service.SpotNavigationService;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import javax.sql.DataSource;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 코스 이동시간 계산 중 길찾기가 실패한 스팟의 진입점(주차장·매표소)을 카카오 장소 검색으로 보정할 때,
 * 검색하는 동안 DB 커넥션을 쥐는지 측정한다.
 *
 * <p>구성
 * <ul>
 *   <li>가짜 카카오 장소 검색: {@code EXT_DELAY_MS}(기본 2초) 뒤에 "결과 없음"을 준다.
 *       그래서 한 스팟마다 "주차장"·"매표소" 두 번을 검색하고(약 4초) 실패로 확정한다.</li>
 *   <li>부하: 처음 보정하는 스팟을 초당 {@code CORRECT_RPS}건씩 {@code LOAD_SECONDS}초 동안 보정한다.
 *       보정은 스팟마다 한 번만 돌므로 요청마다 다른 스팟을 쓴다. 서비스를 직접 부른다(코스 저장 API의 한 단계).</li>
 *   <li>피해 측정: DB만 쓰는 {@code GET /spots/{id}/photos}를 200ms마다 보낸다. 풀은 운영과 같게 10개, 대기 30초.</li>
 * </ul>
 *
 * <p>로컬 Redis·RabbitMQ가 떠 있어야 하고, 이 테스트 하나만 실행한다. DB는 H2라 커넥션 동작만 본다.
 * <pre>
 * $env:NAVIGATION_MEASURE="true"; $env:LABEL="before"; ./gradlew test --tests "*SpotNavigationHoldMeasurementTest" --rerun
 * </pre>
 * 결과는 콘솔과 {@code build/measure/navigation-{LABEL}.txt}에 남는다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "NAVIGATION_MEASURE", matches = "true")
class SpotNavigationHoldMeasurementTest {

    private static final int DELAY_MS = intEnv("EXT_DELAY_MS", 2000);
    private static final int RPS = intEnv("CORRECT_RPS", 3);
    private static final int SECONDS = intEnv("LOAD_SECONDS", 20);
    private static final int VICTIM_INTERVAL_MS = 200;
    private static final String LABEL = System.getenv().getOrDefault("LABEL", "run");

    static HttpServer fakeKakao;
    static final AtomicInteger searchCalls = new AtomicInteger();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        fakeKakao = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fakeKakao.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        fakeKakao.createContext("/", exchange -> {
            searchCalls.incrementAndGet();
            sleep(DELAY_MS);
            byte[] body = "{\"documents\":[]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        fakeKakao.start();
        registry.add("kakao.local-search.base-url", () -> "http://127.0.0.1:" + fakeKakao.getAddress().getPort());
        // 운영 기본값과 같게 둔다(application.yaml에 따로 설정이 없다).
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "10");
        registry.add("spring.datasource.hikari.connection-timeout", () -> "30000");
    }

    @AfterAll
    static void stop() {
        fakeKakao.stop(0);
    }

    @LocalServerPort int port;
    @Autowired SpotRepository spotRepository;
    @Autowired SpotNavigationService spotNavigationService;
    @Autowired DataSource dataSource;

    @Test
    void measure() throws Exception {
        int total = SECONDS * RPS;
        List<Spot> spots = new ArrayList<>();
        for (int i = 0; i <= total; i++) {
            spots.add(spot("보정 측정 스팟 " + i));
        }
        Spot victimSpot = spot("측정용 스팟");
        HttpClient http = HttpClient.newBuilder()
                .executor(Executors.newVirtualThreadPerTaskExecutor())
                .connectTimeout(Duration.ofSeconds(5)).build();
        URI victim = URI.create("http://127.0.0.1:" + port + "/spots/" + victimSpot.getId() + "/photos");
        for (int i = 0; i < 10; i++) {
            get(http, victim);
        }
        spotNavigationService.correctSpotNavigation(spots.get(total)); // 예열
        searchCalls.set(0);

        HikariPoolMXBean pool = dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean();
        List<Long> latency = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger errors = new AtomicInteger();
        AtomicInteger sequence = new AtomicInteger();
        ConcurrentLinkedQueue<long[]> victimResults = new ConcurrentLinkedQueue<>(); // {latencyMs, status}
        List<int[]> poolSamples = Collections.synchronizedList(new ArrayList<>()); // {active, pending}
        AtomicBoolean running = new AtomicBoolean(true);

        ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
        long start = System.nanoTime();
        workers.submit(() -> {
            while (running.get()) {
                poolSamples.add(new int[]{pool.getActiveConnections(), pool.getThreadsAwaitingConnection()});
                sleep(50);
            }
        });
        List<Future<?>> futures = new ArrayList<>();
        Future<?> loadScheduler = workers.submit(() -> dispatch(workers, start, 1000.0 / RPS, total, futures, () -> {
            long t = System.nanoTime();
            try {
                spotNavigationService.correctSpotNavigation(spots.get(sequence.getAndIncrement()));
            } catch (RuntimeException e) {
                errors.incrementAndGet();
            }
            latency.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t));
        }));
        Future<?> victimScheduler = workers.submit(() -> dispatch(workers, start, VICTIM_INTERVAL_MS, SECONDS * 1000 / VICTIM_INTERVAL_MS, futures, () -> {
            long t = System.nanoTime();
            int status = get(http, victim);
            victimResults.add(new long[]{TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t), status});
        }));
        loadScheduler.get();
        victimScheduler.get();
        synchronized (futures) {
            for (var f : futures) {
                f.get(90, TimeUnit.SECONDS);
            }
        }
        running.set(false);
        workers.shutdown();
        workers.awaitTermination(60, TimeUnit.SECONDS);

        List<Long> victimLatency = victimResults.stream().map(r -> r[0]).sorted().toList();
        long victimFailures = victimResults.stream().filter(r -> r[1] != 200).count();
        List<Long> sorted = latency.stream().sorted().toList();
        int maxActive = poolSamples.stream().mapToInt(s -> s[0]).max().orElse(0);
        int maxPending = poolSamples.stream().mapToInt(s -> s[1]).max().orElse(0);
        long pendingSamples = poolSamples.stream().filter(s -> s[1] > 0).count();
        String text = String.format("""

                ===== 진입점 보정 측정: %s =====
                조건: 카카오 장소 검색 지연 %dms(결과 없음 → 스팟당 2회 검색), 처음 보정하는 스팟 초당 %d건 × %d초, H2, 풀 최대 10·대기 30초, %s
                [진입점 보정] SpotNavigationService.correctSpotNavigation
                  처리 %d건, 실패 %d건, 소요 p50 %dms / 최대 %dms, 카카오 검색 %d회
                [영향받는 다른 API] GET /spots/{id}/photos (DB만 사용, 200ms마다)
                  요청 %d건, 실패 %d건, 응답 p50 %dms / p99 %dms / 최대 %dms
                [DB 커넥션 풀]
                  사용 중 최대 %d/10, 대기 최대 %d명, 대기자가 있던 시간 %.0f%%
                """, LABEL, DELAY_MS, RPS, SECONDS, LocalDateTime.now().withNano(0),
                sorted.size(), errors.get(), pct(sorted, 50), last(sorted), searchCalls.get(),
                victimLatency.size(), victimFailures, pct(victimLatency, 50), pct(victimLatency, 99), last(victimLatency),
                maxActive, maxPending, poolSamples.isEmpty() ? 0 : 100.0 * pendingSamples / poolSamples.size());
        System.out.println(text);
        Path out = Path.of("build", "measure", "navigation-" + LABEL + ".txt");
        Files.createDirectories(out.getParent());
        Files.writeString(out, text, StandardCharsets.UTF_8);
    }

    private Spot spot(String name) {
        return spotRepository.save(Spot.builder()
                .name(name).address("서울특별시 종로구 사직로 161")
                .latitude(37.5796).longitude(126.9770)
                .source(SpotSource.TOUR_API).status(SpotStatus.APPROVED).build());
    }

    private static int get(HttpClient http, URI uri) {
        try {
            HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(60)).GET().build();
            return http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (Exception e) {
            return -1;
        }
    }

    /** {@code intervalMs}마다 {@code task}를 새 가상 스레드로 띄운다. 띄운 작업은 {@code futures}에 모은다. */
    private static void dispatch(ExecutorService workers, long start, double intervalMs, int count,
                                 List<Future<?>> futures, Runnable task) {
        for (int i = 0; i < count; i++) {
            long due = start + (long) (i * intervalMs * 1_000_000);
            long wait = due - System.nanoTime();
            if (wait > 0) {
                try {
                    TimeUnit.NANOSECONDS.sleep(wait);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            Future<?> f = workers.submit(task);
            synchronized (futures) {
                futures.add(f);
            }
        }
    }

    private static long pct(List<Long> sorted, int p) {
        if (sorted.isEmpty()) {
            return 0;
        }
        int index = (int) Math.ceil(p / 100.0 * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(index, sorted.size() - 1)));
    }

    private static long last(List<Long> sorted) {
        return sorted.isEmpty() ? 0 : sorted.get(sorted.size() - 1);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static int intEnv(String name, int fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : Integer.parseInt(value);
    }
}
