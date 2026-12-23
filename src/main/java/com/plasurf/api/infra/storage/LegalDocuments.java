package com.plasurf.api.infra.storage;

/**
 * 동의 문서 원문을 보관하는 legal 버킷에서 파일 하나를 읽는다.
 * 근거: plasurf-docs infrastructure/deployment.md "객체 저장소"(legal은 운영자가 쓰고 api는 읽기만 한다)
 *
 * 실패를 예외 대신 값으로 돌려준다. 이유: 파일이 없는 것(데이터 문제)과 지금 읽지 못하는 것(장애)을 부르는 쪽이 다르게 기록해야 한다.
 */
public interface LegalDocuments {

    /** @param key consent_document_versions.content_key */
    Result read(String key);

    sealed interface Result {

        /** 저장된 바이트 그대로 */
        record Found(byte[] content) implements Result {
        }

        /** 저장소가 없다고 답했다. 버킷 이름이 틀려도 저장소는 같은 404로 답한다. */
        record Missing() implements Result {
        }

        /** 파일이 크기 상한을 넘는다. 끝까지 읽지 않았다. */
        record TooLarge() implements Result {
        }

        /** @param reason 로그에 그대로 남겨도 되는 실패 종류. 예외 메시지나 응답 본문을 넣지 않는다 */
        record Unavailable(String reason) implements Result {
        }
    }
}
