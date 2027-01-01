package com.plasurf.api.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.support.FakeOAuthProviders.FakeClient;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * 소셜 로그인 API 테스트의 공통 설정과 HTTP 도우미. 설정을 한곳에 두어 테스트 클래스가 Spring 컨텍스트 하나를 같이 쓴다.
 * 연결을 얻지 못하는 경우를 만들 때 30초를 기다리지 않게 대기 시간을 줄인다. 실행 중에 바꾸면 Hikari가 30초 뒤에야 반영한다.
 */
// 셸에 앱 키 환경 변수가 있어도 실제 공급자 빈이 가짜와 겹치지 않게 비운다.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {"spring.datasource.hikari.connection-timeout=2000",
        "plasurf.oauth.google.client-id=", "plasurf.oauth.kakao.client-id=",
        "plasurf.oauth.naver.client-id="})
@Import({PostgresTestDatabase.class, FixedTestClock.class, FakeOAuthProviders.class})
@ExtendWith(OutputCaptureExtension.class)
public abstract class OAuthApiTest {

    protected static final String ORIGIN = "http://web.test";
    protected static final String OAUTH = "plasurf_oauth";

    @Value("${local.server.port}")
    protected int port;

    @Autowired
    protected JdbcTemplate jdbc;

    @Autowired
    protected HikariDataSource dataSource;

    @Autowired
    protected FixedTestClock.Adjustable clock;

    @Autowired
    @Qualifier("kakaoClient")
    protected FakeClient kakao;

    @Autowired
    @Qualifier("googleClient")
    protected FakeClient google;

    @Autowired
    protected MeterRegistry meters;

    protected double interruptions(String stage) {
        return Counters.value(meters, "plasurf.oauth.interruptions", "stage", stage);
    }

    protected final JdbcTemplate owner = PostgresTestDatabase.migrateJdbc();
    protected final HttpClient http = HttpClient.newHttpClient();
    protected final JsonMapper json = JsonMapper.builder().build();

    @BeforeEach
    void resetOAuth() {
        jdbc.update("DELETE FROM member_oauth_requests");
        kakao.reset();
        google.reset();
    }

    @AfterEach
    void cleanOAuth() {
        clock.reset();
        jdbc.update("DELETE FROM member_oauth_requests");
    }

    protected record Cookie(String value, List<String> attributes) {
    }

    protected Map<String, Cookie> cookies(HttpResponse<String> res) {
        Map<String, Cookie> cookies = new LinkedHashMap<>();
        for (String header : res.headers().allValues("Set-Cookie")) {
            List<String> parts = Arrays.stream(header.split(";")).map(String::strip).toList();
            String[] pair = parts.getFirst().split("=", 2);
            cookies.put(pair[0], new Cookie(pair[1],
                    parts.stream().skip(1).filter(part -> !part.startsWith("Expires=")).toList()));
        }
        return cookies;
    }

    protected void assertStartError(HttpResponse<String> res, int status, String code) {
        assertThat(res.statusCode()).isEqualTo(status);
        assertThat(json.readTree(res.body()).get("code").asString()).isEqualTo(code);
        assertThat(res.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(cookies(res)).isEmpty();
    }

    protected HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/auth/oauth/" + path))
                .timeout(Duration.ofSeconds(40));
    }

    /** HttpClient 기본값은 리다이렉트를 따라가지 않는다. */
    protected HttpResponse<String> send(HttpRequest request) throws Exception {
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    protected HttpResponse<String> post(String provider, String body, String contentType, String origin) throws Exception {
        HttpRequest.Builder request = request(provider + "/login")
                .POST(body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (contentType != null) {
            request.header("Content-Type", contentType);
        }
        if (origin != null) {
            request.header("Origin", origin);
        }
        return send(request.build());
    }

    protected HttpResponse<String> start(String provider, String body) throws Exception {
        return post(provider, body, body == null ? null : "application/json", ORIGIN);
    }

    protected interface Action {
        void run() throws Exception;
    }

    protected void withoutPrivilege(String privilege, String table, Action action) throws Exception {
        owner.execute("REVOKE " + privilege + " ON " + table + " FROM " + PostgresTestDatabase.MEMBER_USER);
        try {
            action.run();
        } finally {
            owner.execute("GRANT " + privilege + " ON " + table + " TO " + PostgresTestDatabase.MEMBER_USER);
        }
    }

    /** 풀에서 held개를 빌린 채로 실행한다. */
    protected void withPool(int held, Action action) throws Exception {
        List<Connection> borrowed = new ArrayList<>();
        try {
            for (int i = 0; i < held; i++) {
                borrowed.add(dataSource.getConnection());
            }
            action.run();
        } finally {
            for (Connection connection : borrowed) {
                connection.close();
            }
        }
    }

    protected int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }
}
