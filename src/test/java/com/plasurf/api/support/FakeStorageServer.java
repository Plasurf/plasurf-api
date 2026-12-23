package com.plasurf.api.support;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

/**
 * 저장소가 오류를 내거나 응답을 붙잡는 상황을 만드는 HTTP 서버. 가짜 저장소 컨테이너(fake-gcs-server)는 이런 응답을 만들 수 없어 따로 둔다.
 */
public final class FakeStorageServer implements AutoCloseable {

    @FunctionalInterface
    public interface Behavior {
        void handle(HttpExchange exchange) throws IOException;
    }

    private final HttpServer server;
    private final CountDownLatch closed = new CountDownLatch(1);
    private volatile Behavior behavior = respond(404, new byte[0]);

    public FakeStorageServer() {
        try {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", exchange -> {
            try (exchange) {
                behavior.handle(exchange);
            }
        });
        server.start();
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public void behave(Behavior behavior) {
        this.behavior = behavior;
    }

    public static Behavior respond(int status, byte[] body) {
        return exchange -> {
            exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
            if (body.length > 0) {
                exchange.getResponseBody().write(body);
            }
        };
    }

    /** 요청을 받고 아무 응답도 하지 않는다. */
    public Behavior hang() {
        return exchange -> awaitClose();
    }

    /** 헤더와 본문 앞부분만 보내고 멈춘다. 응답 헤더까지만 재는 시간 제한은 이 경우를 놓친다. */
    public Behavior hangInBody(byte[] body) {
        return hangInBody(200, body);
    }

    public Behavior hangInBody(int status, byte[] body) {
        return exchange -> {
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body, 0, 1);
            exchange.getResponseBody().flush();
            awaitClose();
        };
    }

    /** 길이를 알리지 않고 받는 쪽이 끊을 때까지 본문을 보낸다. 상한이 없는 구현도 메모리를 다 쓰지 않게 64 MiB에서 멈춰 붙잡는다. */
    public Behavior endlessBody() {
        return exchange -> {
            exchange.sendResponseHeaders(200, 0);
            byte[] chunk = new byte[64 * 1024];
            for (int i = 0; i < 1024; i++) {
                exchange.getResponseBody().write(chunk);
            }
            exchange.getResponseBody().flush();
            awaitClose();
        };
    }

    private void awaitClose() {
        try {
            closed.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        closed.countDown();
        server.stop(0);
    }
}
