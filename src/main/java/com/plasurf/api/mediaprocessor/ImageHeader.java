package com.plasurf.api.mediaprocessor;

import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * 픽셀을 풀지 않고 파일 구조에서 읽은 크기와 움직임 여부.
 *
 * libvips에 맡기지 않는 이유: 픽셀 수 상한은 변환 프로세스를 띄우기 전에 걸러야 한다. 움직이는 파일도 libvips는 첫 장만 풀어 성공해 버린다.
 * 주의: 크기를 libvips가 실제로 풀 값과 다르게 읽으면 상한이 뚫린다. 그래서 값이 여러 곳에 있으면 가장 큰 것을 고르고,
 * JPEG 마커는 libjpeg처럼 사이에 낀 바이트를 건너뛰며 찾는다.
 *
 * @param width 0이면 읽지 못했다
 */
record ImageHeader(boolean animated, long width, long height) {

    private static final ImageHeader UNREADABLE = new ImageHeader(false, 0, 0);

    boolean readable() {
        return width > 0 && height > 0;
    }

    /** 가로와 세로는 각각 2^31보다 작게만 읽으므로 곱이 long을 넘지 않는다. */
    long pixels() {
        return width * height;
    }

    static ImageHeader read(ImageFormat format, byte[] file) {
        return switch (format) {
            case JPEG -> jpeg(file);
            case PNG -> png(file);
            case WEBP -> webp(file);
        };
    }

    /** 첫 SOF 마커의 크기를 읽는다. 그 전에 SOS나 EOI가 나오면 읽지 못한 것이다. */
    private static ImageHeader jpeg(byte[] file) {
        int at = 2;
        while (at + 1 < file.length) {
            if (unsigned(file, at) != 0xff) {
                at++;
                continue;
            }
            int marker = unsigned(file, at + 1);
            if (marker == 0xff) {
                at++;
                continue;
            }
            at += 2;
            // 길이가 없는 마커(0xFF00은 마커가 아니라 건너뛴다)
            if (marker == 0x00 || marker == 0x01 || (marker >= 0xd0 && marker <= 0xd8)) {
                continue;
            }
            if (marker == 0xd9 || marker == 0xda || at + 2 > file.length) {
                return UNREADABLE;
            }
            int length = (int) bigEndian(file, at, 2);
            boolean startOfFrame = marker >= 0xc0 && marker <= 0xcf && marker != 0xc4 && marker != 0xc8 && marker != 0xcc;
            if (startOfFrame) {
                return at + 7 > file.length ? UNREADABLE
                        : new ImageHeader(false, bigEndian(file, at + 5, 2), bigEndian(file, at + 3, 2));
            }
            if (length < 2) {
                return UNREADABLE;
            }
            at += length;
        }
        return UNREADABLE;
    }

    /** 크기는 맨 앞의 IHDR에서, 움직임은 IDAT보다 앞의 acTL(APNG)에서 읽는다. */
    private static ImageHeader png(byte[] file) {
        if (file.length < 24 || !"IHDR".equals(type(file, 12))) {
            return UNREADABLE;
        }
        long width = bigEndian(file, 16, 4);
        long height = bigEndian(file, 20, 4);
        if (width > Integer.MAX_VALUE || height > Integer.MAX_VALUE) {
            return UNREADABLE;
        }
        // 청크는 길이 4, 이름 4, 내용, CRC 4바이트다.
        for (long at = 8; at + 8 <= file.length; at += 12 + bigEndian(file, (int) at, 4)) {
            String type = type(file, (int) at + 4);
            if (type.equals("acTL")) {
                return new ImageHeader(true, width, height);
            }
            if (type.equals("IDAT")) {
                break;
            }
        }
        return new ImageHeader(false, width, height);
    }

    /** VP8X의 캔버스와 VP8, VP8L의 크기 가운데 가장 큰 것을 쓴다. VP8X의 animation 플래그나 ANIM, ANMF가 있으면 움직이는 것이다. */
    private static ImageHeader webp(byte[] file) {
        boolean animated = false;
        ImageHeader largest = UNREADABLE;
        long at = 12;
        while (at + 8 <= file.length) {
            int data = (int) at + 8;
            String type = type(file, (int) at);
            long size = littleEndian(file, (int) at + 4, 4);
            ImageHeader found = UNREADABLE;
            switch (type) {
                case "VP8X" -> {
                    if (data + 10 <= file.length) {
                        animated |= (file[data] & 0x02) != 0;
                        found = new ImageHeader(false,
                                littleEndian(file, data + 4, 3) + 1, littleEndian(file, data + 7, 3) + 1);
                    }
                }
                // 프레임 태그 3바이트, 시작 코드 9D 01 2A, 가로와 세로 14비트
                case "VP8 " -> {
                    if (data + 10 <= file.length && littleEndian(file, data + 3, 3) == 0x2a019d) {
                        found = new ImageHeader(false,
                                littleEndian(file, data + 6, 2) & 0x3fff, littleEndian(file, data + 8, 2) & 0x3fff);
                    }
                }
                // 서명 0x2F, 그 뒤 14비트씩 (가로 - 1), (세로 - 1)
                case "VP8L" -> {
                    if (data + 5 <= file.length && file[data] == 0x2f) {
                        long bits = littleEndian(file, data + 1, 4);
                        found = new ImageHeader(false, (bits & 0x3fff) + 1, ((bits >> 14) & 0x3fff) + 1);
                    }
                }
                case "ANIM", "ANMF" -> animated = true;
                default -> {
                }
            }
            if (found.readable() && found.pixels() > largest.pixels()) {
                largest = found;
            }
            // 청크 내용은 짝수 바이트로 맞춰 있다.
            at += 8 + size + (size & 1);
        }
        return new ImageHeader(animated, largest.width, largest.height);
    }

    /** 변환 결과의 크기. 결과 파일이 WebP가 아니거나 읽을 수 없으면 비어 있다. */
    static Optional<ImageHeader> ofWebp(byte[] file) {
        if (ImageFormat.detect(file).filter(ImageFormat.WEBP::equals).isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(webp(file)).filter(ImageHeader::readable);
    }

    private static int unsigned(byte[] file, int at) {
        return file[at] & 0xff;
    }

    private static long bigEndian(byte[] file, int at, int length) {
        long value = 0;
        for (int i = 0; i < length; i++) {
            value = value << 8 | unsigned(file, at + i);
        }
        return value;
    }

    private static long littleEndian(byte[] file, int at, int length) {
        long value = 0;
        for (int i = length - 1; i >= 0; i--) {
            value = value << 8 | unsigned(file, at + i);
        }
        return value;
    }

    private static String type(byte[] file, int at) {
        return new String(file, at, 4, StandardCharsets.US_ASCII);
    }
}
