package com.plasurf.api.media.dto;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.error.ErrorResponse.FieldError;
import com.plasurf.api.common.json.JsonBody;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 업로드 발급 본문. 형식이 틀리면 400 VALIDATION_FAILED, 형식은 맞고 받지 않는 값이면 400 IMAGE_INVALID다.
 * 정하지 않은 필드는 무시한다: MediaUploadRequest 스키마가 막지 않는다.
 * 근거: plasurf-docs design/api/README.md "이미지 업로드 공통 규약", openapi common.yaml MediaUploadRequest
 */
public record MediaUploadRequest(String contentType, long sizeBytes) {

    private static final Set<String> CONTENT_TYPES = Set.of("image/jpeg", "image/png", "image/webp");
    private static final BigInteger MAX_SIZE = BigInteger.valueOf(20_971_520);

    /** @throws ApiException 400 VALIDATION_FAILED(JSON이 아님 포함), 400 IMAGE_INVALID */
    public static MediaUploadRequest parse(JsonMapper mapper, byte[] body) {
        JsonNode root = JsonBody.object(JsonBody.read(mapper, body));
        String contentType = JsonBody.string(root.get("contentType"));
        JsonNode size = root.get("sizeBytes");
        // long을 넘는 정수도 상한 초과로 답하려고 BigInteger로 비교한다.
        if (size == null || !size.isIntegralNumber() || size.bigIntegerValue().signum() <= 0) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED);
        }
        List<FieldError> errors = new ArrayList<>();
        if (!CONTENT_TYPES.contains(contentType)) {
            errors.add(new FieldError("contentType", "UNSUPPORTED_TYPE"));
        }
        if (size.bigIntegerValue().compareTo(MAX_SIZE) > 0) {
            errors.add(new FieldError("sizeBytes", "TOO_LARGE"));
        }
        if (!errors.isEmpty()) {
            throw new ApiException(ErrorCode.IMAGE_INVALID, errors);
        }
        return new MediaUploadRequest(contentType, size.bigIntegerValue().longValueExact());
    }
}
