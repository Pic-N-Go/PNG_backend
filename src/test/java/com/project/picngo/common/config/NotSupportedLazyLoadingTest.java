package com.project.picngo.common.config;

import com.project.picngo.auth.service.JwtTokenProvider;
import com.project.picngo.common.domain.SpotCategory;
import com.project.picngo.spot.domain.Spot;
import com.project.picngo.spot.domain.enums.SpotSource;
import com.project.picngo.spot.domain.enums.SpotStatus;
import com.project.picngo.spot.repository.SpotRepository;
import com.project.picngo.user.domain.User;
import com.project.picngo.user.repository.UserRepository;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 외부 API를 트랜잭션 밖에서 부르려고 {@code @Transactional(propagation = NOT_SUPPORTED)}를 붙인 메서드는
 * 그 안에서 여러 번 DB를 읽은 뒤에도 지연 로딩이 되어야 한다(OSIV로 요청 동안 세션이 열려 있다).
 *
 * <p>스프링 기본값(SYNCHRONIZATION_ALWAYS)에서는 NOT_SUPPORTED 구간에도 트랜잭션 동기화가 켜진다.
 * 그러면 그 구간의 첫 조회만 OSIV 세션을 쓰고, 두 번째 조회부터는 새 세션을 열었다가 닫는다.
 * 그렇게 읽은 엔티티는 바로 분리돼 지연 로딩에서 LazyInitializationException(500)이 난다.
 * {@link TransactionSynchronizationConfig}가 동기화를 실제 트랜잭션에서만 켜서 이를 막는다.
 *
 * <p>연관 스팟의 인근 스팟 대체 경로(GET /spots/{id}/related)도 같은 문제가 있지만,
 * 그 쿼리가 MySQL 전용 문법(GROUP BY 없는 HAVING)이라 H2에서는 재현하지 못한다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class NotSupportedLazyLoadingTest {

    static HttpServer fakeRelatedApi;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        // 연관 관광지 API가 결과 없음을 준다 → 서비스가 인근 스팟으로 대신 채운다(두 번째 DB 조회).
        fakeRelatedApi = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fakeRelatedApi.createContext("/", exchange -> {
            byte[] body = """
                    {"response":{"header":{"resultCode":"0000","resultMsg":"OK"},
                     "body":{"items":"","numOfRows":0,"pageNo":1,"totalCount":0}}}""".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        fakeRelatedApi.start();
        String url = "http://127.0.0.1:" + fakeRelatedApi.getAddress().getPort();
        registry.add("tar-rlte-tar.api.base-url", () -> url);
        registry.add("tar-rlte-tar.api.key", () -> "test-key");
        // 날씨는 이 테스트의 관심사가 아니다. 없는 주소로 보내 바로 실패시킨다(서비스가 빈 예보로 넘어간다).
        registry.add("weather.api.kma-url", () -> "http://127.0.0.1:1");
        registry.add("weather.api.sunrise-url", () -> "http://127.0.0.1:1");
    }

    @AfterAll
    static void stop() {
        fakeRelatedApi.stop(0);
    }

    @LocalServerPort int port;
    @Autowired SpotRepository spotRepository;
    @Autowired UserRepository userRepository;
    @Autowired JwtTokenProvider jwtTokenProvider;
    @Autowired StringRedisTemplate redisTemplate;

    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void clearCaches() {
        for (String pattern : new String[]{"spot:related:*", "weather:*"}) {
            Set<String> keys = redisTemplate.keys(pattern);
            if (keys != null && !keys.isEmpty()) {
                redisTemplate.delete(keys);
            }
        }
    }

    @Test
    @DisplayName("출사 알림 상세: 여러 번 DB를 읽은 뒤 스팟 카테고리를 읽어도 500이 나지 않는다")
    void spotAlertDetailReadsCategories() throws Exception {
        Spot spot = spot("LazyAlert" + UUID.randomUUID().toString().substring(0, 6), 37.55, 126.98);
        User user = userRepository.save(User.createLocalUser(
                "lazy-" + UUID.randomUUID() + "@test.local", "{noop}x", "lazy" + UUID.randomUUID().toString().substring(0, 6), null));

        HttpResponse<String> response = get("/spot-alerts/" + spot.getId(), jwtTokenProvider.createAccessToken(user));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("PARK");
    }

    private Spot spot(String name, double lat, double lng) {
        Spot spot = Spot.builder()
                .name(name).address("서울특별시 종로구 사직로 161")
                .latitude(lat).longitude(lng)
                .source(SpotSource.TOUR_API).status(SpotStatus.APPROVED).build();
        spot.updateCategories(Set.of(SpotCategory.PARK));
        return spotRepository.save(spot);
    }

    private HttpResponse<String> get(String path, String token) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET();
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
