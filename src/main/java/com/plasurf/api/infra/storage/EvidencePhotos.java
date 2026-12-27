package com.plasurf.api.infra.storage;

import java.util.List;

/**
 * 회원의 표시용 사진을 관리자 전용 증빙 버킷으로 복사한다. 회원 API가 저장소에 쓰는 유일한 길이다.
 * 버킷과 사본의 키는 구현이 정한다. 부르는 쪽은 원본의 키만 넘긴다.
 * 근거: plasurf-docs design/data-lifecycle.md "신고 접수와 증빙 정리"
 */
public interface EvidencePhotos {

    /**
     * 접수 시도 하나의 사진을 모두 복사한다. 하나라도 실패하면 거기서 멈춘다.
     * 주의: 최대 10초 걸린다. DB 트랜잭션 안에서 부르지 않는다.
     *
     * @param mediaKeys media.storage_key. 표시 순서대로
     * @return 같은 순서의 사본
     */
    List<EvidencePhoto> copy(List<String> mediaKeys) throws CopyFailedException;

    /** 검사 예외인 이유: 부르는 쪽이 남은 사본의 정리를 빠뜨리지 않게 한다. */
    final class CopyFailedException extends Exception {

        private final String reason;
        private final boolean needsAttention;
        private final transient List<EvidencePhoto> leftovers;

        CopyFailedException(String reason, boolean needsAttention, List<EvidencePhoto> leftovers) {
            super(reason, null, false, false);
            this.reason = reason;
            this.needsAttention = needsAttention;
            this.leftovers = List.copyOf(leftovers);
        }

        /** 원인 종류. 주소, 객체 키, 응답 본문은 담지 않아 로그에 남길 수 있다. */
        public String reason() {
            return reason;
        }

        /** 기다려서 낫는 실패가 아니다(권한, 설정, 예상하지 못한 응답). */
        public boolean needsAttention() {
            return needsAttention;
        }

        /**
         * 이 시도가 만든 사본과, 실패한 사진의 사본(버전 없음). 그 뒤의 사진은 없다.
         * 실패한 사진은 사본이 만들어졌는지 모르거나 요청을 보내기 전에 멈춘 것이다. 나누지 않는 이유: 없는 파일의 삭제는 성공으로 처리된다
         * (plasurf-docs design/data-lifecycle.md "파일 작업과 재시도").
         */
        public List<EvidencePhoto> leftovers() {
            return leftovers;
        }
    }
}
