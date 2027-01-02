package com.plasurf.api.infra.oauth;

/** 공급자에게 식별자를 확인한 결과 */
public sealed interface OAuthIdentification {

    /** 공급자 안에서 사용자를 가리키는 식별자 */
    record Identified(String subject) implements OAuthIdentification {

        @Override
        public String toString() {
            return "Identified[subject=<hidden>]";
        }
    }

    /** 일시 장애. 결과 화면의 providerUnavailable */
    record Unavailable() implements OAuthIdentification {
    }

    /** 공급자가 거절했거나 응답을 검증하지 못했다. 결과 화면의 failed */
    record Rejected() implements OAuthIdentification {
    }
}
