-- 쿼리 리뷰: 테스트가 도는 동안 HTTP 요청 · 테스트마다 실행한 SQL 과 횟수 (com.prguard.query.QueryTrace)
ALTER TABLE test_runs ADD COLUMN queries JSONB;
