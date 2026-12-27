package com.plasurf.api.support;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 받은 OTLP 지표 요청에서 이름, 라벨, 리소스 속성만 읽는다.
 *
 * 이유: micrometer-registry-otlp에 들어 있는 protobuf 클래스는 쓰기 전용(Marshaler)이라 읽을 수 없고, 읽는 라이브러리를 더하지 않는다.
 * 필드 번호의 근거: https://github.com/open-telemetry/opentelemetry-proto 의 metrics/v1/metrics.proto
 *
 * @param resource 리소스 속성
 * @param points   값 하나마다 "지표 이름{라벨=값}"
 */
public record OtlpMessage(Map<String, String> resource, List<String> points) {

    /** Metric에서 값을 담는 필드: gauge(5), sum(7), histogram(9), exponential_histogram(10), summary(11) */
    private static final Set<Integer> DATA_FIELDS = Set.of(5, 7, 9, 10, 11);

    public static OtlpMessage parse(byte[] request) {
        Map<String, String> resource = new LinkedHashMap<>();
        List<String> points = new ArrayList<>();
        for (Field resourceMetrics : fields(request)) {
            for (Field field : fields(resourceMetrics.bytes())) {
                if (field.number() == 1) {
                    resource.putAll(attributes(fields(field.bytes()), 1));
                } else if (field.number() == 2) {
                    fields(field.bytes()).stream().filter(metric -> metric.number() == 2)
                            .forEach(metric -> addPoints(fields(metric.bytes()), points));
                }
            }
        }
        return new OtlpMessage(resource, points);
    }

    public Set<String> names() {
        Set<String> names = new TreeSet<>();
        points.forEach(point -> names.add(point.substring(0, point.indexOf('{'))));
        return names;
    }

    private static void addPoints(List<Field> metric, List<String> points) {
        String name = metric.stream().filter(field -> field.number() == 1).findFirst().orElseThrow().text();
        for (Field data : metric) {
            if (DATA_FIELDS.contains(data.number())) {
                // 히스토그램 값의 라벨은 9번, 숫자 값의 라벨은 7번 필드다.
                int labelField = data.number() == 9 ? 9 : 7;
                fields(data.bytes()).stream().filter(point -> point.number() == 1)
                        .forEach(point -> points.add(name + attributes(fields(point.bytes()), labelField)));
            }
        }
    }

    private static Map<String, String> attributes(List<Field> message, int number) {
        Map<String, String> attributes = new LinkedHashMap<>();
        for (Field field : message) {
            if (field.number() == number) {
                List<Field> keyValue = fields(field.bytes());
                List<Field> value = fields(keyValue.get(1).bytes());
                attributes.put(keyValue.get(0).text(), value.getFirst().text());
            }
        }
        return attributes;
    }

    private record Field(int number, byte[] bytes) {

        String text() {
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    /** 길이를 가진 필드만 돌려준다. 숫자 필드는 건너뛴다. */
    private static List<Field> fields(byte[] message) {
        var input = new ByteArrayInputStream(message);
        List<Field> fields = new ArrayList<>();
        try {
            while (input.available() > 0) {
                long tag = varint(input);
                switch ((int) (tag & 7)) {
                    case 0 -> varint(input);
                    case 1 -> input.skipNBytes(8);
                    case 2 -> fields.add(new Field((int) (tag >>> 3), input.readNBytes((int) varint(input))));
                    case 5 -> input.skipNBytes(4);
                    default -> throw new IllegalStateException("protobuf가 아니다");
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return fields;
    }

    private static long varint(ByteArrayInputStream input) {
        long value = 0;
        for (int shift = 0; ; shift += 7) {
            int next = input.read();
            value |= (long) (next & 0x7f) << shift;
            if ((next & 0x80) == 0) {
                return value;
            }
        }
    }
}
