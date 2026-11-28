-- 탈퇴한 계정(복구 유예 중·파기 완료 모두)의 FCM 토큰을 지운다.
--
-- 이전에는 탈퇴·파기 과정에서 알림 설정을 건드리지 않아, 탈퇴한 사람에게도
-- 출사알림·골든아워·커뮤니티 푸시가 계속 갈 수 있었다. 이후로는 탈퇴 시점에 지운다(UserService.withdraw).
-- 이 마이그레이션은 그 이전에 탈퇴한 계정에 남아 있는 토큰을 한 번 정리한다.
--
-- 탈퇴를 취소한 사용자는 앱이 로그인할 때 토큰을 다시 등록하므로 영향이 없다.
-- 여러 번 실행돼도 결과가 같다(이미 NULL인 행은 건드리지 않는다).
UPDATE notification_setting ns
JOIN users u ON u.id = ns.user_id
SET ns.fcm_token = NULL
WHERE u.deleted_at IS NOT NULL
  AND ns.fcm_token IS NOT NULL;
