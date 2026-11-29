package com.project.picngo.measure;

import com.project.picngo.spot.domain.Spot;
import com.project.picngo.spot.domain.enums.SpotSource;
import com.project.picngo.spot.domain.enums.SpotStatus;
import com.project.picngo.spot.repository.SpotRepository;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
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
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 외부 API가 느려질 때 DB 커넥션이 묶여 다른 기능까지 느려지는지 측정한다.
 *
 * <p>구성
 * <ul>
 *   <li>가짜 TourAPI: 로컬 HTTP 서버가 정상 응답을 {@code EXT_DELAY_MS}만큼 늦게 준다.
 *       기본 2초는 서킷브레이커의 느린 호출 기준(3초)보다 짧아 서킷이 열리지 않는 구간이다.</li>
 *   <li>부하: {@code GET /spots/nearby}를 초당 {@code NEARBY_RPS}건씩 정해진 시각에 보낸다(고정 유입량).</li>
 *   <li>피해 측정: DB만 쓰는 {@code GET /spots/{id}/photos}를 200ms마다 정해진 시각에 보낸다.
 *       앞 요청이 끝나길 기다리지 않으므로 지연이 가려지지 않는다.</li>
 *   <li>커넥션 풀: 운영 기본값과 같게 최대 10개, 대기 30초. 50ms마다 사용 중·대기 수를 기록한다.</li>
 * </ul>
 *
 * <p>로컬 Redis·RabbitMQ가 떠 있어야 하고, 이 테스트 하나만 실행한다. DB는 H2라 커넥션 풀 동작만 본다.
 * <pre>
 * $env:EXTERNAL_LATENCY_MEASURE="true"; $env:LABEL="before"; ./gradlew test --tests "*ExternalLatencyConnectionHoldTest"
 * </pre>
 * 결과는 콘솔과 {@code build/measure/external-latency-{LABEL}.txt}에 남는다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "EXTERNAL_LATENCY_MEASURE", matches = "true")
class ExternalLatencyConnectionHoldTest {

    private static final int DELAY_MS = intEnv("EXT_DELAY_MS", 2000);
    private static final int NEARBY_RPS = intEnv("NEARBY_RPS", 10);
    private static final int SECONDS = intEnv("LOAD_SECONDS", 20);
    private static final String LABEL = System.getenv().getOrDefault("LABEL", "run");
    private static final String OSIV = System.getenv().getOrDefault("OSIV", "true");
    /** nearby: GET /spots/nearby (TourAPI) / related: GET /spots/{id}/related (연관 관광지 API) / semantic: GET /spots/search (OpenAI 임베딩) */
    private static final String TARGET = System.getenv().getOrDefault("TARGET", "nearby");
    private static final int VICTIM_INTERVAL_MS = 200;

    private static final String EMPTY_TOUR_RESPONSE = """
            {"response":{"header":{"resultCode":"0000","resultMsg":"OK"},
             "body":{"items":"","numOfRows":0,"pageNo":1,"totalCount":0}}}""";

    // 연관 관광지 응답. 항목이 있어야 외부 호출 뒤의 DB 조회(이름으로 스팟 매칭)까지 실제 흐름대로 돈다.
    private static final String RELATED_RESPONSE = """
            {"response":{"header":{"resultCode":"0000","resultMsg":"OK"},
             "body":{"items":{"item":[
               {"rlteTatsNm":"연관 명소 A","rlteRank":"1","rlteCtgryLclsNm":"관광지"},
               {"rlteTatsNm":"연관 명소 B","rlteRank":"2","rlteCtgryLclsNm":"관광지"},
               {"rlteTatsNm":"연관 명소 C","rlteRank":"3","rlteCtgryLclsNm":"관광지"}]},
             "numOfRows":3,"pageNo":1,"totalCount":3}}}""";

    private static final String EMBEDDING_RESPONSE = """
            {"data":[{"embedding":[0.1,0.2,0.3]}]}""";

    static HttpServer fakeTourApi;
    static final AtomicInteger externalCalls = new AtomicInteger();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        fakeTourApi = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fakeTourApi.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        fakeTourApi.createContext("/", exchange -> {
            externalCalls.incrementAndGet();
            try {
                Thread.sleep(DELAY_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            String path = exchange.getRequestURI().getPath();
            String json = path.contains("searchKeyword1") ? RELATED_RESPONSE
                    : path.contains("embeddings") ? EMBEDDING_RESPONSE
                    : EMPTY_TOUR_RESPONSE;
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        fakeTourApi.start();

        registry.add("tour.api.base-url", () -> "http://127.0.0.1:" + fakeTourApi.getAddress().getPort());
        registry.add("tar-rlte-tar.api.base-url", () -> "http://127.0.0.1:" + fakeTourApi.getAddress().getPort());
        registry.add("tar-rlte-tar.api.key", () -> "measure-key"); // 키가 비면 클라이언트가 외부를 부르지 않는다
        // 시맨틱 검색: 운영처럼 켜고, OpenAI 대신 가짜 서버로 보낸다.
        registry.add("picngo.search.semantic-fallback", () -> "true");
        registry.add("picngo.embedding.api-key", () -> "measure-key");
        registry.add("picngo.embedding.base-url", () -> "http://127.0.0.1:" + fakeTourApi.getAddress().getPort() + "/embeddings");
        // 운영 기본값과 같게 둔다(application.yaml에 따로 설정이 없다).
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "10");
        registry.add("spring.datasource.hikari.connection-timeout", () -> "30000");
        registry.add("spring.jpa.open-in-view", () -> OSIV);
        // 실험용 추가 설정: EXTRA_PROPS="키=값;키=값"
        for (String pair : System.getenv().getOrDefault("EXTRA_PROPS", "").split(";")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                String key = pair.substring(0, eq).trim();
                String value = pair.substring(eq + 1).trim();
                registry.add(key, () -> value);
            }
        }
    }

    @AfterAll
    static void stop() {
        fakeTourApi.stop(0);
    }

    @LocalServerPort int port;
    @Autowired SpotRepository spotRepository;
    @Autowired DataSource dataSource;
    @Autowired StringRedisTemplate redisTemplate;

    @Test
    void measure() throws Exception {
        Spot spot = spotRepository.save(Spot.builder()
                .name("측정용 스팟").address("서울특별시 종로구 사직로 161")
                .latitude(37.5796).longitude(126.9770)
                .source(SpotSource.TOUR_API).status(SpotStatus.APPROVED).build());
        HikariPoolMXBean pool = dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean();
        HttpClient http = HttpClient.newBuilder()
                .executor(Executors.newVirtualThreadPerTaskExecutor())
                .connectTimeout(Duration.ofSeconds(5)).build();
        // 부하 대상. related는 같은 스팟이면 Redis 캐시(24시간)가 걸려 외부를 안 부르므로
        // 요청마다 다른 스팟을 쓰고, 시작 전에 캐시를 비운다.
        List<URI> targets = new ArrayList<>();
        if ("related".equals(TARGET)) {
            Set<String> keys = redisTemplate.keys("spot:related:*");
            if (keys != null && !keys.isEmpty()) {
                redisTemplate.delete(keys);
            }
            for (int i = 0; i <= SECONDS * NEARBY_RPS + 1; i++) {
                Spot s = spotRepository.save(Spot.builder()
                        // 연관 관광지 클라이언트는 검색어를 인코딩하지 않고 주소에 넣는다. 공백이 있으면 주소를 못 만들고,
                        // 한글은 그대로 나가 측정용 서버(JDK HttpServer)가 400으로 거절한다. 그래서 측정용 이름은 영문으로 둔다.
                        .name("MeasureSpot" + i).address("서울특별시 종로구 사직로 161")
                        .latitude(37.5796).longitude(126.9770)
                        .source(SpotSource.TOUR_API).status(SpotStatus.APPROVED).build());
                targets.add(URI.create("http://127.0.0.1:" + port + "/spots/" + s.getId() + "/related?limit=10"));
            }
        } else if ("semantic".equals(TARGET)) {
            // 앞 4단계(기본·띄어쓰기 무시·비슷한 글자·오타)에서 0건이어야 5단계 시맨틱까지 간다.
            // 어떤 스팟 이름과도 겹치지 않고 테마 키워드도 아닌 검색어를 요청마다 다르게 쓴다.
            for (int i = 0; i <= SECONDS * NEARBY_RPS + 1; i++) {
                targets.add(URI.create("http://127.0.0.1:" + port + "/spots/search?keyword=zqxwvmeasure" + i));
            }
        } else {
            targets.add(URI.create("http://127.0.0.1:" + port + "/spots/nearby?lat=37.5796&lng=126.9770&radiusKm=5&limit=20"));
        }
        AtomicInteger nextTarget = new AtomicInteger();
        URI nearby = targets.get(0);
        URI victim = URI.create("http://127.0.0.1:" + port + "/spots/" + spot.getId() + "/photos");

        // 예열: 첫 커넥션·JIT·클래스 로딩을 측정에서 뺀다.
        for (int i = 0; i < 10; i++) {
            send(http, victim);
        }
        send(http, targets.get(nextTarget.getAndIncrement() % targets.size()));
        externalCalls.set(0);

        List<Long> nearbyLatency = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger nearbyErrors = new AtomicInteger();
        ConcurrentLinkedQueue<long[]> victimResults = new ConcurrentLinkedQueue<>(); // {latencyMs, status}
        List<int[]> poolSamples = Collections.synchronizedList(new ArrayList<>()); // {active, pending}
        AtomicBoolean running = new AtomicBoolean(true);

        ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
        long start = System.nanoTime();

        // 커넥션 풀 표본
        workers.submit(() -> {
            while (running.get()) {
                poolSamples.add(new int[]{pool.getActiveConnections(), pool.getThreadsAwaitingConnection()});
                sleep(50);
            }
        });
        // 두 API 모두 정해진 시각마다 보낸다(고정 유입량). 서버가 느려져도 보내는 양은 그대로라
        // 앞 요청이 끝나길 기다리느라 지연이 가려지지 않는다.
        List<Future<?>> futures = new ArrayList<>();
        Future<?> nearbyScheduler = workers.submit(() -> dispatch(workers, start, 1000.0 / NEARBY_RPS, SECONDS * NEARBY_RPS, futures, () -> {
            long t = System.nanoTime();
            int status = send(http, targets.get(nextTarget.getAndIncrement() % targets.size()));
            nearbyLatency.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t));
            if (status != 200) {
                nearbyErrors.incrementAndGet();
            }
        }));
        Future<?> victimScheduler = workers.submit(() -> dispatch(workers, start, VICTIM_INTERVAL_MS, SECONDS * 1000 / VICTIM_INTERVAL_MS, futures, () -> {
            long t = System.nanoTime();
            int status = send(http, victim);
            victimResults.add(new long[]{TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t), status});
        }));
        nearbyScheduler.get();
        victimScheduler.get();
        synchronized (futures) {
            for (var f : futures) {
                f.get(90, TimeUnit.SECONDS);
            }
        }
        running.set(false);
        workers.shutdown();
        workers.awaitTermination(60, TimeUnit.SECONDS);

        report(nearbyLatency, nearbyErrors.get(), new ArrayList<>(victimResults), poolSamples);
    }

    private void report(List<Long> nearbyLatency, int nearbyErrors, List<long[]> victim, List<int[]> poolSamples) throws Exception {
        List<Long> victimLatency = victim.stream().map(r -> r[0]).sorted().toList();
        long victimFailures = victim.stream().filter(r -> r[1] != 200).count();
        long victimOver1s = victimLatency.stream().filter(l -> l > 1000).count();
        List<Long> nearbySorted = nearbyLatency.stream().sorted().toList();
        int maxActive = poolSamples.stream().mapToInt(s -> s[0]).max().orElse(0);
        int maxPending = poolSamples.stream().mapToInt(s -> s[1]).max().orElse(0);
        long pendingSamples = poolSamples.stream().filter(s -> s[1] > 0).count();

        String text = String.format("""

                ===== 외부 API 지연 측정: %s =====
                조건: 외부 지연 %dms, 초당 %d건 유입, %d초, 풀 최대 10, OSIV=%s, 추가 설정=[%s], H2, %s
                [느린 외부 호출 API] %s
                  처리 %d건 (%.1f건/초), 실패 %d건
                  응답 p50 %dms / p95 %dms / 최대 %dms
                  외부 API 실제 호출 %d건
                [영향받는 다른 API] GET /spots/{id}/photos (DB만 사용, 200ms마다)
                  요청 %d건, 실패 %d건, 1초 넘은 요청 %d건
                  응답 p50 %dms / p95 %dms / p99 %dms / 최대 %dms
                [DB 커넥션 풀]
                  사용 중 최대 %d/10, 대기 최대 %d명, 대기자가 있던 시간 %.0f%%
                """,
                LABEL, DELAY_MS, NEARBY_RPS, SECONDS, OSIV, System.getenv().getOrDefault("EXTRA_PROPS", ""), LocalDateTime.now().withNano(0),
                "related".equals(TARGET) ? "GET /spots/{id}/related (요청마다 다른 스팟)"
                        : "semantic".equals(TARGET) ? "GET /spots/search (시맨틱 단계까지, 요청마다 다른 검색어)"
                        : "GET /spots/nearby",
                nearbySorted.size(), nearbySorted.size() / (double) SECONDS, nearbyErrors,
                pct(nearbySorted, 50), pct(nearbySorted, 95), last(nearbySorted),
                externalCalls.get(),
                victim.size(), victimFailures, victimOver1s,
                pct(victimLatency, 50), pct(victimLatency, 95), pct(victimLatency, 99), last(victimLatency),
                maxActive, maxPending, poolSamples.isEmpty() ? 0 : 100.0 * pendingSamples / poolSamples.size());
        System.out.println(text);
        Path out = Path.of("build", "measure", "external-latency-" + LABEL + ".txt");
        Files.createDirectories(out.getParent());
        Files.writeString(out, text, StandardCharsets.UTF_8);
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

    private static int send(HttpClient http, URI uri) {
        try {
            HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(40)).GET().build();
            return http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (Exception e) {
            return -1;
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
