package com.plasurf.api.profile.service;

import com.plasurf.api.profile.dto.UsernameAvailabilityResponse;
import com.plasurf.api.profile.entity.Username;
import com.plasurf.api.profile.repository.ProfileRepository;
import com.plasurf.api.profile.repository.ProfileUsernameReservationRepository;
import java.time.Clock;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 사용자명을 지금 쓸 수 있는지 확인한다. 누가 묻는지(가입 쿠키, 회원)는 부르는 쪽이 확인한다.
 * 근거: plasurf-docs design/api/profiles.md "사용자명 사용 가능 여부 확인", design/data-model.md profile_username_reservations
 *
 * 확인은 이름을 선점하지 않아 아무것도 쓰지 않는다. 저장할 때 같은 규칙으로 다시 확인해야 한다.
 */
@Service
@RequiredArgsConstructor
public class UsernameAvailabilityService {

    private final ProfileRepository profileRepository;
    private final ProfileUsernameReservationRepository reservationRepository;
    private final Clock clock;

    /** 형식이나 예약어 위반도 오류가 아니라 available: false다. 위반이면 DB를 보지 않는다. */
    @Transactional(readOnly = true)
    public UsernameAvailabilityResponse check(String raw) {
        Username username = Username.normalize(raw);
        return new UsernameAvailabilityResponse(username.value(), username.isAllowed() && isFree(username));
    }

    /** 활성 프로필이 쓰지 않고 재사용 제한 중도 아닌가. 형식은 부르는 쪽이 먼저 확인한다. 가입 완료가 저장 전에 같은 규칙으로 다시 확인한다. */
    public boolean isFree(Username username) {
        return !profileRepository.existsActiveWithUsername(username.value())
                && !isReserved(username);
    }

    /** 반환된 뒤 재사용 제한 중인가. 만료된 예약은 남아 있어도 제한하지 않는다. */
    public boolean isReserved(Username username) {
        return reservationRepository.existsByUsernameAndReservedUntilAfter(username.value(), clock.instant());
    }
}
