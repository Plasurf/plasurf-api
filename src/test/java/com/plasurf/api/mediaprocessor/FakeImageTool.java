package com.plasurf.api.mediaprocessor;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;

/**
 * libvips 자리에 두는 셸 스크립트. 변환을 붙잡거나 실패시킬 수 있다. 실제 변환은 ImageConverterTest가 확인한다.
 */
final class FakeImageTool {

    static final int WIDTH = 640;
    static final int HEIGHT = 480;

    private final Path root;
    private final Path script;
    private final Path result;

    FakeImageTool() {
        try {
            root = Files.createTempDirectory("fake-image-tool").toRealPath();
            result = Files.write(root.resolve("result.webp"), webp(WIDTH, HEIGHT));
            script = Files.writeString(root.resolve("tool.sh"), """
                    #!/bin/sh
                    case "$*" in *vipsheader*) echo pngload; exit 0 ;; esac
                    cd '%s'
                    touch started
                    while [ -e hold ]; do sleep 0.02; done
                    [ -e fail ] && exit 1
                    [ -e killed ] && kill -KILL $$
                    for a in "$@"; do case "$a" in *display.webp*) cp result.webp "${a%%%%\\[*}" ;; esac; done
                    """.formatted(root));
            Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 변환기마다 임시 폴더를 따로 준다. 변환기는 자기 폴더에 남은 것을 지운다. */
    ImageConverter converter() {
        try {
            return new ImageConverter(List.of(script.toString()), Files.createTempDirectory(root, "work-"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static byte[] result() {
        return webp(WIDTH, HEIGHT);
    }

    void reset() {
        for (String flag : List.of("started", "hold", "fail", "killed")) {
            delete(flag);
        }
    }

    void set(String flag) {
        try {
            Files.writeString(root.resolve(flag), "");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    void delete(String flag) {
        try {
            Files.deleteIfExists(root.resolve(flag));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    void awaitStarted() throws InterruptedException {
        long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!Files.exists(root.resolve("started"))) {
            if (System.nanoTime() > until) {
                throw new AssertionError("변환이 시작되지 않았다");
            }
            Thread.sleep(10);
        }
    }

    /** 크기 정보만 맞는 무손실 WebP */
    private static byte[] webp(int width, int height) {
        ByteBuffer file = ByteBuffer.allocate(26).order(ByteOrder.LITTLE_ENDIAN);
        file.put("RIFF".getBytes()).putInt(18).put("WEBP".getBytes()).put("VP8L".getBytes()).putInt(5);
        file.put((byte) 0x2f).putInt((width - 1) | (height - 1) << 14);
        return file.array();
    }
}
