-- 두 글자 검색 인덱스(ALM-2) — "결제" 같은 두 글자 검색어는 pg_trgm(V42)이 걸러 주지 못한다(글자 셋이 있어야 조각이 나온다).
-- 10만 이슈에서 전 행의 lower(description)을 읽어 몇 초가 걸렸다.
--
-- 방식: 이슈 글(제목·설명·키)을 "이어진 두 글자" 배열로 풀어 곁테이블에 두고 GIN(배열 기본 연산자)으로 찾는다.
--   lower(col) LIKE '%ab%' 와 grams @> '{ab}' 는 정확히 같은 행을 고른다(두 글자일 때만). 조회 쪽은 TwoCharSearch.java.
--
-- 왜 issue에 식 인덱스를 걸지 않고 곁테이블인가: 보드 이동·랭크는 sort_order만 바꿔도 행 버전이 새로 생겨 issue의 모든 인덱스에
--   다시 들어간다. 식 인덱스면 드래그 한 번에 그룹 전체의 설명을 다시 쪼갠다. 곁테이블은 글이 실제로 바뀔 때만 고친다.
--
-- 권한: 확장이 필요 없다 — 함수·테이블·트리거는 다른 마이그레이션이 이미 쓰는 권한(테이블 소유자)으로 만들어진다.
--   테이블이 없는 환경(H2 테스트 등)에서는 애플리케이션이 예전 LIKE 조건으로 돌아간다.
--
-- 시간·잠금: 기존 행을 한 번 푼다 — 이슈 10만 건(설명 500자)에 1분 안팎. CREATE TRIGGER와 FK가 issue에 SHARE ROW EXCLUSIVE를 커밋까지
--   잡아 그동안 issue 쓰기는 기다리고 읽기는 된다. issue에 ACCESS EXCLUSIVE를 잡는 문장(ALTER TABLE issue 등)을 여기 넣지 않는다.

-- 이어진 두 글자의 집합. 홀수·짝수 자리에서 두 글자씩 잘라 합친다 — 글자마다 substr을 부르면 긴 본문에서 길이의 제곱으로 느려진다.
-- 구분자 chr(1)이 본문에 들어 있어도 조각이 짧아질 뿐이고(아래에서 버린다), 검색어는 앞뒤 공백·제어 문자를 잘라 낸 두 글자라 영향이 없다.
-- COLLATE "C": 원소 비교가 바이트 비교면 된다. 언어 정렬 규칙을 쓰면 인덱스 만들기가 몇 배 느리다.
CREATE FUNCTION alm_text_grams(source text) RETURNS text[]
    LANGUAGE plpgsql IMMUTABLE STRICT PARALLEL SAFE COST 5000 AS
$$
BEGIN
    RETURN ARRAY(
        SELECT DISTINCT gram COLLATE "C"
          FROM unnest(string_to_array(regexp_replace(source, '(..)', '\1' || chr(1), 'gs'), chr(1))
                   || string_to_array(regexp_replace(substr(source, 2), '(..)', '\1' || chr(1), 'gs'), chr(1))) AS gram
         WHERE char_length(gram) = 2);
END
$$;

CREATE FUNCTION alm_issue_text_gram_sync() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    INSERT INTO issue_text_gram (issue_id, title_grams, description_grams, key_grams)
    VALUES (NEW.id, alm_text_grams(lower(NEW.title)), alm_text_grams(lower(NEW.description)),
            alm_text_grams(lower(NEW.issue_key)))
    ON CONFLICT (issue_id) DO UPDATE
       SET title_grams = EXCLUDED.title_grams,
           description_grams = EXCLUDED.description_grams,
           key_grams = EXCLUDED.key_grams;
    RETURN NULL;
END
$$;

-- 트리거를 먼저 건다 — 이 잠금이 커밋까지 이어져, 아래 복사와 트리거 사이로 빠지는 쓰기가 없다
CREATE TRIGGER trg_issue_text_gram_insert
    AFTER INSERT ON issue
    FOR EACH ROW EXECUTE FUNCTION alm_issue_text_gram_sync();

-- Hibernate는 바뀌지 않은 컬럼도 UPDATE 문에 싣는다 — UPDATE OF 대신 값을 비교한다
CREATE TRIGGER trg_issue_text_gram_update
    AFTER UPDATE ON issue
    FOR EACH ROW
    WHEN (OLD.title IS DISTINCT FROM NEW.title
       OR OLD.description IS DISTINCT FROM NEW.description
       OR OLD.issue_key IS DISTINCT FROM NEW.issue_key)
    EXECUTE FUNCTION alm_issue_text_gram_sync();

-- CREATE TABLE AS는 병렬로 읽는다(INSERT ... SELECT는 아니다)
CREATE TABLE issue_text_gram AS
SELECT id                                                AS issue_id,
       alm_text_grams(lower(title)) COLLATE "C"          AS title_grams,
       alm_text_grams(lower(description)) COLLATE "C"    AS description_grams,
       alm_text_grams(lower(issue_key)) COLLATE "C"      AS key_grams
  FROM issue;

ALTER TABLE issue_text_gram
    ALTER COLUMN title_grams SET NOT NULL,
    ALTER COLUMN description_grams SET NOT NULL,
    ALTER COLUMN key_grams SET NOT NULL,
    ADD CONSTRAINT issue_text_gram_pkey PRIMARY KEY (issue_id),
    ADD CONSTRAINT issue_text_gram_issue_id_fkey FOREIGN KEY (issue_id) REFERENCES issue (id) ON DELETE CASCADE;

CREATE INDEX idx_issue_text_gram_title ON issue_text_gram USING gin (title_grams);
CREATE INDEX idx_issue_text_gram_description ON issue_text_gram USING gin (description_grams);
CREATE INDEX idx_issue_text_gram_key ON issue_text_gram USING gin (key_grams);

-- 흔한 글자쌍과 드문 글자쌍을 플래너가 처음부터 구별하게 한다
ANALYZE issue_text_gram;
