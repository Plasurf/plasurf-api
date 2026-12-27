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
 * @param objectName uploads 버킷의 객체 이름
 * @param generation 알림이 가리키는 객체 버전
 * @param uploadedAt 업로드 완료 시각(객체의 timeCreated)
 */
record StorageEvent(UUID mediaId, String objectName, String generation, Instant uploadedAt) {

    /** 회원 이미지의 원본 키. 근거: plasurf-docs design/data-model.md "media" */
    private static final Pattern SOURCE_KEY =
            Pattern.compile("members/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})");
    private static final Pattern GENERATION = Pattern.compile("[0-9]{1,20}");

    /**
     * @return 회원 원본의 업로드 완료가 아니면 빈 값. 다시 받아도 같으므로 부르는 쪽은 끝낸 것으로 답한다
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
            return Optional.of(new StorageEvent(UUID.fromString(key.group(1)), name, generation, uploadedAt));
        } catch (JacksonException | IllegalArgumentException | DateTimeParseException e) {
            return Optional.empty();
        }
    }
}
