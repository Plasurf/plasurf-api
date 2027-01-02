package com.plasurf.api.infra.mail;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** 접속 하나를 받는 가짜 SMTP 서버. Mailpit으로는 만들 수 없는 거절과 응답 유실을 만든다. */
class FakeSmtpServer implements AutoCloseable {

    enum Behavior {
        DISCONNECT_AT_MAIL,
        DISCONNECT_AT_RECIPIENT,
        DISCONNECT_AT_DATA,
        ACCEPT_THEN_DISCONNECT,
        ACCEPT_THEN_IGNORE_QUIT,
        DISCONNECT_AFTER_DATA,
        SILENT_AFTER_DATA,
        REJECT_AFTER_DATA,
        REJECT_RECIPIENT
    }

    private final ServerSocket server = new ServerSocket(0);
    private final List<String> commands = new CopyOnWriteArrayList<>();
    private final Behavior behavior;

    FakeSmtpServer(Behavior behavior) throws IOException {
        this.behavior = behavior;
        Thread.ofVirtual().start(this::serve);
    }

    int port() {
        return server.getLocalPort();
    }

    /** 클라이언트가 보낸 명령 줄. 본문은 담지 않는다. */
    List<String> commands() {
        return commands;
    }

    @Override
    public void close() throws IOException {
        server.close();
    }

    private void serve() {
        try (Socket socket = server.accept();
                BufferedReader in = new BufferedReader(
                        new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                OutputStream out = socket.getOutputStream()) {
            reply(out, "220 fake");
            String line;
            while ((line = in.readLine()) != null) {
                commands.add(line);
                if (disconnectsAt(line)) {
                    return;
                }
                if (line.startsWith("EHLO")) {
                    reply(out, "250-fake\r\n250 AUTH PLAIN LOGIN");
                } else if (line.startsWith("AUTH")) {
                    reply(out, "235 ok");
                } else if (line.startsWith("RCPT") && behavior == Behavior.REJECT_RECIPIENT) {
                    reply(out, "550 no such user");
                } else if (line.equals("DATA")) {
                    reply(out, "354 go ahead");
                    String body;
                    do {
                        body = in.readLine();
                        if (body == null) {
                            // 본문 끝(.)을 보내기 전에 클라이언트가 끊었다.
                            return;
                        }
                    } while (!".".equals(body));
                    if (behavior == Behavior.DISCONNECT_AFTER_DATA) {
                        return;
                    }
                    if (behavior == Behavior.SILENT_AFTER_DATA) {
                        in.readLine();
                        return;
                    }
                    reply(out, behavior == Behavior.REJECT_AFTER_DATA ? "554 rejected" : "250 queued");
                    if (behavior == Behavior.ACCEPT_THEN_DISCONNECT) {
                        return;
                    }
                } else if (line.equals("QUIT") && behavior == Behavior.ACCEPT_THEN_IGNORE_QUIT) {
                    // 답하지 않고 연결도 닫지 않는다. 클라이언트가 끊을 때까지 읽는다.
                    continue;
                } else {
                    reply(out, "250 ok");
                }
            }
        } catch (IOException e) {
            // 클라이언트가 먼저 끊었거나 테스트가 서버를 닫았다. 결과는 테스트가 발송기 쪽에서 확인한다.
        }
    }

    /** 해당 명령에 답하지 않고 끊는 경우. */
    private boolean disconnectsAt(String line) {
        return switch (behavior) {
            case DISCONNECT_AT_MAIL -> line.startsWith("MAIL");
            case DISCONNECT_AT_RECIPIENT -> line.startsWith("RCPT");
            case DISCONNECT_AT_DATA -> line.equals("DATA");
            default -> false;
        };
    }

    private static void reply(OutputStream out, String line) throws IOException {
        out.write((line + "\r\n").getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }
}
