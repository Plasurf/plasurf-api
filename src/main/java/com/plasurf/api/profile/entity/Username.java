package com.plasurf.api.profile.entity;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 정규화한 사용자명과 형식, 예약어 규칙. 가입, 프로필 생성과 수정, 사전 확인이 같은 규칙을 쓴다
 * (plasurf-docs design/api/README.md "비밀번호와 사용자명 오류").
 * 근거: plasurf-docs policies/product-policy.md "프로필 정보", "사용자명 등록·변경과 재사용", design/data-model.md profiles
 *
 * 형식 위반이어도 만들 수 있다. 사전 확인은 위반을 오류가 아니라 available: false로 돌려주기 때문이다.
 * 사용 중인지, 재사용 제한 중인지는 DB를 봐야 해서 여기서 판단하지 않는다.
 */
public record Username(String value) {

    /** 근거: policies/product-policy.md "프로필 정보" (고유한 1~30자) */
    public static final int MAX_LENGTH = 30;

    /** 근거: policies/product-policy.md "사용자명 등록·변경과 재사용" (정확히 일치하는 이름만 제한) */
    private static final Set<String> RESERVED = Set.of("plasurf", "admin", "support", "help", "system", "security");

    /** 허용 문자는 모두 ASCII라 이 식을 통과하면 길이가 곧 코드 포인트 수다. */
    private static final Pattern ALLOWED = Pattern.compile("[a-z0-9_.]{1," + MAX_LENGTH + "}");
    private static final Pattern PREFIX = Pattern.compile("[a-z0-9_.]*");
    private static final Pattern LETTER_OR_DIGIT = Pattern.compile("[a-z0-9]");

    /**
     * 영문 대문자 A~Z만 소문자로 바꾼다. 앞뒤 공백 제거와 NFC는 하지 않는다(공백은 형식 위반이다).
     * String.toLowerCase(Locale.ROOT)를 쓰지 않는 이유: 켈빈 기호(U+212A)를 k로 바꿔 영문이 아닌 입력이 형식을 통과한다.
     */
    public static Username normalize(String raw) {
        StringBuilder lowered = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            lowered.append(c >= 'A' && c <= 'Z' ? (char) (c + ('a' - 'A')) : c);
        }
        return new Username(lowered.toString());
    }

    /** 1~30자, 허용 문자만, 영문이나 숫자 하나 이상, 마침표는 처음, 끝, 연속 금지. 밑줄은 어디든 된다. */
    public boolean isWellFormed() {
        return ALLOWED.matcher(value).matches()
                && LETTER_OR_DIGIT.matcher(value).find()
                && !value.startsWith(".")
                && !value.endsWith(".")
                && !value.contains("..");
    }

    /**
     * 허용 문자로만 되어 있어 저장된 사용자명의 앞부분이 될 수 있으면 참. 검색은 거짓이면 DB를 보지 않고 빈 결과다.
     * 널 문자(U+0000)를 여기서 거르는 이유: PostgreSQL text 파라미터가 받지 못해 500이 된다.
     */
    public boolean canStartUsername() {
        return PREFIX.matcher(value).matches();
    }

    public boolean isReserved() {
        return RESERVED.contains(value);
    }

    /**
     * 저장할 사용자명의 형식과 예약어를 확인한다. 위반이면 400 USERNAME_INVALID와 필드 코드 INVALID_FORMAT, RESERVED.
     * 근거: plasurf-docs design/api/README.md "비밀번호와 사용자명 오류"
     */
    public void requireAllowed() {
        if (!isWellFormed()) {
            throw new ApiException(ErrorCode.USERNAME_INVALID, "username", "INVALID_FORMAT");
        }
        if (isReserved()) {
            throw new ApiException(ErrorCode.USERNAME_INVALID, "username", "RESERVED");
        }
    }

    /** 형식과 예약어만 본 결과. 저장할 때는 둘을 구분해 INVALID_FORMAT, RESERVED로 응답한다. */
    public boolean isAllowed() {
        return isWellFormed() && !isReserved();
    }
}
