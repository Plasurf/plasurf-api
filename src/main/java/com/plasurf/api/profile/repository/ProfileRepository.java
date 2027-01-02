package com.plasurf.api.profile.repository;

import com.plasurf.api.profile.entity.Profile;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface ProfileRepository extends JpaRepository<Profile, UUID> {

    /**
     * 활성 프로필이 이 사용자명을 쓰는지. DELETED는 이름을 비우므로 빼도 같지만, 문서 기준(사용 중 = ACTIVE)을 그대로 적는다.
     * lower()를 쓰는 이유: 고유 인덱스 uq_profiles_username이 lower(username)이다. 저장값이 정규화한 소문자라 결과는 같다.
     */
    @Query("select count(p) > 0 from Profile p where lower(p.username) = :username"
            + " and p.status = com.plasurf.api.profile.entity.ProfileStatus.ACTIVE")
    boolean existsActiveWithUsername(String username);
}
