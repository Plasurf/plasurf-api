package com.plasurf.api.profile.entity;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.text.Normalizer;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.UuidGenerator;

/**
 * 계정이 소유하는 활동 주체. 근거: plasurf-docs design/data-model.md profiles
 *
 * 가입의 기본 프로필 생성과 사용자명 사용 여부 확인에 필요한 컬럼만 매핑한다. 수정, 추가, 기본 지정은 ProfileWriteRepository가 SQL로 쓴다.
 * content_version은 매핑하지 않아 새 행은 DB 기본값 1로 시작한다.
 * 주의: 사용자명, 닉네임은 로그에 넣지 않는다. 그래서 Lombok @ToString을 쓰지 않는다.
 */
@Entity
@Table(name = "profiles")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Profile {

    /** 근거: plasurf-docs policies/product-policy.md "프로필 정보" (닉네임 최대 20자) */
    public static final int NICKNAME_MAX_LENGTH = 20;
    /** 근거: policies/product-policy.md "프로필 정보" (새 프로필은 공개로 시작) */
    private static final String PUBLIC = "PUBLIC";

    @Id
    @UuidGenerator(style = UuidGenerator.Style.VERSION_7)
    private UUID id;

    @Column(nullable = false, updatable = false)
    private UUID accountId;

    @Enumerated(EnumType.STRING)
    private ProfileStatus status;

    private boolean isDefault;

    /** ACTIVE에서 필수이고 정규화한 값이다. DELETED로 바뀌면 비운다. */
    private String username;

    private String nickname;

    private String visibility;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant updatedAt;

    /**
     * 가입으로 만드는 계정의 첫 기본 프로필. 사용자명 규칙과 사용 가능 여부는 부르는 쪽이 먼저 확인한다.
     * 근거: design/authentication.md "회원 가입과 동의" (계정과 첫 기본 프로필을 한 트랜잭션에서 만든다)
     *
     * @param nickname normalizeNickname을 거친 값
     */
    public static Profile createDefault(UUID accountId, Username username, String nickname, Instant now) {
        Profile profile = new Profile();
        profile.accountId = accountId;
        profile.status = ProfileStatus.ACTIVE;
        profile.isDefault = true;
        profile.username = username.value();
        profile.nickname = nickname;
        profile.visibility = PUBLIC;
        profile.createdAt = now.truncatedTo(ChronoUnit.MICROS);
        profile.updatedAt = profile.createdAt;
        return profile;
    }

    /**
     * 앞뒤 공백(탭, 줄바꿈 포함) 제거 → NFC → 코드 포인트 수 검사. 비면 null이다. 20자를 넘으면 공통 400 VALIDATION_FAILED.
     * 근거: plasurf-docs design/data-model.md profiles (닉네임은 비어 있으면 NULL), policies/product-policy.md "닉네임·소개 입력 처리".
     *   닉네임 전용 오류 코드가 없어 공통 형식 오류로 응답한다(openapi/member/signup.yaml completeSignup 400 목록).
     */
    public static String normalizeNickname(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = Normalizer.normalize(raw.strip(), Normalizer.Form.NFC);
        // NUL(U+0000)만 거른다. PostgreSQL text는 NUL을 저장하지 못해 그대로 두면 500이 된다(PR #29 리뷰, R-06).
        // 다른 제어문자 제한은 문서에 범위가 없어 넣지 않았다(총괄 결정 2026-12-10).
        if (normalized.codePointCount(0, normalized.length()) > NICKNAME_MAX_LENGTH || normalized.indexOf('\u0000') >= 0) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED);
        }
        return normalized.isEmpty() ? null : normalized;
    }
}
