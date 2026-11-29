package com.project.picngo.album.service;

import com.project.picngo.album.domain.Album;
import com.project.picngo.album.domain.AlbumPhoto;
import com.project.picngo.album.dto.AlbumCreateRequest;
import com.project.picngo.album.dto.AlbumDetailResponse;
import com.project.picngo.album.dto.AlbumResponse;
import com.project.picngo.album.dto.AlbumUpdateRequest;
import com.project.picngo.album.repository.AlbumPhotoRepository;
import com.project.picngo.album.repository.AlbumRepository;
import com.project.picngo.common.exception.CustomException;
import com.project.picngo.common.exception.code.AlbumErrorCode;
import com.project.picngo.user.domain.User;
import com.project.picngo.user.service.UserService;
import com.project.picngo.common.util.AfterCommit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import com.project.picngo.common.image.dto.ImageUploadResult;
import com.project.picngo.common.image.service.ImageStorageService;
import org.springframework.web.multipart.MultipartFile;

import java.util.ArrayList;
import java.util.List;

@Service
@RequiredArgsConstructor
@Slf4j
@Transactional(readOnly = true)
public class AlbumService {

    private final AlbumRepository albumRepository;
    private final AlbumPhotoRepository albumPhotoRepository;
    private final UserService userService;
    private final ImageStorageService imageStorageService;
    private final TransactionTemplate transactionTemplate;

    // 내 앨범 목록 조회
    public List<AlbumResponse> getMyAlbums(Long userId) {
        User user = userService.getById(userId);

        return albumRepository.findAllByUser(user).stream()
                .map(album -> AlbumResponse.from(
                        album,
                        albumPhotoRepository.countByAlbum(album)
                )).toList();
    }

    // 앨범 상세 조회
    public AlbumDetailResponse getAlbumDetail(Long userId, Long albumId) {
        Album album = getAlbum(albumId);
        validateOwner(userId, album);

        List<AlbumPhoto> photos = albumPhotoRepository.findAllByAlbum(album);

        return AlbumDetailResponse.from(album, photos, imageStorageService);
    }

    // 앨범 생성
    @Transactional
    public AlbumResponse createAlbum(Long userId, AlbumCreateRequest request){
        User user = userService.getById(userId);

        Album album = Album.create(
                user,
                request.name(),
                request.category(),
                request.isPublic()
        );

        Album savedAlbum = albumRepository.save(album);

        return AlbumResponse.from(savedAlbum, 0);
    }

    // 앨범 수정
    @Transactional
    public AlbumResponse updateAlbum(Long userId, Long albumId, AlbumUpdateRequest request){
        Album album = getAlbum(albumId);
        validateOwner(userId, album);

        album.update(
                request.name(),
                request.category(),
                request.isPublic()
        );

        long photoCount = albumPhotoRepository.countByAlbum(album);

        return AlbumResponse.from(album, photoCount);
    }

    // 앨범 삭제
    @Transactional
    public void deleteAlbum(Long userId, Long albumId) {
        Album album = getAlbum(albumId);
        validateOwner(userId, album);

        List<String> imageKeys = albumPhotoRepository.findAllByAlbum(album).stream()
                .map(AlbumPhoto::getImageUrl)
                .toList();

        albumPhotoRepository.deleteAllByAlbum(album);
        albumRepository.delete(album);

        // S3는 커밋 뒤에 지운다(AfterCommit 설명 참고).
        AfterCommit.run(() -> imageKeys.forEach(this::deleteImageQuietly));
    }

    // 앨범 사진 추가
    // 사진 업로드(S3)는 트랜잭션 밖에서 하고, 사진 저장만 짧은 트랜잭션으로 묶는다.
    // 업로드가 느려도 DB 커넥션을 쥐고 기다리지 않게 하기 위해서다. 저장이 실패하면 올린 사진을 지운다.
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public AlbumDetailResponse addAlbumPhoto(Long userId, Long albumId, List<MultipartFile> photos) {
        // 남의 앨범이면 사진을 올리기 전에 거절한다.
        validateOwner(userId, getAlbum(albumId));

        List<String> uploadedKeys = new ArrayList<>();

        try{
            for(MultipartFile photo : photos){
                if(photo == null || photo.isEmpty()){
                    continue;
                }

                ImageUploadResult uploadResult = imageStorageService.upload(photo, "albums/" + albumId);
                uploadedKeys.add(uploadResult.key());
            }

            return transactionTemplate.execute(status -> {
                Album album = getAlbum(albumId);
                validateOwner(userId, album);
                for (String key : uploadedKeys) {
                    albumPhotoRepository.save(AlbumPhoto.create(album, key));
                }
                List<AlbumPhoto> albumPhotos = albumPhotoRepository.findAllByAlbum(album);
                return AlbumDetailResponse.from(album, albumPhotos, imageStorageService);
            });

        } catch(RuntimeException e){
            for(String uploadedKey : uploadedKeys){
                imageStorageService.delete(uploadedKey);
            }
            throw e;
        }
    }

    // 앨범 사진 삭제
    @Transactional
    public void deleteAlbumPhoto(Long userId, Long albumId, Long photoId) {
        Album album = getAlbum(albumId);
        validateOwner(userId, album);

        AlbumPhoto albumPhoto = albumPhotoRepository.findById(photoId)
                .orElseThrow(() -> new CustomException(AlbumErrorCode.ALBUM_PHOTO_NOT_FOUND));

        if (!albumPhoto.getAlbum().getId().equals(album.getId())) {
            throw new CustomException(AlbumErrorCode.ALBUM_ACCESS_DENIED);
        }

        String imageKey = albumPhoto.getImageUrl();
        albumPhotoRepository.delete(albumPhoto);

        // S3는 커밋 뒤에 지운다(AfterCommit 설명 참고).
        AfterCommit.run(() -> deleteImageQuietly(imageKey));
    }

    /** 지우기에 실패해도 사용자 동작은 성공이다. S3에 남은 사진은 경고 로그로 추적한다. */
    private void deleteImageQuietly(String imageKey) {
        try {
            imageStorageService.delete(imageKey);
        } catch (RuntimeException e) {
            log.warn("앨범 사진 S3 삭제 실패. key={}", imageKey, e);
        }
    }

    private Album getAlbum(Long albumId) {
        return albumRepository.findById(albumId)
                .orElseThrow(() -> new CustomException(AlbumErrorCode.ALBUM_NOT_FOUND));
    }

    private void validateOwner(Long userId, Album album) {
        if(!album.getUser().getId().equals(userId)) {
            throw new CustomException(AlbumErrorCode.ALBUM_ACCESS_DENIED);
        }
    }
}
