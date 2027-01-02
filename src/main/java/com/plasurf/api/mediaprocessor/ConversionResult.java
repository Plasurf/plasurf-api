package com.plasurf.api.mediaprocessor;

/** 파일 하나를 변환한 결과. 근거: plasurf-docs design/data-lifecycle.md "업로드와 변환" */
public sealed interface ConversionResult {

    /** @param content 표시용 WebP. 바이트 수는 이 배열의 길이다 */
    record Converted(byte[] content, int width, int height) implements ConversionResult {
    }

    /** 파일 탓인 최종 실패. 다시 해도 같다. */
    record Rejected(Failure failure) implements ConversionResult {
    }

    /** 파일 탓인지 알 수 없거나 아닌 실패. 전체 처리 시한 안에서 다시 시도할 수 있다. */
    record Retryable(Cause cause) implements ConversionResult {
    }

    /** media.error_code에 저장하는 값. 근거: plasurf-docs design/data-model.md "media" */
    enum Failure {
        UNSUPPORTED_TYPE,
        TOO_LARGE,
        PROCESSING_FAILED
    }

    enum Cause {
        /** 시간 안에 끝나지 않았다 */
        TIMEOUT,
        INTERRUPTED,
        /** 다른 변환이 진행 중이다 */
        BUSY,
        /** 변환 도구를 실행하지 못했거나 임시 파일을 다루지 못했다 */
        UNAVAILABLE,
        /**
         * 변환 도구가 신호로 끝났다. 메모리 부족으로 강제 종료됐을 수도, 파일 때문에 죽었을 수도 있어 최종 실패로 정하지 않는다.
         * 파일 탓이어도 전체 처리 시한이 지나면 최종 실패가 된다.
         */
        KILLED
    }
}
