package com.plasurf.api.common.error;

import org.springframework.http.HttpStatus;

/**
 * 공통 오류 코드. 기능별 코드는 해당 기능을 만들 때 문서에 정의된 이름으로 추가한다.
 *
 * VALIDATION_FAILED와 HTTP 상태 이름을 쓰는 코드(FORBIDDEN, NOT_FOUND 등): plasurf-docs design/api/README.md "오류와 재시도"
 * SIGNUP_SESSION_UNAVAILABLE: plasurf-docs design/api/authentication.md "회원 가입"
 * EMAIL_CHALLENGE_*, EMAIL_CODE_INVALID: plasurf-docs design/api/README.md "이메일 코드 오류"
 * SIGNUP_EMAIL_IN_USE: plasurf-docs design/api/authentication.md "가입 인증 코드 확인"
 * 나머지: 코드 위의 주석
 */
public enum ErrorCode {

    VALIDATION_FAILED(HttpStatus.BAD_REQUEST, "입력값을 확인해 주세요."),
    // 근거: design/api/README.md "페이지 조회", design/api/openapi/common.yaml InvalidPage. 웹은 커서를 버리고 첫 페이지부터 다시 읽는다.
    // 메시지는 문서에 없어 정했다. 다른 메시지처럼 "~습니다"로 쓰고, 어느 대조에서 실패했는지는 말하지 않는다.
    INVALID_CURSOR(HttpStatus.BAD_REQUEST, "목록 위치 정보가 올바르지 않습니다. 처음부터 다시 불러와 주세요."),
    // 요청 출처 거절 등. 근거: plasurf-docs design/api/README.md "오류와 재시도"(403). 거절 이유는 로그에만 남긴다.
    FORBIDDEN(HttpStatus.FORBIDDEN, "요청을 처리할 수 없습니다."),
    // 가입 쿠키가 없거나, 세션이 없거나 만료, 소비됐을 때. 근거: design/api/authentication.md "회원 가입". 메시지는 문서에 없어 정했다. 다른 메시지처럼 "~습니다"로 쓰고, 쿠키가 없을 때도 맞도록 원인을 말하지 않는다.
    SIGNUP_SESSION_UNAVAILABLE(HttpStatus.UNAUTHORIZED, "가입 정보를 확인할 수 없습니다. 처음부터 다시 시작해 주세요."),
    // 메시지는 계약 값이 아닌 표시 문구라 서버가 정한다(design/api/README.md "오류와 재시도"). 다른 메시지처럼 "~습니다"로 쓴다.
    EMAIL_CHALLENGE_RATE_LIMITED(HttpStatus.TOO_MANY_REQUESTS, "인증 코드 요청이 너무 많습니다. 잠시 후 다시 요청해 주세요."),
    // 기존 활성 코드는 원래 만료 시각까지 유효하다(문서). 메시지는 문서에 없어 정했다.
    EMAIL_CHALLENGE_DELIVERY_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "인증 코드를 보내지 못했습니다. 잠시 후 다시 요청해 주세요."),
    // 같은 코드의 입력 화면을 유지한다(문서). 메시지는 문서에 없어 정했다.
    EMAIL_CODE_INVALID(HttpStatus.BAD_REQUEST, "인증 코드가 일치하지 않습니다."),
    // 새 코드를 요청하도록 안내한다(문서). 메시지는 문서에 없어 정했다.
    EMAIL_CHALLENGE_UNAVAILABLE(HttpStatus.CONFLICT, "인증 코드를 사용할 수 없습니다. 새 코드를 요청해 주세요."),
    // 근거: design/api/authentication.md "가입 인증 코드 확인". 화면 문구는 문서에 있고("이미 가입된 이메일이에요."), 응답 메시지는 다른 메시지처럼 "~습니다"로 쓴다.
    SIGNUP_EMAIL_IN_USE(HttpStatus.CONFLICT, "이미 가입된 이메일입니다."),
    // 근거: design/api/README.md "비밀번호와 사용자명 오류", design/api/authentication.md "가입 완료", "가입 완료 조건".
    // 메시지는 문서에 없어 정했다. 다른 메시지처럼 "~습니다"로 쓰고, 필드별 이유는 fieldErrors로 보낸다.
    USERNAME_INVALID(HttpStatus.BAD_REQUEST, "사용할 수 없는 사용자명입니다."),
    USERNAME_UNAVAILABLE(HttpStatus.CONFLICT, "이미 사용 중인 사용자명입니다."),
    // 근거: design/api/profiles.md "새 프로필 생성", openapi member/profiles.yaml createProfile. 메시지는 문서에 없어 정했다.
    PROFILE_LIMIT_REACHED(HttpStatus.CONFLICT, "프로필은 최대 5개까지 만들 수 있습니다."),
    // 근거: design/api/profiles.md "프로필 삭제". 메시지는 문서에 없어 정했다. 웹은 이 코드에서 계정 탈퇴 경로를 안내한다(문서).
    LAST_PROFILE(HttpStatus.CONFLICT, "마지막 프로필은 삭제할 수 없습니다."),
    // 근거: design/api/README.md "비밀번호와 사용자명 오류". 메시지는 문서에 없어 정했다.
    PASSWORD_INVALID(HttpStatus.BAD_REQUEST, "비밀번호 조건을 확인해 주세요."),
    // 근거: design/api/authentication.md "회원 비밀번호 설정 링크 사전 확인", "새 비밀번호 설정", openapi common.yaml LinkInvalid.
    // 메시지는 문서에 없어 정했다. 웹은 이 코드에서 새 링크 요청을 안내한다(문서). 없는 링크와 만료, 소비를 구분하지 않는다.
    LINK_INVALID(HttpStatus.NOT_FOUND, "링크를 사용할 수 없습니다. 새 링크를 요청해 주세요."),
    // 근거: design/api/authentication.md "가입 완료 조건", openapi member/signup.yaml completeSignup. 메시지는 문서에 없어 정했다.
    SIGNUP_EMAIL_VERIFICATION_REQUIRED(HttpStatus.CONFLICT, "이메일 확인이 필요합니다."),
    SIGNUP_CONSENTS_CHANGED(HttpStatus.CONFLICT, "필수 동의 문서가 바뀌었습니다. 다시 확인해 주세요."),
    // 근거: design/api/authentication.md "가입 완료" (해당 공급자로 로그인하도록 안내한다). 메시지는 문서에 없어 정했다.
    SIGNUP_SOCIAL_IDENTITY_IN_USE(HttpStatus.CONFLICT, "이미 연결된 소셜 계정입니다. 해당 소셜 로그인을 이용해 주세요."),
    // 근거: design/api/authentication.md "동의 문서 원문 조회"(일시 장애, 행은 있는데 원문이 없거나 content_hash와 다를 때). 메시지는 문서에 없어 정했다.
    CONSENT_DOCUMENT_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "문서를 불러올 수 없습니다. 잠시 후 다시 시도해 주세요."),
    // 근거: design/api/authentication.md "현재 위치 이용 동의". 메시지는 문서에 없어 정했다.
    LOCATION_CONSENT_CHANGED(HttpStatus.CONFLICT, "위치정보 이용약관이 바뀌었습니다. 다시 확인해 주세요."),
    // 근거: design/api/authentication.md "소셜 로그인 시작"(일시 장애). 메시지는 문서에 없어 정했다.
    OAUTH_START_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "지금은 소셜 로그인을 시작할 수 없습니다. 잠시 후 다시 시도해 주세요."),
    // 회원 인증 오류. 근거: design/api/README.md "세션 오류와 재시도"(AUTHENTICATION_REQUIRED와 SESSION_UNAVAILABLE 조건은 plasurf-docs PR #4),
    // design/authentication.md "회원 세션과 갱신" 요청별 확인 표. 메시지는 문서에 없어 정했다. 웹은 code로 처리하므로 원인을 자세히 말하지 않는다.
    AUTHENTICATION_REQUIRED(HttpStatus.UNAUTHORIZED, "로그인이 필요합니다."),
    ACCESS_TOKEN_EXPIRED(HttpStatus.UNAUTHORIZED, "로그인 정보가 만료됐습니다."),
    SESSION_UNAVAILABLE(HttpStatus.UNAUTHORIZED, "로그인 정보를 확인할 수 없습니다. 다시 로그인해 주세요."),
    PROFILE_UNAVAILABLE(HttpStatus.CONFLICT, "사용할 수 없는 프로필입니다."),
    // 근거: design/api/authentication.md "이메일과 비밀번호로 로그인", design/authentication.md "로그인 실패 제한"(plasurf-docs PR #5).
    // 메시지는 문서에 없어 정했다. INVALID_CREDENTIALS는 없는 이메일, 비밀번호 없는 계정, ACTIVE가 아닌 계정에도 같다(계정 존재를 드러내지 않는다).
    // LOGIN_RATE_LIMITED는 이메일 차단인지 출처 차단인지 말하지 않는다.
    INVALID_CREDENTIALS(HttpStatus.UNAUTHORIZED, "이메일 또는 비밀번호가 올바르지 않습니다."),
    LOGIN_RATE_LIMITED(HttpStatus.TOO_MANY_REQUESTS, "로그인 시도가 너무 많습니다. 잠시 후 다시 시도해 주세요."),
    // 근거: design/api/authentication.md "이메일과 비밀번호로 로그인"(탈퇴 예약 중), "탈퇴 복구 상태 조회", "계정 탈퇴 철회".
    // 메시지는 문서에 없어 정했다. WITHDRAWAL_PENDING에서 웹은 탈퇴 취소 화면을 연다. WITHDRAWAL_RECOVERY_UNAVAILABLE은 원인을 구분하지 않는다.
    WITHDRAWAL_PENDING(HttpStatus.CONFLICT, "탈퇴 예약 중인 계정입니다."),
    WITHDRAWAL_RECOVERY_UNAVAILABLE(HttpStatus.UNAUTHORIZED, "탈퇴 취소 정보를 확인할 수 없습니다. 다시 로그인해 주세요."),
    // 근거: design/api/social.md "팔로우 요청 승인·거절·취소", "관계 상태와 요청 처리"(먼저 끝난 결정을 기록하고 다른 결정이 도착하면 409).
    // 메시지는 계약 값이 아닌 표시 문구라 서버가 정한다(design/api/README.md "오류와 재시도"). 다른 메시지처럼 "~습니다"로 쓴다.
    FOLLOW_REQUEST_RESOLVED(HttpStatus.CONFLICT, "이미 처리된 팔로우 요청입니다."),
    // 내 장소 기록 변경. 근거: design/api/places-and-records.md "내 장소 기록 변경", "리뷰 쓰기·수정·삭제", openapi member/records.yaml
    // patchMyPlaceRecord. REVIEW_CHANGED 문구는 records.yaml 409 예시와 같다. 나머지 둘은 문서에 문구가 없어 정했다.
    REVIEW_EMPTY(HttpStatus.BAD_REQUEST, "별점, 본문, 사진 중 하나 이상을 입력해 주세요."),
    REVIEW_CHANGED(HttpStatus.CONFLICT, "리뷰가 변경되었습니다. 최신 내용을 확인해 주세요."),
    MEDIA_NOT_READY(HttpStatus.CONFLICT, "아직 사용할 수 없는 이미지가 있습니다. 잠시 후 다시 시도해 주세요."),
    // 이미지 업로드 발급. 근거: design/api/README.md "이미지 업로드 공통 규약". 메시지는 문서에 없어 정했다.
    IMAGE_INVALID(HttpStatus.BAD_REQUEST, "올릴 수 없는 이미지입니다. 형식과 크기를 확인해 주세요."),
    // 근거: design/api/places-and-records.md "이미지 업로드 주소 발급"의 발급 한도. 메시지는 문서에 없어 정했다.
    MEDIA_UPLOAD_RATE_LIMITED(HttpStatus.TOO_MANY_REQUESTS, "사진을 너무 많이 올렸습니다. 잠시 후 다시 시도해 주세요."),
    // 게시글 쓰기. 근거: design/api/feed-and-posts.md "장소 게시글 작성", "게시글 수정", design/api/README.md "오류와 재시도",
    // openapi member/posts-and-feeds.yaml createPlacePost, updatePost. 메시지는 문서에 없어 정했다.
    // IDEMPOTENCY_IN_PROGRESS는 두지 않는다: 같은 키의 동시 요청은 먼저 온 요청의 커밋을 기다렸다가 그 결과로 응답한다(같은 절).
    POST_EMPTY(HttpStatus.BAD_REQUEST, "본문이나 사진 중 하나 이상을 입력해 주세요."),
    IDEMPOTENCY_KEY_CONFLICT(HttpStatus.CONFLICT, "이미 다른 내용으로 처리된 작성 요청입니다. 새로 작성해 주세요."),
    IDEMPOTENCY_RESULT_GONE(HttpStatus.CONFLICT, "이 요청으로 작성한 게시글이 삭제되었습니다."),
    // 신고 접수. 근거: design/api/social.md "신고 접수", "알림 형식과 신고 처리"(최신 내용 재확인 안내), openapi member/reports.yaml submitReport.
    // 메시지는 문서에 없어 정했다.
    REPORT_CONTENT_CHANGED(HttpStatus.CONFLICT, "신고하려는 내용이 변경되었습니다. 최신 내용을 확인한 뒤 다시 신고해 주세요."),
    NOT_FOUND(HttpStatus.NOT_FOUND, "요청한 대상을 찾을 수 없습니다."),
    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "지원하지 않는 요청 방식입니다."),
    // 근거: design/api/README.md "오류와 재시도"(406). 메시지는 문서에 없어 정했다.
    NOT_ACCEPTABLE(HttpStatus.NOT_ACCEPTABLE, "지원하지 않는 응답 형식입니다."),
    UNSUPPORTED_MEDIA_TYPE(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "지원하지 않는 요청 형식입니다."),
    // 근거: design/api/README.md "오류와 재시도"(503). 메시지는 문서에 없어 정했다.
    SERVICE_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "지금은 요청을 처리할 수 없습니다. 잠시 후 다시 시도해 주세요."),
    // 문서: 메시지에 내부 원인을 노출하지 않는다.
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "일시적인 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.");

    private final HttpStatus status;
    private final String message;

    ErrorCode(HttpStatus status, String message) {
        this.status = status;
        this.message = message;
    }

    public HttpStatus status() {
        return status;
    }

    public String message() {
        return message;
    }
}
