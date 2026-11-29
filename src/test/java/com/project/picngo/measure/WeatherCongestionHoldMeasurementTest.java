package com.project.picngo.measure;

import com.project.picngo.auth.service.JwtTokenProvider;
import com.project.picngo.course.domain.Course;
import com.project.picngo.course.domain.CourseSpot;
import com.project.picngo.course.repository.CourseRepository;
import com.project.picngo.course.repository.CourseSpotRepository;
import com.project.picngo.spot.domain.Spot;
import com.project.picngo.spot.domain.enums.SpotSource;
import com.project.picngo.spot.domain.enums.SpotStatus;
import com.project.picngo.spot.repository.SpotRepository;
import com.project.picngo.user.domain.User;
import com.project.picngo.user.repository.UserRepository;
import com.sun.net.httpserver.HttpExchange;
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
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 날씨·혼잡도를 보여 주는 화면 API가 캐시가 없을 때 외부 API를 기다리는 동안 DB 커넥션을 쥐는지 측정한다.
 *
 * <p>구성
 * <ul>
 *   <li>가짜 외부 서버 하나가 기상청(단기·중기 예보), 일출·일몰, 대기질, 관광공사 혼잡도를 모두 흉내 낸다.
 *       모든 응답을 {@code EXT_DELAY_MS}(기본 2초) 늦게 준다.</li>
 *   <li>캐시가 걸리지 않게 요청마다 다른 스팟을 쓴다. 날씨 캐시는 0.1도 격자 단위라 스팟 좌표도 0.1도씩 떨어뜨린다.
 *       대상마다 시작 전에 Redis의 날씨·혼잡도 캐시를 비운다.</li>
 *   <li>대상마다: 요청을 초당 {@code LOAD_RPS}건씩 {@code LOAD_SECONDS}초 동안 보낸다(고정 유입량).
 *       DB만 쓰는 {@code GET /spots/{id}/photos}를 200ms마다 보내 피해를 잰다. 풀은 운영과 같게 10개, 대기 30초.</li>
 * </ul>
 *
 * <p>로컬 Redis·RabbitMQ가 떠 있어야 하고, 이 테스트 하나만 실행한다. DB는 H2라 커넥션 동작만 본다.
 * <pre>
 * $env:WEATHER_CONGESTION_MEASURE="true"; $env:LABEL="before"; ./gradlew test --tests "*WeatherCongestionHoldMeasurementTest" --rerun
 * </pre>
 * 결과는 콘솔과 {@code build/measure/weather-congestion-{LABEL}.txt}에 남는다.
 * {@code TARGETS=congestion,photogenic}처럼 골라 돌릴 수 있다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "WEATHER_CONGESTION_MEASURE", matches = "true")
class WeatherCongestionHoldMeasurementTest {

    private static final int DELAY_MS = intEnv("EXT_DELAY_MS", 2000);
    private static final int RPS = intEnv("LOAD_RPS", 2);
    private static final int SECONDS = intEnv("LOAD_SECONDS", 20);
    private static final int VICTIM_INTERVAL_MS = 200;
    private static final String LABEL = System.getenv().getOrDefault("LABEL", "run");
    private static final List<String> TARGETS = List.of(
            System.getenv().getOrDefault("TARGETS", "congestion,photogenic,courseWeather,spotAlert").split(","));
    private static final int GRID = 21; // 위도·경도 21칸씩, 0.1도 간격

    private static final String KMA_SHORT_EMPTY = """
            {"response":{"header":{"resultCode":"00","resultMsg":"NORMAL_SERVICE"},
             "body":{"dataType":"JSON","items":{"item":[]},"pageNo":1,"numOfRows":10,"totalCount":0}}}""";
    private static final String KMA_MID = """
            {"response":{"header":{"resultCode":"00","resultMsg":"NORMAL_SERVICE"},
             "body":{"dataType":"JSON","items":{"item":[{"regId":"11B00000"}]},"pageNo":1,"numOfRows":10,"totalCount":1}}}""";
    private static final String SUNRISE = """
            {"results":{"sunrise":"2026-11-29T22:30:00+00:00","sunset":"2026-11-30T08:15:00+00:00","solar_noon":"2026-11-30T03:20:00+00:00"},"status":"OK"}""";
    private static final String AIR = """
            {"response":{"body":{"items":[{"stationName":"측정","pm10Value":"20","pm25Value":"10","o3Value":"0.02","pm10Grade":"1","o3Grade":"1"}]}}}""";
    private static final String TOUR_EMPTY = """
            {"response":{"header":{"resultCode":"0000","resultMsg":"OK"},
             "body":{"items":"","numOfRows":0,"pageNo":1,"totalCount":0}}}""";

    static HttpServer fakeApis;
    static final AtomicInteger externalCalls = new AtomicInteger();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        fakeApis = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fakeApis.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        fakeApis.createContext("/", WeatherCongestionHoldMeasurementTest::handle);
        fakeApis.start();
        String url = "http://127.0.0.1:" + fakeApis.getAddress().getPort();
        registry.add("weather.api.kma-url", () -> url);
        registry.add("weather.api.sunrise-url", () -> url);
        registry.add("air.quality.base-url", () -> url + "/air");
        registry.add("congestion.api.base-url", () -> url);
        registry.add("congestion.api.key", () -> "measure-key"); // 키가 비면 클라이언트가 외부를 부르지 않는다
        // 운영 기본값과 같게 둔다(application.yaml에 따로 설정이 없다).
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "10");
        registry.add("spring.datasource.hikari.connection-timeout", () -> "30000");
    }

    private static void handle(HttpExchange exchange) throws IOException {
        externalCalls.incrementAndGet();
        sleep(DELAY_MS);
        String path = exchange.getRequestURI().getPath();
        String json = path.contains("getVilageFcst") ? KMA_SHORT_EMPTY
                : path.contains("getMidLandFcst") || path.contains("getMidTa") ? KMA_MID
                : path.endsWith("/json") ? SUNRISE
                : path.startsWith("/air") ? AIR
                : TOUR_EMPTY;
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    @AfterAll
    static void stop() {
        fakeApis.stop(0);
    }

    @LocalServerPort int port;
    @Autowired SpotRepository spotRepository;
    @Autowired UserRepository userRepository;
    @Autowired CourseRepository courseRepository;
    @Autowired CourseSpotRepository courseSpotRepository;
    @Autowired JwtTokenProvider jwtTokenProvider;
    @Autowired StringRedisTemplate redisTemplate;
    @Autowired DataSource dataSource;

    private final AtomicInteger gridIndex = new AtomicInteger();
    private HttpClient http;

    /** 요청 하나를 만드는 방법. 인자는 요청 순번(-1은 예열)이다. */
    private record Target(String name, String endpoint, List<HttpRequest> requests) {
    }

    @Test
    void measure() throws Exception {
        http = HttpClient.newBuilder()
                .executor(Executors.newVirtualThreadPerTaskExecutor())
                .connectTimeout(Duration.ofSeconds(5)).build();
        Spot victimSpot = spot();
        URI victim = uri("/spots/" + victimSpot.getId() + "/photos");
        for (int i = 0; i < 10; i++) {
            send(HttpRequest.newBuilder(victim).GET().build());
        }
        User user = userRepository.save(User.createLocalUser(
                "measure-" + UUID.randomUUID() + "@measure.test", "{noop}x", "측정" + UUID.randomUUID().toString().substring(0, 6), null));
        String token = jwtTokenProvider.createAccessToken(user);

        StringBuilder report = new StringBuilder(String.format("""

                ===== 날씨·혼잡도 측정: %s =====
                조건: 외부 응답 지연 %dms(호출마다), 요청마다 다른 스팟(캐시 없음), 초당 %d건 × %d초, H2, 풀 최대 10·대기 30초, %s
                """, LABEL, DELAY_MS, RPS, SECONDS, LocalDateTime.now().withNano(0)));
        for (String name : TARGETS) {
            Target target = prepare(name.trim(), user, token);
            clearCaches();
            int warmStatus = send(target.requests().get(0));
            if (warmStatus != 200) {
                throw new IllegalStateException(name + " 예열 요청이 " + warmStatus + "로 실패했다");
            }
            report.append(measure(target, victim));
        }
        System.out.println(report);
        Path out = Path.of("build", "measure", "weather-congestion-" + LABEL + ".txt");
        Files.createDirectories(out.getParent());
        Files.writeString(out, report.toString(), StandardCharsets.UTF_8);
    }

    /** 대상마다 요청 목록을 만든다. 0번은 예열용이다. */
    private Target prepare(String name, User user, String token) {
        int count = SECONDS * RPS + 1;
        List<HttpRequest> requests = new ArrayList<>();
        String today = LocalDate.now(ZoneId.of("Asia/Seoul")).toString();
        for (int i = 0; i < count; i++) {
            Spot spot = spot();
            URI uri = switch (name) {
                case "congestion" -> uri("/spots/" + spot.getId() + "/congestion");
                case "photogenic" -> uri("/spots/" + spot.getId() + "/photogenic-score?date=" + today + "&time=17:00");
                case "courseWeather" -> {
                    Course course = courseRepository.save(Course.builder().userId(user.getId()).title("측정 코스")
                            .startDate(LocalDate.now(ZoneId.of("Asia/Seoul"))).endDate(LocalDate.now(ZoneId.of("Asia/Seoul"))).build());
                    courseSpotRepository.save(CourseSpot.builder().course(course).spotId(spot.getId())
                            .dayNumber(1).sequenceOrder(1).build());
                    yield uri("/courses/" + course.getId() + "/weather");
                }
                case "spotAlert" -> uri("/spot-alerts/" + spot.getId());
                default -> throw new IllegalArgumentException("알 수 없는 대상: " + name);
            };
            requests.add(HttpRequest.newBuilder(uri).header("Authorization", "Bearer " + token)
                    .timeout(Duration.ofSeconds(60)).GET().build());
        }
        String endpoint = switch (name) {
            case "congestion" -> "GET /spots/{id}/congestion";
            case "photogenic" -> "GET /spots/{id}/photogenic-score";
            case "courseWeather" -> "GET /courses/{id}/weather";
            default -> "GET /spot-alerts/{spotId}";
        };
        return new Target(name, endpoint, requests);
    }

    private void clearCaches() {
        for (String pattern : List.of("weather:*", "congestion:*")) {
            Set<String> keys = redisTemplate.keys(pattern);
            if (keys != null && !keys.isEmpty()) {
                redisTemplate.delete(keys);
            }
        }
    }

    private String measure(Target target, URI victim) throws Exception {
        externalCalls.set(0);
        HikariPoolMXBean pool = dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean();
        List<Long> latency = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger errors = new AtomicInteger();
        AtomicInteger sequence = new AtomicInteger(1);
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
        Future<?> loadScheduler = workers.submit(() -> dispatch(workers, start, 1000.0 / RPS, SECONDS * RPS, futures, () -> {
            long t = System.nanoTime();
            int status = send(target.requests().get(sequence.getAndIncrement()));
            latency.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t));
            if (status != 200) {
                errors.incrementAndGet();
            }
        }));
        Future<?> victimScheduler = workers.submit(() -> dispatch(workers, start, VICTIM_INTERVAL_MS, SECONDS * 1000 / VICTIM_INTERVAL_MS, futures, () -> {
            long t = System.nanoTime();
            int status = send(HttpRequest.newBuilder(victim).timeout(Duration.ofSeconds(60)).GET().build());
            victimResults.add(new long[]{TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t), status});
        }));
        loadScheduler.get();
        victimScheduler.get();
        synchronized (futures) {
            for (var f : futures) {
                f.get(120, TimeUnit.SECONDS);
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
        return String.format("""
                [%s] %s
                  처리 %d건, 실패 %d건, 응답 p50 %dms / 최대 %dms, 외부 호출 %d회
                  사진 목록(DB만) 요청 %d건, 실패 %d건, 응답 p50 %dms / p99 %dms / 최대 %dms
                  커넥션 사용 중 최대 %d/10, 대기 최대 %d명, 대기자가 있던 시간 %.0f%%
                """, target.name(), target.endpoint(),
                sorted.size(), errors.get(), pct(sorted, 50), last(sorted), externalCalls.get(),
                victimLatency.size(), victimFailures, pct(victimLatency, 50), pct(victimLatency, 99), last(victimLatency),
                maxActive, maxPending, poolSamples.isEmpty() ? 0 : 100.0 * pendingSamples / poolSamples.size());
    }

    /** 0.1도씩 떨어진 좌표의 스팟. 날씨 캐시(0.1도 격자)가 서로 겹치지 않는다. */
    private Spot spot() {
        int g = gridIndex.getAndIncrement();
        double lat = 35.0 + 0.1 * ((g / GRID) % GRID);
        double lng = 126.6 + 0.1 * (g % GRID);
        return spotRepository.save(Spot.builder()
                .name("측정 스팟 " + g).address("서울특별시 종로구 사직로 161")
                .latitude(lat).longitude(lng)
                .source(SpotSource.TOUR_API).status(SpotStatus.APPROVED).build());
    }

    private int send(HttpRequest request) {
        try {
            return http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (Exception e) {
            return -1;
        }
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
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
