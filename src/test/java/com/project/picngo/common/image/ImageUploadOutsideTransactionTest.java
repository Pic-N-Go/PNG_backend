package com.project.picngo.common.image;

import com.project.picngo.album.domain.Album;
import com.project.picngo.album.domain.AlbumPhoto;
import com.project.picngo.album.repository.AlbumPhotoRepository;
import com.project.picngo.album.repository.AlbumRepository;
import com.project.picngo.album.service.AlbumService;
import com.project.picngo.common.domain.SpotCategory;
import com.project.picngo.common.exception.CustomException;
import com.project.picngo.common.exception.code.ContestErrorCode;
import com.project.picngo.common.exception.code.ReviewErrorCode;
import com.project.picngo.common.exception.code.UserErrorCode;
import com.project.picngo.common.image.domain.ExifConsentStatus;
import com.project.picngo.common.image.dto.ImageUploadResult;
import com.project.picngo.common.image.dto.PhotoExifInfo;
import com.project.picngo.common.image.service.ExifExtractor;
import com.project.picngo.common.image.service.ImageStorageService;
import com.project.picngo.contest.domain.Contest;
import com.project.picngo.contest.domain.ContestEntry;
import com.project.picngo.contest.domain.ContestPhase;
import com.project.picngo.contest.dto.ContestCreateEntryRequest;
import com.project.picngo.contest.repository.ContestEntryRepository;
import com.project.picngo.contest.repository.ContestRepository;
import com.project.picngo.contest.service.ContestService;
import com.project.picngo.spot.domain.Review;
import com.project.picngo.spot.domain.ReviewPhoto;
import com.project.picngo.spot.domain.Spot;
import com.project.picngo.spot.domain.enums.TimePeriod;
import com.project.picngo.spot.dto.ReviewCreateRequest;
import com.project.picngo.spot.repository.ReviewPhotoRepository;
import com.project.picngo.spot.repository.ReviewRepository;
import com.project.picngo.spot.repository.SpotRepository;
import com.project.picngo.spot.service.ReviewService;
import com.project.picngo.support.NoOpTransactionManager;
import com.project.picngo.user.domain.User;
import com.project.picngo.user.repository.UserRepository;
import com.project.picngo.user.service.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 사진을 올리는 API는 S3 업로드를 트랜잭션 밖에서 하고, DB 저장만 트랜잭션 안에서 한다.
 * 저장이 실패하면 이미 올린 사진을 지운다. (게시글은 PostServiceTest가 확인한다)
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ImageUploadOutsideTransactionTest {

    private static final Long USER_ID = 1L;

    @Mock ReviewRepository reviewRepository;
    @Mock ReviewPhotoRepository reviewPhotoRepository;
    @Mock SpotRepository spotRepository;
    @Mock UserRepository userRepository;
    @Mock AlbumRepository albumRepository;
    @Mock AlbumPhotoRepository albumPhotoRepository;
    @Mock ContestRepository contestRepository;
    @Mock ContestEntryRepository contestEntryRepository;
    @Mock ImageStorageService imageStorageService;
    @Mock ExifExtractor exifExtractor;
    @Spy TransactionTemplate transactionTemplate = new TransactionTemplate(new NoOpTransactionManager());

    @InjectMocks ReviewService reviewService;
    @InjectMocks AlbumService albumService;
    @InjectMocks ContestService contestService;
    @InjectMocks UserService userService;

    private final MockMultipartFile photo = new MockMultipartFile("photo", "a.jpg", "image/jpeg", new byte[]{1, 2, 3});
    /** 호출 순서와 그때 트랜잭션 안이었는지를 "이름 tx=true/false"로 남긴다. */
    private final List<String> calls = new ArrayList<>();

    @BeforeEach
    void recordUpload() {
        given(imageStorageService.upload(any(), anyString())).willAnswer(invocation -> {
            record("upload");
            return new ImageUploadResult("new-key", "new-url");
        });
        given(exifExtractor.extract(any(), any(), any())).willReturn(mock(PhotoExifInfo.class));
    }

    private void record(String name) {
        calls.add(name + " tx=" + TransactionSynchronizationManager.isActualTransactionActive());
    }

    // ---------- 리뷰 작성 ----------

    @Test
    @DisplayName("리뷰 작성: 업로드는 트랜잭션 밖, 리뷰·사진 저장은 트랜잭션 안")
    void reviewUploadsOutsideTransaction() {
        stubReviewPreChecks();
        given(reviewRepository.saveAndFlush(any(Review.class))).willAnswer(invocation -> {
            record("saveReview");
            return invocation.getArgument(0);
        });
        given(reviewPhotoRepository.save(any(ReviewPhoto.class))).willAnswer(invocation -> {
            record("savePhoto");
            return invocation.getArgument(0);
        });

        reviewService.createReview(USER_ID, 9L, reviewRequest(), List.of(photo));

        assertThat(calls).containsExactly("upload tx=false", "saveReview tx=true", "savePhoto tx=true");
        verify(imageStorageService).upload(photo, "reviews/users/" + USER_ID);
    }

    @Test
    @DisplayName("리뷰 작성: 동시 요청으로 저장 단계에서 중복이 확인되면 409로 바꾸고 올린 사진을 지운다")
    void reviewDeletesUploadedPhotoOnDuplicate() {
        stubReviewPreChecks();
        given(reviewRepository.saveAndFlush(any(Review.class)))
                .willThrow(new DataIntegrityViolationException("uk_review_spot_user"));

        assertThatThrownBy(() -> reviewService.createReview(USER_ID, 9L, reviewRequest(), List.of(photo)))
                .isInstanceOf(CustomException.class)
                .extracting(e -> ((CustomException) e).getErrorCode())
                .isEqualTo(ReviewErrorCode.REVIEW_ALREADY_EXISTS);
        verify(imageStorageService).delete("new-key");
    }

    @Test
    @DisplayName("리뷰 작성: 이미 리뷰가 있으면 사진을 올리기 전에 거절한다")
    void reviewRejectsDuplicateBeforeUpload() {
        given(spotRepository.existsById(9L)).willReturn(true);
        given(reviewRepository.existsBySpotIdAndUserId(9L, USER_ID)).willReturn(true);

        assertThatThrownBy(() -> reviewService.createReview(USER_ID, 9L, reviewRequest(), List.of(photo)))
                .isInstanceOf(CustomException.class);
        verifyNoInteractions(imageStorageService);
    }

    private void stubReviewPreChecks() {
        given(spotRepository.existsById(9L)).willReturn(true);
        given(reviewRepository.existsBySpotIdAndUserId(9L, USER_ID)).willReturn(false);
        given(spotRepository.findById(9L)).willReturn(Optional.of(mock(Spot.class)));
    }

    private static ReviewCreateRequest reviewRequest() {
        return new ReviewCreateRequest(5, "이 스팟 정말 좋았습니다 추천합니다", TimePeriod.SUNSET,
                null, null, LocalDate.of(2026, 11, 1),
                ExifConsentStatus.DECLINED, ExifConsentStatus.DECLINED);
    }

    // ---------- 앨범 사진 추가 ----------

    @Test
    @DisplayName("앨범 사진 추가: 업로드는 트랜잭션 밖, 사진 저장은 트랜잭션 안")
    void albumUploadsOutsideTransaction() {
        User owner = mock(User.class);
        given(owner.getId()).willReturn(USER_ID);
        given(albumRepository.findById(3L)).willReturn(Optional.of(Album.create(owner, "앨범", SpotCategory.PARK, true)));
        given(albumPhotoRepository.save(any(AlbumPhoto.class))).willAnswer(invocation -> {
            record("savePhoto");
            return invocation.getArgument(0);
        });

        albumService.addAlbumPhoto(USER_ID, 3L, List.of(photo));

        assertThat(calls).containsExactly("upload tx=false", "savePhoto tx=true");
    }

    @Test
    @DisplayName("앨범 사진 추가: 저장이 실패하면 올린 사진을 지운다")
    void albumDeletesUploadedPhotoWhenSaveFails() {
        User owner = mock(User.class);
        given(owner.getId()).willReturn(USER_ID);
        given(albumRepository.findById(3L)).willReturn(Optional.of(Album.create(owner, "앨범", SpotCategory.PARK, true)));
        given(albumPhotoRepository.save(any(AlbumPhoto.class))).willThrow(new IllegalStateException("db down"));

        assertThatThrownBy(() -> albumService.addAlbumPhoto(USER_ID, 3L, List.of(photo)))
                .isInstanceOf(IllegalStateException.class);
        verify(imageStorageService).delete("new-key");
    }

    // ---------- 공모전 출품 ----------

    @Test
    @DisplayName("공모전 출품: 업로드는 트랜잭션 밖, 출품작 저장은 트랜잭션 안. 저장이 실패하면 올린 사진을 지운다")
    void contestUploadsOutsideTransactionAndCleansUp() {
        stubSubmittingContest();
        given(contestEntryRepository.save(any(ContestEntry.class))).willAnswer(invocation -> {
            record("saveEntry");
            throw new IllegalStateException("db down");
        });

        assertThatThrownBy(() -> contestService.createEntry(5L, USER_ID, entryRequest(), photo))
                .isInstanceOf(IllegalStateException.class);
        assertThat(calls).containsExactly("upload tx=false", "saveEntry tx=true");
        verify(imageStorageService).delete("new-key");
    }

    @Test
    @DisplayName("공모전 출품: 출품 기간이 아니면 사진을 올리기 전에 거절한다")
    void contestRejectsOutsidePeriodBeforeUpload() {
        Contest contest = stubSubmittingContest();
        given(contest.getPhase(any())).willReturn(ContestPhase.VOTING);

        assertThatThrownBy(() -> contestService.createEntry(5L, USER_ID, entryRequest(), photo))
                .isInstanceOf(CustomException.class)
                .extracting(e -> ((CustomException) e).getErrorCode())
                .isEqualTo(ContestErrorCode.NOT_SUBMITTING_PERIOD);
        verifyNoInteractions(imageStorageService);
        verify(contestEntryRepository, never()).save(any());
    }

    private Contest stubSubmittingContest() {
        Contest contest = mock(Contest.class);
        given(contest.getPhase(any())).willReturn(ContestPhase.SUBMITTING);
        given(contest.getMaxEntriesPerUser()).willReturn(3);
        given(contestRepository.findById(5L)).willReturn(Optional.of(contest));
        given(userRepository.findById(USER_ID)).willReturn(Optional.of(mock(User.class)));
        given(contestEntryRepository.countByContestAndUser(any(), any())).willReturn(0L);
        return contest;
    }

    private static ContestCreateEntryRequest entryRequest() {
        return new ContestCreateEntryRequest("출품", null, "장소", LocalDateTime.of(2026, 11, 1, 6, 30));
    }

    // ---------- 프로필 사진 ----------

    @Test
    @DisplayName("프로필 사진: 업로드가 끝난 뒤 트랜잭션 안에서 사용자를 읽고 고친다")
    void profileUploadsOutsideTransaction() {
        User user = User.createLocalUser("a@b.c", "x", "닉네임", null);
        given(userRepository.findById(USER_ID)).willAnswer(invocation -> {
            record("findUser");
            return Optional.of(user);
        });

        userService.updateProfileImage(USER_ID, photo);

        assertThat(calls).containsExactly("upload tx=false", "findUser tx=true");
        assertThat(user.getProfileImageUrl()).isEqualTo("new-key");
    }

    @Test
    @DisplayName("프로필 사진: 저장 단계에서 실패하면 올린 사진을 지운다")
    void profileDeletesUploadedImageWhenSaveFails() {
        given(userRepository.findById(USER_ID)).willReturn(Optional.empty());

        assertThatThrownBy(() -> userService.updateProfileImage(USER_ID, photo))
                .isInstanceOf(CustomException.class)
                .extracting(e -> ((CustomException) e).getErrorCode())
                .isEqualTo(UserErrorCode.USER_NOT_FOUND);
        verify(imageStorageService).delete("new-key");
    }
    // ---------- 앨범 사진 삭제 ----------

    @Test
    @DisplayName("앨범 사진 삭제: S3는 트랜잭션 안에서 지우지 않고 커밋 뒤에 지운다")
    void albumPhotoDeletedFromStorageAfterCommit() {
        User owner = mock(User.class);
        given(owner.getId()).willReturn(USER_ID);
        Album album = Album.create(owner, "앨범", SpotCategory.PARK, true);
        org.springframework.test.util.ReflectionTestUtils.setField(album, "id", 3L);
        AlbumPhoto photo = AlbumPhoto.create(album, "albums/3/a.jpg");
        given(albumRepository.findById(3L)).willReturn(Optional.of(album));
        given(albumPhotoRepository.findById(7L)).willReturn(Optional.of(photo));

        transactionTemplate.executeWithoutResult(status -> {
            albumService.deleteAlbumPhoto(USER_ID, 3L, 7L);
            verify(imageStorageService, never()).delete(anyString());
        });

        verify(albumPhotoRepository).delete(photo);
        verify(imageStorageService).delete("albums/3/a.jpg");
    }

    @Test
    @DisplayName("앨범 사진 삭제: DB 삭제가 롤백되면 S3 사진은 지우지 않는다")
    void albumPhotoKeptWhenRolledBack() {
        User owner = mock(User.class);
        given(owner.getId()).willReturn(USER_ID);
        Album album = Album.create(owner, "앨범", SpotCategory.PARK, true);
        org.springframework.test.util.ReflectionTestUtils.setField(album, "id", 3L);
        given(albumRepository.findById(3L)).willReturn(Optional.of(album));
        given(albumPhotoRepository.findById(7L)).willReturn(Optional.of(AlbumPhoto.create(album, "albums/3/a.jpg")));

        transactionTemplate.executeWithoutResult(status -> {
            albumService.deleteAlbumPhoto(USER_ID, 3L, 7L);
            status.setRollbackOnly();
        });

        verify(imageStorageService, never()).delete(anyString());
    }
}
