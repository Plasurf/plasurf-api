package com.plasurf.api.infra.mail;

/** 근거: plasurf-docs design/authentication.md "이메일 확인과 발송" 3 (실패는 FAILED, 접수 미확인이나 시한 경과는 UNKNOWN) */
public enum EmailSendResult {
    ACCEPTED,
    FAILED,
    /** 제한 시간 안에 접수 여부를 알지 못했다. 실제로는 접수됐을 수 있다. */
    UNCONFIRMED
}
