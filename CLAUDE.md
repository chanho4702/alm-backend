# alm-backend 작업 규약

루트 `C:/MSA_TEMPLATE/CLAUDE.md`를 먼저 따른다.

- Java 24 / Spring Boot 4 / Gradle Wrapper를 사용한다.
- REST 정본은 PostgreSQL이며 스키마 변경은 Flyway migration으로만 한다.
- 권한은 org-service gRPC의 `PROJECT` resource로 확인한다. 장애를 권한 없음으로 오인하지 않는다.
- Redis Streams 이벤트는 커밋 이후 발행하고 본문을 싣지 않는다.
- search-service용 gRPC(:9121)는 내부망 전용이며 호스트에 공개하지 않는다.
- 이슈 목록 API는 상한 없이 내주지 않는다 — 보드 2000건(`X-Total-Count`), 프로젝트 목록 5000건(초과 400), 검색 200건. 새 목록도 DB에서 자른다.
- 이슈 순서(`sort_order`)는 `issue/IssueRankGroups`로만 바꾼다 — 그룹을 엔티티로 올리지 않는다. 새 번호는 `IssueRankGroups.after(max)`. 번호는 크기만 뜻이 있다(1..n 아님). 여러 스프린트를 섞어 정렬하는 화면이 있으니 한 그룹만 다시 매기지 않는다.
- 두 글자 텍스트 검색은 `issue_text_gram`(V51, 트리거가 채움)을 탄다 — 이슈 글을 찾는 새 조건은 `issue/TwoCharSearch`를 함께 쓴다.
- 프로젝트·이슈 키는 불변이고, 갱신은 `expectedVersion` 충돌을 검증한다.
- 완료 전 `gradlew test`와 `gradlew bootJar`를 통과시킨다.
