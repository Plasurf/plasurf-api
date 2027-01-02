package com.plasurf.api.auth.entity;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 기준: plasurf-docs design/authentication.md "로그인 실패 제한"(X-Forwarded-For 끝에서 두 번째 값, IPv6는 /64),
 *       값이 둘 미만이거나 IP가 아니면 remoteAddr(2026-12-11 D3 작업 지시의 총괄 결정)
 * 주소는 문서용 예시 범위(192.0.2.0/24, 198.51.100.0/24, 203.0.113.0/24, 2001:db8::/32)만 쓴다.
 */
@DisplayName("로그인 접속 출처")
class SourceAddressTest {

    private static final String REMOTE = "203.0.113.9";

    @Test
    @DisplayName("X-Forwarded-For가 없으면 remoteAddr")
    void usesRemoteWithoutHeader() {
        assertThat(SourceAddress.resolve(List.of(), REMOTE).value()).isEqualTo(REMOTE);
    }

    @Test
    @DisplayName("값이 하나면 로드밸런서를 거치지 않은 요청으로 보고 remoteAddr")
    void usesRemoteWithSingleValue() {
        assertThat(SourceAddress.resolve(List.of("192.0.2.1"), REMOTE).value()).isEqualTo(REMOTE);
    }

    @Test
    @DisplayName("값이 둘이면 앞의 값(클라이언트 IP)")
    void usesClientOfTwo() {
        assertThat(SourceAddress.resolve(List.of("192.0.2.1, 198.51.100.7"), REMOTE).value()).isEqualTo("192.0.2.1");
    }

    @Test
    @DisplayName("값이 셋이면 끝에서 두 번째 값이고, 클라이언트가 보낸 앞부분은 믿지 않는다")
    void ignoresClientSuppliedPrefix() {
        assertThat(SourceAddress.resolve(List.of("192.0.2.200, 192.0.2.1, 198.51.100.7"), REMOTE).value()).isEqualTo("192.0.2.1");
    }

    @Test
    @DisplayName("헤더가 여러 줄이면 이어서 하나의 목록으로 본다")
    void joinsHeaderLines() {
        assertThat(SourceAddress.resolve(List.of("192.0.2.200", "192.0.2.1,198.51.100.7"), REMOTE).value()).isEqualTo("192.0.2.1");
    }

    @Test
    @DisplayName("끝에서 두 번째 값이 IP가 아니거나 비어 있으면 remoteAddr")
    void usesRemoteWhenNotIp() {
        assertThat(SourceAddress.resolve(List.of("example.com, 198.51.100.7"), REMOTE).value()).isEqualTo(REMOTE);
        assertThat(SourceAddress.resolve(List.of("192.0.2.1,, 198.51.100.7"), REMOTE).value()).isEqualTo(REMOTE);
    }

    @Test
    @DisplayName("IPv6는 같은 /64면 같은 출처이고 /64가 다르면 다른 출처다")
    void groupsIpv6By64() {
        String first = SourceAddress.resolve(List.of("2001:db8:1:2:aaaa::1, 198.51.100.7"), REMOTE).value();
        String sameBlock = SourceAddress.resolve(List.of("2001:DB8:1:2:bbbb:cccc:dddd:eeee, 198.51.100.7"), REMOTE).value();
        String otherBlock = SourceAddress.resolve(List.of("2001:db8:1:3::1, 198.51.100.7"), REMOTE).value();

        assertThat(first).isEqualTo("2001:db8:1:2:0:0:0:0/64").isEqualTo(sameBlock);
        assertThat(otherBlock).isNotEqualTo(first);
    }

    @Test
    @DisplayName("remoteAddr가 IPv6여도 /64로 묶는다")
    void groupsIpv6Remote() {
        assertThat(SourceAddress.resolve(List.of(), "2001:db8:1:2:0:0:0:1").value()).isEqualTo("2001:db8:1:2:0:0:0:0/64");
    }

    @Test
    @DisplayName("IPv4로 바꿀 수 있는 IPv6 표기는 IPv4와 같은 출처다")
    void mapsIpv4MappedAddress() {
        assertThat(SourceAddress.resolve(List.of("::ffff:192.0.2.1, 198.51.100.7"), REMOTE).value()).isEqualTo("192.0.2.1");
    }

    @Test
    @DisplayName("toString에 IP가 나오지 않는다")
    void hidesValue() {
        assertThat(SourceAddress.resolve(List.of(), REMOTE).toString()).doesNotContain(REMOTE);
    }
}
