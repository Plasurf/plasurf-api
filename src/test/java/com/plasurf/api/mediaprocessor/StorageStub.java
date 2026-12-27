package com.plasurf.api.mediaprocessor;

import com.plasurf.api.support.FakeStorageServer;
import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 처리기가 쓰는 저장소 요청 셋(버전 지정 받기, 없을 때만 만들기, 메타데이터)을 흉내 내고, 요청을 기록하고, 원하는 자리에서 끼어들 수 있게 한다.
 * 실제 요청 모양이 저장소와 맞는지는 infra/storage/CloudStorageObjectsTest가 가짜 저장소 컨테이너로 확인한다.
 */
final class StorageStub implements AutoCloseable {

    static final String UPLOADS = "test-uploads";
    static final String MEDIA = "test-media";

    /** 객체를 만든 뒤 응답하기 전, 또는 받기 요청에 답하기 전에 끼어든다. */
    @FunctionalInterface
    interface Step {
        void run() throws Exception;
    }

    record Stored(byte[] content, String metadataJson) {
    }

    record Request(String method, String rawPath, String query, String authorization) {
    }

    final FakeStorageServer server = new FakeStorageServer();
    private final Map<String, byte[]> sources = new ConcurrentHashMap<>();
    final Map<String, Stored> media = new ConcurrentHashMap<>();
    final List<Request> requests = new CopyOnWriteArrayList<>();
    private final Map<String, FakeStorageServer.Behavior> overrides = new ConcurrentHashMap<>();
    private final Map<String, Step> steps = new ConcurrentHashMap<>();
    /** 마지막으로 올리려 한 객체의 메타데이터 JSON */
    final Map<String, String> uploadedObjects = new ConcurrentHashMap<>();

    StorageStub() {
        server.behave(this::handle);
    }

    void reset() {
        sources.clear();
        media.clear();
        requests.clear();
        overrides.clear();
        steps.clear();
    }

    void source(String key, long generation, byte[] content) {
        sources.put(key + "#" + generation, content);
    }

    /** 다른 시도가 먼저 저장해 둔 표시용 파일. sourceGeneration이 null이면 메타데이터가 없다. */
    void display(String key, String sourceGeneration, byte[] content) {
        media.put(key, new Stored(content, sourceGeneration == null ? "{}" : "{\"sourceGeneration\":\"" + sourceGeneration + "\"}"));
    }

    /** @param operation download, upload, stat */
    void override(String operation, FakeStorageServer.Behavior behavior) {
        overrides.put(operation, behavior);
    }

    /** 한 번만 실행한다. */
    void during(String operation, Step step) {
        steps.put(operation, step);
    }

    long count(String operation) {
        return requests.stream().filter(request -> operation(request.method(), request.query()).equals(operation)).count();
    }

    private static String operation(String method, String query) {
        if (method.equals("POST")) {
            return "upload";
        }
        return query != null && query.contains("alt=media") ? "download" : "stat";
    }

    private void handle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        String rawPath = exchange.getRequestURI().getRawPath();
        String query = exchange.getRequestURI().getRawQuery();
        requests.add(new Request(method, rawPath, query, exchange.getRequestHeaders().getFirst("Authorization")));
        String operation = operation(method, query);
        byte[] body = exchange.getRequestBody().readAllBytes();
        FakeStorageServer.Behavior override = overrides.get(operation);
        if (override != null) {
            override.handle(exchange);
            return;
        }
        switch (operation) {
            case "upload" -> upload(exchange, body);
            case "download" -> {
                run("download");
                Matcher generation = Pattern.compile("generation=([0-9]+)").matcher(query);
                byte[] content = generation.find() ? sources.get(key(rawPath) + "#" + generation.group(1)) : null;
                reply(exchange, content == null ? 404 : 200, content == null ? new byte[0] : content);
            }
            default -> {
                Stored stored = media.get(key(rawPath));
                if (stored == null) {
                    reply(exchange, 404, new byte[0]);
                } else {
                    reply(exchange, 200, ("{\"size\":\"" + stored.content().length + "\",\"metadata\":" + stored.metadataJson() + "}")
                            .getBytes(StandardCharsets.UTF_8));
                }
            }
        }
    }

    /** multipart/related: 첫 부분은 객체의 메타데이터 JSON, 둘째 부분은 내용이다. */
    private void upload(HttpExchange exchange, byte[] body) throws IOException {
        String type = exchange.getRequestHeaders().getFirst("Content-Type");
        String boundary = type.substring(type.indexOf("boundary=") + 9);
        String text = new String(body, StandardCharsets.ISO_8859_1);
        int jsonStart = text.indexOf("\r\n\r\n") + 4;
        int jsonEnd = text.indexOf("\r\n--" + boundary, jsonStart);
        int contentStart = text.indexOf("\r\n\r\n", jsonEnd) + 4;
        int contentEnd = text.lastIndexOf("\r\n--" + boundary + "--");
        String json = text.substring(jsonStart, jsonEnd);
        Matcher name = Pattern.compile("\"name\":\"([^\"]+)\"").matcher(json);
        if (!name.find()) {
            reply(exchange, 400, new byte[0]);
            return;
        }
        Matcher metadata = Pattern.compile("\"metadata\":(\\{[^}]*})").matcher(json);
        Stored stored = new Stored(text.substring(contentStart, contentEnd).getBytes(StandardCharsets.ISO_8859_1),
                metadata.find() ? metadata.group(1) : "{}");
        uploadedObjects.put(name.group(1), json);
        boolean createOnly = String.valueOf(exchange.getRequestURI().getRawQuery()).contains("ifGenerationMatch=0");
        if (createOnly && media.putIfAbsent(name.group(1), stored) != null) {
            reply(exchange, 412, new byte[0]);
            return;
        }
        if (!createOnly) {
            media.put(name.group(1), stored);
        }
        run("upload");
        reply(exchange, 200, "{}".getBytes(StandardCharsets.UTF_8));
    }

    private void run(String operation) throws IOException {
        Step step = steps.remove(operation);
        if (step != null) {
            try {
                step.run();
            } catch (Exception e) {
                throw new IOException(e);
            }
        }
    }

    private static String key(String rawPath) {
        List<String> parts = new ArrayList<>(List.of(rawPath.split("/")));
        return URLDecoder.decode(parts.getLast(), StandardCharsets.UTF_8);
    }

    private static void reply(HttpExchange exchange, int status, byte[] body) throws IOException {
        exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        if (body.length > 0) {
            exchange.getResponseBody().write(body);
        }
    }

    @Override
    public void close() {
        server.close();
    }
}
