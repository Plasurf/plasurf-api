package com.plasurf.api.mediaprocessor;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 원본 업로드 완료 알림 하나. Pub/Sub 푸시 봉투에 담긴 Cloud Storage 알림이다(payload_format JSON_API_V1).
 *
 * @param kind 객체 이름의 앞부분으로 정한 이미지 종류
 * @param objectName uploads 버킷의 객체 이름
 * @param generation 알림이 가리키는 객체 버전
 * @param uploadedAt 업로드 완료 시각(객체의 timeCreated)
 */
record StorageEvent(Kind kind, UUID imageId, String objectName, String generation, Instant uploadedAt) {

    /** MEMBER는 회원 이미지, PLACE는 관리자가 올린 공용 장소 사진이다. */
    enum Kind {
        /** 비공개로 바꾸거나 차단한 뒤 브라우저에 사본이 남지 않게 한다. */
        MEMBER("private, no-store"),
        /** 장소에 연결할 때 바꾸지 않으므로 처음 저장할 때 정한다. */
        PLACE("private, max-age=60");

        /** 표시용 파일의 Cache-Control. 근거: plasurf-docs infrastructure/deployment.md "객체 저장소" */
        final String cacheControl;

        Kind(String cacheControl) {
            this.cacheControl = cacheControl;
        }
    }

    /** 원본 키. 근거: plasurf-docs design/data-model.md "media", "place_photo_uploads" */
    private static final Pattern SOURCE_KEY =
            Pattern.compile("(members|places)/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})");
    private static final Pattern GENERATION = Pattern.compile("[0-9]{1,20}");

    /**
     * @return 회원 이미지나 장소 사진 원본의 업로드 완료가 아니면 빈 값. 다시 받아도 같으므로 부르는 쪽은 끝낸 것으로 답한다
     */
    static Optional<StorageEvent> parse(byte[] body, String uploadsBucket, JsonMapper json) {
        try {
            JsonNode message = json.readTree(body).path("message");
            JsonNode attributes = message.path("attributes");
            String name = attributes.path("objectId").asString("");
            String generation = attributes.path("objectGeneration").asString("");
            Matcher key = SOURCE_KEY.matcher(name);
            if (!"OBJECT_FINALIZE".equals(attributes.path("eventType").asString(""))
                    || !uploadsBucket.equals(attributes.path("bucketId").asString(""))
                    || !key.matches() || !GENERATION.matcher(generation).matches()) {
                return Optional.empty();
            }
            byte[] object = Base64.getDecoder().decode(message.path("data").asString("").getBytes(StandardCharsets.US_ASCII));
            Instant uploadedAt = Instant.parse(json.readTree(object).path("timeCreated").asString(""));
            Kind kind = key.group(1).equals("members") ? Kind.MEMBER : Kind.PLACE;
            return Optional.of(new StorageEvent(kind, UUID.fromString(key.group(2)), name, generation, uploadedAt));
        } catch (JacksonException | IllegalArgumentException | DateTimeParseException e) {
            return Optional.empty();
        }
    }
}
