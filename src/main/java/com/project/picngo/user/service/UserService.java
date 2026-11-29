package com.project.picngo.user.service;

import com.project.picngo.common.exception.CustomException;
import com.project.picngo.auth.service.RefreshTokenService;
import com.project.picngo.common.image.dto.ImageUploadResult;
import com.project.picngo.common.image.service.ImageStorageService;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.security.crypto.password.PasswordEncoder;
import com.project.picngo.common.util.ValidationRules;

import static com.project.picngo.common.util.ValidationRules.NICKNAME_MAX;
import static com.project.picngo.common.util.ValidationRules.NICKNAME_MIN;

import com.project.picngo.common.exception.code.AuthErrorCode;
import com.project.picngo.common.exception.code.UserErrorCode;
import com.project.picngo.common.domain.SpotCategory;
import com.project.picngo.user.domain.Follow;
import com.project.picngo.user.domain.UserBlock;
import com.project.picngo.user.domain.SocialProvider;
import com.project.picngo.user.domain.User;
import com.project.picngo.user.dto.*;
import com.project.picngo.community.repository.PostRepository;
import com.project.picngo.notification.service.NotificationService;
import com.project.picngo.user.repository.FollowRepository;
import com.project.picngo.user.repository.UserBlockRepository;
import com.project.picngo.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
@Slf4j
public class UserService {

	/**
	 * 탈퇴 후 복구 가능 기간(일). 개인정보처리방침에 적은 보관 기간과 같아야 한다.
	 * ponytail: 상수로 둔다 — 운영 중 조정할 값이 아니고, 바꿀 일이 생기면 이 한 줄이다.
	 */
	public static final int WITHDRAWAL_GRACE_DAYS = 30;

	/** 사용자 검색 한 페이지 최대 크기. 스팟 검색(SpotService)과 같은 값으로 맞춘다. */
	private static final int MAX_PAGE_SIZE = 50;

	private final UserRepository userRepository;
	private final FollowRepository followRepository;
	private final UserBlockRepository userBlockRepository;
	private final PostRepository postRepository;
	private final PasswordEncoder passwordEncoder;
	private final ImageStorageService imageStorageService;
	private final RefreshTokenService refreshTokenService;
	private final NotificationService notificationService;
	private final TransactionTemplate transactionTemplate;

	/**
	 * 프로필 사진은 S3 objectKey로 저장돼 있어 그대로는 열리지 않는다 — 응답에 담기 전에
	 * presigned URL로 바꾼다. 카카오처럼 http로 시작하는 값은 getPresignedUrl이 통과시키므로
	 * 두 형태가 같은 컬럼에 섞여 있어도 된다.
	 */
	private String profileImageUrlOf(User user) {
		return imageStorageService.getPresignedUrl(user.getDisplayProfileImage());
	}

	/**
	 * getById와 대칭으로 탈퇴 계정을 걸러낸다.
	 *
	 * 이 메서드는 비밀번호 재설정 경로(코드 발송·실제 교체)만 쓴다. 걸러내지 않으면 탈퇴 계정이
	 * 재설정 코드를 받고 비밀번호까지 바꿀 수 있다 — 복구는 /auth/restore로만 가야 한다.
	 *
	 * 탈퇴 계정을 찾아야 하는 경로(로그인 차단 판정, 복구)는 findByEmail을 쓴다.
	 */
	public User getByEmail(String email) {
		User user = userRepository.findByEmail(email)
			.orElseThrow(() -> new CustomException(UserErrorCode.USER_NOT_FOUND));
		if (user.isWithdrawn()) {
			throw new CustomException(AuthErrorCode.ACCOUNT_WITHDRAWN);
		}
		return user;
	}

	/**
	 * 탈퇴 계정은 없는 것으로 취급한다.
	 *
	 * 단 이 메서드가 모든 경로를 막아주지는 않는다 — 글쓰기·댓글은 userRepository.findById를
	 * 직접 쓴다(PostService, PostCommentService). 그래서 실제 차단은 인증 단계
	 * (CustomUserDetailsService.requireActive)에서 하고, 이건 그 뒤의 2차 방어다.
	 *
	 * 복구·파기 경로는 탈퇴 계정을 찾아야 하므로 이걸 쓰지 않는다(findByIdIncludingWithdrawn).
	 */
	public User getById(Long userId) {
		return userRepository.findById(userId)
			.filter(user -> !user.isWithdrawn())
			.orElseThrow(() -> new CustomException(UserErrorCode.USER_NOT_FOUND));
	}

	/** 탈퇴 계정까지 포함해 찾는다. 복구 경로 전용. */
	public Optional<User> findByIdIncludingWithdrawn(Long userId) {
		return userRepository.findById(userId);
	}

	/** 소셜 계정 조회. 탈퇴 여부를 걸러내지 않는다 — 복구 경로가 탈퇴 계정을 찾아야 한다. */
	public Optional<User> findByProviderAndProviderId(SocialProvider provider, String providerId) {
		return userRepository.findByProviderAndProviderId(provider, providerId);
	}

	public boolean existsByEmail(String email) {
		return userRepository.existsByEmail(email);
	}

	public boolean existsByNickname(String nickname) {
		return userRepository.existsByNickname(nickname);
	}

	public Optional<User> findByEmail(String email){
		return userRepository.findByEmail(email);
	}

	public UserResponse getMyInfo(Long userId) {
		User user = getById(userId);
		return UserResponse.from(user, profileImageUrlOf(user));
	}

	@Transactional
	public User createLocalUser(String email, String encodedPassword, String nickname, Set<SpotCategory> spotCategories) {
		// 유예 기간에는 탈퇴 계정이 이메일을 선점하고 있다. "이미 가입된 이메일"로만 알리면
		// 본인인데 원인을 알 수 없으니, 복구로 안내할 수 있게 코드를 나눈다.
		userRepository.findByEmail(email).ifPresent(existing -> {
			throw new CustomException(existing.isWithdrawn()
					? AuthErrorCode.EMAIL_RESERVED_BY_WITHDRAWN_ACCOUNT
					: UserErrorCode.EMAIL_ALREADY_EXISTS);
		});

		if (userRepository.existsByNickname(nickname)) {
			throw new CustomException(UserErrorCode.NICKNAME_ALREADY_EXISTS);
		}

		User user = User.createLocalUser(email, encodedPassword, nickname, spotCategories);
		return userRepository.save(user);
	}

	/** 소셜 로그인 결과. 신규 가입이면 클라이언트를 온보딩으로 보내야 해서 함께 돌려준다. */
	public record SocialUserResult(User user, boolean newUser) {
	}

	@Transactional
	public SocialUserResult getOrCreateSocialUser(
		String email,
		String nickname,
		String profileImageUrl,
		SocialProvider provider,
		String providerId
	) {
		return userRepository.findByProviderAndProviderId(provider, providerId)
			.map(user -> {
				// 탈퇴 계정은 토큰을 받지 못한다. 복구는 /auth/restore/social(카카오), /auth/restore/apple로만 가능하다.
				if (user.isWithdrawn()) {
					throw new CustomException(AuthErrorCode.ACCOUNT_WITHDRAWN);
				}
				// 닉네임은 덮지 않는다 — 사용자가 프로필 편집에서 바꾼 값이 매 로그인마다 카카오
				// 이름으로 원복된다. 사진은 카카오가 유일한 출처라 계속 동기화한다
				// (앱 자체 업로드가 생기면 그때 직접 올린 사진을 지키는 분기가 필요하다).
				user.updateSocialProfile(profileImageUrl);
				return new SocialUserResult(user, !user.isOnboarded());
			})
			.orElseGet(() -> {
				Optional<User> byEmail = userRepository.findByEmail(email);
				if (byEmail.isPresent()) {
					throw new CustomException(byEmail.get().isWithdrawn()
							? AuthErrorCode.EMAIL_RESERVED_BY_WITHDRAWN_ACCOUNT
							: AuthErrorCode.SOCIAL_EMAIL_ALREADY_EXISTS);
				}

				String resolved = resolveUniqueNickname(sanitizeNickname(nickname, providerId), providerId);
				User created = userRepository.save(
					User.createSocialUser(email, resolved, profileImageUrl, provider, providerId));
				return new SocialUserResult(created, true);
			});
	}

	/**
	 * 카카오 닉네임을 우리 규칙(ValidationRules.NICKNAME_REGEX)에 맞게 다듬는다.
	 * 이 경로는 요청 DTO를 거치지 않아 @Pattern이 걸리지 않는다 — 이모지·특수문자·1자·11자
	 * 이상이 그대로 들어오므로 여기서 직접 막지 않으면 규칙 위반 데이터가 DB에 남는다.
	 */
	private String sanitizeNickname(String rawNickname, String providerId) {
		String cleaned = rawNickname == null ? "" : rawNickname.replaceAll("[^가-힣a-zA-Z0-9]", "");
		if (cleaned.length() > NICKNAME_MAX) {
			cleaned = cleaned.substring(0, NICKNAME_MAX);
		}
		// 정제 후 남는 글자가 없거나 너무 짧은 경우(이모지만으로 된 닉네임 등)
		if (cleaned.length() < NICKNAME_MIN) {
			return fallbackNickname(providerId);
		}
		return cleaned;
	}

	/**
	 * 닉네임으로 쓸 글자가 하나도 안 남았을 때의 대체값. providerId는 계정마다 다르므로
	 * 여기서 나온 값은 사실상 겹치지 않는다 — 숫자가 없는 providerId도 해시로 떨어뜨려
	 * 전부 "user"로 수렴하지 않게 한다(그러면 아래 접미사 루프가 상시 동작한다).
	 */
	private String fallbackNickname(String providerId) {
		if (providerId == null || providerId.isBlank()) {
			return "user";
		}
		String digits = providerId.replaceAll("\\D", "");
		if (!digits.isEmpty()) {
			return "user" + (digits.length() > 6 ? digits.substring(digits.length() - 6) : digits);
		}
		// 36진수라 [0-9a-z]만 나온다. 최대 7자까지 나오므로 "user"(4자)와 합쳐 10자를
		// 넘지 않도록 자른다 — 넘으면 NICKNAME_REGEX를 위반한 값이 저장된다.
		String hashed = Integer.toUnsignedString(providerId.hashCode(), 36);
		int room = NICKNAME_MAX - "user".length();
		return "user" + (hashed.length() > room ? hashed.substring(hashed.length() - room) : hashed);
	}

	/**
	 * 이미 쓰이는 닉네임이면 뒤에 숫자를 붙인다. 정상 경로는 온보딩에서 사용자가 직접 고르는
	 * 것이고, 이건 온보딩을 마치지 못한 계정도 유효한 닉네임을 갖게 하는 안전망이다.
	 *
	 * ⚠️ `users.nickname`에 unique 제약이 있으므로 이 사전 검사만으로는 부족하다. 검사와
	 * INSERT 사이에 다른 요청이 같은 값을 넣으면 저장 시점에 DataIntegrityViolationException이
	 * 난다. 지금은 GlobalExceptionHandler가 400으로 바꿔 "다시 시도해 주세요"로 안내한다 —
	 * 사용자가 값을 고르는 경로(가입·프로필 수정)는 그걸로 충분하다. 다만 소셜 로그인은
	 * 사용자가 고른 값이 아니라, 경합이 실제로 관측되면 여기서 재시도를 넣어야 한다.
	 * `createLocalUser`·`updateMyProfile`도 같은 check-then-write 구조다.
	 */
	private String resolveUniqueNickname(String base, String providerId) {
		if (!userRepository.existsByNickname(base)) {
			return base;
		}
		// 순차 조회라 시도 횟수가 곧 쿼리 수다. 98개까지만 훑고 그 뒤는 계정 고유값으로 뛴다.
		for (int suffix = 2; suffix <= 99; suffix++) {
			String tail = String.valueOf(suffix);
			// 접미사를 붙여도 최대 길이를 넘지 않도록 앞을 자른다
			String head = base.length() + tail.length() > NICKNAME_MAX
				? base.substring(0, NICKNAME_MAX - tail.length())
				: base;
			String candidate = head + tail;
			if (!userRepository.existsByNickname(candidate)) {
				return candidate;
			}
		}
		// 여기까지 왔으면 예외를 던지는 대신 계정 고유값으로 떨어진다 — 카카오 로그인 버튼을
		// 누른 사용자에게 "이미 사용 중인 닉네임입니다"(입력한 적도 없는 값)를 돌려줄 수는 없다.
		return fallbackNickname(providerId);
	}

	@Transactional
	public UserResponse updateUserSpotCategories(Long userId, Set<SpotCategory> spotCategories) {
		User user = getById(userId);
		user.updateSpotCategories(spotCategories);
		return UserResponse.from(user, profileImageUrlOf(user));
	}

	// 내 프로필 수정
	@Transactional
	public UserResponse updateMyProfile(Long userId, UserProfileUpdateRequest request){
		User user = getById(userId);

		// 닉네임을 실제로 바꾼 경우에만 형식·중복을 검사한다. 안 바꿨으면 그냥 통과시킨다 —
		// 새 규칙 이전에 만들어진 닉네임(카카오 원본 등)을 가진 계정이 자기소개만 고치려다
		// 막히면 안 된다. 그 계정은 닉네임을 한 번 바꿀 때 자연스럽게 규칙에 맞춰진다.
		if (!user.getNickname().equals(request.nickname())) {
			if (!request.nickname().matches(ValidationRules.NICKNAME_REGEX)) {
				throw new CustomException(UserErrorCode.INVALID_NICKNAME);
			}
			// 자기 자신은 제외한다 — MySQL 기본 collation(utf8mb4_0900_ai_ci)은 대소문자를
			// 구분하지 않아, abc → Abc처럼 대소문자만 바꾸면 자기 행에 매치돼 중복으로 잡힌다.
			if (userRepository.existsByNicknameAndIdNot(request.nickname(), userId)) {
				throw new CustomException(UserErrorCode.NICKNAME_ALREADY_EXISTS);
			}
		}

		user.updateProfile(request.nickname(), request.bio());

		return UserResponse.from(user, profileImageUrlOf(user));
	}

	/**
	 * 설정에서 비밀번호 변경. 이메일 코드로 재설정하는 `/auth/password/reset`과 달리
	 * 이미 로그인한 사용자가 현재 비밀번호를 확인받고 바꾼다.
	 *
	 * 소셜 계정은 비밀번호가 없어(password null) 이 경로를 쓸 수 없다. 여기서 막지 않으면
	 * matches(raw, null)이 터지거나 소셜 계정에 비밀번호가 생겨 이메일 로그인 진입점이 열린다.
	 */
	@Transactional
	public void changePassword(Long userId, PasswordChangeRequest request) {
		User user = getById(userId);

		if (user.getProvider() != SocialProvider.LOCAL || user.getPassword() == null) {
			throw new CustomException(AuthErrorCode.SOCIAL_ACCOUNT_HAS_NO_PASSWORD);
		}
		if (!passwordEncoder.matches(request.currentPassword(), user.getPassword())) {
			throw new CustomException(AuthErrorCode.INVALID_CURRENT_PASSWORD);
		}

		user.updatePassword(passwordEncoder.encode(request.newPassword()));
		// 이전 비밀번호로 만들어진 세션은 끊는다 — 비밀번호를 바꾸는 이유가 보통
		// "남이 쓰고 있을지도 모른다"라서, 기존 리프레시 토큰이 살아 있으면 의미가 반감된다.
		refreshTokenService.revokeAllByUserId(userId);
	}

	/**
	 * 프로필 사진 교체. 게시글·리뷰 사진과 같은 저장소를 쓰고(ImageStorageService), DB에는
	 * objectKey만 담는다 — presigned URL은 만료되므로 저장하면 안 된다.
	 *
	 * <p>사진 업로드(S3)는 트랜잭션 밖에서 하고, 사용자 정보 저장만 짧은 트랜잭션으로 묶는다.
	 * 업로드가 느려도 DB 커넥션을 쥐고 기다리지 않게 하기 위해서다. 사용자는 업로드가 끝난 뒤 저장 단계에서 읽는다.
	 * 미리 읽어 두면 OSIV 때문에 저장 단계에서 업로드 전의 값을 그대로 쓰게 되고, 그 사이 바뀐 다른 정보를 덮어쓸 수 있다.
	 * 저장이 실패하면 올린 사진을 지운다.
	 */
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	public UserResponse updateProfileImage(Long userId, MultipartFile image) {
		ImageUploadResult uploaded = imageStorageService.upload(image, "profile/" + userId);
		try {
			return transactionTemplate.execute(status -> {
				User user = getById(userId);
				String previousKey = user.getProfileImageUrl();
				user.updateProfileImage(uploaded.key());

				// 새 사진이 올라간 뒤에 지운다 — 먼저 지우면 업로드가 실패했을 때 사진 없는 계정이 된다.
				// 소셜 사진은 다른 칸에 있어 여기서 지워지지 않는다.
				deleteAfterCommit(previousKey);

				return UserResponse.from(user, uploaded.url());
			});
		} catch (RuntimeException e) {
			deletePreviousImage(uploaded.key());
			throw e;
		}
	}

	/**
	 * 올린 프로필 사진 삭제. 소셜 계정이면 카카오 사진으로 되돌아간다 —
	 * 소셜 사진은 별도 칸에 남아 있어 표시값이 자연스럽게 그쪽으로 떨어진다.
	 */
	@Transactional
	public UserResponse deleteProfileImage(Long userId) {
		User user = getById(userId);
		String previousKey = user.getProfileImageUrl();

		user.updateProfileImage(null);
		deleteAfterCommit(previousKey);

		return UserResponse.from(user, profileImageUrlOf(user));
	}

	/**
	 * 커밋이 끝난 뒤에 저장소에서 지운다.
	 *
	 * 트랜잭션 안에서 바로 지우면, 이후 flush·commit이 실패했을 때 DB는 이전 키를 그대로
	 * 가리키는데 파일은 이미 없어 사진이 깨진다. 커밋 후로 미루면 실패 시 고아 객체만 남고
	 * 사용자에게 보이는 손상은 없다 — 둘 중에는 후자가 낫다.
	 *
	 * 트랜잭션 밖에서 호출된 경우(테스트 등)에는 즉시 지운다.
	 */
	private void deleteAfterCommit(String objectKey) {
		if (objectKey == null) {
			return;
		}
		if (!TransactionSynchronizationManager.isSynchronizationActive()) {
			deletePreviousImage(objectKey);
			return;
		}
		TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
			@Override
			public void afterCommit() {
				deletePreviousImage(objectKey);
			}
		});
	}

	/** 저장소에서 지우는 데 실패해도 사용자 동작은 성공이다 — 남은 객체는 정리 작업의 몫이다. */
	private void deletePreviousImage(String objectKey) {
		if (objectKey == null) {
			return;
		}
		try {
			imageStorageService.delete(objectKey);
		} catch (RuntimeException e) {
			log.warn("이전 프로필 사진 삭제 실패 (key={}): {}", objectKey, e.getMessage());
		}
	}

	// 타 유저 프로필 조회
	public UserProfileResponse getUserProfile(Long userId) {
		// 탈퇴 계정은 404로 막지 않고 툼스톤을 돌려준다 — 게시글·댓글의 작성자 탭으로 닿을 수 있고,
		// 404면 "없는 사용자"와 구별되지 않아 오류로 읽힌다. getById는 탈퇴를 걸러내므로 쓰지 않는다.
		User withdrawnOrActive = findByIdIncludingWithdrawn(userId)
				.orElseThrow(() -> new CustomException(UserErrorCode.USER_NOT_FOUND));
		if (withdrawnOrActive.isWithdrawn()) {
			return UserProfileResponse.withdrawn(withdrawnOrActive);
		}

		// 타 유저 프로필은 공개 가능한 정보만 응답
		User user = withdrawnOrActive;
		return UserProfileResponse.from(
				user,
				profileImageUrlOf(user),
				followRepository.countByFollowing(user),
				followRepository.countByFollower(user)
		);
	}

	// 팔로우
	@Transactional
	public void follow(Long followerId, Long followingId) {
		User follower = getById(followerId);
		User following = getById(followingId);

		// 자기 자신을 팔로우 할 수 없다.
		if(follower.getId().equals(following.getId())) {
			throw new CustomException(UserErrorCode.CANNOT_FOLLOW_SELF);
		}

		// 이미 팔로우한 사용자는 다시 팔로우할 수 없다.
		if(followRepository.existsByFollowerAndFollowing(follower, following)) {
			throw new CustomException(UserErrorCode.ALREADY_FOLLOWING);
		}

		followRepository.save(Follow.create(follower, following));

		// 🔔 새 팔로워 발생 알림 (본인 제외)
		if (!follower.getId().equals(following.getId())) {
			String dedupeKey = "FOLLOW:" + follower.getId() + ":" + following.getId() + ":" + java.time.LocalDate.now();
			notificationService.sendPushNotification(
					following.getId(),
					"COMMUNITY_FOLLOW",
					"새 팔로워 알림",
					follower.getNickname() + "님이 회원님을 팔로우하기 시작했습니다.",
					"/users/" + follower.getId(),
					null,
					dedupeKey
			);
		}
	}

	// 언팔로우
	@Transactional
	public void unfollow(Long followerId, Long followingId) {
		User follower = getById(followerId);
		User following = getById(followingId);

		Follow follow = followRepository.findByFollowerAndFollowing(follower, following)
				.orElseThrow(()-> new CustomException(UserErrorCode.FOLLOW_NOT_FOUND));

		followRepository.delete(follow);
	}

	// ── 사용자 차단 ───────────────────────────────────────────────

	/**
	 * 사용자 차단. App Store 가이드라인 1.2가 UGC·소셜 앱에 요구하는 기능이다.
	 *
	 * 차단은 단방향이고 상대에게 알리지 않는다 — 알리면 보복으로 이어진다. 반면 팔로우는
	 * 양쪽 다 끊는다. 내가 B를 차단해도 B가 나를 팔로우한 채로 두면 내 글이 B 피드에 계속
	 * 떠서 차단한 의미가 반감된다(인스타그램·X도 같은 방식).
	 *
	 * 이미 차단한 상대를 다시 차단해도 오류로 보지 않는다. 목록에서 한 번, 게시글에서 한 번
	 * 누르는 식으로 중복 요청이 쉽게 생기는데, 결과가 같으므로 실패시킬 이유가 없다.
	 */
	@Transactional
	public void blockUser(Long blockerId, Long blockedId) {
		User blocker = getById(blockerId);
		User blocked = getById(blockedId);

		if (blocker.getId().equals(blocked.getId())) {
			throw new CustomException(UserErrorCode.CANNOT_BLOCK_SELF);
		}
		if (userBlockRepository.existsByBlockerAndBlocked(blocker, blocked)) {
			return;
		}

		userBlockRepository.save(UserBlock.create(blocker, blocked));

		followRepository.findByFollowerAndFollowing(blocker, blocked)
				.ifPresent(followRepository::delete);
		followRepository.findByFollowerAndFollowing(blocked, blocker)
				.ifPresent(followRepository::delete);
	}

	/** 차단 해제. 끊었던 팔로우는 되돌리지 않는다 — 다시 팔로우할지는 사용자가 정할 일이다. */
	@Transactional
	public void unblockUser(Long blockerId, Long blockedId) {
		User blocker = getById(blockerId);
		User blocked = getById(blockedId);

		userBlockRepository.findByBlockerAndBlocked(blocker, blocked)
				.ifPresent(userBlockRepository::delete);
	}

	/** 차단 목록. 팔로워/팔로잉 목록과 같이 페이징 없이 돌려준다. */
	public List<BlockedUserResponse> getBlockedUsers(Long blockerId) {
		return userBlockRepository.findBlockedUsers(blockerId).stream()
				.map(block -> BlockedUserResponse.from(block, profileImageUrlOf(block.getBlocked())))
				.toList();
	}

	// 팔로워 목록 조회
	public List<FollowUserResponse> getFollowers(Long userId) {
		User user = getById(userId);

		// 탈퇴 계정은 Follow row가 남아 있어도 목록에서 빼야 한다 — 파기 전에는 닉네임이 그대로다.
		return followRepository.findAllByFollowing(user).stream()
				.map(Follow::getFollower)
				.filter(follower -> !follower.isWithdrawn())
				.map(follower -> FollowUserResponse.from(follower, profileImageUrlOf(follower)))
				.toList();
	}

	// 팔로잉 목록 조회
	public List<FollowUserResponse> getFollowing(Long userId) {
		User user = getById(userId);

		return followRepository.findAllByFollower(user).stream()
				.map(Follow::getFollowing)
				.filter(following -> !following.isWithdrawn())
				.map(following -> FollowUserResponse.from(following, profileImageUrlOf(following)))
				.toList();
	}

	// ── 회원 탈퇴 / 복구 / 파기 ─────────────────────────────────────

	/**
	 * 회원 탈퇴(소프트 삭제). 개인정보는 유예 기간 동안 그대로 남긴다 — 마스킹하면
	 * 복구할 원본이 사라진다. 실제 파기는 UserPurgeScheduler가 기간 경과 후에 한다.
	 */
	/**
	 * 폐기할 Apple refresh token을 돌려준다(없으면 null). Apple 호출은 호출부가 트랜잭션 밖에서
	 * 한다 — AuthController가 identity token을 검증하는 것과 같은 이유로, 외부 응답이 늦을 때
	 * DB 커넥션을 붙잡고 있으면 안 된다.
	 */
	@Transactional
	public String withdraw(Long userId) {
		User user = getById(userId);
		String appleRefreshToken = user.getAppleRefreshToken();

		user.withdraw(LocalDateTime.now());
		// 재발급 경로를 의도적으로 닫는다. 액세스 토큰은 만료를 기다리지만(최대 1시간),
		// 리프레시 토큰이 살아 있으면 그 뒤로도 세션이 이어진다.
		refreshTokenService.revokeAllByUserId(userId);
		// 탈퇴한 사람에게 출사알림·커뮤니티 푸시가 계속 가지 않도록 기기 토큰을 지운다.
		// 탈퇴를 취소하면 앱이 로그인할 때 토큰을 다시 등록한다.
		notificationService.removeFcmToken(userId);

		return appleRefreshToken;
	}

	/**
	 * 탈퇴 취소. 자격증명 검증은 호출부(AuthService)가 이미 마쳤다.
	 * 유예 기간이 지났으면 되돌리지 않는다 — 이미 파기됐거나 곧 파기될 데이터다.
	 */
	@Transactional
	public void restore(User user) {
		if (!user.isWithdrawn()) {
			return;
		}
		if (!user.isRestorableAt(LocalDateTime.now(), WITHDRAWAL_GRACE_DAYS)) {
			throw new CustomException(AuthErrorCode.RESTORE_PERIOD_EXPIRED);
		}
		user.restore();
	}

	/**
	 * 유예 기간이 지난 탈퇴 계정의 개인정보를 파기한다. row는 남긴다.
	 * 이미 파기된 계정은 조회에서 빠지므로 여러 번 돌려도(다중 인스턴스 포함) 안전하다.
	 * 업로드한 프로필 사진은 커밋 후 저장소에서 지운다.
	 */
	@Transactional
	public int purgeExpiredAccounts() {
		LocalDateTime cutoff = LocalDateTime.now().minusDays(WITHDRAWAL_GRACE_DAYS);
		int purged = 0;
		for (User user : userRepository.findPurgeTargets(cutoff, User.PURGED_NICKNAME_PREFIX)) {
			if (user.isPurged()) {
				continue;
			}
			// 업로드한 사진의 objectKey는 purgePersonalData가 비운다. 먼저 들고 있지 않으면
			// 지울 키를 잃어버려 개인정보인 사진만 저장소에 영구히 남는다.
			String uploadedImageKey = user.getProfileImageUrl();
			user.purgePersonalData();
			// 기기 토큰도 기기를 식별하는 개인정보다. 탈퇴 때 이미 지웠더라도 파기 시점에 한 번 더 확인한다.
			notificationService.removeFcmToken(user.getId());
			deleteAfterCommit(uploadedImageKey);
			purged++;
		}
		return purged;
	}

	// 사용자 검색 — 팔로우할 사람을 찾는 경로다. 응답은 팔로워·팔로잉 목록과 같은 DTO를 쓴다(항목이 동일).
	public Page<FollowUserResponse> searchUsers(String keyword, int page, int size) {
		if (keyword == null || keyword.isBlank()) {
			throw new CustomException(UserErrorCode.SEARCH_KEYWORD_REQUIRED);
		}

		// 음수면 PageRequest.of가 IllegalArgumentException을 던져 500이 되고, 큰 size는 행마다
		// presigned URL을 만드는 비용까지 같이 늘어난다. 다른 목록 조회와 같은 방식으로 잘라 쓴다.
		Pageable pageable = PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), MAX_PAGE_SIZE));

		return userRepository
				.findByNicknameContainingIgnoreCaseAndDeletedAtIsNull(keyword.trim(), pageable)
				.map(user -> FollowUserResponse.from(user, profileImageUrlOf(user)));
	}

    // 내 활동 통계 조회 서비스
    public UserStatsResponse getMyStats(Long userId){
        User user = getById(userId);

        long followerCount = followRepository.countByFollowing(user);
        long followingCount = followRepository.countByFollower(user);

        // TODO: 리뷰/방문 장소 기준은 아직 확정되지 않아 임시로 0을 반환한다
        //  (방문 스팟은 "리뷰를 쓴 스팟 ∪ 게시글에 태그한 스팟" 정도로 정의하면 지금 데이터로 셀 수 있다)
        long reviewCount = 0;
        long visitedSpotCount = 0;

        return new UserStatsResponse(
                followerCount,
                followingCount,
                reviewCount,
                visitedSpotCount,
                postRepository.countByAuthorId(userId)
        );
    }
}
