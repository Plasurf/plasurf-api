package com.plasurf.api.mediaprocessor;

import com.plasurf.api.mediaprocessor.ConversionResult.Cause;
import com.plasurf.api.mediaprocessor.ConversionResult.Converted;
import com.plasurf.api.mediaprocessor.ConversionResult.Failure;
import com.plasurf.api.mediaprocessor.ConversionResult.Rejected;
import com.plasurf.api.mediaprocessor.ConversionResult.Retryable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 업로드된 파일 하나를 검사하고 표시용 WebP로 바꾼다.
 * 근거: plasurf-docs policies/product-policy.md "이미지 업로드와 변환", design/data-lifecycle.md "업로드와 변환"
 *
 * 변환은 libvips 명령줄 도구를 별도 프로세스로 실행한다. 회원이 올린 파일을 여는 네이티브 코드라, 프로세스를 나누면
 * 파일 때문에 죽어도 서버는 남고 시간이 지나면 강제로 끝낼 수 있다. 같은 프로세스에서 도는 JNI 라이브러리는 그럴 수 없어 쓰지 않았다.
 * 실패는 도구의 오류 문구가 아니라 종료 코드로만 나눈다. 문구는 버전마다 달라진다.
 */
public class ImageConverter {

    /** 원본 상한 20MiB. 근거: plasurf-docs policies/product-policy.md "이미지 업로드와 변환" */
    static final int MAX_SOURCE_BYTES = 20 * 1024 * 1024;

    /** 가로 × 세로 상한. 근거: 위 정책의 같은 절 */
    static final long MAX_PIXELS = 50_000_000;

    /** 긴 변이 이보다 길 때만 줄인다. 근거: 위 정책의 같은 절 */
    static final int MAX_LONG_SIDE = 2048;

    /** WebP 품질. 근거: 위 정책의 같은 절 */
    static final int QUALITY = 82;

    /** 처리 1회의 상한. 더 긴 값을 받아도 여기서 자른다. 근거: plasurf-docs design/data-lifecycle.md "업로드와 변환" */
    static final Duration MAX_TIME = Duration.ofSeconds(60);

    private static final Logger log = LoggerFactory.getLogger(ImageConverter.class);

    private final List<String> commandPrefix;
    private final Path workDirectory;
    /** 한 번에 하나만 바꾼다. 50MP 한 장이 메모리 수백 MiB를 쓴다. */
    private final Semaphore permit = new Semaphore(1);
    /** 강제 종료했지만 끝난 것을 확인하지 못한 프로세스. 끝나기 전에 다음 변환이 겹치면 처리기의 메모리 2 GiB를 넘을 수 있다. */
    private volatile Future<?> unconfirmedExit = CompletableFuture.completedFuture(null);

    /**
     * @param commandPrefix 도구 명령 앞에 붙일 것. 운영은 비어 있다
     * @param workDirectory 임시 폴더를 만들 곳. 도구를 실행하는 쪽에서도 같은 경로로 보여야 한다. 변환기 전용이라
     *                      남아 있는 것은 지운다
     */
    public ImageConverter(List<String> commandPrefix, Path workDirectory) {
        this.commandPrefix = List.copyOf(commandPrefix);
        this.workDirectory = workDirectory;
    }

    /**
     * 검사 순서는 파일 크기, 형식, 정지 이미지, 픽셀 수다. 모두 통과해야 도구를 실행한다.
     * 부작용: 임시 폴더를 만들고 돌아오기 전에 지운다.
     *
     * @param source 원본 전체. 상한을 넘었는지 알 수 있게 상한보다 한 바이트 이상 더 읽은 것을 그대로 넘긴다
     * @param timeLimit 이 변환에 남은 시간
     */
    public ConversionResult convert(byte[] source, Duration timeLimit) {
        if (source.length > MAX_SOURCE_BYTES) {
            return new Rejected(Failure.TOO_LARGE);
        }
        if (source.length == 0) {
            return new Rejected(Failure.PROCESSING_FAILED);
        }
        Optional<ImageFormat> format = ImageFormat.detect(source);
        if (format.isEmpty()) {
            return new Rejected(Failure.UNSUPPORTED_TYPE);
        }
        ImageHeader header = ImageHeader.read(format.get(), source);
        if (header.animated()) {
            return new Rejected(Failure.UNSUPPORTED_TYPE);
        }
        if (!header.readable()) {
            return new Rejected(Failure.PROCESSING_FAILED);
        }
        if (header.pixels() > MAX_PIXELS) {
            return new Rejected(Failure.TOO_LARGE);
        }
        long deadline = System.nanoTime() + (timeLimit.compareTo(MAX_TIME) < 0 ? timeLimit : MAX_TIME).toNanos();
        if (!permit.tryAcquire()) {
            return new Retryable(Cause.BUSY);
        }
        try {
            if (!unconfirmedExit.isDone()) {
                return new Retryable(Cause.BUSY);
            }
            deleteLeftovers();
            return inTemporaryDirectory(source, format.get(), deadline);
        } finally {
            permit.release();
        }
    }

    /** 다음 변환은 이 프로세스가 끝날 때까지 받지 않는다. */
    void holdUntil(Future<?> exit) {
        unconfirmedExit = exit;
    }

    /** 앞선 변환이 지우지 못한 파일. Cloud Run의 임시 폴더는 메모리를 쓴다. */
    private void deleteLeftovers() {
        try (Stream<Path> left = Files.list(workDirectory)) {
            left.toList().forEach(ImageConverter::delete);
        } catch (IOException | UncheckedIOException e) {
            log.error("남은 임시 파일을 찾지 못했다: {}", e.getClass().getSimpleName());
        }
    }

    private ConversionResult inTemporaryDirectory(byte[] source, ImageFormat format, long deadline) {
        Path directory;
        try {
            directory = Files.createTempDirectory(workDirectory, "image-");
        } catch (IOException e) {
            log.error("임시 폴더를 만들지 못했다: {}", e.getClass().getSimpleName());
            return new Retryable(Cause.UNAVAILABLE);
        }
        try {
            return run(source, format, directory, deadline);
        } catch (IOException e) {
            log.error("임시 파일을 읽거나 쓰지 못했다: {}", e.getClass().getSimpleName());
            return new Retryable(Cause.UNAVAILABLE);
        } finally {
            delete(directory);
        }
    }

    private ConversionResult run(byte[] source, ImageFormat format, Path directory, long deadline) throws IOException {
        // 파일 이름은 여기서 정한 것만 쓴다. 회원이 정한 값은 인자에 들어가지 않는다.
        Path input = Files.write(directory.resolve("source." + format.extension()), source);
        Path output = directory.resolve("display.webp");

        // 서명으로 정한 형식과 같은 로더가 열 때만 변환한다. 머리 정보만 읽는다.
        ToolProcess.Outcome probe = tool(directory, deadline, "vipsheader", "-f", "vips-loader", input.toString());
        Optional<ConversionResult> failed = failure(probe);
        if (failed.isPresent()) {
            return failed.get();
        }
        if (!((ToolProcess.Outcome.Exited) probe).output().strip().equals(format.loader())) {
            return new Rejected(Failure.PROCESSING_FAILED);
        }

        // thumbnail은 촬영 방향대로 돌린다. --fail-on이 없으면 잘린 파일도 빈 부분을 채워 성공한다.
        failed = failure(tool(directory, deadline,
                "vips", "thumbnail", input.toString(), output + "[Q=" + QUALITY + ",keep=none]",
                Integer.toString(MAX_LONG_SIDE), "--height", Integer.toString(MAX_LONG_SIDE), "--size", "down",
                "--output-profile", "srgb", "--fail-on", "truncated"));
        if (failed.isPresent()) {
            return failed.get();
        }
        byte[] content = Files.readAllBytes(output);
        Optional<ImageHeader> result = ImageHeader.ofWebp(content);
        if (result.isEmpty()) {
            log.error("변환 도구가 성공으로 끝났지만 결과가 WebP가 아니다.");
            return new Retryable(Cause.UNAVAILABLE);
        }
        return new Converted(content, (int) result.get().width(), (int) result.get().height());
    }

    /**
     * 환경 변수는 env로 준다. 명령 앞부분이 다른 곳에서 실행해도 따라가야 해서다.
     * VIPS_BLOCK_UNTRUSTED: 믿을 수 없는 파일에 약한 로더를 끈다. 근거: libvips "Developer checklist"
     * VIPS_CONCURRENCY: 처리기는 CPU 1개다. 스레드를 늘리면 메모리만 더 쓴다.
     * TMPDIR: libvips가 큰 이미지를 디스크에 풀 때도 이 임시 폴더를 써서 함께 지워지게 한다.
     */
    private ToolProcess.Outcome tool(Path directory, long deadline, String... arguments) {
        List<String> command = new ArrayList<>(commandPrefix);
        command.addAll(List.of("env", "VIPS_BLOCK_UNTRUSTED=1", "VIPS_CONCURRENCY=1", "TMPDIR=" + directory));
        command.addAll(List.of(arguments));
        return ToolProcess.run(command, deadline, this::holdUntil);
    }

    private static Optional<ConversionResult> failure(ToolProcess.Outcome outcome) {
        return switch (outcome) {
            case ToolProcess.Outcome.TimedOut() -> Optional.of(new Retryable(Cause.TIMEOUT));
            case ToolProcess.Outcome.Interrupted() -> Optional.of(new Retryable(Cause.INTERRUPTED));
            case ToolProcess.Outcome.NotStarted() -> Optional.of(new Retryable(Cause.UNAVAILABLE));
            case ToolProcess.Outcome.Exited(int code, String ignored) -> exitFailure(code);
        };
    }

    /** 126, 127은 env가 도구를 실행하지 못한 것이고, 128보다 크면 신호로 끝난 것이다. 그 밖의 실패는 파일을 열거나 바꾸지 못한 것이다. */
    private static Optional<ConversionResult> exitFailure(int code) {
        if (code == 0) {
            return Optional.empty();
        }
        if (code == 126 || code == 127) {
            log.error("이미지 변환 도구를 실행하지 못했다: exitCode={}", code);
            return Optional.of(new Retryable(Cause.UNAVAILABLE));
        }
        if (code > 128) {
            log.warn("이미지 변환 도구가 신호로 끝났다: exitCode={}", code);
            return Optional.of(new Retryable(Cause.KILLED));
        }
        return Optional.of(new Rejected(Failure.PROCESSING_FAILED));
    }

    private static void delete(Path directory) {
        try (Stream<Path> paths = Files.walk(directory)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        } catch (IOException | UncheckedIOException e) {
            // Files.walk는 훑는 중의 오류를 UncheckedIOException으로 던진다. 잡지 않으면 끝난 변환의 결과가 예외로 바뀐다.
            log.error("임시 파일을 지우지 못했다: {}", e.getClass().getSimpleName());
        }
    }
}
