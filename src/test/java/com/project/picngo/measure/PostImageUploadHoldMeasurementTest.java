package com.project.picngo.measure;

import com.project.picngo.auth.service.JwtTokenProvider;
import com.project.picngo.common.image.dto.ImageUploadResult;
import com.project.picngo.common.image.service.ImageStorageService;
import com.project.picngo.spot.domain.Spot;
import com.project.picngo.spot.domain.enums.SpotSource;
import com.project.picngo.spot.domain.enums.SpotStatus;
import com.project.picngo.spot.repository.SpotRepository;
import com.project.picngo.user.domain.User;
import com.project.picngo.user.repository.UserRepository;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import javax.sql.DataSource;
import java.io.ByteArrayOutputStream;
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
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;

/**
 * 사진 업로드(S3)가 느릴 때 게시글 작성·수정이 DB 커넥션과 행 잠금을 얼마나 오래 쥐는지 측정한다.
 *
 * <p>구성
 * <ul>
 *   <li>가짜 S3: {@link ImageStorageService#upload}가 {@code UPLOAD_DELAY_MS}(기본 2초) 뒤에 성공한다.
 *       EXIF 동의는 둘 다 거절으로 보내 카카오 주소 변환은 부르지 않는다(외부 호출은 S3 하나).</li>
 *   <li>① 커넥션 풀: {@code POST /posts}(사진 1장)를 초당 {@code POST_RPS}건씩 {@code LOAD_SECONDS}초 동안 보낸다.
 *       DB만 쓰는 {@code GET /spots/{id}/photos}를 200ms마다 보내 피해를 잰다. 풀은 운영과 같게 10개, 대기 30초.</li>
 *   <li>② 행 잠금: 한 글을 사진 1장 바꿔 수정({@code PATCH /posts/{id}})하는 동안, 300ms 뒤에 다른 사용자가
 *       같은 글에 좋아요({@code POST /posts/{id}/like})를 누른다. 좋아요도 같은 글을 잠그므로 수정이 끝날 때까지 기다린다.
 *       {@code LOCK_ROUNDS}번 반복한다. H2 잠금 대기는 MySQL 기본값(50초)에 맞춘다.</li>
 * </ul>
 *
 * <p>로컬 Redis·RabbitMQ가 떠 있어야 하고, 이 테스트 하나만 실행한다. DB는 H2라 커넥션·잠금 동작만 본다.
 * <pre>
 * $env:POST_UPLOAD_MEASURE="true"; $env:LABEL="before"; ./gradlew test --tests "*PostImageUploadHoldMeasurementTest" --rerun
 * </pre>
 * 결과는 콘솔과 {@code build/measure/post-upload-{LABEL}.txt}에 남는다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "POST_UPLOAD_MEASURE", matches = "true")
class PostImageUploadHoldMeasurementTest {

    private static final int DELAY_MS = intEnv("UPLOAD_DELAY_MS", 2000);
    private static final int POST_RPS = intEnv("POST_RPS", 5);
    private static final int SECONDS = intEnv("LOAD_SECONDS", 20);
    private static final int LOCK_ROUNDS = intEnv("LOCK_ROUNDS", 10);
    private static final int LIKE_AFTER_MS = 300;
    private static final int VICTIM_INTERVAL_MS = 200;
    private static final String LABEL = System.getenv().getOrDefault("LABEL", "run");
    private static final String BOUNDARY = "measure-boundary";
    // 가짜 JPEG. EXIF를 읽지 않으므로 내용은 상관없다.
    private static final byte[] IMAGE = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xD9};

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        // 운영 기본값과 같게 둔다(application.yaml에 따로 설정이 없다).
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "10");
        registry.add("spring.datasource.hikari.connection-timeout", () -> "30000");
        // H2 잠금 대기 기본값은 1초다. MySQL(innodb_lock_wait_timeout 기본 50초)처럼 기다리게 맞춘다.
        registry.add("spring.datasource.url",
                () -> "jdbc:h2:mem:postuploadmeasure;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=50000");
    }

    @LocalServerPort int port;
    @Autowired SpotRepository spotRepository;
    @Autowired UserRepository userRepository;
    @Autowired JwtTokenProvider jwtTokenProvider;
    @Autowired DataSource dataSource;
    @MockitoBean ImageStorageService imageStorageService;

    private final AtomicInteger uploadDelay = new AtomicInteger(0);
    private final AtomicInteger uploads = new AtomicInteger();
    private HttpClient http;

    @Test
    void measure() throws Exception {
        given(imageStorageService.upload(any(), anyString())).willAnswer(invocation -> {
            uploads.incrementAndGet();
            sleep(uploadDelay.get());
            String key = invocation.getArgument(1) + "/" + UUID.randomUUID() + ".jpg";
            return new ImageUploadResult(key, "https://s3.example/" + key);
        });
        given(imageStorageService.getPresignedUrl(anyString())).willReturn("https://s3.example/presigned");

        http = HttpClient.newBuilder()
                .executor(Executors.newVirtualThreadPerTaskExecutor())
                .connectTimeout(Duration.ofSeconds(5)).build();
        Spot spot = spotRepository.save(Spot.builder()
                .name("측정용 스팟").address("서울특별시 종로구 사직로 161")
                .latitude(37.5796).longitude(126.9770)
                .source(SpotSource.TOUR_API).status(SpotStatus.APPROVED).build());
        String authorToken = token("author");
        String likerToken = token("liker");
        URI victim = uri("/spots/" + spot.getId() + "/photos");

        // 예열: 첫 커넥션·JIT·클래스 로딩을 측정에서 뺀다. 이때는 업로드 지연 없이 보낸다.
        for (int i = 0; i < 10; i++) {
            get(victim);
        }
        String created = createPost(authorToken).body();
        long postId = Long.parseLong(created.replaceAll("(?s).*?\"id\":(\\d+).*", "$1"));
        String lockReport = measureRowLock(authorToken, likerToken, postId);
        String poolReport = measurePool(authorToken, victim);

        String text = String.format("""

                ===== 사진 업로드 측정: %s =====
                조건: 업로드 지연 %dms, H2(잠금 대기 50초), 풀 최대 10·대기 30초, %s
                %s%s""", LABEL, DELAY_MS, LocalDateTime.now().withNano(0), lockReport, poolReport);
        System.out.println(text);
        Path out = Path.of("build", "measure", "post-upload-" + LABEL + ".txt");
        Files.createDirectories(out.getParent());
        Files.writeString(out, text, StandardCharsets.UTF_8);
    }

    /** ② 글을 수정하는 동안 같은 글의 좋아요가 얼마나 기다리는지. */
    private String measureRowLock(String authorToken, String likerToken, long postId) throws Exception {
        uploadDelay.set(DELAY_MS);
        List<Long> likeLatency = new ArrayList<>();
        List<Long> updateLatency = new ArrayList<>();
        int likeFailures = 0;
        int updateFailures = 0;
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        for (int round = 0; round < LOCK_ROUNDS; round++) {
            long updateStart = System.nanoTime();
            // 기존 사진은 모두 빼고 새 사진 1장으로 바꾼다. 매번 사진 수가 1장으로 유지된다.
            Future<HttpResponse<String>> update = executor.submit(() -> updatePost(authorToken, postId));
            sleep(LIKE_AFTER_MS);
            long likeStart = System.nanoTime();
            int likeStatus = send(HttpRequest.newBuilder(uri("/posts/" + postId + "/like"))
                    .header("Authorization", "Bearer " + likerToken)
                    .POST(HttpRequest.BodyPublishers.noBody()));
            likeLatency.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - likeStart));
            HttpResponse<String> updated = update.get(90, TimeUnit.SECONDS);
            updateLatency.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - updateStart));
            if (likeStatus != 200) {
                likeFailures++;
            }
            if (updated.statusCode() != 200) {
                updateFailures++;
            }
        }
        executor.shutdown();
        List<Long> likes = likeLatency.stream().sorted().toList();
        List<Long> updates = updateLatency.stream().sorted().toList();
        return String.format("""
                [② 행 잠금] 글 수정(사진 1장 교체) 중 %dms 뒤 같은 글에 좋아요, %d회
                  좋아요 응답 p50 %dms / 최대 %dms, 실패 %d건
                  수정 응답 p50 %dms / 최대 %dms, 실패 %d건
                """, LIKE_AFTER_MS, LOCK_ROUNDS,
                pct(likes, 50), last(likes), likeFailures,
                pct(updates, 50), last(updates), updateFailures);
    }

    /** ① 글 작성이 몰릴 때 커넥션 풀과 DB만 쓰는 다른 API가 어떻게 되는지. */
    private String measurePool(String authorToken, URI victim) throws Exception {
        uploadDelay.set(DELAY_MS);
        uploads.set(0);
        HikariPoolMXBean pool = dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean();
        List<Long> postLatency = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger postErrors = new AtomicInteger();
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
        // 두 API 모두 정해진 시각마다 보낸다(고정 유입량). 앞 요청이 끝나길 기다리지 않아 지연이 가려지지 않는다.
        List<Future<?>> futures = new ArrayList<>();
        Future<?> postScheduler = workers.submit(() -> dispatch(workers, start, 1000.0 / POST_RPS, SECONDS * POST_RPS, futures, () -> {
            long t = System.nanoTime();
            int status = createPost(authorToken).statusCode();
            postLatency.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t));
            if (status != 201) {
                postErrors.incrementAndGet();
            }
        }));
        Future<?> victimScheduler = workers.submit(() -> dispatch(workers, start, VICTIM_INTERVAL_MS, SECONDS * 1000 / VICTIM_INTERVAL_MS, futures, () -> {
            long t = System.nanoTime();
            int status = get(victim);
            victimResults.add(new long[]{TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t), status});
        }));
        postScheduler.get();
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
        long victimOver1s = victimLatency.stream().filter(l -> l > 1000).count();
        List<Long> posts = postLatency.stream().sorted().toList();
        int maxActive = poolSamples.stream().mapToInt(s -> s[0]).max().orElse(0);
        int maxPending = poolSamples.stream().mapToInt(s -> s[1]).max().orElse(0);
        long pendingSamples = poolSamples.stream().filter(s -> s[1] > 0).count();
        return String.format("""
                [① 커넥션 풀] POST /posts(사진 1장) 초당 %d건, %d초
                  처리 %d건, 실패 %d건, 응답 p50 %dms / p95 %dms / 최대 %dms, 업로드 호출 %d건
                  GET /spots/{id}/photos(DB만 사용, 200ms마다) 요청 %d건, 실패 %d건, 1초 넘은 요청 %d건
                  응답 p50 %dms / p95 %dms / p99 %dms / 최대 %dms
                  커넥션 사용 중 최대 %d/10, 대기 최대 %d명, 대기자가 있던 시간 %.0f%%
                """, POST_RPS, SECONDS,
                posts.size(), postErrors.get(), pct(posts, 50), pct(posts, 95), last(posts), uploads.get(),
                victimLatency.size(), victimFailures, victimOver1s,
                pct(victimLatency, 50), pct(victimLatency, 95), pct(victimLatency, 99), last(victimLatency),
                maxActive, maxPending, poolSamples.isEmpty() ? 0 : 100.0 * pendingSamples / poolSamples.size());
    }

    private String token(String name) {
        User user = userRepository.save(User.createLocalUser(
                name + "-" + UUID.randomUUID() + "@measure.test", "{noop}x", name + UUID.randomUUID().toString().substring(0, 6), null));
        return jwtTokenProvider.createAccessToken(user);
    }

    private HttpResponse<String> createPost(String token) {
        String json = """
                {"content":"측정용 글","shootingTime":"05:30:00","weather":"CLEAR","tags":[],
                 "technicalExifConsent":"DECLINED","locationExifConsent":"DECLINED"}""";
        return multipart(HttpRequest.newBuilder(uri("/posts")).header("Authorization", "Bearer " + token),
                "POST", json, "images");
    }

    private HttpResponse<String> updatePost(String token, long postId) {
        String json = """
                {"content":"수정한 글","retainedImageIds":[]}""";
        return multipart(HttpRequest.newBuilder(uri("/posts/" + postId)).header("Authorization", "Bearer " + token),
                "PATCH", json, "newImages");
    }

    private HttpResponse<String> multipart(HttpRequest.Builder builder, String method, String json, String filePart) {
        try {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            body.write(("--" + BOUNDARY + "\r\n"
                    + "Content-Disposition: form-data; name=\"request\"\r\n"
                    + "Content-Type: application/json\r\n\r\n" + json + "\r\n").getBytes(StandardCharsets.UTF_8));
            body.write(("--" + BOUNDARY + "\r\n"
                    + "Content-Disposition: form-data; name=\"" + filePart + "\"; filename=\"photo.jpg\"\r\n"
                    + "Content-Type: image/jpeg\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            body.write(IMAGE);
            body.write(("\r\n--" + BOUNDARY + "--\r\n").getBytes(StandardCharsets.UTF_8));
            HttpRequest request = builder
                    .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
                    .timeout(Duration.ofSeconds(60))
                    .method(method, HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()))
                    .build();
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private int get(URI uri) {
        return send(HttpRequest.newBuilder(uri).GET());
    }

    private int send(HttpRequest.Builder builder) {
        try {
            return http.send(builder.timeout(Duration.ofSeconds(60)).build(), HttpResponse.BodyHandlers.discarding()).statusCode();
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
