package com.plasurf.api.profile.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.Immutable;

/**
 * 계정이 소유하는 활동 주체. 근거: plasurf-docs design/data-model.md profiles
 *
 * 지금은 사용자명 사용 여부 확인만 해서 읽기 전용(@Immutable)으로 필요한 컬럼만 매핑한다. 나머지 컬럼과 쓰기는 가입 완료와
 * 프로필 생성을 만들 때 붙인다.
 */
@Entity
@Table(name = "profiles")
@Immutable
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Profile {

    @Id
    private UUID id;

    @Enumerated(EnumType.STRING)
    private ProfileStatus status;

    /** ACTIVE에서 필수이고 정규화한 값이다. DELETED로 바뀌면 비운다. */
    private String username;
}
