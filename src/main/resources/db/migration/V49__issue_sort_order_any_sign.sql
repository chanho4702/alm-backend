-- 이슈 순서 번호는 크기만 뜻이 있다(ALM-2, issue/IssueRankGroups) — 맨 앞에 놓으면 0 이하가 될 수 있어 양수 제약을 뺀다.
-- ACCESS EXCLUSIVE 잠금이라 이 문장만 따로 커밋한다 — 다음 마이그레이션(V50·V51)이 도는 몇 분 동안 issue를 읽을 수 있어야 한다.
ALTER TABLE issue DROP CONSTRAINT ck_issue_sort_order_positive;
