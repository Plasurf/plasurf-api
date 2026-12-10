package com.plasurf.api.profile.repository;

import com.plasurf.api.profile.entity.ProfileUsernameReservation;
import java.time.Instant;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ProfileUsernameReservationRepository extends JpaRepository<ProfileUsernameReservation, String> {

    /** reserved_until이 지난 예약은 남아 있어도 제한하지 않는다(worker가 지우기 전일 수 있다). */
    boolean existsByUsernameAndReservedUntilAfter(String username, Instant now);
}
