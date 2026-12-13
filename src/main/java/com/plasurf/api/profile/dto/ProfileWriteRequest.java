package com.plasurf.api.profile.dto;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.json.FieldChange;
import com.plasurf.api.common.json.JsonBody;
import com.plasurf.api.common.text.InputText;
import com.plasurf.api.profile.entity.NewProfile;
import com.plasurf.api.profile.entity.Profile;
import com.plasurf.api.profile.entity.ProfilePatch;
import com.plasurf.api.profile.entity.ProfileVisibility;
import com.plasurf.api.profile.entity.Username;
import java.util.Set;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 프로필 수정, 추가, 기본 지정의 본문을 읽어 형식과 값 범위를 검사한다.
 * 사용자명 규칙 위반(400 USERNAME_INVALID)은 다른 필드의 형식 오류(400 VALIDATION_FAILED)를 모두 본 뒤에 낸다: 본문 자체가 틀린 요청에
 * 사용자명만 고치라고 답하지 않는다.
 * 근거: plasurf-docs design/api/profiles.md "내 프로필 수정", "새 프로필 생성", "기본 프로필 지정",
 *       openapi member/profiles.yaml ProfileUpdate, ProfileCreate, DefaultProfileRequest
 */
public final class ProfileWriteRequest {

    /** 근거: plasurf-docs policies/product-policy.md "프로필 정보"(소개 최대 200자), design/data-model.md profiles.bio */
    static final int BIO_MAX_LENGTH = 200;
    private static final Set<String> UPDATE_FIELDS = Set.of("username", "nickname", "bio", "photoId", "visibility");

    private ProfileWriteRequest() {
    }

    /**
     * 빈 객체, 정하지 않은 필드, username과 visibility의 null은 400이다.
     *
     * @throws ApiException 400 VALIDATION_FAILED, 400 USERNAME_INVALID
     */
    public static ProfilePatch parseUpdate(JsonMapper mapper, byte[] body) {
        JsonNode root = JsonBody.object(JsonBody.read(mapper, body), UPDATE_FIELDS);
        if (root.isEmpty()) {
            throw invalid();
        }
        ProfilePatch patch = new ProfilePatch(root.has("username") ? username(root) : null,
                root.has("nickname") ? new FieldChange<>(nickname(root)) : null,
                root.has("bio") ? new FieldChange<>(bio(root)) : null,
                root.has("photoId") ? new FieldChange<>(photoId(root.get("photoId"))) : null,
                root.has("visibility") ? visibility(root) : null);
        if (patch.username() != null) {
            patch.username().requireAllowed();
        }
        return patch;
    }

    /**
     * 정하지 않은 필드는 무시한다: 문서는 수정에서만 거절하고, ProfileCreate 스키마는 막지 않는다(게시글 작성과 같다).
     *
     * @throws ApiException 400 VALIDATION_FAILED, 400 USERNAME_INVALID
     */
    public static NewProfile parseCreate(JsonMapper mapper, byte[] body) {
        JsonNode root = JsonBody.object(JsonBody.read(mapper, body));
        NewProfile profile = new NewProfile(username(root), root.has("nickname") ? nickname(root) : null, root.has("bio") ? bio(root) : null);
        profile.username().requireAllowed();
        return profile;
    }

    /** @throws ApiException 400 VALIDATION_FAILED */
    public static UUID parseDefault(JsonMapper mapper, byte[] body) {
        return JsonBody.uuid(JsonBody.object(JsonBody.read(mapper, body)).get("profileId"));
    }

    private static Username username(JsonNode root) {
        return Username.normalize(JsonBody.string(root.get("username")));
    }

    private static String nickname(JsonNode root) {
        return InputText.optional(JsonBody.nullableString(root.get("nickname")), Profile.NICKNAME_MAX_LENGTH);
    }

    private static String bio(JsonNode root) {
        return InputText.optional(JsonBody.nullableString(root.get("bio")), BIO_MAX_LENGTH);
    }

    private static UUID photoId(JsonNode node) {
        return node.isNull() ? null : JsonBody.uuid(node);
    }

    private static ProfileVisibility visibility(JsonNode root) {
        return ProfileVisibility.ofCode(JsonBody.string(root.get("visibility"))).orElseThrow(ProfileWriteRequest::invalid);
    }

    private static ApiException invalid() {
        return new ApiException(ErrorCode.VALIDATION_FAILED);
    }
}
