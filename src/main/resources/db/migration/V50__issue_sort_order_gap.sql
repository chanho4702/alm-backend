-- 이슈 순서 번호 벌리기(ALM-2, issue/IssueRankGroups) — 번호 사이를 1024씩 띄워 두고 사이 값을 준다. 1..n으로 붙어 있으면 이동 한 번이
-- 수만 행을 고친다.
-- 모든 이슈에 같은 배수를 곱한다 — 칸반과 프로젝트 목록은 여러 스프린트를 (sort_order, issue_key)로 섞어 정렬하므로, 일부 그룹만
-- 벌리면 사용자가 손대지 않은 카드의 순서가 바뀐다.
-- 잠금은 행 단위(ROW EXCLUSIVE)라 읽기는 된다. 이슈 10만 건에 1분 안팎이다.
UPDATE issue SET sort_order = sort_order * 1024;
