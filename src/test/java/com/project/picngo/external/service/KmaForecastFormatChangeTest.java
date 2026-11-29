package com.project.picngo.external.service;

import com.project.picngo.external.WeatherClient;
import com.project.picngo.external.dto.WeatherForecastResponse;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.web.reactive.function.client.WebClient;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 2026-11 기상청 예보 개편 뒤의 실제 응답을 흉내 낸 가짜 기상청으로, 7일 예보가 제대로 채워지는지 확인한다.
 *
 * <p>가짜 기상청은 운영 서버에서 직접 받아 본 응답(2026-11-29)을 따른다.
 * <ul>
 *   <li>중기예보(육상·기온): 가장 최근 18시 발표분만 데이터가 있고, 06시분과 그 이전분은 "03 NO_DATA".</li>
 *   <li>중기예보 형식: D+3·4 칸이 없어지고 D+5~7(오전·오후)과 D+8~10(하루 단위)만 온다.</li>
 *   <li>단기예보: D+4(일부 D+5)까지 나와 1,000행을 넘는다. 요청한 numOfRows만큼만 돌려준다.</li>
 * </ul>
 *
 * <p>"지금"은 오늘 13:00(KST)으로 고정한다. 운영에서 실패가 몰렸던 낮 시간대다.
 * 같은 위치를 10번 조회하며 7일이 다 채워지는지, 캐시되는지, 기상청을 몇 번 부르는지 센다.
 */
class KmaForecastFormatChangeTest {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final String[] CATEGORIES =
            {"TMP", "UUU", "VVV", "VEC", "WSD", "SKY", "PTY", "POP", "WAV", "PCP", "REH", "SNO"};

    private static final String NO_DATA = """
            {"response":{"header":{"resultCode":"03","resultMsg":"NO_DATA"}}}""";
    // 운영 서버에서 받은 18시 발표분 응답(regId 11B00000)과 같은 형식
    private static final String MID_LAND_NEW_FORMAT = """
            {"response":{"header":{"resultCode":"00","resultMsg":"NORMAL_SERVICE"},"body":{"dataType":"JSON","items":{"item":[
            {"regId":"11B00000","rnSt5Am":10,"rnSt5Pm":30,"rnSt6Am":30,"rnSt6Pm":30,"rnSt7Am":30,"rnSt7Pm":60,"rnSt8":60,"rnSt9":30,"rnSt10":30,
             "wf5Am":"맑음","wf5Pm":"흐림","wf6Am":"흐림","wf6Pm":"흐림","wf7Am":"흐림","wf7Pm":"흐리고 비","wf8":"흐리고 비","wf9":"흐림","wf10":"흐림"}]},
            "pageNo":1,"numOfRows":10,"totalCount":1}}}""";
    private static final String MID_TA_NEW_FORMAT = """
            {"response":{"header":{"resultCode":"00","resultMsg":"NORMAL_SERVICE"},"body":{"dataType":"JSON","items":{"item":[
            {"regId":"11B10101","taMin5":6,"taMax5":14,"taMin6":7,"taMax6":13,"taMin7":7,"taMax7":12,
             "taMin8":7,"taMax8":11,"taMin9":5,"taMax9":9,"taMin10":2,"taMax10":7}]},
            "pageNo":1,"numOfRows":10,"totalCount":1}}}""";

    private HttpServer fakeKma;
    private final AtomicInteger shortTermCalls = new AtomicInteger();
    private final AtomicInteger midLandCalls = new AtomicInteger();
    private final AtomicInteger midTaCalls = new AtomicInteger();
    private final LocalDateTime now = LocalDate.now(KST).atTime(13, 0);
    private final String latestMidTermTmFc = now.toLocalDate().minusDays(1).format(DATE) + "1800";

    private final Map<String, String> redis = new ConcurrentHashMap<>();
    private final Map<String, Long> redisTtlMinutes = new ConcurrentHashMap<>();
    private WeatherCacheService cacheService;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws IOException {
        fakeKma = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fakeKma.createContext("/", this::handle);
        fakeKma.start();

        WeatherClient weatherClient = new WeatherClient(WebClient.builder(), CircuitBreakerRegistry.ofDefaults(),
                "http://127.0.0.1:" + fakeKma.getAddress().getPort(), "http://127.0.0.1:1", "test-key");
        Clock clock = Clock.fixed(now.atZone(KST).toInstant(), KST);
        WeatherForecastService forecastService = new WeatherForecastService(weatherClient, clock);

        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(ops);
        when(ops.get(anyString())).thenAnswer(inv -> redis.get(inv.<String>getArgument(0)));
        doAnswer(inv -> {
            redis.put(inv.getArgument(0), inv.getArgument(1));
            redisTtlMinutes.put(inv.getArgument(0), inv.<TimeUnit>getArgument(3).toMinutes(inv.<Long>getArgument(2)));
            return null;
        }).when(ops).set(anyString(), anyString(), anyLong(), any(TimeUnit.class));

        cacheService = new WeatherCacheService(forecastService, weatherClient, null, redisTemplate);
    }

    @AfterEach
    void tearDown() {
        fakeKma.stop(0);
    }

    @Test
    @DisplayName("기상청 개편 뒤 응답으로도 7일 예보가 채워지고 3시간 캐시된다 (같은 위치 10회 조회)")
    void sevenDaysFilledAndCachedAfterKmaChange() {
        List<WeatherForecastResponse> first = null;
        for (int i = 0; i < 10; i++) {
            List<WeatherForecastResponse> result = cacheService.getCached7DayForecast(37.5665, 126.9780, now.format(DATE));
            if (first == null) {
                first = result;
            }
        }

        TreeSet<String> dates = new TreeSet<>();
        first.forEach(f -> dates.add(f.date()));
        List<String> missing = new ArrayList<>();
        for (int d = 0; d < 7; d++) {
            String date = now.toLocalDate().plusDays(d).format(DATE);
            if (!dates.contains(date)) {
                missing.add("오늘+" + d);
            }
        }
        Long ttl = redisTtlMinutes.get("weather:forecast:7days:37.6_127.0");

        System.out.printf("""

                ===== 기상청 개편 대응 확인 (지금=%s) =====
                7일 중 채워진 날: %d/7  빠진 날: %s
                응답에 있는 날짜: %s
                캐시: %s
                같은 위치 10회 조회 중 기상청 호출: 단기 %d / 중기 육상 %d / 중기 기온 %d
                """,
                now, 7 - missing.size(), missing, dates,
                ttl == null ? "저장 안 함" : ttl + "분",
                shortTermCalls.get(), midLandCalls.get(), midTaCalls.get());

        assertThat(missing).as("7일 예보에 빠진 날").isEmpty();
        assertThat(ttl).as("완전한 예보는 3시간 캐시").isEqualTo(180L);
        assertThat(shortTermCalls.get()).as("단기예보 호출 수").isEqualTo(1);
        assertThat(midLandCalls.get()).as("중기 육상 호출 수(06시분 확인 후 전일 18시분)").isLessThanOrEqualTo(2);
        assertThat(midTaCalls.get()).as("중기 기온 호출 수").isEqualTo(1);
    }

    private void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        Map<String, String> query = query(exchange.getRequestURI().getRawQuery());
        String body;
        if (path.endsWith("/getVilageFcst")) {
            shortTermCalls.incrementAndGet();
            body = shortTerm(query.get("base_date"), query.get("base_time"), Integer.parseInt(query.get("numOfRows")));
        } else if (path.endsWith("/getMidLandFcst")) {
            midLandCalls.incrementAndGet();
            body = latestMidTermTmFc.equals(query.get("tmFc")) ? MID_LAND_NEW_FORMAT : NO_DATA;
        } else if (path.endsWith("/getMidTa")) {
            midTaCalls.incrementAndGet();
            body = latestMidTermTmFc.equals(query.get("tmFc")) ? MID_TA_NEW_FORMAT : NO_DATA;
        } else {
            body = NO_DATA;
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    /** 발표 1시간 뒤부터 D+4 끝까지, D+5는 새벽 3시간만. 시간마다 12개 항목. 요청한 행 수만큼만 돌려준다. */
    private static String shortTerm(String baseDate, String baseTime, int numOfRows) {
        LocalDateTime base = LocalDate.parse(baseDate, DATE).atTime(Integer.parseInt(baseTime.substring(0, 2)), 0);
        LocalDateTime end = base.toLocalDate().plusDays(5).atTime(2, 0);
        List<String> rows = new ArrayList<>();
        for (LocalDateTime t = base.plusHours(1); !t.isAfter(end); t = t.plusHours(1)) {
            for (String category : CATEGORIES) {
                String value = switch (category) {
                    case "TMP" -> "10";
                    case "SKY" -> "1";
                    case "PTY" -> "0";
                    default -> "0";
                };
                rows.add(String.format(
                        "{\"baseDate\":\"%s\",\"baseTime\":\"%s\",\"category\":\"%s\",\"fcstDate\":\"%s\",\"fcstTime\":\"%s\",\"fcstValue\":\"%s\",\"nx\":60,\"ny\":127}",
                        baseDate, baseTime, category, t.format(DATE), String.format("%02d00", t.getHour()), value));
            }
        }
        int total = rows.size();
        List<String> page = rows.subList(0, Math.min(numOfRows, total));
        return "{\"response\":{\"header\":{\"resultCode\":\"00\",\"resultMsg\":\"NORMAL_SERVICE\"},\"body\":{\"dataType\":\"JSON\",\"items\":{\"item\":["
                + String.join(",", page) + "]},\"pageNo\":1,\"numOfRows\":" + numOfRows + ",\"totalCount\":" + total + "}}}";
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> map = new HashMap<>();
        if (raw == null) {
            return map;
        }
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                map.put(pair.substring(0, eq), URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
            }
        }
        return map;
    }
}
