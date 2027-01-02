package com.plasurf.api.profile.entity;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.Immutable;

/**
 * 반환한 사용자명의 재사용 제한. 근거: plasurf-docs design/data-model.md profile_username_reservations
 *
 * 저장은 사용자명 변경(ProfileWriteRepository.reserve), 프로필 삭제, 파기 작업이 한다. 엔티티로는 확인만 해서 읽기 전용으로 둔다.
 * 만료된 행은 worker가 지우므로 조회할 때 reserved_until을 직접 비교해야 한다.
 */
@Entity
@Table(name = "profile_username_reservations")
@Immutable
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ProfileUsernameReservation {

    /** 정규화한 이전 사용자명 */
    @Id
    private String username;

    private Instant reservedUntil;
}
