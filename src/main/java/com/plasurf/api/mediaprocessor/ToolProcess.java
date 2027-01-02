package com.plasurf.api.mediaprocessor;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 외부 프로그램 하나를 셸 없이 실행하고, 정한 시각까지만 기다린다. */
final class ToolProcess {

    /** 표준 출력에서 남기는 양. 읽는 값은 로더 이름 하나다. 넘는 부분은 읽고 버려 프로세스가 멈추지 않게 한다. */
    private static final int MAX_OUTPUT_BYTES = 4096;

    /** 강제 종료한 뒤 끝났는지 확인하며 기다리는 상한 */
    private static final long KILL_WAIT_SECONDS = 5;

    private static final Logger log = LoggerFactory.getLogger(ToolProcess.class);

    sealed interface Outcome {
        record Exited(int code, String output) implements Outcome {
        }

        record TimedOut() implements Outcome {
        }

        record Interrupted() implements Outcome {
        }

        record NotStarted() implements Outcome {
        }
    }

    private ToolProcess() {
    }

    /**
     * 부작용: 시간이 지나거나 인터럽트되면 프로세스와 그 자식을 강제로 끝내고, 끝난 것을 확인한 뒤 돌아온다.
     * 인터럽트됐으면 스레드의 인터럽트 표시를 다시 세운다.
     *
     * @param deadline System.nanoTime() 기준
     * @param unconfirmed 강제 종료했지만 끝난 것을 확인하지 못했을 때, 끝나면 완료되는 값을 받는다
     */
    static Outcome run(List<String> command, long deadline, Consumer<Future<?>> unconfirmed) {
        if (deadline - System.nanoTime() <= 0) {
            return new Outcome.TimedOut();
        }
        Process process;
        try {
            // 표준 오류는 버린다. 파이프로 두고 읽지 않으면 프로세스가 멈추고, 내용에는 파일에서 온 문자열이 섞일 수 있어 로그에 남기지 않는다.
            process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        } catch (IOException e) {
            log.error("이미지 변환 도구를 실행하지 못했다: {}", e.getClass().getSimpleName());
            return new Outcome.NotStarted();
        }
        CompletableFuture<String> output = new CompletableFuture<>();
        Thread.ofVirtual().name("image-tool-output").start(() -> drain(process.getInputStream(), output));
        try {
            process.getOutputStream().close();
        } catch (IOException e) {
            // 입력을 주지 않으므로 닫지 못해도 결과에는 영향이 없다.
        }
        try {
            if (!process.waitFor(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) {
                return new Outcome.TimedOut();
            }
            return new Outcome.Exited(process.exitValue(),
                    output.get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Outcome.Interrupted();
        } catch (TimeoutException e) {
            return new Outcome.TimedOut();
        } catch (ExecutionException e) {
            return new Outcome.Exited(process.exitValue(), "");
        } finally {
            kill(process, unconfirmed);
        }
    }

    private static void drain(InputStream stream, CompletableFuture<String> output) {
        try (stream) {
            byte[] kept = stream.readNBytes(MAX_OUTPUT_BYTES);
            stream.transferTo(OutputStream.nullOutputStream());
            output.complete(new String(kept, StandardCharsets.UTF_8));
        } catch (IOException e) {
            output.completeExceptionally(e);
        }
    }

    /** 자식 목록을 먼저 잡는다. 부모가 끝난 뒤에는 자식을 찾을 수 없다. */
    private static void kill(Process process, Consumer<Future<?>> unconfirmed) {
        List<ProcessHandle> children = process.descendants().toList();
        if (!process.isAlive() && children.isEmpty()) {
            return;
        }
        process.destroyForcibly();
        children.forEach(ProcessHandle::destroyForcibly);
        List<CompletableFuture<?>> exits = new ArrayList<>();
        exits.add(process.onExit());
        children.forEach(child -> exits.add(child.onExit()));
        // join은 인터럽트에 끊기지 않는다. 인터럽트로 여기 왔을 때도 끝난 것을 확인해야 한다.
        CompletableFuture<Void> all = CompletableFuture.allOf(exits.toArray(CompletableFuture[]::new));
        try {
            // orTimeout은 그 값 자체를 실패로 끝낸다. 복사본에 걸어야 뒤에 실제로 끝난 것을 알 수 있다.
            all.copy().orTimeout(KILL_WAIT_SECONDS, TimeUnit.SECONDS).join();
        } catch (CompletionException e) {
            log.error("이미지 변환 도구를 강제 종료했지만 끝난 것을 확인하지 못했다.");
            unconfirmed.accept(all);
        }
    }
}
