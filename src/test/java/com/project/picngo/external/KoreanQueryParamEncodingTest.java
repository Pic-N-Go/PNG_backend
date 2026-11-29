package com.project.picngo.external;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 관광공사 API에 한글 값을 인코딩해서 보내는지 확인한다.
 *
 * <p>세 클라이언트는 서비스키가 이미 인코딩된 값이라 주소 인코딩을 꺼 두었다(EncodingMode.NONE).
 * 그 바람에 한글 검색어까지 인코딩 없이 나가 관광공사 서버가 400으로 거절했다(운영 로그와 서버에서 직접 호출해 확인).
 * 가짜 서버(JDK HttpServer)도 인코딩 안 된 한글이 오면 400으로 거절하므로, 요청이 도착했는지로 전후를 가른다.
 */
class KoreanQueryParamEncodingTest {

    private static final String NAME = "성산 일출봉";            // 한글 + 공백
    private static final String ENCODED_KEY = "abc%2Bdef%3D%3D";  // 공공데이터포털처럼 이미 인코딩된 키

    private HttpServer server;
    private final List<String> rawQueries = new CopyOnWriteArrayList<>();
    private String baseUrl;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            rawQueries.add(exchange.getRequestURI().getRawQuery());
            byte[] body = "{\"response\":{\"header\":{\"resultCode\":\"0000\",\"resultMsg\":\"OK\"},\"body\":{\"items\":\"\",\"numOfRows\":0,\"pageNo\":1,\"totalCount\":0}}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    @DisplayName("연관 관광지: 한글 스팟 이름을 인코딩해 보내고, 서비스키는 그대로 둔다")
    void relatedTourEncodesKeyword() {
        new TarRlteTarApiClient(WebClient.builder(), ENCODED_KEY, baseUrl).searchKeyword(NAME, "11", null, "202609", 5);

        assertReceived("keyword");
    }

    @Test
    @DisplayName("혼잡도: 한글 관광지 이름을 인코딩해 보내고, 서비스키는 그대로 둔다")
    void congestionEncodesSpotName() {
        new CongestionApiClient(WebClient.builder(), ENCODED_KEY, baseUrl).getConcentrationRate("11", "11110", NAME, 1, 10);

        assertReceived("tAtsNm");
    }

    @Test
    @DisplayName("사진 공모전 수상작: 한글 검색어를 인코딩해 보내고, 서비스키는 그대로 둔다")
    void photoAwardEncodesKeyword() {
        new PhotoAwardApiClient(WebClient.builder(), ENCODED_KEY, baseUrl).getPhotoAwardList(null, NAME, 1, 10);

        assertReceived("keyword");
    }

    private void assertReceived(String param) {
        assertThat(rawQueries).as("관광공사 서버에 요청이 도착해야 한다(인코딩 안 된 한글이면 400으로 거절됨)").hasSize(1);
        String raw = rawQueries.get(0);
        assertThat(raw).as("서비스키는 두 번 인코딩하지 않는다").contains("serviceKey=" + ENCODED_KEY);
        assertThat(decode(raw).get(param)).isEqualTo(NAME);
    }

    private static Map<String, String> decode(String raw) {
        Map<String, String> map = new HashMap<>();
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                map.put(pair.substring(0, eq), URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
            }
        }
        return map;
    }
}
