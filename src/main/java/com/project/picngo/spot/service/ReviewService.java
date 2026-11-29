package com.project.picngo.spot.service;

import com.project.picngo.common.exception.CustomException;
import com.project.picngo.common.exception.code.ImageErrorCode;
import com.project.picngo.common.exception.code.ReviewErrorCode;
import com.project.picngo.common.exception.code.SpotErrorCode;
import com.project.picngo.common.image.domain.ExifConsentStatus;
import com.project.picngo.common.image.dto.ImageUploadResult;
import com.project.picngo.common.image.dto.PhotoExifInfo;
import com.project.picngo.common.image.dto.PhotoExifResponse;
import com.project.picngo.common.image.service.ExifExtractor;
import com.project.picngo.common.image.service.ImageStorageService;
import com.project.picngo.spot.domain.Review;
import com.project.picngo.common.domain.SpotCategory;
import com.project.picngo.spot.domain.enums.ReviewTag;
import com.project.picngo.spot.domain.ReviewPhoto;
import com.project.picngo.spot.domain.Spot;
import com.project.picngo.spot.dto.*;
import com.project.picngo.spot.repository.ReviewPhotoRepository;
import com.project.picngo.spot.repository.ReviewRepository;
import com.project.picngo.spot.repository.SpotRepository;
import com.project.picngo.user.domain.User;
import com.project.picngo.user.repository.UserRepository;
import com.project.picngo.common.util.AfterCommit;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
@Slf4j
public class ReviewService {

    private static final int MAX_REVIEW_PHOTO_COUNT = 5;
    private static final int MAX_EQUIPMENT_INFO_LENGTH = 100; // Review.equipmentInfo 컬럼 길이와 동일해야 한다

    private final ReviewRepository reviewRepository;
    private final ReviewPhotoRepository reviewPhotoRepository;
    private final SpotRepository spotRepository;
    private final UserRepository userRepository;
    private final ImageStorageService imageStorageService;
    private final ExifExtractor exifExtractor;
    private final TransactionTemplate transactionTemplate;

    /** 트랜잭션 밖에서 올린 사진. 저장 단계에서 리뷰에 붙인다. */
    private record UploadedPhoto(String key, String url, PhotoExifInfo exif) {
    }

    public ReviewListResponse getReviews(Long spotId, String sort, int page, int size) {
        if (!spotRepository.existsById(spotId)) {
            throw new CustomException(SpotErrorCode.SPOT_NOT_FOUND);
        }

        Pageable pageable = toPageable(sort, page, size);
        Page<Review> reviewPage = reviewRepository.findBySpotId(spotId, pageable);

        List<Object[]> avgAndCountList = reviewRepository.findAvgAndCountBySpotId(spotId);
        Double avgRating = null;
        if (avgAndCountList != null && !avgAndCountList.isEmpty()) {
            avgRating = (Double) avgAndCountList.get(0)[0];
        }
        Map<Integer, Long> distribution = buildDistribution(spotId);

        List<Review> reviews = reviewPage.getContent();
        List<Long> reviewIds = reviews.stream().map(Review::getId).toList();
        List<Long> userIds = reviews.stream().map(Review::getUserId).toList();

        // profileImageUrl은 null이 정상 케이스라 Collectors.toMap의 값으로 쓰면 NPE가 난다. User째로 담는다.
        Map<Long, User> userMap = userRepository.findByIdIn(userIds).stream()
                .collect(Collectors.toMap(User::getId, Function.identity()));
        Map<Long, List<ReviewPhotoResponse>> photoMap = photosByReviewId(reviewIds);
        Map<Long, Set<ReviewTag>> tagMap = tagsByReviewId(reviewIds);

        List<ReviewListResponse.ReviewInfo> reviewInfos = reviews.stream()
                .map(review -> {
                    User user = userMap.get(review.getUserId());
                    // 탈퇴 계정은 게시글(PostAuthorResponse.from)과 같은 규칙으로 가린다 —
                    // 파기(30일)까지 기다리면 그 기간 동안 닉네임과 프로필 사진이 그대로 노출된다.
                    boolean withdrawn = user != null && user.isWithdrawn();
                    return ReviewListResponse.ReviewInfo.of(
                            review,
                            user == null ? "알 수 없음"
                                    : withdrawn ? User.WITHDRAWN_DISPLAY_NAME : user.getNickname(),
                            user == null || withdrawn ? null
                                    : imageStorageService.getPresignedUrl(user.getDisplayProfileImage()),
                            tagMap.getOrDefault(review.getId(), Set.of()),
                            photoMap.getOrDefault(review.getId(), List.of())
                    );
                })
                .toList();

        return new ReviewListResponse(
                new ReviewListResponse.SummaryInfo(
                        avgRating != null ? Math.round(avgRating * 10) / 10.0 : 0.0,
                        reviewPage.getTotalElements(),
                        distribution
                ),
                new ReviewListResponse.PageInfo(
                        reviewInfos,
                        reviewPage.getTotalElements(),
                        reviewPage.getTotalPages(),
                        reviewPage.getNumber()
                )
        );
    }

    public MyReviewListResponse getMyReviews(Long userId, String sort, int page, int size) {
        Pageable pageable = toPageable(sort, page, size);
        Page<Review> reviewPage = reviewRepository.findByUserIdWithSpot(userId, pageable);

        List<Review> reviews = reviewPage.getContent();
        List<Long> reviewIds = reviews.stream().map(Review::getId).toList();
        Map<Long, List<ReviewPhotoResponse>> photoMap = photosByReviewId(reviewIds);
        Map<Long, Set<ReviewTag>> tagMap = tagsByReviewId(reviewIds);

        return new MyReviewListResponse(
                reviews.stream()
                        .map(review -> MyReviewListResponse.MyReviewInfo.of(
                                review,
                                tagMap.getOrDefault(review.getId(), Set.of()),
                                photoMap.getOrDefault(review.getId(), List.of())
                        ))
                        .toList(),
                reviewPage.getTotalElements(),
                reviewPage.getTotalPages(),
                reviewPage.getNumber()
        );
    }

    // PIC MAP의 리뷰 핀 전체. 좌표·이름은 projection이 만들고 카테고리만 따로 붙인다.
    public List<ReviewedSpotResponse> getReviewedSpots(Long userId) {
        Map<Long, List<String>> categoryMap = categoryNamesBySpotId(userId);
        return reviewRepository.findReviewedSpotsByUserId(userId).stream()
                .map(pin -> pin.withCategories(
                        categoryMap.getOrDefault(pin.spotId(), List.of("ETC"))))
                .toList();
    }

    // Spot.getCategoryNames()와 같은 규칙을 지킨다 — 이름 정렬, 비어 있으면 ETC.
    // 즐겨찾기 핀(SpotResponse)과 형태가 어긋나면 프론트가 두 핀을 다르게 그리게 된다.
    private Map<Long, List<String>> categoryNamesBySpotId(Long userId) {
        Map<Long, List<String>> map = new HashMap<>();
        for (Object[] row : reviewRepository.findReviewedSpotCategories(userId)) {
            map.computeIfAbsent((Long) row[0], k -> new ArrayList<>())
                    .add(((SpotCategory) row[1]).name());
        }
        map.values().forEach(Collections::sort);
        return map;
    }

    // 수정 화면 진입 시 폼을 채울 원본값. 스팟 상세의 myReviewId로 받은 id를 그대로 쓴다.
    public ReviewResponse getMyReview(Long userId, Long reviewId) {
        Review review = findMyReview(userId, reviewId);
        return ReviewResponse.from(review, tagsOf(reviewId), photosOf(reviewId));
    }

    /**
     * 사진 업로드(S3)와 EXIF 추출은 트랜잭션 밖에서 하고, 리뷰·사진 저장과 스팟 평점 갱신만 짧은 트랜잭션으로 묶는다.
     * 업로드가 느려도 DB 커넥션을 쥐고 기다리지 않게 하기 위해서다.
     * <ol>
     *   <li>입력 검증, 스팟 존재·중복 리뷰 확인 (짧은 조회)</li>
     *   <li>사진마다 EXIF 추출·업로드 (트랜잭션 없음)</li>
     *   <li>리뷰·사진 저장, 스팟 평점 갱신 (트랜잭션)</li>
     * </ol>
     * 2·3단계가 실패하면 이미 올린 사진을 지운다(보상 삭제). 3단계는 롤백된다.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public ReviewResponse createReview(Long userId, Long spotId, ReviewCreateRequest request, List<MultipartFile> photos) {
        validateExifConsent(request.technicalExifConsent(), request.locationExifConsent());

        // 스팟은 엔티티 대신 있는지만 본다. 미리 읽어 두면 OSIV 때문에 3단계에서 업로드 전의 스팟을 그대로 쓰게 되고,
        // 평점을 갱신하며 그 사이 바뀐 스팟 정보를 덮어쓸 수 있다.
        if (!spotRepository.existsById(spotId)) {
            throw new CustomException(SpotErrorCode.SPOT_NOT_FOUND);
        }

        // 스팟당 1인 1리뷰. 대부분의 케이스를 여기서 걸러내고(사진을 올리기 전에), 동시 요청은 저장 단계의 DB 제약이 막는다.
        if (reviewRepository.existsBySpotIdAndUserId(spotId, userId)) {
            throw new CustomException(ReviewErrorCode.REVIEW_ALREADY_EXISTS);
        }

        validatePhotoCount(0, photos);

        List<UploadedPhoto> uploaded = new ArrayList<>();
        try {
            // 리뷰 ID가 아직 없어 작성자 기준 폴더에 올린다. 사진 위치는 사진마다 DB에 저장되므로 폴더 이름에 기대는 곳은 없다.
            uploadPhotos(photos, "reviews/users/" + userId,
                    request.technicalExifConsent(), request.locationExifConsent(), uploaded);
            return transactionTemplate.execute(status -> saveReview(userId, spotId, request, uploaded));
        } catch (RuntimeException e) {
            deleteUploadedImages(keysOf(uploaded));
            throw e;
        }
    }

    private ReviewResponse saveReview(Long userId, Long spotId, ReviewCreateRequest request, List<UploadedPhoto> uploaded) {
        Spot spot = spotRepository.findById(spotId)
                .orElseThrow(() -> new CustomException(SpotErrorCode.SPOT_NOT_FOUND));

        Review review = Review.builder()
                .spot(spot)
                .userId(userId)
                .rating(request.rating())
                .content(request.content())
                .equipmentInfo(joinEquipmentInfo(request.equipmentInfo()))
                .timePeriod(request.timePeriod())
                .visitedAt(request.visitedAt())
                .tags(request.tags())
                .technicalExifConsent(request.technicalExifConsent())
                .locationExifConsent(request.locationExifConsent())
                .build();

        // 커밋까지 미루면 제약 위반이 커밋 시점에 터진다. 여기서 flush해 409로 바꿀 수 있게 한다.
        // 위반이면 롤백되고, 바깥에서 이미 올린 사진을 지운다.
        Review savedReview;
        try {
            savedReview = reviewRepository.saveAndFlush(review);
        } catch (DataIntegrityViolationException e) {
            // 스팟+사용자 유니크 위반만 409. 다른 제약 위반은 그대로 올려 500으로 드러낸다.
            if (String.valueOf(e.getMostSpecificCause().getMessage()).contains("uk_review_spot_user")) {
                throw new CustomException(ReviewErrorCode.REVIEW_ALREADY_EXISTS);
            }
            throw e;
        }

        List<ReviewPhotoResponse> photoResponses = savePhotos(savedReview, uploaded);

        updateSpotReviewStats(spot);

        return ReviewResponse.from(savedReview, request.tags() == null ? Set.of() : request.tags(), photoResponses);
    }

    @Transactional
    public ReviewResponse updateReview(Long userId, Long reviewId, ReviewUpdateRequest request) {
        Review review = findMyReview(userId, reviewId);
        review.update(
                request.rating(),
                request.content(),
                joinEquipmentInfo(request.equipmentInfo()),
                request.timePeriod(),
                request.visitedAt(),
                request.tags()
        );
        // 별점이 바뀌면 스팟 평균도 다시 계산해야 한다. 빠지면 스팟 상세에 옛 평점이 남는다.
        updateSpotReviewStats(review.getSpot());

        // photos 없이 반환하면 프론트가 응답을 그대로 반영할 때 사진이 사라진 것처럼 보인다.
        return ReviewResponse.from(review, tagsOf(reviewId), photosOf(reviewId));
    }

    // 사진 추가. PUT은 JSON이라 파일 파트를 받을 수 없어 별도 엔드포인트로 분리했다.
    // 작성과 같이 업로드는 트랜잭션 밖에서 하고, 사진 저장만 짧은 트랜잭션으로 묶는다.
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public List<ReviewPhotoResponse> addReviewPhotos(Long userId, Long reviewId, List<MultipartFile> photos) {
        Review review = findMyReview(userId, reviewId);
        validatePhotoCount(reviewPhotoRepository.countByReviewId(reviewId), photos);

        List<UploadedPhoto> uploaded = new ArrayList<>();
        try {
            uploadPhotos(photos, "reviews/" + reviewId,
                    review.getTechnicalExifConsent(), review.getLocationExifConsent(), uploaded);
            return transactionTemplate.execute(status -> {
                Review target = findMyReview(userId, reviewId);
                // 올리는 사이 다른 요청이 사진을 더했을 수 있어 다시 센다.
                validatePhotoCount(reviewPhotoRepository.countByReviewId(reviewId), uploaded.size());
                savePhotos(target, uploaded);
                return photosOf(reviewId);
            });
        } catch (RuntimeException e) {
            deleteUploadedImages(keysOf(uploaded));
            throw e;
        }
    }

    public ReviewExifResponse getReviewExif(Long reviewId){
        if(!reviewRepository.existsById(reviewId)) {
            throw new CustomException(ReviewErrorCode.REVIEW_NOT_FOUND);
        }

        List<PhotoExifResponse> images = reviewPhotoRepository
                .findByReviewIdOrderByIdAsc(reviewId)
                .stream()
                .map(this::toExifResponse)
                .toList();

        return new ReviewExifResponse(reviewId, images);
    }

    private PhotoExifResponse toExifResponse(ReviewPhoto photo) {
        return new PhotoExifResponse(
                photo.getId(),
                photo.getCameraModel(),
                photo.getLensModel(),
                photo.getIso(),
                photo.getFNumber(),
                photo.getExposureTime(),
                photo.getFocalLength(),
                photo.getExposureMode(),
                photo.getMeteringMode(),
                photo.getWhiteBalance(),
                photo.getFlash(),
                photo.getFocalLength35mm(),
                photo.getSoftware(),
                photo.getLatitude(),
                photo.getLongitude(),
                photo.getAddress(),
                photo.getFileSize(),
                photo.getFileFormat(),
                photo.getOriginalFileName()
        );
    }

    @Transactional
    public void deleteReviewPhoto(Long userId, Long reviewId, Long photoId) {
        findMyReview(userId, reviewId);

        // 다른 리뷰의 사진 id를 조용히 통과시키면 지운 줄 알았던 사진이 남는다. 404로 막는다.
        ReviewPhoto photo = reviewPhotoRepository.findById(photoId)
                .filter(saved -> saved.getReview().getId().equals(reviewId))
                .orElseThrow(() -> new CustomException(ReviewErrorCode.REVIEW_PHOTO_NOT_FOUND));

        reviewPhotoRepository.delete(photo);
        reviewPhotoRepository.flush();

        // S3는 커밋 뒤에 지운다(AfterCommit 설명 참고).
        List<String> photoKeys = List.of(photo.getObjectKey());
        AfterCommit.run(() -> deleteUploadedImages(photoKeys));
    }

    @Transactional
    public void deleteReview(Long userId, Long reviewId) {
        Review review = findMyReview(userId, reviewId);
        Spot spot = review.getSpot();

        List<String> photoKeys = reviewPhotoRepository.findByReviewId(reviewId).stream()
                .map(ReviewPhoto::getObjectKey)
                .toList();

        reviewRepository.delete(review);
        reviewRepository.flush();

        // S3는 커밋 뒤에 지운다(AfterCommit 설명 참고).
        AfterCommit.run(() -> deleteUploadedImages(photoKeys));

        updateSpotReviewStats(spot);
    }

    private Review findMyReview(Long userId, Long reviewId) {
        Review review = reviewRepository.findById(reviewId)
                .orElseThrow(() -> new CustomException(ReviewErrorCode.REVIEW_NOT_FOUND));
        if (!review.getUserId().equals(userId)) {
            throw new CustomException(ReviewErrorCode.REVIEW_FORBIDDEN);
        }
        return review;
    }

    // 범위 밖 page/size는 PageRequest.of가 IllegalArgumentException을 던져 500이 된다. 여기서 잘라낸다.
    static Pageable toPageable(String sort, int page, int size) {
        return PageRequest.of(Math.max(page, 0), Math.clamp(size, 1, 100), toSort(sort));
    }

    // 동점 행 순서는 DB가 보장하지 않아 페이지 경계에서 중복·누락이 생긴다. id를 타이브레이커로 고정한다.
    static Sort toSort(String sort) {
        Sort tieBreaker = Sort.by(Sort.Direction.DESC, "id");
        return switch (sort) {
            case "LATEST" -> Sort.by(Sort.Direction.DESC, "createdAt").and(tieBreaker);
            case "RATING_HIGH" -> Sort.by(Sort.Direction.DESC, "rating").and(tieBreaker);
            case "RATING_LOW" -> Sort.by(Sort.Direction.ASC, "rating").and(tieBreaker);
            default -> throw new CustomException(ReviewErrorCode.REVIEW_INVALID_SORT);
        };
    }

    private void updateSpotReviewStats(Spot spot) {
        List<Object[]> rows = reviewRepository.findAvgAndCountBySpotId(spot.getId());
        Double avg = (rows != null && !rows.isEmpty()) ? (Double) rows.get(0)[0] : null;
        int count = (rows != null && !rows.isEmpty() && rows.get(0)[1] != null)
                ? ((Long) rows.get(0)[1]).intValue() : 0;
        spot.updateReviewStats(avg, count);
    }

    // 지연 로딩에 맡기면 리뷰 행마다 review_tag를 조회한다(페이지 20건이면 20회). 한 번에 가져와 묶는다.
    private Map<Long, Set<ReviewTag>> tagsByReviewId(List<Long> reviewIds) {
        if (reviewIds.isEmpty()) {
            return Map.of();
        }
        return reviewRepository.findTagsByReviewIds(reviewIds).stream()
                .collect(Collectors.groupingBy(
                        row -> (Long) row[0],
                        // HashSet이면 응답 배열 순서가 요청마다 달라진다. 조회 순서를 유지한다.
                        Collectors.mapping(row -> (ReviewTag) row[1],
                                Collectors.toCollection(java.util.LinkedHashSet::new))
                ));
    }

    private Map<Long, List<ReviewPhotoResponse>> photosByReviewId(List<Long> reviewIds) {
        if (reviewIds.isEmpty()) {
            return Map.of();
        }
        return reviewPhotoRepository.findByReview_IdInOrderByIdAsc(reviewIds).stream()
                .collect(Collectors.groupingBy(
                        photo -> photo.getReview().getId(),
                        Collectors.mapping(this::toPhotoResponse, Collectors.toList())
                ));
    }

    private ReviewPhotoResponse toPhotoResponse(ReviewPhoto photo) {
        return new ReviewPhotoResponse(photo.getId(), imageStorageService.getPresignedUrl(photo.getObjectKey()));
    }

    private Set<ReviewTag> tagsOf(Long reviewId) {
        return tagsByReviewId(List.of(reviewId)).getOrDefault(reviewId, Set.of());
    }

    private List<ReviewPhotoResponse> photosOf(Long reviewId) {
        return photosByReviewId(List.of(reviewId)).getOrDefault(reviewId, List.of());
    }

    private Map<Integer, Long> buildDistribution(Long spotId) {
        Map<Integer, Long> distribution = new HashMap<>();
        for (int i = 1; i <= 5; i++) distribution.put(i, 0L);
        reviewRepository.findRatingDistributionBySpotId(spotId)
                .forEach(row -> distribution.put((Integer) row[0], (Long) row[1]));
        return distribution;
    }

    /** 사진마다 EXIF를 뽑고 S3에 올린다. 올린 것은 실패해도 지울 수 있게 {@code uploaded}에 바로 쌓는다. 빈 파트는 건너뛴다. */
    private void uploadPhotos(List<MultipartFile> photos, String directory,
                              ExifConsentStatus technicalConsent, ExifConsentStatus locationConsent,
                              List<UploadedPhoto> uploaded) {
        if (photos == null) {
            return;
        }
        for (MultipartFile photo : photos) {
            if (photo == null || photo.isEmpty()) {
                continue;
            }
            PhotoExifInfo exif = exifExtractor.extract(photo, technicalConsent, locationConsent);
            ImageUploadResult uploadResult = imageStorageService.upload(photo, directory);
            uploaded.add(new UploadedPhoto(uploadResult.key(), uploadResult.url(), exif));
        }
    }

    private List<ReviewPhotoResponse> savePhotos(Review review, List<UploadedPhoto> uploaded) {
        List<ReviewPhotoResponse> responses = new ArrayList<>();
        for (UploadedPhoto photo : uploaded) {
            ReviewPhoto reviewPhoto = ReviewPhoto.uploaded(review, photo.key(), photo.exif());
            reviewPhotoRepository.save(reviewPhoto);
            responses.add(new ReviewPhotoResponse(reviewPhoto.getId(), photo.url()));
        }
        return responses;
    }

    private static List<String> keysOf(List<UploadedPhoto> uploaded) {
        return uploaded.stream().map(UploadedPhoto::key).toList();
    }

    // 빈 파트는 업로드에서 건너뛰므로 개수 검증도 같은 기준으로 센다.
    static int countUploadable(List<MultipartFile> photos) {
        if (photos == null) {
            return 0;
        }
        return (int) photos.stream().filter(photo -> photo != null && !photo.isEmpty()).count();
    }

    // 기존 사진 + 신규 파일 합계로 상한을 검증한다. 작성은 기존 0장.
    static void validatePhotoCount(int existingCount, List<MultipartFile> newPhotos) {
        validatePhotoCount(existingCount, countUploadable(newPhotos));
    }

    static void validatePhotoCount(int existingCount, int newCount) {
        if (existingCount + newCount > MAX_REVIEW_PHOTO_COUNT) {
            throw new CustomException(ReviewErrorCode.REVIEW_PHOTO_TOO_MANY);
        }
    }

    private void validateExifConsent(ExifConsentStatus technicalConsent, ExifConsentStatus locationConsent) {
        if (!isConsentDecision(technicalConsent) || !isConsentDecision(locationConsent)) {
            throw new CustomException(ImageErrorCode.INVALID_EXIF_CONSENT);
        }
    }

    private boolean isConsentDecision(ExifConsentStatus status) {
        return status == ExifConsentStatus.GRANTED || status == ExifConsentStatus.DECLINED;
    }

    private void deleteUploadedImages(List<String> uploadedKeys) {
        for (String uploadedKey : uploadedKeys) {
            try {
                imageStorageService.delete(uploadedKey);
            } catch (RuntimeException e) {
                log.warn("이미지 삭제에 실패했습니다. key={}", uploadedKey, e);;
            }
        }
    }

    // ", "로 합쳐 한 컬럼에 저장하므로 요소별 길이 제한(@Size)으로는 컬럼 초과를 막을 수 없다.
    // 검증 없이 넘기면 DataIntegrityViolationException → 500이 되므로 합친 길이로 400을 낸다.
    static String joinEquipmentInfo(List<String> equipmentInfo) {
        if (equipmentInfo == null || equipmentInfo.isEmpty()) {
            return null;
        }

        String joined = equipmentInfo.stream()
                .filter(value -> value != null && !value.isBlank())
                .collect(Collectors.joining(", "));
        if (joined.length() > MAX_EQUIPMENT_INFO_LENGTH) {
            throw new CustomException(ReviewErrorCode.REVIEW_EQUIPMENT_INFO_TOO_LONG);
        }
        return joined.isBlank() ? null : joined;
    }
}
