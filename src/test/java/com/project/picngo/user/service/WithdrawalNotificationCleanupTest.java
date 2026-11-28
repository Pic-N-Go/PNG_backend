package com.project.picngo.user.service;

import com.project.picngo.auth.service.RefreshTokenService;
import com.project.picngo.notification.service.NotificationService;
import com.project.picngo.user.domain.SocialProvider;
import com.project.picngo.user.domain.User;
import com.project.picngo.user.repository.UserRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 탈퇴한 사람에게 푸시가 계속 가지 않도록, 탈퇴·파기 때 기기 토큰을 지우는지 확인한다.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class WithdrawalNotificationCleanupTest {

    @Mock UserRepository userRepository;
    @Mock RefreshTokenService refreshTokenService;
    @Mock NotificationService notificationService;

    @InjectMocks UserService service;

    @Test
    @DisplayName("탈퇴하면 기기 토큰을 지워 푸시 발송 대상에서 뺀다")
    void withdrawRemovesFcmToken() {
        User user = user(7L);
        when(userRepository.findById(7L)).thenReturn(Optional.of(user));

        service.withdraw(7L);

        assertThat(user.isWithdrawn()).isTrue();
        verify(notificationService).removeFcmToken(7L);
    }

    @Test
    @DisplayName("파기 배치에서도 기기 토큰을 한 번 더 지운다 (기기를 식별하는 개인정보)")
    void purgeRemovesFcmToken() {
        User user = user(9L);
        user.withdraw(LocalDateTime.now().minusDays(31));
        when(userRepository.findPurgeTargets(any(), anyString())).thenReturn(List.of(user));

        assertThat(service.purgeExpiredAccounts()).isEqualTo(1);

        verify(notificationService).removeFcmToken(9L);
    }

    private static User user(Long id) {
        User user = User.createSocialUser("a@kakao.local", "홍길동", null, SocialProvider.KAKAO, "1");
        ReflectionTestUtils.setField(user, "id", id);
        return user;
    }
}
