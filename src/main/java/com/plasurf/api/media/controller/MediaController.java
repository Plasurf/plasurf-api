package com.plasurf.api.media.controller;

import com.plasurf.api.common.json.JsonBody;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.media.dto.MediaStatusView;
import com.plasurf.api.media.dto.MediaUploadRequest;
import com.plasurf.api.media.dto.MediaUploadView;
import com.plasurf.api.media.service.MediaService;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/** 근거: plasurf-docs openapi member/images.yaml createMediaUpload, getMediaStatus, previewMyMedia */
@RestController
@RequiredArgsConstructor
public class MediaController {

    private final MediaService mediaService;
    private final JsonMapper jsonMapper;

    /** 검사 순서: 인증(401, 409) → 본문 형식(415, 400) → 이미지 조건(400 IMAGE_INVALID) → 이후는 MediaService.issue */
    @PostMapping(ApiPaths.V1 + "/media/uploads")
    public ResponseEntity<MediaUploadView> upload(MemberPrincipal member, @RequestBody(required = false) byte[] body,
            @RequestHeader(value = HttpHeaders.CONTENT_TYPE, required = false) String contentType) throws HttpMediaTypeNotSupportedException {
        JsonBody.require(body, contentType);
        MediaUploadView view = mediaService.issue(member, MediaUploadRequest.parse(jsonMapper, body));
        return ResponseEntity.status(HttpStatus.CREATED)
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(view);
    }

    @GetMapping(ApiPaths.V1 + "/media/{mediaId}")
    public ResponseEntity<MediaStatusView> status(MemberPrincipal member, @PathVariable UUID mediaId) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(mediaService.status(member, mediaId));
    }

    @GetMapping(ApiPaths.V1 + "/media/{mediaId}/preview")
    public ResponseEntity<Void> preview(MemberPrincipal member, @PathVariable UUID mediaId) {
        return ResponseEntity.status(HttpStatus.FOUND)
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .header(HttpHeaders.LOCATION, mediaService.previewUrl(member, mediaId))
                .build();
    }
}
