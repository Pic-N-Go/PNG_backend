package com.project.picngo.external.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.project.picngo.external.AirQualityClient;
import com.project.picngo.external.WeatherClient;
import com.project.picngo.external.dto.AirQualityResponse;
import com.project.picngo.external.dto.GoldenHourResponse;
import com.project.picngo.external.dto.WeatherForecastResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Service
@RequiredArgsConstructor
public class WeatherCacheService {

    private final WeatherForecastService weatherForecastService;
    private final WeatherClient weatherClient;
    private final AirQualityClient airQualityClient;

    // Redis 연동
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper = new ObjectMapper();

    // 3시간 TTL
    private static final long TTL_HOURS = 3;
    private static final long INCOMPLETE_TTL_MINUTES = 10;

    public List<WeatherForecastResponse> getCached7DayForecast(Double lat, Double lng, String date) {
        String key = "weather:forecast:7days:" + String.format(Locale.US, "%.1f_%.1f", lat, lng);
        
        String cachedData = redisTemplate.opsForValue().get(key);
        if (cachedData != null) {
            try {
                log.info("캐시 히트(Cache Hit) 발생: 7일 통합예보(단기+중기) - {}", key);
                return objectMapper.readValue(cachedData, new com.fasterxml.jackson.core.type.TypeReference<List<WeatherForecastResponse>>() {});
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                log.warn("Redis 7일 통합예보 파싱 실패 (key: {})", key, e);
            }
        }

        WeatherForecastService.CombinedForecastResult result =
                weatherForecastService.getCombined7DayForecastResult(lat, lng, date);
        List<WeatherForecastResponse> freshData = result.forecasts();

        // 단기·중기 어느 한쪽이라도 반쪽으로 온 결과는 3시간 캐시하지 않는다.
        // 저장하면 TTL(3시간) 동안 모든 요청이 그 구멍(가까운 날 또는 D+3 이후 공백)을 그대로 돌려받는다.
        // 대신 아래에서 10분만 기억해, 같은 실패로 기상청을 반복 호출하지 않게 한다.
        if (freshData != null && !freshData.isEmpty() && result.complete()) {
            try {
                redisTemplate.opsForValue().set(key, objectMapper.writeValueAsString(freshData), TTL_HOURS, java.util.concurrent.TimeUnit.HOURS);
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                log.warn("Redis 7일 통합예보 저장 실패 (key: {})", key, e);
            }
        } else if (freshData != null && !freshData.isEmpty()) {
            // 불완전한 결과도 짧게(10분) 기억한다. 저장하지 않으면 기상청이 계속 비어 있을 때
            // 요청마다 기상청을 다시 부르고 또 실패한다(운영 24시간 78회 관측). 10분 뒤에는 다시 시도한다.
            log.warn("예보 병합이 불완전하여 {}분만 캐시합니다 (key: {}, 단기={}, 중기={}).",
                    INCOMPLETE_TTL_MINUTES, key, result.shortTermMerged(), result.midTermMerged());
            try {
                redisTemplate.opsForValue().set(key, objectMapper.writeValueAsString(freshData),
                        INCOMPLETE_TTL_MINUTES, java.util.concurrent.TimeUnit.MINUTES);
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                log.warn("Redis 7일 통합예보 저장 실패 (key: {})", key, e);
            }
        }

        return freshData;
    }

    public GoldenHourResponse getCachedGoldenHour(Double lat, Double lng, String targetDate) {
        String key = "weather:goldenhour:" + String.format(Locale.US, "%.0f_%.0f_%s", lat, lng, targetDate);
        
        String cachedData = redisTemplate.opsForValue().get(key);
        if (cachedData != null) {
            try {
                log.info("캐시 히트(Cache Hit) 발생: 골든아워 - {}", key);
                return objectMapper.readValue(cachedData, GoldenHourResponse.class);
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                log.warn("Redis 골든아워 파싱 실패 (key: {})", key, e);
            }
        }

        GoldenHourResponse freshData = weatherClient.getGoldenHour(lat, lng, targetDate);
        
        try {
            redisTemplate.opsForValue().set(key, objectMapper.writeValueAsString(freshData), TTL_HOURS, java.util.concurrent.TimeUnit.HOURS);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            log.warn("Redis 골든아워 저장 실패 (key: {})", key, e);
        }
        
        return freshData;
    }

    public AirQualityResponse.Item getCachedAirQuality(String sidoName) {
        String key = "weather:airquality:" + sidoName;
        
        String cachedData = redisTemplate.opsForValue().get(key);
        if (cachedData != null) {
            try {
                log.info("캐시 히트(Cache Hit) 발생: 미세먼지 - {}", key);
                return objectMapper.readValue(cachedData, AirQualityResponse.Item.class);
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                log.warn("Redis 미세먼지 파싱 실패 (key: {})", key, e);
            }
        }

        AirQualityResponse.Item freshData = airQualityClient.getAirQuality(sidoName);
        if (freshData != null) {
            try {
                redisTemplate.opsForValue().set(key, objectMapper.writeValueAsString(freshData), TTL_HOURS, java.util.concurrent.TimeUnit.HOURS);
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                log.warn("Redis 미세먼지 저장 실패 (key: {})", key, e);
            }
        }
        return freshData;
    }
}
