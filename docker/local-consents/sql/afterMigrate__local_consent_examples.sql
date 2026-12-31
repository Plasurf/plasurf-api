-- 로컬 확인용 예시 동의 문서. docker-compose.yml의 migrate만 읽는다. 테스트 DB와 운영에는 넣지 않는다.
-- 가입은 termsOfService와 privacy가 모두 적용 중이어야 받는다. locationInformation은 가입에 필요 없고 원문 조회 확인용이다. 근거: plasurf-docs design/data-model.md "동의 문서 종류"
-- 원문은 ../storage/legal/ 아래에 있고 가짜 저장소(storage)가 시작할 때 읽는다.
--
-- Flyway 콜백이라 migrate할 때마다 실행한다. 이미 있는 행은 건드리지 않는다.
-- 주의: content_hash는 원문 파일 바이트의 SHA-256이다. 원문을 고치면 원문 조회가 503이 되니 새 버전의 파일과 행을 더한다.

INSERT INTO consent_document_versions (consent_code, version, title, content_key, content_hash, published_at, effective_at)
VALUES
    ('termsOfService', '2026-01-01', '서비스 이용약관 (로컬 확인용 예시)', 'termsOfService/2026-01-01.md',
     decode('b16e59bbd3645a969a05a69766ee152c1456f7d54595457837732bdc45cc9a39', 'hex'),
     '2026-01-01 00:00:00+09', '2026-01-01 00:00:00+09'),
    ('privacy', '2026-01-01', '개인정보 수집 및 이용 (로컬 확인용 예시)', 'privacy/2026-01-01.md',
     decode('67b9065676f8d8906b6d3588dcdaf90e601ce0cca3049063753b1de5bf2f4a45', 'hex'),
     '2026-01-01 00:00:00+09', '2026-01-01 00:00:00+09'),
    ('locationInformation', '2026-01-01', '위치정보 이용약관 (로컬 확인용 예시)', 'locationInformation/2026-01-01.md',
     decode('56969026d87d079283215580cad2e1286e9ce1d5b5e42e60655fb972791f2a64', 'hex'),
     '2026-01-01 00:00:00+09', '2026-01-01 00:00:00+09')
ON CONFLICT DO NOTHING;
