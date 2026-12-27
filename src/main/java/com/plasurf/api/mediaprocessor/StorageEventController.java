package com.plasurf.api.mediaprocessor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/**
 * Pub/Sub 푸시를 받는다. 2xx면 끝난 것이고 그 밖이면 다시 보낸다.
 * 발신자는 Cloud Run이 OIDC 토큰으로 확인하므로 여기에는 검증이 없다. 근거: plasurf-docs infrastructure/deployment.md "이미지 처리기 실행 한도"
 */
@RestController
class StorageEventController {

    private static final Logger log = LoggerFactory.getLogger(StorageEventController.class);

    private final ImageProcessingService service;
    private final JsonMapper json;

    StorageEventController(ImageProcessingService service, JsonMapper json) {
        this.service = service;
        this.json = json;
    }

    /** 본문을 바이트로 받는 이유: JSON이 아니어도 4xx를 주지 않는다. 4xx를 받으면 Pub/Sub이 계속 다시 보낸다. */
    @PostMapping("/events/storage")
    ResponseEntity<Void> receive(@RequestBody(required = false) byte[] body) {
        long receivedAt = System.nanoTime();
        ImageProcessingService.Response response = StorageEvent.parse(body == null ? new byte[0] : body, service.uploadsBucket(), json)
                .map(event -> service.process(event, receivedAt))
                .orElseGet(() -> {
                    log.info("처리 대상이 아닌 알림을 무시한다.");
                    return ImageProcessingService.Response.DONE;
                });
        return ResponseEntity.status(response == ImageProcessingService.Response.DONE ? HttpStatus.NO_CONTENT : HttpStatus.SERVICE_UNAVAILABLE)
                .build();
    }
}
