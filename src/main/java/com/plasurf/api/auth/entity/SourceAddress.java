package com.plasurf.api.auth.entity;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * 로그인 실패 집계(SOURCE)의 접속 출처. IPv4는 그대로, IPv6는 /64로 묶은 정규 문자열이다.
 * 근거: plasurf-docs design/authentication.md "로그인 실패 제한", design/data-model.md login_throttles.scope_key
 * 주의: IP는 로그에 남기지 않는다. 그래서 toString이 값을 숨긴다.
 */
public record SourceAddress(String value) {

    private static final int IPV6_PREFIX_BYTES = 8;

    /**
     * X-Forwarded-For의 끝에서 두 번째 값을 쓴다. HTTPS 로드밸런서가 클라이언트 IP와 로드밸런서 IP를 이 순서로 덧붙인다는 가정이다(같은 절).
     * 그보다 앞의 값은 클라이언트가 보낸 것이라 믿지 않는다. 헤더가 여러 줄이면 온 순서대로 이어 하나의 목록으로 본다.
     *
     * 대체 규칙(plasurf-docs design/authentication.md "로그인 실패 제한", 4ccef03): 값이 둘 미만이면(로드밸런서를 거치지 않은 로컬 실행) remoteAddr를 쓴다.
     *   끝에서 두 번째 값이 IP가 아니어도 400을 내지 않고 remoteAddr를 쓴다.
     *
     * @param forwardedFor X-Forwarded-For 헤더 값들. 없으면 빈 목록
     * @param remoteAddr 서블릿이 준 접속 주소(IP 문자열)
     */
    public static SourceAddress resolve(List<String> forwardedFor, String remoteAddr) {
        List<String> hops = forwardedFor.stream()
                .flatMap(header -> Arrays.stream(header.split(",", -1)))
                .map(String::strip)
                .toList();
        if (hops.size() >= 2) {
            Optional<SourceAddress> fromLoadBalancer = parse(hops.get(hops.size() - 2));
            if (fromLoadBalancer.isPresent()) {
                return fromLoadBalancer.get();
            }
        }
        return parse(remoteAddr).orElseThrow(() -> new IllegalStateException("서블릿 접속 주소가 IP 형식이 아니다"));
    }

    /**
     * InetAddress.ofLiteral은 IP 표기만 해석하고 DNS를 조회하지 않는다. getByName은 IP가 아닌 값이면 DNS를 조회해서 쓰지 않는다.
     * IPv4로 바꿀 수 있는 IPv6(::ffff:a.b.c.d)는 ofLiteral이 IPv4로 돌려줘 같은 출처로 묶인다.
     */
    private static Optional<SourceAddress> parse(String text) {
        if (text == null) {
            return Optional.empty();
        }
        InetAddress address;
        try {
            address = InetAddress.ofLiteral(text);
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        if (!(address instanceof Inet6Address)) {
            return Optional.of(new SourceAddress(address.getHostAddress()));
        }
        byte[] prefix = Arrays.copyOf(Arrays.copyOf(address.getAddress(), IPV6_PREFIX_BYTES), 16);
        try {
            return Optional.of(new SourceAddress(InetAddress.getByAddress(prefix).getHostAddress() + "/64"));
        } catch (UnknownHostException e) {
            throw new IllegalStateException("16바이트 주소는 언제나 IPv6로 만들 수 있다", e);
        }
    }

    @Override
    public String toString() {
        return "SourceAddress[<hidden>]";
    }
}
