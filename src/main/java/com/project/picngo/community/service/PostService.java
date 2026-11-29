package com.project.picngo.community.service;

import com.project.picngo.common.exception.CustomException;
import com.project.picngo.common.exception.code.AuthErrorCode;
import com.project.picngo.common.exception.code.CommunityErrorCode;
import com.project.picngo.common.exception.code.ImageErrorCode;
import com.project.picngo.common.exception.code.SpotErrorCode;
import com.project.picngo.common.exception.code.UserErrorCode;
import com.project.picngo.common.image.domain.ExifConsentStatus;
import com.project.picngo.common.image.dto.ImageUploadResult;
import com.project.picngo.common.image.dto.PhotoExifInfo;
import com.project.picngo.common.image.dto.PhotoExifResponse;
import com.project.picngo.common.image.service.ExifExtractor;
import com.project.picngo.common.image.service.ImageStorageService;
import com.project.picngo.community.domain.*;
import com.project.picngo.community.dto.*;
import com.project.picngo.community.repository.*;
import com.project.picngo.notification.service.NotificationService;
import com.project.picngo.user.domain.User;
import com.project.picngo.user.repository.FollowRepository;
import com.project.picngo.user.repository.UserRepository;
import com.project.picngo.spot.domain.Spot;
import com.project.picngo.spot.repository.SpotRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.util.*;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
@Slf4j
public class PostService {

    private static final int MAX_PAGE_SIZE = 100;
    private static final int MAX_POST_IMAGE_COUNT = 5;

    private final PostRepository postRepository;
    private final PostImageRepository imageRepository;
    private final PostLikeRepository likeRepository;
    private final PostBookmarkRepository bookmarkRepository;
    private final PostCommentRepository commentRepository;
    private final PostCommentLikeRepository commentLikeRepository;
    private final UserRepository userRepository;
    private final FollowRepository followRepository;
    private final SpotRepository spotRepository;
    private final ExifExtractor exifExtractor;
    private final ImageStorageService imageStorageService;
    private final NotificationService notificationService;
    private final TransactionTemplate transactionTemplate;

    /** 트랜잭션 밖에서 올린 사진. 저장 단계에서 글에 붙인다. */
    private record UploadedImage(String key, PhotoExifInfo exif) {
    }

    /**
     * @param authorId 지정하면 그 사용자가 쓴 글만 준다(프로필 화면의 게시글 탭).
     *                 POPULAR·LATEST에만 적용된다. MY_POSTS·FOLLOWING·BOOKMARKED는 대상 글이
     *                 "내 글"·"팔로우한 사람의 글"·"내가 저장한 글"로 이미 정해져 있어 이 값을 무시한다
     *                 (섞어 쓸 화면이 없다 — 프로필 게시글 탭은 LATEST + authorId로 조회한다).
     */
    public PostPageResponse getPosts(Long userId, PostSort sort, String keyword, Long authorId, int page, int size) {

        if ((sort == PostSort.MY_POSTS || sort == PostSort.FOLLOWING || sort == PostSort.BOOKMARKED) && userId == null) {
            throw new CustomException(AuthErrorCode.LOGIN_REQUIRED);
        }
        // 너무 큰 사이즈 요청이 올 경우 100으로 조정
        int normalizedSize = Math.max(1, Math.min(size, MAX_PAGE_SIZE));
        Pageable pageable = PageRequest.of(Math.max(page, 0), normalizedSize, toSort(sort));
        String normalizedKeyword = normalize(keyword);

        Page<Post> result = switch (sort) {
            case MY_POSTS -> postRepository.search(normalizedKeyword, userId, userId, pageable);
            case POPULAR, LATEST -> postRepository.search(normalizedKeyword, authorId, userId, pageable);
            case FOLLOWING -> postRepository.searchFollowing(normalizedKeyword, userId, pageable);
            case BOOKMARKED -> postRepository.searchBookmarked(normalizedKeyword, userId, pageable);
        };
        List<PostResponse> posts = toFeedResponses(result.getContent(), userId);

        return new PostPageResponse(
                posts,
                result.getTotalElements(),
                result.getTotalPages(),
                result.getNumber(),
                result.getSize(),
                result.hasNext()
        );
    }

    public PostResponse getPost(Long postId, Long userId) {
        return toResponse(findPost(postId), userId);
    }

    /**
     * 사진 업로드(S3)와 EXIF 주소 변환(카카오)은 트랜잭션 밖에서 하고, DB 저장만 짧은 트랜잭션으로 묶는다.
     * 업로드가 느려도 DB 커넥션을 쥐고 기다리지 않게 하기 위해서다.
     * <ol>
     *   <li>입력 검증, 작성자·스팟 확인 (짧은 조회)</li>
     *   <li>사진마다 EXIF 추출·업로드 (트랜잭션 없음)</li>
     *   <li>글·사진 저장, 팔로워 알림 (트랜잭션)</li>
     * </ol>
     * 2·3단계가 실패하면 이미 올린 사진을 지운다(보상 삭제). 3단계는 롤백된다.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public PostResponse createPost(Long userId, PostCreateRequest request, List<MultipartFile> images) {
        validateExifConsent(request.technicalExifConsent(), request.locationExifConsent());
        validatePostImages(images);
        // 없는 사용자·스팟이면 사진을 올리기 전에 거절한다.
        findAuthor(userId);
        findSpot(request.spotId());

        List<UploadedImage> uploaded = new ArrayList<>();
        try {
            uploadImages(images, userId, request.technicalExifConsent(), request.locationExifConsent(), uploaded);
            return transactionTemplate.execute(status -> savePost(userId, request, uploaded));
        } catch (RuntimeException exception) {
            deleteUploadedImages(keysOf(uploaded));
            throw exception;
        }
    }

    private PostResponse savePost(Long userId, PostCreateRequest request, List<UploadedImage> uploaded) {
        // 트랜잭션 안에서 다시 읽는다. OSIV가 켜져 있으면 1단계에서 읽은 것이 1차 캐시에서 나와 쿼리는 다시 나가지 않는다.
        User author = findAuthor(userId);
        Spot spot = findSpot(request.spotId());

        Post post = postRepository.save(Post.create(
                author,
                request.content().trim(),
                spot,
                request.shootingTime(),
                request.weather(),
                request.cameraModel(),
                request.lensModel(),
                normalizeTags(request.tags()),
                request.technicalExifConsent(),
                request.locationExifConsent()
        ));
        attachImages(post, userId, uploaded, 0);
        imageRepository.flush();

        // 🔔 팔로워(구독자) 대상 새 글 알림 비동기 큐 Fan-out
        sendNewPostNotificationsToFollowers(author, post);

        return toResponse(post, userId);
    }

    @Transactional
    public ReactionResponse like(Long postId, Long userId) {
        Post post = findPostForUpdate(postId);
        if (!likeRepository.existsByPostIdAndUserId(postId, userId)) {
            likeRepository.save(new PostLike(post, userId));
            postRepository.changeLikeCount(postId, 1);

            // 🔔 게시글 좋아요 알림 (본인 좋아요 제외)
            if (post.getAuthor() != null && !post.getAuthor().getId().equals(userId)) {
                User liker = userRepository.findById(userId).orElse(null);
                String likerNickname = liker != null ? liker.getNickname() : "회원";
                Long spotId = post.getSpot() != null ? post.getSpot().getId() : null;
                String dedupeKey = "LIKE:" + userId + ":" + postId + ":" + java.time.LocalDate.now();

                notificationService.sendPushNotification(
                        post.getAuthor().getId(),
                        "COMMUNITY_LIKE",
                        "게시글 좋아요",
                        likerNickname + "님이 회원님의 게시글을 좋아합니다.",
                        "/community/post/" + postId,
                        spotId,
                        dedupeKey
                );
            }
        }
        return new ReactionResponse(true, findPost(postId).getLikeCount());
    }

    @Transactional
    public ReactionResponse unlike(Long postId, Long userId) {
        findPostForUpdate(postId);
        likeRepository.findByPostIdAndUserId(postId, userId).ifPresent(like -> {
            likeRepository.delete(like);
            postRepository.changeLikeCount(postId, -1);
        });
        return new ReactionResponse(false, findPost(postId).getLikeCount());
    }

    @Transactional
    public ReactionResponse bookmark(Long postId, Long userId) {
        Post post = findPostForUpdate(postId);
        if (!bookmarkRepository.existsByPostIdAndUserId(postId, userId)) {
            bookmarkRepository.save(new PostBookmark(post, userId));
            postRepository.changeBookmarkCount(postId, 1);
        }
        return new ReactionResponse(true, findPost(postId).getBookmarkCount());
    }

    @Transactional
    public ReactionResponse removeBookmark(Long postId, Long userId) {
        findPostForUpdate(postId);
        bookmarkRepository.findByPostIdAndUserId(postId, userId).ifPresent(bookmark -> {
            bookmarkRepository.delete(bookmark);
            postRepository.changeBookmarkCount(postId, -1);
        });
        return new ReactionResponse(false, findPost(postId).getBookmarkCount());
    }

    /**
     * 새 사진 업로드는 트랜잭션 밖에서 하고, 글을 잠그고 고치는 부분만 짧은 트랜잭션으로 묶는다.
     * 업로드하는 동안 글에 잠금(SELECT ... FOR UPDATE)이 걸려 있으면 같은 글의 좋아요·북마크가 업로드가 끝날 때까지 기다린다.
     * <ol>
     *   <li>새 사진이 있으면: 작성자·최종 장수를 잠금 없이 먼저 확인 (틀리면 올리기 전에 거절)</li>
     *   <li>새 사진 EXIF 추출·업로드 (트랜잭션 없음)</li>
     *   <li>글을 잠그고 다시 확인한 뒤 수정·사진 반영 (트랜잭션)</li>
     * </ol>
     * 1단계는 엔티티가 아니라 필요한 값만 읽는다. 엔티티를 미리 읽어 두면 OSIV 때문에 3단계에서 업로드 전의 값을 그대로 쓰게 되고,
     * 그 사이 다른 요청이 올린 좋아요 수를 수정 저장이 덮어쓸 수 있다.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public PostResponse updatePost(Long postId, Long userId, PostUpdateRequest request, List<MultipartFile> newImages) {
        List<MultipartFile> files = newImages == null ? List.of() : newImages;
        validateNewImageFiles(files);
        if (files.isEmpty()) {
            return transactionTemplate.execute(status -> applyUpdate(postId, userId, request, List.of()));
        }

        PostImageUploadTarget target = postRepository.findImageUploadTarget(postId)
                .orElseThrow(() -> new CustomException(CommunityErrorCode.POST_NOT_FOUND));
        if (userId == null || !Objects.equals(target.authorId(), userId)) {
            throw new CustomException(CommunityErrorCode.POST_FORBIDDEN);
        }
        int retainedCount = request.retainedImageIds() == null
                ? (int) imageRepository.countByPostId(postId)
                : request.retainedImageIds().size();
        validateFinalImageCount(retainedCount + files.size());

        List<UploadedImage> uploaded = new ArrayList<>();
        try {
            uploadImages(files, userId, target.technicalExifConsent(), target.locationExifConsent(), uploaded);
            return transactionTemplate.execute(status -> applyUpdate(postId, userId, request, uploaded));
        } catch (RuntimeException exception) {
            deleteUploadedImages(keysOf(uploaded));
            throw exception;
        }
    }

    private PostResponse applyUpdate(Long postId, Long userId, PostUpdateRequest request, List<UploadedImage> uploaded) {
        Post post = findPostForUpdate(postId);
        validatePostAuthor(post, userId);

        if (request.spotId() != null) {
            Spot spot = spotRepository.findById(request.spotId())
                    .orElseThrow(() -> new CustomException(SpotErrorCode.SPOT_NOT_FOUND));
            post.changeSpot(spot);
        }

        List<String> normalizedTags = request.tags() == null ? null : normalizeTags(request.tags());

        post.update(request.content(), request.shootingTime(), request.weather(), request.cameraModel(), request.lensModel(), normalizedTags);

        List<PostImage> existingImages = imageRepository.findByPostIdOrderByPostOrderAsc(postId);

        List<PostImage> retainedImages = resolveRetainedImages(existingImages, request.retainedImageIds());

        validateFinalImageCount(retainedImages.size() + uploaded.size());

        Set<Long> retainedImageIds = retainedImages.stream()
                .map(PostImage::getId)
                .collect(Collectors.toSet());

        List<PostImage> removedImages = existingImages.stream()
                .filter(image -> !retainedImageIds.contains(image.getId()))
                .toList();

        List<String> removedObjectKeys = removedImages.stream()
                .map(PostImage::getObjectKey)
                .toList();

        for (int index = 0; index < retainedImages.size(); index++) {
            retainedImages.get(index).changePostOrder(index);
        }

        attachImages(post, userId, uploaded, retainedImages.size());

        if (!removedImages.isEmpty()) {
            imageRepository.deleteAll(removedImages);
        }

        imageRepository.flush();

        deleteImagesAfterCommit(removedObjectKeys);

        return toResponse(post, userId);
    }

    /** 사진마다 EXIF를 뽑고 S3에 올린다. 올린 것은 실패해도 지울 수 있게 {@code uploaded}에 바로 쌓는다. */
    private void uploadImages(List<MultipartFile> files, Long userId,
                              ExifConsentStatus technicalConsent, ExifConsentStatus locationConsent,
                              List<UploadedImage> uploaded) {
        for (MultipartFile file : files) {
            PhotoExifInfo exif = exifExtractor.extract(file, technicalConsent, locationConsent);
            ImageUploadResult result = imageStorageService.upload(file, "community/" + userId);
            uploaded.add(new UploadedImage(result.key(), exif));
        }
    }

    private void attachImages(Post post, Long userId, List<UploadedImage> uploaded, int firstOrder) {
        for (int index = 0; index < uploaded.size(); index++) {
            UploadedImage upload = uploaded.get(index);
            PostImage image = PostImage.uploaded(userId, upload.key(), upload.exif());
            image.attachTo(post, firstOrder + index);
            imageRepository.save(image);
        }
    }

    private static List<String> keysOf(List<UploadedImage> uploaded) {
        return uploaded.stream().map(UploadedImage::key).toList();
    }

    private User findAuthor(Long userId) {
        return userRepository.findById(userId)
                .orElseThrow(() -> new CustomException(UserErrorCode.USER_NOT_FOUND));
    }

    private Spot findSpot(Long spotId) {
        return spotId == null ? null : spotRepository.findById(spotId)
                .orElseThrow(() -> new CustomException(SpotErrorCode.SPOT_NOT_FOUND));
    }

    @Transactional
    public void deletePost(Long postId, Long userId) {
        Post post = findPostForUpdate(postId);
        validatePostAuthor(post, userId);

        List<String> imageObjectKeys = imageRepository.findObjectKeysByPostId(postId);

        // 댓글·좋아요·북마크는 데이터가 많아질 수 있으므로 JPA Cascade 대신 게시글 ID 기준 일괄 삭제 쿼리를 사용
        // 댓글 좋아요는 댓글을 참조하므로 반드시 댓글보다 먼저 지운다(FK 위반 방지).
        commentLikeRepository.deleteAllByPostId(postId);
        commentRepository.deleteAllByPostId(postId);
        likeRepository.deleteAllByPostId(postId);
        bookmarkRepository.deleteAllByPostId(postId);
        imageRepository.deleteAllByPostId(postId);
        postRepository.delete(post);
        postRepository.flush();

        deleteImagesAfterCommit(imageObjectKeys);
    }

    public PostExifResponse getExif(Long postId) {
        findPost(postId);
        List<PhotoExifResponse> exif = imageRepository.findByPostIdOrderByPostOrderAsc(postId).stream()
                .map(this::toExifResponse)
                .toList();
        return new PostExifResponse(postId, exif);
    }

    // ===== 내부 헬퍼 메서드 ======

    private PhotoExifResponse toExifResponse(PostImage image) {
        return new PhotoExifResponse(
                image.getId(),
                image.getCameraModel(),
                image.getLensModel(),
                image.getIso(),
                image.getFNumber(),
                image.getExposureTime(),
                image.getFocalLength(),
                image.getExposureMode(),
                image.getMeteringMode(),
                image.getWhiteBalance(),
                image.getFlash(),
                image.getFocalLength35mm(),
                image.getSoftware(),
                image.getLatitude(),
                image.getLongitude(),
                image.getAddress(),
                image.getFileSize(),
                image.getFileFormat(),
                image.getOriginalFileName()
        );
    }

    private Post findPost(Long postId) {
        return postRepository.findById(postId)
                .orElseThrow(() -> new CustomException(CommunityErrorCode.POST_NOT_FOUND));
    }

    // 비관적 쓰기 잠금 적용 (동시성 문제)
    private Post findPostForUpdate(Long postId) {
        return postRepository.findByIdForUpdate(postId)
                .orElseThrow(() -> new CustomException(CommunityErrorCode.POST_NOT_FOUND));
    }

    private PostResponse toResponse(Post post, Long userId) {
        List<PostImageResponse> images = imageRepository.findByPostIdOrderByPostOrderAsc(post.getId()).stream()
                .map(image -> new PostImageResponse(
                        image.getId(),
                        imageStorageService.getPresignedUrl(image.getObjectKey()),
                        image.getImageWidth(),
                        image.getImageHeight()
                ))
                .toList();

        boolean liked = userId != null && likeRepository.existsByPostIdAndUserId(post.getId(), userId);
        boolean bookmarked = userId != null && bookmarkRepository.existsByPostIdAndUserId(post.getId(), userId);

        return buildResponse(post, images, liked, bookmarked);
    }

    private List<PostResponse> toFeedResponses(List<Post> posts, Long userId) {
        if (posts.isEmpty()) {
            return List.of();
        }

        List<Long> postIds = posts.stream()
                .map(Post::getId)
                .toList();

        Map<Long, List<PostImageResponse>> imagesByPostId = imageRepository.findAllByPostIds(postIds).stream()
                .collect(Collectors.groupingBy(
                        image -> image.getPost().getId(),
                        LinkedHashMap::new,
                        Collectors.mapping(this::toImageResponse, Collectors.toList())
                ));

        Set<Long> likedPostIds = userId == null ? Collections.emptySet() : new HashSet<>(likeRepository.findLikedPostIds(userId, postIds));

        Set<Long> bookmarkedPostIds = userId == null ? Collections.emptySet() : new HashSet<>(bookmarkRepository.findBookmarkedPostIds(userId, postIds));

        return posts.stream()
                .map(post -> buildResponse(
                        post,
                        imagesByPostId.getOrDefault(post.getId(), List.of()),
                        likedPostIds.contains(post.getId()),
                        bookmarkedPostIds.contains(post.getId())
                ))
                .toList();
    }

    private PostImageResponse toImageResponse(PostImage image) {
        return new PostImageResponse(
                image.getId(),
                imageStorageService.getPresignedUrl(image.getObjectKey()),
                image.getImageWidth(),
                image.getImageHeight()
        );
    }

    private PostResponse buildResponse(Post post, List<PostImageResponse> images, boolean liked, boolean bookmarked) {
        return new PostResponse(
                post.getId(),
                post.getContent(),
                post.getSpot() == null ? null : post.getSpot().getId(),
                post.getSpot() == null ? null : post.getSpot().getName(),
                post.getShootingTime(),
                post.getWeather(),
                post.getCameraModel(),
                post.getLensModel(),
                List.copyOf(post.getTags()),
                PostAuthorResponse.from(post.getAuthor(), imageStorageService.getPresignedUrl(post.getAuthor().getDisplayProfileImage())),
                images,
                post.getLikeCount(),
                post.getCommentCount(),
                post.getBookmarkCount(),
                liked,
                bookmarked,
                post.getCreatedAt(),
                post.getUpdatedAt()
        );
    }

    // 게시글 정렬 기준
    private Sort toSort(PostSort sort) {
        return switch (sort) {
            case POPULAR -> Sort.by(
                    Sort.Order.desc("likeCount"),
                    Sort.Order.desc("createdAt"),
                    Sort.Order.desc("id")
            );
            case MY_POSTS, LATEST, FOLLOWING, BOOKMARKED -> Sort.by(
                    Sort.Order.desc("createdAt"),
                    Sort.Order.desc("id")
            );
        };
    }

    // 키워드 정제화
    private String normalize(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    // 태그 입력 정제
    private List<String> normalizeTags(List<String> tags) {
        if (tags == null) {
            return List.of();
        }
        return tags.stream()
                .map(String::trim)
                .filter(tag -> !tag.isBlank())
                .distinct()
                .toList();
    }

    private List<PostImage> resolveRetainedImages(
            List<PostImage> existingImages,
            List<Long> requestedImageIds
    ) {
        if (requestedImageIds == null) {
            return new ArrayList<>(existingImages);
        }

        if (new HashSet<>(requestedImageIds).size() != requestedImageIds.size()) {
            throw new CustomException(CommunityErrorCode.POST_IMAGE_INVALID);
        }

        Map<Long, PostImage> existingImageMap = existingImages.stream()
                .collect(Collectors.toMap(
                        PostImage::getId,
                        image -> image
                ));
        List<PostImage> retainedImages = new ArrayList<>();

        for (Long imageId : requestedImageIds) {
            PostImage image = existingImageMap.get(imageId);
            if (image == null) {
                throw new CustomException(CommunityErrorCode.POST_IMAGE_INVALID);
            }
            retainedImages.add(image);
        }

        return retainedImages;
    }

    private void validatePostAuthor(Post post, Long userId
    ) {
        if (userId == null || !Objects.equals(post.getAuthor().getId(), userId)) {
            throw new CustomException(CommunityErrorCode.POST_FORBIDDEN);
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

    // 이미지 입력 정제 최소 1개, 최대 5개 제한
    private void validatePostImages(List<MultipartFile> images) {
        if (images == null || images.isEmpty()
                || images.stream().anyMatch(image -> image == null || image.isEmpty())) {
            throw new CustomException(CommunityErrorCode.POST_IMAGE_REQUIRED);
        }
        if (images.size() > MAX_POST_IMAGE_COUNT) {
            throw new CustomException(CommunityErrorCode.POST_IMAGE_TOO_MANY);
        }
    }

    private void validateNewImageFiles(List<MultipartFile> images) {
        if (images.stream().anyMatch(image -> image == null || image.isEmpty())) {
            throw new CustomException(CommunityErrorCode.POST_IMAGE_REQUIRED);
        }
    }

    private void validateFinalImageCount(int imageCount) {
        if (imageCount < 1) {
            throw new CustomException(CommunityErrorCode.POST_IMAGE_REQUIRED);
        }
        if (imageCount > MAX_POST_IMAGE_COUNT) {
            throw new CustomException(CommunityErrorCode.POST_IMAGE_TOO_MANY);
        }
    }

    private void deleteImagesAfterCommit(List<String> objectKeys) {
        if (objectKeys.isEmpty()) {
            return;
        }

        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            deleteUploadedImages(objectKeys);
            return;
        }

        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        deleteUploadedImages(objectKeys);
                    }
                }
        );
    }

    // 게시글 작성 실패 시 이미 업로드된 S3 이미지 보상 삭제
    private void deleteUploadedImages(List<String> uploadedKeys) {
        for (String uploadedKey : uploadedKeys) {
            try {
                imageStorageService.delete(uploadedKey);
            } catch (RuntimeException cleanupException) {
                log.warn(
                        "S3 이미지 정리 중 삭제에 실패했습니다. key={}",
                        uploadedKey,
                        cleanupException
                );
            }
        }
    }

    private void sendNewPostNotificationsToFollowers(User author, Post post) {
        try {
            List<Long> followerIds = followRepository.findFollowerUserIdsByFollowingId(author.getId());
            if (!followerIds.isEmpty()) {
                String postSnippet = post.getContent().length() > 30
                        ? post.getContent().substring(0, 30) + "..."
                        : post.getContent();
                Long spotId = post.getSpot() != null ? post.getSpot().getId() : null;

                for (Long followerId : followerIds) {
                    notificationService.sendPushNotification(
                            followerId,
                            "COMMUNITY_NEW_POST",
                            "새 게시글 알림",
                            author.getNickname() + "님이 새 글을 등록했습니다: " + postSnippet,
                            "/community/post/" + post.getId(),
                            spotId
                    );
                }
            }
        } catch (Exception e) {
            log.warn("게시글 등록 알림 발송 중 예외 발생 (authorId: {}, postId: {})", author.getId(), post.getId(), e);
        }
    }
}
