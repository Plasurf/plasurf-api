package com.plasurf.api.auth.entity;

import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

/**
 * 이메일 링크(회원 비밀번호 재설정)의 토큰. 인증 행 ID 16바이트와 무작위 비밀 32바이트를 이어 패딩 없는 base64url 64자로 쓴다.
 * DB에는 비밀의 검증값(email_verifications.secret_digest)만 둔다. 근거: plasurf-docs design/data-model.md email_verifications
 *
 * 직접 정함(2026-12-17, E 작업 지시 "작업자가 정하고 표시해도 되는 것"): 총괄이 판단할 것.
 *   행 ID를 넣은 이유: secret_digest에는 인덱스가 없어(plasurf-infra migrations V8) 검증값만으로 찾으면 표를 다 읽는다.
 *     ID로 행을 찾고 검증값을 비교한다. ID가 드러나도 비밀 256비트를 모르면 쓸 수 없다.
 *   64자 고정이라 패딩 비트가 없어 같은 바이트를 다르게 쓴 문자열이 없다.
 * 주의: 원문을 로그와 예외 메시지에 넣지 않는다(docs/code-guide.md "9. 로그"). toString은 가린다.
 */
public record LinkToken(UUID verificationId, byte[] secret) {

    private static final int ID_BYTES = 16;
    private static final int SECRET_BYTES = 32;
    private static final int ENCODED_LENGTH = 64;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();

    public static LinkToken generate(UUID verificationId) {
        return new LinkToken(verificationId, newSecret());
    }

    /** 발급할 때 쓴다. 행 ID는 DB가 저장할 때 만들어서, 비밀을 먼저 만들어 검증값을 저장한 뒤 토큰을 조립한다. */
    public static byte[] newSecret() {
        byte[] secret = new byte[SECRET_BYTES];
        RANDOM.nextBytes(secret);
        return secret;
    }

    /** 형식이 틀리면 빈 값이다. 부르는 쪽은 없는 링크와 같게 404 LINK_INVALID로 답한다. */
    public static Optional<LinkToken> parse(String value) {
        if (value == null || value.length() != ENCODED_LENGTH) {
            return Optional.empty();
        }
        byte[] bytes;
        try {
            bytes = DECODER.decode(value);
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        // 64자여도 끝에 패딩(=)이 있으면 48바이트보다 짧게 풀린다. 그대로 읽으면 500이 났다(LinkTokenTest, 2026-12-17).
        if (bytes.length != ID_BYTES + SECRET_BYTES) {
            return Optional.empty();
        }
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        UUID id = new UUID(buffer.getLong(), buffer.getLong());
        byte[] secret = new byte[SECRET_BYTES];
        buffer.get(secret);
        return Optional.of(new LinkToken(id, secret));
    }

    /** 메일의 링크 주소에 넣을 값 */
    public String value() {
        ByteBuffer buffer = ByteBuffer.allocate(ID_BYTES + SECRET_BYTES);
        buffer.putLong(verificationId.getMostSignificantBits()).putLong(verificationId.getLeastSignificantBits()).put(secret);
        return ENCODER.encodeToString(buffer.array());
    }

    @Override
    public String toString() {
        return "LinkToken[verificationId=" + verificationId + ", secret=<hidden>]";
    }
}
