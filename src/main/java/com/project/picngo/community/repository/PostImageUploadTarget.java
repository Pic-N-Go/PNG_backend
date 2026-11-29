package com.project.picngo.community.repository;

import com.project.picngo.common.image.domain.ExifConsentStatus;

/** 글 수정에서 새 사진을 올리기 전에 확인하는 값. 작성자 확인과 EXIF 동의에 쓴다. */
public record PostImageUploadTarget(
        Long authorId,
        ExifConsentStatus technicalExifConsent,
        ExifConsentStatus locationExifConsent
) {
}
