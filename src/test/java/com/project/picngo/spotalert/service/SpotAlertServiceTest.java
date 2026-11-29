package com.project.picngo.spotalert.service;

import com.project.picngo.common.exception.CustomException;
import com.project.picngo.external.service.WeatherCacheService;
import com.project.picngo.notification.repository.NotificationSettingRepository;
import com.project.picngo.spot.domain.Spot;
import com.project.picngo.spot.repository.SpotRepository;
import com.project.picngo.spotalert.domain.SpotAlert;
import com.project.picngo.spotalert.dto.SpotAlertActiveUpdateRequest;
import com.project.picngo.spotalert.dto.SpotAlertSettingResponse;
import com.project.picngo.spotalert.repository.SpotAlertRepository;
import com.project.picngo.user.repository.UserRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import com.project.picngo.support.NoOpTransactionManager;
import com.project.picngo.spotalert.dto.SpotAlertSettingUpdateRequest;
import java.util.ArrayList;
import java.util.List;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Collections;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;

@ExtendWith(MockitoExtension.class)
class SpotAlertServiceTest {

    @Mock
    private SpotAlertRepository spotAlertRepository;
    @Mock
    private WeatherCacheService weatherCacheService;
    @Mock
    private UserRepository userRepository;
    @Mock
    private SpotRepository spotRepository;
    @Mock
    private NotificationSettingRepository notificationSettingRepository;
    @Mock
    private WeatherMatchService weatherMatchService;

    // 콜백을 실제로 실행하는 트랜잭션 템플릿. 콜백 안에서는 "트랜잭션 중"으로 보인다.
    @Spy
    private TransactionTemplate transactionTemplate = new TransactionTemplate(new NoOpTransactionManager());

    @InjectMocks
    private SpotAlertService spotAlertService;

    @Test
    @DisplayName("개별 출사알림 ON/OFF 상태를 성공적으로 변경한다")
    void updateSpotAlertActive_success() {
        // given
        Long userId = 1L;
        Long spotId = 10L;
        SpotAlert spotAlert = SpotAlert.builder()
                .userId(userId)
                .spotId(spotId)
                .isActive(true)
                .build();

        Spot spot = Spot.builder()
                .name("서울숲")
                .address("서울특별시 성동구")
                .latitude(37.5445)
                .longitude(127.0371)
                .build();

        given(spotAlertRepository.findByUserIdAndSpotId(userId, spotId)).willReturn(Optional.of(spotAlert));

        SpotAlertActiveUpdateRequest request = new SpotAlertActiveUpdateRequest(false);

        // when
        com.project.picngo.spotalert.dto.SpotAlertActiveResponse response = spotAlertService.updateSpotAlertActive(userId, spotId, request);

        // then
        assertThat(response).isNotNull();
        assertThat(response.spotId()).isEqualTo(spotId);
        assertThat(response.isAlertEnabled()).isFalse();
        assertThat(spotAlert.getIsActive()).isFalse();
    }

    @Test
    @DisplayName("존재하지 않는 출사알림의 상태 변경 시 예외가 발생한다")
    void updateSpotAlertActive_notFound_throwsException() {
        // given
        Long userId = 1L;
        Long spotId = 999L;

        given(spotAlertRepository.findByUserIdAndSpotId(userId, spotId)).willReturn(Optional.empty());


        SpotAlertActiveUpdateRequest request = new SpotAlertActiveUpdateRequest(true);

        // when & then
        assertThatThrownBy(() -> spotAlertService.updateSpotAlertActive(userId, spotId, request))
                .isInstanceOf(CustomException.class);
    }

    @Test
    @DisplayName("DB에 출사알림이 아직 저장되지 않은 스팟도 기본 설정값으로 상세 조회가 가능하다")
    void getSpotAlertDetail_unregisteredSpot_returnsDefaultResponse() {
        // given
        Long userId = 1L;
        Long spotId = 10L;
        Spot spot = Spot.builder()
                .name("남산 팔각정")
                .address("서울특별시 중구 회현동")
                .latitude(37.551)
                .longitude(126.988)
                .build();
        org.springframework.test.util.ReflectionTestUtils.setField(spot, "id", spotId);

        given(userRepository.existsById(userId)).willReturn(true);
        given(spotAlertRepository.findByUserIdAndSpotId(userId, spotId)).willReturn(Optional.empty());
        given(spotRepository.findById(spotId)).willReturn(Optional.of(spot));
        given(weatherCacheService.getCached7DayForecast(anyDouble(), anyDouble(), anyString()))
                .willReturn(Collections.emptyList());

        // when
        SpotAlertSettingResponse response = spotAlertService.getSpotAlertDetail(userId, spotId);

        // then
        assertThat(response).isNotNull();
        assertThat(response.spotId()).isEqualTo(spotId);
        assertThat(response.spotName()).isEqualTo("남산 팔각정");
        assertThat(response.isAlertEnabled()).isTrue();
        assertThat(response.alertTimingDays()).isEqualTo(1);
    }

    @Test
    @DisplayName("출사알림 설정 저장: 저장은 트랜잭션 안에서, 날씨 예보는 커밋 뒤 트랜잭션 밖에서 붙인다")
    void updateSpotAlertSettings_weatherOutsideTransaction() {
        Long userId = 1L;
        Long spotId = 10L;
        Spot spot = Spot.builder()
                .name("남산 팔각정")
                .address("서울특별시 중구 회현동")
                .latitude(37.551)
                .longitude(126.988)
                .build();
        List<String> calls = new ArrayList<>();
        given(userRepository.existsById(userId)).willReturn(true);
        given(spotAlertRepository.findByUserIdAndSpotId(userId, spotId)).willReturn(Optional.empty());
        given(spotAlertRepository.save(org.mockito.ArgumentMatchers.any(SpotAlert.class))).willAnswer(invocation -> {
            calls.add("save tx=" + TransactionSynchronizationManager.isActualTransactionActive());
            return invocation.getArgument(0);
        });
        given(spotRepository.findById(spotId)).willReturn(Optional.of(spot));
        given(weatherCacheService.getCached7DayForecast(anyDouble(), anyDouble(), anyString())).willAnswer(invocation -> {
            calls.add("weather tx=" + TransactionSynchronizationManager.isActualTransactionActive());
            return Collections.emptyList();
        });
        SpotAlertSettingUpdateRequest request = new SpotAlertSettingUpdateRequest(
                "메모", null, null, null, true, 1, null, null);

        spotAlertService.updateSpotAlertSettings(userId, spotId, request);

        assertThat(calls).containsExactly("save tx=true", "weather tx=false");
    }
}
