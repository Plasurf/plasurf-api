package com.plasurf.api.mediaprocessor;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.mediaprocessor.ConversionResult.Cause;
import com.plasurf.api.mediaprocessor.ConversionResult.Failure;
import com.plasurf.api.mediaprocessor.ConversionResult.Rejected;
import com.plasurf.api.mediaprocessor.ConversionResult.Retryable;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * 도구 대신 가짜 실행 파일을 둬서 프로세스를 다루는 부분과, 도구를 실행하지 않고 끝나는 검사를 확인한다.
 * 실제 libvips는 ImageConverterTest가 쓴다. docker exec는 끊어도 안의 프로세스가 남아 여기서 확인한다.
 * 근거: plasurf-docs policies/product-policy.md "이미지 업로드와 변환"(상한과 형식), design/data-lifecycle.md "업로드와 변환"(시간과 재시도)
 */
@DisplayName("이미지 변환 도구 실행")
class ImageConverterProcessTest {

    private static final Duration LIMIT = Duration.ofSeconds(30);

    @TempDir
    Path root;

    private Path work;
    private Path pids;
    private Path called;

    @BeforeEach
    void prepare() throws IOException {
        work = Files.createDirectory(root.resolve("work"));
        pids = root.resolve("pids");
        called = root.resolve("called");
    }

    @Test
    @DisplayName("20MiB를 1바이트 넘으면 형식을 보기 전에 TOO_LARGE다")
    void tooManyBytes() throws IOException {
        byte[] source = new byte[20 * 1024 * 1024 + 1];

        assertRejectedWithoutTool(source, Failure.TOO_LARGE);
    }

    @Test
    @DisplayName("빈 파일은 처리 실패다")
    void empty() throws IOException {
        assertRejectedWithoutTool(new byte[0], Failure.PROCESSING_FAILED);
    }

    @ParameterizedTest
    @CsvSource({"GIF89a-not-supported", "BM-bitmap", "<svg xmlns='http://www.w3.org/2000/svg'/>", "RIFF0000WAVEfmt "})
    @DisplayName("JPEG, PNG, WebP의 서명이 아니면 받지 않는다")
    void unsupported(String content) throws IOException {
        assertRejectedWithoutTool(content.getBytes(), Failure.UNSUPPORTED_TYPE);
    }

    @ParameterizedTest
    @CsvSource({"10000,5001", "50000001,1", "2147483647,2147483647", "65536,65536"})
    @DisplayName("머리 정보의 픽셀 수가 50,000,000을 넘으면 풀지 않고 TOO_LARGE다")
    void tooManyPixels(int width, int height) throws IOException {
        assertRejectedWithoutTool(TestImages.pngHeaderOnly(width, height), Failure.TOO_LARGE);
    }

    @Test
    @DisplayName("JPEG 마커 사이에 낀 바이트가 있어도 크기를 읽어 거른다")
    void jpegWithExtraneousBytes() throws IOException {
        // APP0 뒤에 마커가 아닌 바이트, 그 뒤에 가로세로 60000인 SOF0
        byte[] source = {(byte) 0xff, (byte) 0xd8, (byte) 0xff, (byte) 0xe0, 0, 4, 0, 0, 1, 2, (byte) 0xff, 0,
            (byte) 0xff, (byte) 0xc0, 0, 11, 8, (byte) 0xea, 0x60, (byte) 0xea, 0x60, 1, 1, 0x11, 0};

        assertRejectedWithoutTool(source, Failure.TOO_LARGE);
    }

    @ParameterizedTest
    @CsvSource({"VP8X,0000000010270087130000", "'VP8 ',3001009d012aff3fff3f", "VP8L,2fffffff0f"})
    @DisplayName("WebP의 VP8X, VP8, VP8L 크기가 상한을 넘으면 TOO_LARGE다")
    void webpTooManyPixels(String type, String hex) throws IOException {
        byte[] data = java.util.HexFormat.of().parseHex(hex);
        byte[] source = java.nio.ByteBuffer.allocate(20 + data.length).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .put("RIFF".getBytes()).putInt(12 + data.length).put("WEBP".getBytes())
                .put(type.getBytes()).putInt(data.length).put(data).array();

        assertRejectedWithoutTool(source, Failure.TOO_LARGE);
    }

    @Test
    @DisplayName("머리 정보에 닿기 전에 잘린 파일은 처리 실패다")
    void truncatedHeader() throws IOException {
        for (byte[] whole : List.of(TestImages.png(8, 8), TestImages.jpeg(8, 8))) {
            assertRejectedWithoutTool(java.util.Arrays.copyOf(whole, 12), Failure.PROCESSING_FAILED);
        }
    }

    @Test
    @DisplayName("믿을 수 없는 로더를 끄고, 품질 82와 메타데이터 제거를 지정해 실행한다")
    void arguments() throws IOException {
        Path script = script("""
                echo "$@" >> '%s'
                case "$*" in *vipsheader*) echo pngload ;; *) exit 1 ;; esac
                """.formatted(called));

        converter(script).convert(TestImages.png(8, 8), LIMIT);

        assertThat(Files.readAllLines(called)).hasSize(2)
                .allSatisfy(line -> assertThat(line).startsWith("env VIPS_BLOCK_UNTRUSTED=1 "))
                .last().asString().contains("[Q=82,keep=none]", "--fail-on truncated");
    }

    @Test
    @DisplayName("서명과 다른 로더가 열면 변환하지 않는다")
    void otherLoader() throws IOException {
        Path script = script("echo \"$@\" >> '%s'\necho magickload\n".formatted(called));

        ConversionResult result = converter(script).convert(TestImages.png(8, 8), LIMIT);

        assertThat(result).isEqualTo(new Rejected(Failure.PROCESSING_FAILED));
        assertThat(Files.readAllLines(called)).hasSize(1);
    }

    @ParameterizedTest
    @CsvSource({"exit 1,", "kill -KILL $$,KILLED", "kill -SEGV $$,KILLED", "exit 127,UNAVAILABLE", "exit 126,UNAVAILABLE"})
    @DisplayName("종료 코드 1은 파일의 실패이고, 신호로 죽거나 실행하지 못한 것은 다시 시도할 수 있다")
    void exitCodes(String body, Cause cause) throws IOException {
        ConversionResult result = converter(script(body)).convert(TestImages.png(8, 8), LIMIT);

        assertThat(result).isEqualTo(cause == null ? new Rejected(Failure.PROCESSING_FAILED) : new Retryable(cause));
        assertThat(work).isEmptyDirectory();
    }

    @Test
    @DisplayName("실행 파일이 없으면 파일의 실패가 아니다")
    void missingExecutable() {
        ConversionResult result = new ImageConverter(List.of(root.resolve("missing").toString()), work)
                .convert(TestImages.png(8, 8), LIMIT);

        assertThat(result).isEqualTo(new Retryable(Cause.UNAVAILABLE));
        assertThat(work).isEmptyDirectory();
    }

    @Test
    @DisplayName("성공으로 끝났는데 결과가 없으면 다시 시도할 수 있다")
    void noOutput() throws IOException {
        Path script = script("case \"$*\" in *vipsheader*) echo pngload ;; esac\n");

        ConversionResult result = converter(script).convert(TestImages.png(8, 8), LIMIT);

        assertThat(result).isEqualTo(new Retryable(Cause.UNAVAILABLE));
        assertThat(work).isEmptyDirectory();
    }

    @Test
    @DisplayName("임시 폴더를 지우지 못해도 변환 결과를 돌려준다")
    void undeletableDirectory() throws IOException {
        Path script = script("for a in \"$@\"; do case \"$a\" in TMPDIR=*) d=\"${a#TMPDIR=}\" ;; esac; done\n"
                + "mkdir \"$d/locked\"\nchmod 000 \"$d/locked\"\nexit 1\n");

        ConversionResult result = converter(script).convert(TestImages.png(8, 8), LIMIT);

        assertThat(result).isEqualTo(new Rejected(Failure.PROCESSING_FAILED));
        // 남은 폴더의 권한을 돌려놔야 테스트가 끝날 때 지워진다.
        try (Stream<Path> left = Files.list(work)) {
            Path locked = left.findFirst().orElseThrow().resolve("locked");
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test
    @DisplayName("출력이 많아도 멈추지 않는다")
    void floodedOutput() throws IOException {
        Path script = script("head -c 5000000 /dev/zero\nhead -c 5000000 /dev/zero >&2\n");

        ConversionResult result = converter(script).convert(TestImages.png(8, 8), LIMIT);

        assertThat(result).isEqualTo(new Rejected(Failure.PROCESSING_FAILED));
    }

    @Test
    @DisplayName("시간이 지나면 자식까지 끝내고 임시 파일을 지운다")
    void timeout() throws Exception {
        Path script = hanging();

        ConversionResult result = converter(script).convert(TestImages.png(8, 8), Duration.ofSeconds(2));

        assertThat(result).isEqualTo(new Retryable(Cause.TIMEOUT));
        assertStopped();
        assertThat(work).isEmptyDirectory();
    }

    @Test
    @DisplayName("남은 시간이 없으면 도구를 실행하지 않는다")
    void noTimeLeft() throws IOException {
        Path script = script("echo called >> '%s'\n".formatted(called));

        ConversionResult result = converter(script).convert(TestImages.png(8, 8), Duration.ZERO);

        assertThat(result).isEqualTo(new Retryable(Cause.TIMEOUT));
        assertThat(called).doesNotExist();
    }

    @Test
    @DisplayName("인터럽트되면 자식까지 끝내고 인터럽트 표시를 남긴다. 그동안 다른 변환은 받지 않는다")
    void interrupted() throws Exception {
        ImageConverter converter = converter(hanging());
        AtomicReference<ConversionResult> result = new AtomicReference<>();
        AtomicBoolean flag = new AtomicBoolean();
        Thread thread = Thread.ofPlatform().start(() -> {
            result.set(converter.convert(TestImages.png(8, 8), LIMIT));
            flag.set(Thread.currentThread().isInterrupted());
        });
        awaitPids();

        ConversionResult second = converter.convert(TestImages.png(8, 8), LIMIT);
        thread.interrupt();
        thread.join(Duration.ofSeconds(20));

        assertThat(second).isEqualTo(new Retryable(Cause.BUSY));
        assertThat(result.get()).isEqualTo(new Retryable(Cause.INTERRUPTED));
        assertThat(flag).isTrue();
        assertStopped();
        assertThat(work).isEmptyDirectory();
    }

    @Test
    @DisplayName("강제 종료한 프로세스가 끝난 것을 확인하지 못했으면 끝날 때까지 다음 변환을 받지 않는다")
    void waitsForUnconfirmedExit() throws IOException {
        ImageConverter converter = converter(script("exit 1\n"));
        CompletableFuture<Void> exit = new CompletableFuture<>();
        converter.holdUntil(exit);

        ConversionResult during = converter.convert(TestImages.png(8, 8), LIMIT);
        exit.complete(null);
        ConversionResult after = converter.convert(TestImages.png(8, 8), LIMIT);

        assertThat(during).isEqualTo(new Retryable(Cause.BUSY));
        assertThat(after).isEqualTo(new Rejected(Failure.PROCESSING_FAILED));
    }

    @Test
    @DisplayName("지우지 못하고 남은 임시 파일은 다음 변환을 시작할 때 지운다")
    void removesLeftovers() throws IOException {
        Path leftover = Files.createDirectories(work.resolve("image-old/inner"));
        Files.writeString(leftover.resolve("source.png"), "old");
        Path script = script("[ -e '%s' ] && echo called >> '%s'\nexit 1\n".formatted(leftover, called));

        converter(script).convert(TestImages.png(8, 8), LIMIT);

        assertThat(called).doesNotExist();
        assertThat(work).isEmptyDirectory();
    }

    private void assertRejectedWithoutTool(byte[] source, Failure failure) throws IOException {
        Path script = script("echo called >> '%s'\n".formatted(called));

        assertThat(converter(script).convert(source, LIMIT)).isEqualTo(new Rejected(failure));
        assertThat(called).doesNotExist();
    }

    private ImageConverter converter(Path script) {
        return new ImageConverter(List.of(script.toString()), work);
    }

    private Path script(String body) throws IOException {
        Path script = Files.writeString(Files.createTempFile(root, "tool-", ".sh"), "#!/bin/sh\n" + body);
        return Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
    }

    /** 자식을 하나 띄우고 끝나지 않는다. 두 프로세스 번호를 적는다. */
    private Path hanging() throws IOException {
        return script("sleep 600 &\necho \"$$ $!\" > '%s'\nwait\n".formatted(pids));
    }

    private void awaitPids() throws Exception {
        long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!Files.exists(pids) || !Files.readString(pids).endsWith("\n")) {
            assertThat(System.nanoTime()).isLessThan(until);
            Thread.sleep(20);
        }
    }

    private void assertStopped() throws IOException {
        List<Long> started = Stream.of(Files.readString(pids).strip().split(" ")).map(Long::parseLong).toList();
        assertThat(started).hasSize(2)
                .noneMatch(pid -> ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));
    }
}
