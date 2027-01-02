package com.plasurf.api.infra.mail;

/** 메일로 보내는 코드가 확인하는 동작. 받는 사람이 무엇을 승인하는 코드인지 알 수 있게 문구를 나눈다. */
public enum EmailCodePurpose {
    SIGNUP,
    PROFILE_DELETE,
    WITHDRAWAL_REQUEST,
    /** 코드 대신 링크 주소를 보낸다. */
    PASSWORD_RESET
}
