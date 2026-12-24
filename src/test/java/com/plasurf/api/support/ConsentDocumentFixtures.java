package com.plasurf.api.support;

import com.plasurf.api.auth.entity.ConsentDocumentVersion.Key;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 가입 테스트가 같이 쓰는 동의 문서 준비. 회원 계정은 동의 문서를 읽기만 하므로 owner에는 migrate 계정의 JdbcTemplate을 넘긴다.
 * 필수 종류는 main의 목록을 가져다 쓰지 않고 여기에 적는다. 목록이 문서와 달라지면 테스트가 실패해야 한다.
 * 근거: plasurf-docs design/data-model.md "동의 문서 종류"
 */
public final class ConsentDocumentFixtures {

    /** 문서 표의 순서 */
    public static final List<String> REQUIRED_CODES = List.of("termsOfService", "privacy", "locationInformation");

    public static final String VERSION = "2026-12-01";

    /** insertRequired로 넣은 문서에 모두 동의한 제출값 */
    public static final Set<Key> REQUIRED_KEYS = REQUIRED_CODES.stream()
            .map(code -> new Key(code, VERSION))
            .collect(Collectors.toUnmodifiableSet());

    private ConsentDocumentFixtures() {
    }

    public static void insertRequired(JdbcTemplate owner, Instant effectiveAt) {
        REQUIRED_CODES.forEach(code -> insert(owner, code, VERSION, effectiveAt));
    }

    public static void insert(JdbcTemplate owner, String code, String version, Instant effectiveAt) {
        insert(owner, code, version, code + " " + version, effectiveAt);
    }

    public static void insert(JdbcTemplate owner, String code, String version, String title, Instant effectiveAt) {
        owner.update("INSERT INTO consent_document_versions "
                        + "(consent_code, version, title, content_key, content_hash, published_at, effective_at) "
                        + "VALUES (?, ?, ?, ?, '\\x00', ?, ?)",
                code, version, title, code + "/" + version, Timestamp.from(effectiveAt), Timestamp.from(effectiveAt));
    }
}
