package com.plasurf.api.common.web;

import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 회원 기록 쓰기가 기록 행보다 먼저 거는 계정과 프로필 행 잠금. 부르는 쪽 트랜잭션 안에서 lockAccount → holdProfile →
 * MemberPrincipalResolver.recheck 순서로 부른다. 근거: plasurf-docs design/data-model.md media(계정 행을 먼저 잠그는 것은 계정 파기의
 * 잠금 순서와 맞추기 위해서다). 내 장소 기록 변경에서 쓰던 것을 게시글 쓰기가 같이 쓰려고 옮겼다.
 * 부르는 쪽 트랜잭션이 없으면 예외를 낸다(MANDATORY). 트랜잭션 밖에서 부르면 문장이 끝나자마자 잠금이 풀려, 잠근 줄 알고 이어서 쓰게 된다.
 * 계정 잠금은 둘이다. 로그인을 막아야 하는 쓰기(비밀번호 재설정, 탈퇴 예약 #40)는 lockAccountAgainstLogin, 나머지는 lockAccount를 쓴다.
 * 세 메서드 모두 행이 없어도 예외를 내지 않는다. 없거나 쓸 수 없는지는 이어지는 다시 확인이 인증 계층과 같은 오류로 판정한다.
 */
@Component
@RequiredArgsConstructor
public class MemberLocks {

    /**
     * 토큰의 계정 행. NO KEY UPDATE로도 계정 파기와 탈퇴의 계정 잠금(FOR UPDATE 또는 NO KEY UPDATE)과 부딪히고,
     * 계정을 FK로 참조하는 다른 행 쓰기와 로그인(KEY SHARE, AccountRepository.findByEmailForKeyShare)은 막지 않는다.
     */
    private static final String LOCK_ACCOUNT = "SELECT id FROM accounts WHERE id = ? FOR NO KEY UPDATE";

    /**
     * 로그인의 KEY SHARE와 부딪히는 잠금은 FOR UPDATE뿐이다. 계정을 FK로 참조하는 행의 INSERT(KEY SHARE)도 커밋까지 기다리게 하므로
     * 로그인을 막아야 하는 쓰기에만 쓴다.
     */
    private static final String LOCK_ACCOUNT_AGAINST_LOGIN = "SELECT id FROM accounts WHERE id = ? FOR UPDATE";

    /**
     * KEY SHARE로 고른 이유: 기록 행 INSERT의 FK 확인이 거는 잠금과 같은 강도라 추가로 막는 것이 없다. 프로필 행 삭제와 키 변경만 커밋까지
     * 기다리게 하고, 상태와 표시 정보 변경(FOR NO KEY UPDATE)과 다른 기록 쓰기의 FK 확인(KEY SHARE)은 막지 않는다.
     * 계정 파기는 프로필 행을 지우지 않고 상태와 식별 정보만 바꾸므로(data-lifecycle "계정 파기" 4단계) 이 잠금과 서로 기다리지 않는다.
     */
    private static final String HOLD_PROFILE = "SELECT id FROM profiles WHERE id = ? FOR KEY SHARE";

    private final JdbcTemplate jdbc;

    /** 이미지 연결을 바꿀 수 있는 쓰기에서 기록 행보다 먼저 부른다. 이미지 행은 이 뒤에 잠근다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockAccount(UUID accountId) {
        jdbc.queryForList(LOCK_ACCOUNT, UUID.class, accountId);
    }

    /**
     * lockAccount가 막는 쓰기에 더해 로그인도 커밋까지 기다리게 한다. 계정의 세션을 모두 폐기하는 쓰기가 다른 행보다 먼저 부른다(AccountAccessRevoker).
     * 이유: 로그인이 먼저면 그 로그인이 만든 세션까지 보고 폐기하고, 이쪽이 먼저면 로그인이 바뀐 비밀번호와 계정 상태로 판정한다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockAccountAgainstLogin(UUID accountId) {
        jdbc.queryForList(LOCK_ACCOUNT_AGAINST_LOGIN, UUID.class, accountId);
    }

    /** 기록 행을 만들기 전에 프로필 행이 커밋까지 남아 있게 한다. 다시 확인과 INSERT 사이에 행이 사라져 FK 오류가 나지 않게 한다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void holdProfile(UUID profileId) {
        jdbc.queryForList(HOLD_PROFILE, UUID.class, profileId);
    }
}
