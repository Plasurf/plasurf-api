package com.plasurf.api.mediaprocessor;

import java.util.Optional;

/**
 * 받는 형식 세 가지. 근거: plasurf-docs policies/product-policy.md "이미지 업로드와 변환"
 * 파일 이름이나 신고한 형식은 보지 않고 파일 앞부분의 서명으로만 정한다.
 */
enum ImageFormat {

    JPEG("jpg", "jpegload"),
    PNG("png", "pngload"),
    WEBP("webp", "webpload");

    private static final byte[] PNG_SIGNATURE = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'};

    private final String extension;
    private final String loader;

    ImageFormat(String extension, String loader) {
        this.extension = extension;
        this.loader = loader;
    }

    String extension() {
        return extension;
    }

    /** 이 형식을 여는 libvips 로더 이름 */
    String loader() {
        return loader;
    }

    static Optional<ImageFormat> detect(byte[] file) {
        if (matches(file, 0, new byte[] {(byte) 0xff, (byte) 0xd8, (byte) 0xff})) {
            return Optional.of(JPEG);
        }
        if (matches(file, 0, PNG_SIGNATURE)) {
            return Optional.of(PNG);
        }
        if (matches(file, 0, "RIFF".getBytes()) && matches(file, 8, "WEBP".getBytes())) {
            return Optional.of(WEBP);
        }
        return Optional.empty();
    }

    private static boolean matches(byte[] file, int offset, byte[] expected) {
        if (file.length < offset + expected.length) {
            return false;
        }
        for (int i = 0; i < expected.length; i++) {
            if (file[offset + i] != expected[i]) {
                return false;
            }
        }
        return true;
    }
}
