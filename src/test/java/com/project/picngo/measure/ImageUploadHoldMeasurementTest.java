package com.project.picngo.measure;

import com.project.picngo.album.domain.Album;
import com.project.picngo.album.domain.AlbumPhoto;
import com.project.picngo.album.repository.AlbumPhotoRepository;
import com.project.picngo.album.repository.AlbumRepository;
import com.project.picngo.auth.service.JwtTokenProvider;
import com.project.picngo.common.domain.SpotCategory;
import com.project.picngo.common.image.dto.ImageUploadResult;
import com.project.picngo.common.image.service.ImageStorageService;
import com.project.picngo.contest.domain.Contest;
import com.project.picngo.contest.repository.ContestRepository;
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
import java.util.function.IntFunction;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;

/**
 * 사진을 올리는 API(리뷰 작성·앨범 사진 추가·공모전 출품·프로필 사진)가 업로드 동안 DB 커넥션을 쥐는지 측정한다.
 * 게시글은 {@link PostImageUploadHoldMeasurementTest}가 잰다.
 *
 * <p>구성
 * <ul>
 *   <li>가짜 S3: {@link ImageStorageService#upload}가 {@code UPLOAD_DELAY_MS}(기본 2초) 뒤에 성공한다.
 *       EXIF는 동의 거절·촬영 시각 직접 입력으로 보내 카카오 주소 변환은 부르지 않는다(외부 호출은 S3 하나).</li>
 *   <li>대상마다: 사진 1장 업로드 요청을 초당 {@code UPLOAD_RPS}건씩 {@code LOAD_SECONDS}초 동안 보낸다(고정 유입량).
 *       DB만 쓰는 {@code GET /spots/{id}/photos}를 200ms마다 보내 피해를 잰다. 풀은 운영과 같게 10개, 대기 30초.</li>
 * </ul>
 *
 * <p>로컬 Redis·RabbitMQ가 떠 있어야 하고, 이 테스트 하나만 실행한다. DB는 H2라 커넥션 동작만 본다.
 * <pre>
 * $env:IMAGE_UPLOAD_MEASURE="true"; $env:LABEL="before"; ./gradlew test --tests "*ImageUploadHoldMeasurementTest" --rerun
 * </pre>
 * 결과는 콘솔과 {@code build/measure/image-upload-{LABEL}.txt}에 남는다. {@code TARGETS=review,album}처럼 골라 돌릴 수 있다.
 *
 * <p>사진 삭제도 잴 수 있다. 가짜 S3의 {@code delete}도 같은 시간만큼 늦게 끝난다.
 * {@code postDelete}는 커밋 뒤에 S3를 지우는 게시글 삭제, {@code albumPhotoDelete}는 앨범 사진 삭제다.
 * 기본 대상에는 들어 있지 않다: {@code TARGETS=postDelete,albumPhotoDelete}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "IMAGE_UPLOAD_MEASURE", matches = "true")
class ImageUploadHoldMeasurementTest {

    private static final int DELAY_MS = intEnv("UPLOAD_DELAY_MS", 2000);
    private static final int RPS = intEnv("UPLOAD_RPS", 5);
    private static final int SECONDS = intEnv("LOAD_SECONDS", 20);
    private static final int VICTIM_INTERVAL_MS = 200;
    private static final String LABEL = System.getenv().getOrDefault("LABEL", "run");
    private static final List<String> TARGETS = List.of(
            System.getenv().getOrDefault("TARGETS", "review,album,contest,profile").split(","));
    private static final String BOUNDARY = "measure-boundary";
    // 가짜 JPEG. EXIF를 읽지 않으므로 내용은 상관없다.
    private static final byte[] IMAGE = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xD9};

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        // 운영 기본값과 같게 둔다(application.yaml에 따로 설정이 없다).
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "10");
        registry.add("spring.datasource.hikari.connection-timeout", () -> "30000");
    }

    @LocalServerPort int port;
    @Autowired SpotRepository spotRepository;
    @Autowired UserRepository userRepository;
    @Autowired AlbumRepository albumRepository;
    @Autowired AlbumPhotoRepository albumPhotoRepository;
    @Autowired ContestRepository contestRepository;
    @Autowired JwtTokenProvider jwtTokenProvider;
    @Autowired DataSource dataSource;
    @MockitoBean ImageStorageService imageStorageService;

    private final AtomicInteger uploadDelay = new AtomicInteger(0);
    private final AtomicInteger uploads = new AtomicInteger();
    private final AtomicInteger deletes = new AtomicInteger();
    private HttpClient http;

    /** 요청 하나를 보내는 방법. 인자는 요청 순번(대상마다 다른 스팟을 쓰는 데 쓴다). */
    private record Target(String name, String endpoint, int successStatus, IntFunction<HttpResponse<String>> send) {
    }

    @Test
    void measure() throws Exception {
        given(imageStorageService.upload(any(), anyString())).willAnswer(invocation -> {
            uploads.incrementAndGet();
            sleep(uploadDelay.get());
            String key = invocation.getArgument(1) + "/" + UUID.randomUUID() + ".jpg";
            return new ImageUploadResult(key, "https://s3.example/" + key);
        });
        given(imageStorageService.getPresignedUrl(anyString())).willReturn("https://s3.example/presigned");
        willAnswer(invocation -> {
            deletes.incrementAndGet();
            sleep(uploadDelay.get());
            return null;
        }).given(imageStorageService).delete(anyString());

        http = HttpClient.newBuilder()
                .executor(Executors.newVirtualThreadPerTaskExecutor())
                .connectTimeout(Duration.ofSeconds(5)).build();
        Spot victimSpot = spot("측정용 스팟");
        URI victim = uri("/spots/" + victimSpot.getId() + "/photos");
        for (int i = 0; i < 10; i++) {
            get(victim);
        }

        StringBuilder report = new StringBuilder(String.format("""

                ===== 사진 업로드 측정: %s =====
                조건: 업로드 지연 %dms, 사진 1장 요청 초당 %d건 × %d초, H2, 풀 최대 10·대기 30초, %s
                """, LABEL, DELAY_MS, RPS, SECONDS, LocalDateTime.now().withNano(0)));
        for (String name : TARGETS) {
            Target target = prepare(name.trim());
            // 예열: 지연 없이 한 번 보내 첫 호출 비용을 뺀다.
            uploadDelay.set(0);
            int warmStatus = target.send().apply(-1).statusCode();
            if (warmStatus / 100 != 2) {
                throw new IllegalStateException(name + " 예열 요청이 " + warmStatus + "로 실패했다");
            }
            report.append(measure(target, victim));
        }
        System.out.println(report);
        Path out = Path.of("build", "measure", "image-upload-" + LABEL + ".txt");
        Files.createDirectories(out.getParent());
        Files.writeString(out, report.toString(), StandardCharsets.UTF_8);
    }

    private Target prepare(String name) {
        uploadDelay.set(0); // 준비 단계(글 작성 등)는 지연 없이
        User user = user(name);
        String token = jwtTokenProvider.createAccessToken(user);
        int total = SECONDS * RPS + 1;
        switch (name) {
            case "review" -> {
                // 스팟당 1인 1리뷰라 요청마다 다른 스팟을 쓴다.
                List<Long> spotIds = new ArrayList<>();
                for (int i = 0; i <= total; i++) {
                    spotIds.add(spot("리뷰 측정 스팟 " + i).getId());
                }
                String json = """
                        {"rating":5,"content":"측정용 리뷰입니다. 사진이 잘 나오는 곳이었습니다.","timePeriod":"SUNSET",
                         "visitedAt":"2026-11-01","technicalExifConsent":"DECLINED","locationExifConsent":"DECLINED"}""";
                return new Target(name, "POST /spots/{id}/reviews", 201, i -> multipart(
                        "/spots/" + spotIds.get(i + 1) + "/reviews", "POST", token, json, "photos"));
            }
            case "album" -> {
                Album album = albumRepository.save(Album.create(user, "측정 앨범", SpotCategory.PARK, true));
                return new Target(name, "POST /users/me/albums/{id}/photos", 200, i -> multipart(
                        "/users/me/albums/" + album.getId() + "/photos", "POST", token, null, "photos"));
            }
            case "contest" -> {
                Contest contest = contestRepository.save(Contest.create("측정 공모전", "측정", null,
                        LocalDateTime.now(Contest.ZONE).minusMinutes(1), 1000, 3));
                String json = """
                        {"caption":"측정용 출품작","spotName":"측정 장소","shotAt":"2026-11-01T06:30:00"}""";
                return new Target(name, "POST /contests/{id}/entries", 200, i -> multipart(
                        "/contests/" + contest.getId() + "/entries", "POST", token, json, "photo"));
            }
            case "profile" -> {
                return new Target(name, "PATCH /users/me/profile-image", 200, i -> multipart(
                        "/users/me/profile-image", "PATCH", token, null, "image"));
            }
            case "postDelete" -> {
                // 지울 글을 미리 만든다. 0번은 예열용.
                String json = """
                        {"content":"측정용 글","shootingTime":"05:30:00","weather":"CLEAR","tags":[],
                         "technicalExifConsent":"DECLINED","locationExifConsent":"DECLINED"}""";
                List<Long> postIds = new ArrayList<>();
                for (int i = 0; i <= total; i++) {
                    String body = multipart("/posts", "POST", token, json, "images").body();
                    postIds.add(Long.parseLong(body.replaceAll("(?s).*?\"id\":(\\d+).*", "$1")));
                }
                return new Target(name, "DELETE /posts/{id}", 204, i -> request(
                        "/posts/" + postIds.get(i + 1), "DELETE", token));
            }
            case "albumPhotoDelete" -> {
                Album album = albumRepository.save(Album.create(user, "측정 앨범", SpotCategory.PARK, true));
                List<Long> photoIds = new ArrayList<>();
                for (int i = 0; i <= total; i++) {
                    photoIds.add(albumPhotoRepository.save(AlbumPhoto.create(album, "albums/" + album.getId() + "/" + i + ".jpg")).getId());
                }
                return new Target(name, "DELETE /users/me/albums/{id}/photos/{photoId}", 200, i -> request(
                        "/users/me/albums/" + album.getId() + "/photos/" + photoIds.get(i + 1), "DELETE", token));
            }
            default -> throw new IllegalArgumentException("알 수 없는 대상: " + name);
        }
    }

    private String measure(Target target, URI victim) throws Exception {
        uploadDelay.set(DELAY_MS);
        uploads.set(0);
        deletes.set(0);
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
        // 두 API 모두 정해진 시각마다 보낸다(고정 유입량). 앞 요청이 끝나길 기다리지 않아 지연이 가려지지 않는다.
        List<Future<?>> futures = new ArrayList<>();
        Future<?> loadScheduler = workers.submit(() -> dispatch(workers, start, 1000.0 / RPS, SECONDS * RPS, futures, () -> {
            long t = System.nanoTime();
            int status = target.send().apply(sequence.getAndIncrement()).statusCode();
            latency.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t));
            if (status != target.successStatus()) {
                errors.incrementAndGet();
            }
        }));
        Future<?> victimScheduler = workers.submit(() -> dispatch(workers, start, VICTIM_INTERVAL_MS, SECONDS * 1000 / VICTIM_INTERVAL_MS, futures, () -> {
            long t = System.nanoTime();
            int status = get(victim);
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
        return String.format("""
                [%s] %s
                  처리 %d건, 실패 %d건, 응답 p50 %dms / 최대 %dms, S3 업로드 %d건·삭제 %d건
                  사진 목록(DB만) 요청 %d건, 실패 %d건, 응답 p50 %dms / p99 %dms / 최대 %dms
                  커넥션 사용 중 최대 %d/10, 대기 최대 %d명, 대기자가 있던 시간 %.0f%%
                """, target.name(), target.endpoint(),
                sorted.size(), errors.get(), pct(sorted, 50), last(sorted), uploads.get(), deletes.get(),
                victimLatency.size(), victimFailures, pct(victimLatency, 50), pct(victimLatency, 99), last(victimLatency),
                maxActive, maxPending, poolSamples.isEmpty() ? 0 : 100.0 * pendingSamples / poolSamples.size());
    }

    private Spot spot(String name) {
        return spotRepository.save(Spot.builder()
                .name(name).address("서울특별시 종로구 사직로 161")
                .latitude(37.5796).longitude(126.9770)
                .source(SpotSource.TOUR_API).status(SpotStatus.APPROVED).build());
    }

    private User user(String name) {
        return userRepository.save(User.createLocalUser(
                name + "-" + UUID.randomUUID() + "@measure.test", "{noop}x",
                name + UUID.randomUUID().toString().substring(0, 6), null));
    }

    private HttpResponse<String> multipart(String path, String method, String token, String json, String filePart) {
        try {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            if (json != null) {
                body.write(("--" + BOUNDARY + "\r\n"
                        + "Content-Disposition: form-data; name=\"request\"\r\n"
                        + "Content-Type: application/json\r\n\r\n" + json + "\r\n").getBytes(StandardCharsets.UTF_8));
            }
            body.write(("--" + BOUNDARY + "\r\n"
                    + "Content-Disposition: form-data; name=\"" + filePart + "\"; filename=\"photo.jpg\"\r\n"
                    + "Content-Type: image/jpeg\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            body.write(IMAGE);
            body.write(("\r\n--" + BOUNDARY + "--\r\n").getBytes(StandardCharsets.UTF_8));
            HttpRequest request = HttpRequest.newBuilder(uri(path))
                    .header("Authorization", "Bearer " + token)
                    .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
                    .timeout(Duration.ofSeconds(60))
                    .method(method, HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()))
                    .build();
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private HttpResponse<String> request(String path, String method, String token) {
        try {
            HttpRequest request = HttpRequest.newBuilder(uri(path))
                    .header("Authorization", "Bearer " + token)
                    .timeout(Duration.ofSeconds(60))
                    .method(method, HttpRequest.BodyPublishers.noBody())
                    .build();
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private int get(URI uri) {
        try {
            HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(60)).GET().build();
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
