<div align="center">

<picture><source media="(prefers-color-scheme: dark)" srcset="https://raw.githubusercontent.com/chanho4702/chanho4702/main/assets/brand/worktrack-wordmark-dark.svg"><img src="https://raw.githubusercontent.com/chanho4702/chanho4702/main/assets/brand/worktrack-wordmark-light.svg" alt="WorkTrack" height="56"></picture>

**이슈·스프린트 관리 — 프로젝트·이슈 정본 서비스**

<a href="https://github.com/chanho4702"><img src="https://img.shields.io/badge/part_of-Work-8FAEFF?style=flat-square&labelColor=121826" alt="part of Work"></a>
<img src="https://img.shields.io/badge/WorkTrack-backend-4F63D8?style=flat-square&labelColor=121826" alt="WorkTrack backend">

</div>

---

# alm-backend

[![CI](https://github.com/chanho4702/alm-backend/actions/workflows/ci.yml/badge.svg)](https://github.com/chanho4702/alm-backend/actions/workflows/ci.yml)
![Java](https://img.shields.io/badge/Java-24-ED8B00?logo=openjdk&logoColor=white)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.0.6-6DB33F?logo=springboot&logoColor=white)
![PostgreSQL](https://img.shields.io/badge/PostgreSQL-almdb-4169E1?logo=postgresql&logoColor=white)
![Redis Streams](https://img.shields.io/badge/Redis-Streams-DC382D?logo=redis&logoColor=white)

MSA_TEMPLATE의 **ALM 프로젝트·이슈 정본 서비스**다. PostgreSQL에 데이터를 저장하고,
org-service의 grant로 요청을 인가한다(프로젝트 권한과 전역 관리자 모두 — Keycloak 역할이 아니다). 변경 이벤트는 Redis Streams에 발행하며,
search-service는 내부 gRPC로 이슈 원문을 가져가 `alm-issue` 인덱스를 만든다.

전체 플랫폼 구성은 [infra-settings](https://github.com/chanho4702/infra-settings), 컨테이너
배포는 [infra README](https://github.com/chanho4702/infra-settings/blob/main/infra/README.md)를 참고한다.

지라 코어 대비 기능 갭 분석과 이 서비스에 필요한 계약 확장(스프린트 목표·기간, 완료 시 이관
대상, 상태 변경 이력·리포트 집계)은 alm-front `docs/roadmap/2026-08-28-core-feature-gap-requirements.md`에
정리돼 있다.

## 한눈에 보기

| 항목 | 내용 |
|---|---|
| 런타임 | Java 24 · Spring Boot 4.0.6 · Gradle |
| REST | `:9120` / dev `:19120` · `/api/alm/**` |
| 내부 gRPC | `:9121` / dev `:19121` · `AlmContentService` |
| 데이터 | PostgreSQL `almdb` · Flyway · 첨부 바이트는 MinIO(S3 호환, `ALM_S3_*`) — 끄면 로컬 파일 |
| 인증·인가 | auth-server RS256 JWT 검증 + org-service grant(`PROJECT` · 전역은 `GLOBAL`/`ADMIN`) |
| 이벤트 | Redis Streams `platform:events:v1` |

## 빠른 시작

JDK 24와 `common-proto`·`common-starter` 패키지(같은 태그 버전, 기본값은 `build.gradle`의
`commonProtoVersion` = `0.17.0`)가 필요하다. 발행본을 받으려면 `GITHUB_TOKEN`에 GitHub Packages
`read:packages` 권한을 설정한다.

```powershell
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-24'
$env:GITHUB_TOKEN = (gh auth token)

.\gradlew.bat test
.\gradlew.bat bootJar
.\gradlew.bat bootRun   # http://localhost:9120
```

실행에는 PostgreSQL `almdb`, Redis, auth-server JWKS, org-service gRPC가 필요하다.
백킹 서비스는 루트에서 다음과 같이 올릴 수 있다.

```powershell
docker compose -f ..\infra\keycloak\docker-compose.yml up -d postgres redis keycloak auth-server org-service
```

proto 변경을 발행 전에 먼저 검증할 때만 Maven Local을 사용한다(공유 아티팩트 버전은 하나다 — 브랜치 전용
proto를 만들지 않고, 변경은 platform-backend main에 올려 태그로 발행한다).

```powershell
cd ..\platform-backend
..gradlew.bat :common-proto:publishToMavenLocal :common-starter:publishToMavenLocal '-PprotoVersion=0.18.0-SNAPSHOT'

cd ..\alm-backend
.\gradlew.bat test '-PuseMavenLocal' '-PcommonProtoVersion=0.18.0-SNAPSHOT'
```

dev 오프셋 프로필은 `--args='--spring.profiles.active=dev'`를 붙인다. REST와 gRPC가 각각
`:19120`, `:19121`로 이동하고 Redis DB 1, dev auth/org 포트를 사용한다.

## API

모든 REST 엔드포인트는 Bearer JWT가 필요하며, 외부에서는 gateway-server를 통해 접근한다.

| 메서드 | 경로 | 필요 권한 | 설명 |
|---|---|---|---|
| `GET` | `/api/alm/projects` | 접근 가능한 프로젝트 | 프로젝트 목록 |
| `POST` | `/api/alm/projects` | 인증 | 프로젝트 생성, 생성자에게 ADMIN grant 부여 시도 |
| `GET` | `/api/alm/projects/{projectId}` | VIEW | 프로젝트 조회 |
| `PUT` | `/api/alm/projects/{projectId}` | ADMIN | 프로젝트 수정 |
| `DELETE` | `/api/alm/projects/{projectId}` | ADMIN | 휴지통으로 이동 — 그 안의 이슈는 조회·검색·AQL·쓰기 어디서도 닿지 않는다(404/결과 제외) |
| `GET` | `/api/alm/projects/statuses` | 접근 가능한 프로젝트 | 프로젝트별 해석된 상태 목록을 한 번에(`{ "<projectId>": [status…] }`, order 순) |
| `GET` | `/api/alm/projects/{projectId}/issues` | VIEW | 이슈 목록(보드 순서, 트리아지 대기열 제외). **5000건을 넘으면 400** — 본문을 만들기 전에 건수로 판단하고 검색 API를 안내한다 |
| `GET` | `/api/alm/boards/{boardId}/issues` | VIEW | 보드에 보이는 이슈 — 보드 순서로 최대 2000건, `X-Total-Count`=자르기 전 건수. 칸반은 14일 지난 완료를 뺀다. 아래 "보드 이슈의 크기 규칙" 절 |
| `POST` | `/api/alm/projects/{projectId}/issues` | EDIT | 이슈 생성(201). 선택 헤더 `Idempotency-Key`(1~128자 ASCII) — 같은 사용자·같은 키는 24시간 동안 처음 이슈를 200 + `Idempotency-Replayed: true`로 재응답, 첫 요청 처리 중이면 409 `같은 요청이 처리 중입니다`, Redis 장애 중엔 멱등 없이 생성 |
| `GET` | `/api/alm/issues/{issueId}` | VIEW | 이슈 조회 |
| `PUT` | `/api/alm/issues/{issueId}` | EDIT | 이슈 수정 — `details.resolution`(V6), `details.fixVersionId`(같은 프로젝트·보관 아님; V7). **전체 교체**다 — `status`·`sprintId`는 보드 이동·랭크와 version을 공유하지 않으므로 오래된 스냅샷으로 PUT하면 그 사이의 이동을 되돌릴 수 있다 |
| `POST` | `/api/alm/issues/{issueId}/clone` | 원본 VIEW + EDIT | 복제(201) — 제목 "복제: " 접두·타입·본문·우선순위·라벨·컴포넌트·상위만 복사, 처음 상태·스프린트 없음, 원본과 `clones` 링크 |
| `DELETE` | `/api/alm/sprints/{sprintId}` | ADMIN | 예정 스프린트 삭제(204) — 이슈는 원래 순서로 백로그 맨 위. 진행 중·완료는 409 |
| `GET` | `/api/alm/filters/shared` | 인증 | 남이 공유한 저장 필터(조직 전체, V28). 결과는 실행하는 사람 권한으로 걸러진다 |
| `GET` | `/api/alm/filters/{id}` | 인증 | 저장 필터 단건 — 내 것이거나 공유된 것(비공개 남의 것 404). 남의 공유 필터 수정·삭제는 403 |
| `POST` | `/api/alm/issues/bulk` | 행마다 EDIT | 일괄 편집 — 보낸 필드만, 행별 트랜잭션·행별 결과(`CONFLICT`면 `currentVersion`). 최대 200건. 아래 "일괄 편집" 절 |
| `GET` | `/api/alm/issues/search` | 접근 가능한 프로젝트 | 조건 검색·페이징(최대 200). 응답 `truncated`=뒤에 더 있음. 검색어의 `%`·`_`는 글자 그대로. `triage=true\|false`(2026-10-24) — 생략하면 조건 없음(옛 동작), `false`면 트리아지 대기열 밖만(보드·백로그 목록 — `total`도 서버가 맞춘다), `true`면 대기열(보류 포함)만. AQL `triage`와 같은 판정. `noSprint=true`면 스프린트 없는 이슈만(백로그; 생략·`false`는 조건 없음). `/issues/aggregate`도 같은 파라미터. 정렬 `sort=rank`는 보드·백로그 순서(sortOrder, key) — 기본 방향이 desc라 `dir=asc`를 함께 준다 |
| `GET` | `/api/alm/issues/aggregate` | 접근 가능한 프로젝트 | 조건 집계(GROUP BY) — 진행률·통계는 목록 대신 이것으로 센다 |
| `POST` | `/api/alm/issues/query` | 접근 가능한 프로젝트 | **AQL** 검색 — 아래 "AQL" 절 |
| `POST` | `/api/alm/issues/query/validate` | 인증 | AQL 문법 검사(에디터 실시간) |
| `GET` | `/api/alm/issues/query/fields` | 접근 가능한 프로젝트 | AQL 자동완성 사전(필드·별칭·연산자·값 후보) |
| `GET` | `/api/alm/me/filters` | 인증(본인) | 저장 필터 목록(이름 순) — 아래 "저장 필터" 절 |
| `POST` | `/api/alm/me/filters` | 인증(본인) | 저장 필터 생성(이름 중복 409, `kind=aql`이면 문법 검사) |
| `PUT` | `/api/alm/me/filters/{id}` | 인증(본인) | 저장 필터 수정(보낸 항목만) |
| `DELETE` | `/api/alm/me/filters/{id}` | 인증(본인) | 저장 필터 삭제 |
| `POST` | `/api/alm/issues/{issueId}/move` | EDIT | 보드 컬럼 이동·순서 변경 — 전환 규칙(조건·검증·후처리)과 해결 규칙을 탄다. 아래 "워크플로 엔진" 절 |
| `GET` | `/api/alm/issues/{issueId}/transitions` | VIEW | 가용 전환 — 조건까지 평가, 못 하는 것도 이유와 함께(`available`·`unavailableReason`·`screenFields`) |
| `POST` | `/api/alm/issues/{issueId}/transitions` | EDIT | 전환 실행 — 전환 화면 값(해결·담당자·수정 버전·마감일)과 코멘트를 한 요청으로. 조건·검증 거부는 400 |
| `POST` | `/api/alm/issues/{issueId}/rank` | EDIT | 백로그/스프린트 랭크 이동 |
| `DELETE` | `/api/alm/issues/{issueId}` | EDIT | 이슈 삭제 |
| `GET` | `/api/alm/projects/{projectId}/versions` | VIEW | 버전 목록 |
| `POST` | `/api/alm/projects/{projectId}/versions` | EDIT | 버전 생성(이름은 프로젝트 안에서 유일, 중복 409) |
| `PUT` | `/api/alm/versions/{versionId}` | EDIT | 버전 수정(`expectedVersion`, 날짜 역전 400) |
| `POST` | `/api/alm/versions/{versionId}/release` | EDIT | 릴리스 — `moveUnresolvedToVersionId`로 미완료 이관(선택). 완료 판정은 서버 워크플로(complete 분류)이고 `doneStatuses`는 무시한다(deprecated) |
| `POST` | `/api/alm/versions/{versionId}/archive` | EDIT | 보관 |
| `DELETE` | `/api/alm/versions/{versionId}` | EDIT | 삭제(달린 이슈의 `fixVersionId`를 비운다) |
| `POST` | `/api/alm/issues/{issueId}/attachments` | EDIT | 첨부 올리기(multipart `file`, 최대 `ALM_MAX_ATTACHMENT_MB`=20) |
| `GET` | `/api/alm/issues/{issueId}/attachments` | VIEW | 첨부 목록 |
| `GET` | `/api/alm/attachments/{id}` | VIEW | 내려받기(attachment 처분, nosniff) |
| `GET` | `/api/alm/attachments/{id}/inline` | VIEW | 인라인(래스터 이미지만) |
| `DELETE` | `/api/alm/attachments/{id}` | EDIT | 삭제(오브젝트는 커밋 뒤 정리) |
| `GET` | `/api/alm/projects/{projectId}/changes` | VIEW | 변경 이력(리포트 원천) — `field`·`sprintId`·`since`(포함)·`until`(배타)·`limit`(기본·최대 20000). 넘으면 최신 쪽만 남기고 `X-Result-Truncated: true` |
| `GET` | `/api/alm/projects/{projectId}/links` | VIEW | 프로젝트의 이슈 링크 묶음 `[{id, sourceId, targetId, type}]` — 출발이나 도착이 이 프로젝트, id 순 최대 10000건, `X-Total-Count`는 자르기 전 건수. 한쪽이라도 보관된 이슈면 빠진다. 다른 프로젝트 이슈는 id만 나온다 |
| `GET` | `/api/alm/issues/{issueId}/links` | VIEW | 이슈 링크 — 반대편 프로젝트를 볼 수 없으면 `restricted: true`이고 `other`는 키·타입·상태만(제목 "볼 수 없는 이슈") |
| `POST` | `/api/alm/issues/{issueId}/links` | 원본 EDIT + 대상 VIEW | 이슈 연결 |
| `DELETE` | `/api/alm/comments/{id}`, `/api/alm/worklogs/{id}` | 작성자(지금 VIEW) 또는 프로젝트 ADMIN | 댓글·워크로그 삭제. 댓글 수정은 작성자(지금 VIEW)만 |
| `POST` | `/api/alm/projects/{projectId}/issues/import` | EDIT | CSV 가져오기 — 최대 5000건, 본문 20MB(`platform.alm.import.max-body-size`, 넘으면 413) |
| `PUT` | `/api/alm/issues/{issueId}/flag` | EDIT | 플래그(막힘) 켜기·끄기 — version 불변. 아래 "계획 필드·플래그" 절 |
| `GET` | `/api/alm/projects/{projectId}/estimation/summary`, `/reports/velocity` | VIEW | 추정 합계·속도(포인트·시간·건수) |
| `GET`·`POST`·`PUT`·`DELETE` | `/api/alm/views/**`, `/api/alm/me/views`, `/api/alm/projects/{projectId}/views` | 범위별 | 저장된 보기(V31) — 아래 "저장된 보기" 절 |
| `GET`·`PUT`·`POST` | `/api/alm/projects/{projectId}/triage/**`, `/api/alm/issues/{issueId}/triage/**` | VIEW·EDIT·ADMIN | 트리아지(V35) — 아래 "트리아지" 절 |
| `GET`·`POST`·`PUT`·`DELETE` | `/api/alm/projects/{projectId}/automation/**`, `/api/alm/automation/rules/**` | ADMIN | 자동화 규칙(V36·V37) — 아래 "자동화 규칙" 절 |
| `GET` | `/api/alm/projects/{projectId}/sprints` | VIEW | 스프린트 목록 |
| `POST` | `/api/alm/projects/{projectId}/sprints` | EDIT | 스프린트 생성(`Sprint N` 자동 명명) |
| `GET` | `/api/alm/sprints/{sprintId}` | VIEW | 스프린트 단건 |
| `PUT` | `/api/alm/sprints/{sprintId}` | EDIT | 계획 메타 수정(이름·목표·예정 기간, `expectedVersion`) |
| `POST` | `/api/alm/sprints/{sprintId}/start` | EDIT | 스프린트 시작(프로젝트당 1개) |
| `POST` | `/api/alm/sprints/{sprintId}/complete` | EDIT | 스프린트 완료, 미완료 이슈는 지정 스프린트(`moveUnfinishedToSprintId`) · 방향(`moveUnfinishedTo` backlog·next) · 계획 설정 기본값 순으로. 응답에 `carryOver`(V39) — 아래 "사이클" 절 |
| `GET` | `/api/alm/projects/{projectId}/stream` | VIEW | 실시간 무효화 신호(SSE) — 아래 "실시간 동기화" 절 |
| `GET`·`PUT` | `/api/alm/projects/{projectId}/planning-settings` | VIEW·ADMIN | 사이클(스프린트 자동화)·추정 척도(V39) — 아래 "사이클"·"추정 척도" 절 |
| `GET` | `/api/alm/notifications/inbox` | 인증(본인) | 알림 인박스 — 커서·필터(V40). 아래 "알림 인박스" 절 |
| `POST`·`DELETE` | `/api/alm/notifications/{id}/snooze`, `POST /{id}/archive`·`/{id}/unarchive`, `POST /api/alm/notifications/bulk` | 인증(본인) | 미루기·보관·일괄 처리(V40) |
| `GET`·`PUT` | `/api/alm/projects/{projectId}/settings/repositories` | VIEW·ADMIN | 프로젝트 저장소 등록(V41, 통째 교체·최대 20) — 아래 "개발 기록" 절 |
| `GET`·`PUT` | `/api/alm/projects/{projectId}/settings/development` | VIEW·ADMIN | 프로젝트 개발 설정(V43) — `{projectId, branchPrefix, version}`. PUT `{branchPrefix, expectedVersion}`(어긋나면 409). 아래 "이슈 키·브랜치 이름 규칙" |
| `POST` | `/api/alm/dev/commits` | 키마다 대상 프로젝트 EDIT | 커밋 수집·이슈 연결(V41, 최대 500건, 멱등) |
| `GET` | `/api/alm/issues/{issueId}/development` | VIEW | 이슈 개발 정보 — 커밋(최신 순)·PR·요약 |
| `GET` | `/api/alm/projects/{projectId}/commits` | VIEW | 프로젝트 최근 커밋(`cursor`·`limit` 기본 50·최대 100) |

### 상태 아이콘 (V20)

상태를 색만으로 구분하면 색각 이상·흑백 인쇄에서 정보가 사라진다. `status_def.icon`이 프론트
아이콘 맵의 lucide 키를 담고, 화면은 아이콘 모양과 상태 이름을 늘 함께 쓴다.

- `GET/POST/PUT /api/alm/settings/statuses`의 `icon`은 **저장된 원본**이다 — 빈 문자열은 "미지정"이라는
  유효한 값이고 레지스트리 편집기가 그대로 보여야 한다. `PUT`에서 `icon`을 아예 보내지 않으면 안 바꾸고,
  빈 문자열을 보내면 미지정으로 되돌린다.
- 워크플로 본문(`GET /api/alm/projects/{id}/settings`, `GET/PUT /api/alm/settings/schemes/{id}`)의
  `body.statuses[].icon`은 **해석된 값**이다 — 미지정이면 카테고리 의미별 기본
  (`new`=`circle`, `active`=`refresh-cw`, `complete`=`circle-check`)으로 폴백해 내려간다.
  `kind`·`color`와 마찬가지로 읽기 전용 파생값이라 저장되지 않는다.
- 기본 3종 시드: `todo`=`circle`, `inprogress`=`loader-circle`, `done`=`circle-check`.

### 아바타 — org-service로 이관 (V21)

프로필 사진은 더 이상 여기 없다. 아바타는 ALM만의 것이 아니라 위키·보드가 함께 보는 값이고
사용자 디렉터리(`GET /api/org/members`)도 org-service에 있어서, 2026-09-05에 정본을
org-service `member_profile`(V7)로 옮겼다. `user_preference`의 `avatar_key`·`avatar_updated_at`은
**V21에서 제거**했고 `GET /api/alm/me/preferences` 응답에도 `avatarUrl`이 없다.

| 옮기기 전 (ALM) | 옮긴 뒤 (org-service) |
|---|---|
| `PUT/DELETE /api/alm/me/avatar` | `PUT/DELETE /api/org/me/avatar` |
| `GET /api/alm/users/{userId}/avatar` | `GET /api/org/members/{memberId}/avatar` |
| `GET /api/alm/users/avatars` | 없음 — `GET /api/org/members`가 항목마다 `avatarUrl`을 싣는다 |
| `GET /api/alm/me/preferences`의 `avatarUrl` | `GET /api/org/me`의 `avatarUrl` |

기존 오브젝트(`alm-attachments` 버킷의 `avatars/...`)는 **옮기지 않았다** — 개발 단계라 재업로드가
싸고, 남은 바이트는 버킷에서 손으로 지운다.

`AttachmentStorage`의 키 지정 저장(`store(..., key)`)·`requireSafeKey`·`defaultBucket()`은 남겨 두었다.
첨부 자체가 쓰지는 않지만 저장소 계약의 일부이고 `AttachmentStorageKeyTest`가 지키고 있다.

프로젝트 키와 이슈 키는 생성 후 바뀌지 않는다. 프로젝트·이슈 수정 요청에는
`expectedVersion`이 필요하며, 현재 버전과 다르면 `409 Conflict`를 반환한다.

이슈는 부모·마감일·예상 시간·라벨·정렬 순서를 저장한다. 생성/수정 요청에서는 확장값을
`details`로 묶는다. `PUT`에서 `details`를 생략하면 V1 클라이언트로 간주해 기존 확장값을
보존하며, 객체를 보내면 nullable 필드를 `null`로 명시적으로 해제할 수 있다.

```json
{
  "title": "로그인 오류",
  "description": "OIDC callback 실패",
  "type": "BUG",
  "status": "todo",
  "priority": "HIGH",
  "assigneeId": 2,
  "details": {
    "parentId": null,
    "dueDate": "2026-08-20",
    "estimateHours": 3.5,
    "labels": ["security", "backend"]
  },
  "expectedVersion": 2
}
```

스프린트는 프로젝트 안에서 `Sprint N`으로 자동 명명하며(이름을 보내면 그 값을 쓴다),
`PLANNED → ACTIVE → DONE`으로만 움직인다. 진행 중인 스프린트는 프로젝트당 하나뿐이고, 이 규칙은
애플리케이션 검사와 함께 부분 unique 인덱스가 최종 판정한다. 완료 시 미완료 이슈는 백로그 맨 뒤로
돌아가며(또는 `moveUnfinishedToSprintId`), **무엇을 완료로 볼지는 서버가 정한다** — 프로젝트 워크플로에서
상태 분류 `kind=complete`인 상태다(V11부터 스킴이 서버에 있다). 요청의 `doneStatuses`는 옛 클라이언트 호환으로
받기만 하고 쓰지 않는다(2026-10-18 감사 A-18 — 낡은 목록이 완료 이슈를 다음 스프린트로 옮겨 번다운을 오염시켰다).

순서는 두 종류의 그룹으로 관리한다 — 보드 컬럼(프로젝트+스프린트+상태)과 랭크 그룹
(프로젝트+스프린트, 상태 무관)이다. `move`는 컬럼 안에서, `rank`는 랭크 그룹 안에서 `beforeId`
앞에 놓는다. 번호 사이를 1024씩 띄워 두고 사이 값을 줘서 옮긴 이슈 말고는 거의 고치지 않는다 — 응답의 `order`는
**크기 비교로만** 쓴다(빈 번호·0·음수가 있다). 자리가 모자라 다른 이슈를 밀 때는 프로젝트 전체의 순서를 지킨다 — 칸반과
프로젝트 목록은 여러 스프린트를 같은 번호로 섞어 정렬한다. 그룹을 엔티티로 올리지 않는다(`issue/IssueRankGroups`). `beforeId`가 대상 그룹에
없으면 오류가 아니라 맨 뒤다 — 드래그 도중 다른 사용자가 그 이슈를 옮겼을 수 있고, 화면은 이동 후
항상 재조회한다. 두 연산 모두 프로젝트 행을 잠그고 한 트랜잭션에서 끝내며, 순서는 사용자가 편집
폼에서 보고 있던 값이 아니므로 `version`을 올리지 않는다(드래그가 남의 저장을 409로 만들지 않는다).

계층 깊이는 제한하지 않는다(확정 결정 — 하위의 하위 허용). 부모는 같은 프로젝트에 있어야 하고, 자기 자신이나
자기 자손을 부모로 지정하면 400("상위 항목이 순환합니다" — 재귀 CTE 한 번으로 검사)이다. 부모 삭제 시 자식의
`parentId`는 해제된다. `order`는 응답에만
포함되는 서버 관리 값이며 생성 시 프로젝트 내 다음 번호로 발급한다. 재정렬은 별도 API로
제공하기 전까지 일반 수정 요청으로 바꿀 수 없다.

## 일괄 편집 — `POST /api/alm/issues/bulk`

이슈 N개(최대 200)에 같은 필드 변경을 한 요청으로 적용한다. 행마다 자기 트랜잭션에서 단건 `PUT`과 같은 경로
(권한·보관 가드·전이 규칙·스프린트/버전 검증·변경 이력·알림·이벤트)를 타므로 일부만 성공할 수 있고, 응답은 항상
200 + 행별 결과다(요청 자체가 잘못되면 400: 빈 `items`, 중복 이슈, 바꿀 내용 없음).

```json
{
  "items": [{ "issueId": 101, "expectedVersion": 3 }, { "issueId": 102 }],
  "changes": { "status": "inprogress", "assigneeId": null, "addLabels": ["urgent"], "removeLabels": ["old"] }
}
```

- `changes`는 **키를 보낸 필드만** 바꾼다: `status`·`priority`(null이면 그대로), `assigneeId`·`sprintId`·`fixVersionId`
  (null이면 해제 — 미지정·백로그·없음), `addLabels`·`removeLabels`(뺀 뒤 더한다).
- `expectedVersion`이 서버 버전과 다르면 그 행만 `CONFLICT`. 생략하면 행을 처리하는 순간 읽은 버전으로 저장한다
  (읽은 뒤 잠그기 전에 누가 고쳤으면 역시 `CONFLICT` — 덮어쓰지 않는다).

```json
{
  "updated": 1, "failed": 1,
  "results": [
    { "issueId": 101, "key": "ALM-7", "ok": true, "code": "OK", "error": null, "currentVersion": null, "issue": { "...": "IssueResponse" } },
    { "issueId": 102, "key": "ALM-8", "ok": false, "code": "CONFLICT", "error": "다른 사용자가 먼저 이슈를 수정했습니다. 현재 5, 요청 4", "currentVersion": 5, "issue": null }
  ]
}
```

`code`: `OK`·`CONFLICT`·`FORBIDDEN`·`NOT_FOUND`·`INVALID`(규칙 위반·없는 상태 등)·`UNAVAILABLE`(권한 서비스 불능)·`ERROR`.
볼 수 없는 프로젝트의 이슈·없는 이슈는 `key`가 null이다.

## 워크플로 엔진 — 해결 규칙·전환·조건·검증·후처리 (2026-10-24)

상태가 바뀌는 **모든 경로**(`PUT /issues/{id}`, `POST /issues/{id}/move`, `POST /issues/bulk`, `POST /issues/{id}/transitions`,
스킴 변경에 따른 이관)가 같은 규칙을 탄다 — `workflow/WorkflowEngine`(전환 고르기·조건·검증·후처리)과
`issue/ResolutionRule`(해결). 규칙은 스킴/커스텀 본문(JSON) 안에 있어 **마이그레이션이 없다**(V29 백필만).

### 해결(resolution) 규칙 — 서버가 정본

| 상황 | 결과 |
|---|---|
| 완료 의미(kind=complete) 상태로 **들어감** | 해결 = 기본값(`DONE`, 전환 후처리 `setResolution`이 있으면 그 값), 해결일 = 지금 |
| 완료에서 **나감** | 해결·해결일 비움 |
| 완료 안에서 해결을 다른 값으로 지정 | 그 값. 해결일은 처음 해결한 시각 그대로 |
| 완료 안에서 해결을 `null`로 지정 | 기본값(`DONE`) — 완료 이슈는 해결이 비지 않는다 |
| 완료가 아닌 상태에 해결을 지정 | **400** `완료된 이슈에만 해결을 설정할 수 있습니다` |
| 완료 상태로 **생성** | 해결 = `DONE` |

"지정"의 판정: `PUT`은 화면이 들고 있던 값을 그대로 다시 보내므로(REST 어댑터가 현재 값을 실어 보낸다)
**`details.resolution`이 서버의 현재 값과 다를 때만** 지정으로 본다. 그래서 완료 → 할 일로 되돌리며 옛 `DONE`을
그대로 실어 보내도 거부하지 않고 비운다. 보드 이동·일괄 편집은 해결을 지정하지 않는다. 프론트 목업
`applyResolutionRule`(`mock/rules.ts`)과 같은 규칙이고, REST 어댑터 주석("기본값·해제 규칙은 프론트 몫",
`store/api/issues.ts`)은 이제 틀리다 — 프론트는 값을 보내기만 하면 된다.

### V29 해결 백필

`V29__resolution_backfill.sql` — 완료 의미 상태(`status_def → status_category.kind = 'complete'`, 레지스트리에 없는
옛 id는 `done`만)인데 해결이 빈 이슈(보관 포함)를 `DONE`으로 채운다. 해결일은 **현재 상태로 들어온 마지막 상태
변경 시각**(`issue_change_log`, `field='STATUS' AND to_value = 현재 상태`), 이력이 없으면 `updated_at`. `updated_at`은
건드리지 않는다. 반대 방향(완료가 아닌데 해결이 남은 이슈)은 바꾸지 않는다 — 그런 이슈는 다음 상태 변경 때 규칙이 비운다.

운영 반영 전 영향 건수(같은 술어):

```sql
SELECT count(*) FROM issue i
WHERE i.resolution IS NULL
  AND (EXISTS (SELECT 1 FROM status_def d JOIN status_category c ON c.id = d.category_id
               WHERE d.id = i.status AND c.kind = 'complete')
       OR (i.status = 'done' AND NOT EXISTS (SELECT 1 FROM status_def d WHERE d.id = i.status)));
```

### 가용 전환 — `GET /api/alm/issues/{issueId}/transitions` (VIEW)

지금 상태에서 갈 수 있는 전환. 조건 때문에 못 하는 전환도 **숨기지 않고** `available: false` + 이유를 준다.
편집 권한이 없거나 보관된 프로젝트면 전부 `available: false`(이유는 403 문구). 자기 자신으로 가는 전환은 뺀다.
전환 목록이 빈 워크플로(= 모든 상태 ↔ 모든 상태, 지라 기본 워크플로와 같은 뜻)는 다른 모든 상태로 가는 암묵 전환
(`id = "implicit:<상태 id>"`, `isGlobal: true`)을 준다. 지라 `getTransitions`의 `isGlobal`·`isAvailable`·`hasScreen`과 같은 뜻.

```json
{
  "issueId": 1024, "status": "inprogress", "version": 3, "typeWorkflow": false,
  "transitions": [
    { "id": "t-done", "name": "끝내기", "to": "done", "toName": "완료", "toKind": "complete", "toIcon": "check-circle",
      "isGlobal": false, "available": false, "unavailableReason": "담당자만 이 전환을 할 수 있습니다",
      "hasScreen": true, "screenFields": ["resolution", "comment", "dueDate"],
      "requiredFields": ["dueDate"], "missingFields": ["dueDate"] },
    { "id": "t-reset", "name": "처음으로", "to": "todo", "toName": "할 일", "toKind": "new", "toIcon": "circle",
      "isGlobal": true, "available": true, "unavailableReason": null,
      "hasScreen": false, "screenFields": [], "requiredFields": [], "missingFields": [] }
  ]
}
```

- `name`: 전환 이름, 비어 있으면 대상 상태 이름. `requiredFields`: 전환 검증 필드, `missingFields`: 그중 지금 빈 것
  (화면 칸으로 채우지 않으면 실행이 400). `typeWorkflow`: 이슈 타입별 워크플로가 적용됐는가.

### 전환 실행 — `POST /api/alm/issues/{issueId}/transitions` (EDIT)

```json
{
  "transitionId": "t-done",
  "expectedVersion": 3,
  "fields": { "resolution": "WONT_DO", "dueDate": "2026-11-01" },
  "comment": "범위에서 뺍니다"
}
```

- 응답은 `IssueResponse`(저장 후). 한 트랜잭션: 조건 → 화면 값 반영 → 검증 → 상태 + 해결 규칙 → 후처리 → 코멘트.
- `fields`는 **그 전환의 `screenFields`에 있는 칸만**(키를 보낸 것만 바뀐다): `resolution`(null이면 기본값),
  `assigneeId`·`fixVersionId`·`dueDate`(null이면 해제). 화면에 없는 칸 → 400 `이 전환 화면에 없는 칸입니다: 담당자`,
  화면에 `comment`가 없는데 코멘트 → 400.
- `expectedVersion`은 선택 — 주면 어긋날 때 409. 버전은 편집 폼이 보는 값(담당자·수정 버전·마감일)이 바뀐 때만 오른다
  (상태·해결만 바뀐 전환은 보드 이동처럼 그대로).
- 거부: 없는 전환 400 `없는 전환입니다: x`, 지금 상태에서 못 하는 전환 400 `지금 상태(할 일)에서는 할 수 없는 전환입니다: 끝내기`,
  조건·검증 미충족 400(아래 문구), 프로젝트 권한 없음 403, org 불능 503.
- **A4 결정(권장안 채택)**: 완료로 옮길 때 창은 **전환 화면이 설정된 전환에서만** 띄운다. 화면 없는 전환·보드 이동은 창 없이
  해결 `DONE`이 자동으로 붙는다(지라 기본 `hasScreen: false`와 같다).

### 전환 규칙 — 스킴/커스텀 본문 `transitions[]`

```json
{ "id": "t-done", "name": "끝내기", "from": ["inprogress"], "to": "done",
  "conditions":    [{ "type": "assignee" }, { "type": "role", "role": "ADMIN" }, { "type": "subtasksDone" }],
  "validators":    ["dueDate", "fixVersion"],
  "screenFields":  ["resolution", "comment", "assignee", "fixVersion", "dueDate"],
  "postFunctions": [{ "type": "assignToActor" }, { "type": "setResolution", "value": "WONT_DO" }],
  "appearance":    { "type": "complete", "color": "success", "line": "solid", "tags": ["승인"] } }
```

| 항목 | 값 | 미충족·거부 문구(400) |
|---|---|---|
| 조건 `assignee` | 실행자 = 담당자 | `담당자만 이 전환을 할 수 있습니다` |
| 조건 `role` | `ADMIN`·`EDIT` — org-service `PROJECT` 판정(gRPC, 불능이면 503) | `프로젝트 관리자만 이 전환을 할 수 있습니다` |
| 조건 `subtasksDone` | 하위 이슈(보관 제외)가 모두 완료 의미 | `완료되지 않은 하위 이슈가 N개 있습니다` |
| 검증 | `description`·`assignee`·`labels`·`components`·`parent`·`sprint`·`dueDate`·`fixVersion`·`estimate`·`startDate`·`storyPoints`(2026-11-01) | `마감일은 필수입니다`(생성 필수 검사와 같은 문구) |
| 화면 칸 | `resolution`(완료로 가는 전환만)·`comment`·`assignee`·`fixVersion`·`dueDate` | — |
| 후처리 | `assignToActor`(담당자 = 실행자)·`clearAssignee`·`setResolution`(완료로 가는 전환만, 기본 해결 값) | — |

- **선 표시 `appearance`(2026-12-12, 전부 선택)**: 워크플로 그림에서 이 전환의 선을 어떻게 보일지다. 전환 가능 여부·해결 처리에는
  쓰지 않는다. `type` = `forward`·`complete`·`back`·`reopen`·`hold`·`cancel`, `color` = `neutral`·`info`·`success`·`warning`·`danger`,
  `line` = `solid`·`dashed`·`dotted`, `tags` = 3개까지·각 20자(앞뒤 공백은 떼고, 빈 값·중복은 400). 비운 값은 `null`로 돌아오고
  화면이 출발·도착 상태의 의미로 정한다(자동). 전부 비면 `appearance` 자체가 `null`이다.
- 조건·검증 거부는 **400**이다(403은 권한 없음에만 — 2026-10-24 사용자 결정, 기획 §7-9).
- 전환 id 없이 상태만 오는 경로(PUT·move·bulk)는 같은 대상으로 가는 전환 중 **조건을 충족하는 첫 번째**를 쓰고,
  하나도 못 하면 첫 후보의 이유로 거부한다. 정의되지 않은 이동은 예전 문구 `할 일에서 완료로 옮길 수 없습니다`.
- **상태를 지우며 저장(2026-10-24)**: 스킴·커스텀 본문 저장은 검증 **전에** 이번 저장에서 지운 상태(지금 저장본에는 있고 새 본문에는
  없는 것)의 잔여 참조를 서버가 덜어낸다 — 대상이 그 상태인 전환은 통째로, 출발 목록에서는 그 상태만(출발을 전부 잃은 전환은 통째로,
  원래 전역 전환은 그대로), 타입별 워크플로 상태 목록·배치에서도. 조건·검증·화면·후처리는 보존한다. 프론트 `pruneWorkflowRefs`와 같은
  규칙이라 API를 직접 부르는 쪽도 400을 맞지 않는다. **처음부터 없던 id(오타)는 덜지 않는다** — 그대로 400(`전환의 대상 상태가 워크플로에
  없습니다`)이라 클라이언트 버그가 조용히 숨지 않는다. 덜어낸 결과가 규칙을 어기면(예: 타입 워크플로의 유일한 진행 중 상태를 지움) 여전히 400.
- 저장 검증(스킴/커스텀 저장 400): 대상·출발 상태가 워크플로에 있어야 하고, 위 어휘만, 같은 전환 id 중복 금지,
  `assignToActor`+`clearAssignee` 동시 금지. 해결 해제는 내장 규칙이라 후처리로 두지 않는다.

### 이슈 타입별 워크플로 — 본문 `workflowsByType` (C5)

```json
"workflowsByType": {
  "bug": { "statuses": ["todo", "review", "done"], "transitions": [] }
}
```

- 타입 키가 없으면 프로젝트 기본 워크플로(폴백). 키는 레지스트리 타입 id 그대로(`fieldsByType`과 같은 규칙).
- `statuses`는 프로젝트 `statuses`의 **부분집합**(비면 전부) — 상태 정의는 프로젝트 목록 하나뿐이라 보드 열·완료 판정·
  리포트는 지금처럼 그 목록을 본다. 부분집합도 의미(할 일/진행 중/완료)마다 상태가 하나 이상 있어야 한다.
- `transitions`: `null`(생략)이면 프로젝트 전환 중 이 상태들 사이의 것만, `[]`이면 모두 허용, 목록이면 그것.
- 생성: 기본 상태는 그 타입 워크플로의 첫 '할 일' 상태. 그 워크플로에 없는 상태를 보내면 400
  `이 이슈 타입의 워크플로에 없는 상태입니다: 진행 중`.
- **타입 변경 매핑**: 새 타입 워크플로에 지금 상태가 없을 때 — 화면이 대상 상태를 골라 `status`로 보내면 그 값(전환 규칙은
  적용하지 않는다, 이관이다), 지금 상태를 그대로 보내면 서버가 **같은 카테고리의 첫 상태 → 같은 의미의 첫 상태 → 첫 상태**로
  옮긴다(설정 변경 이관과 같은 규칙). 해결 규칙은 함께 적용된다.
- 스킴/커스텀 저장으로 타입 워크플로가 바뀌면 그 타입의 이슈 중 새 워크플로에 없는 상태의 이슈를 같은 규칙으로 이관한다.

### 보드 열 매핑 — `columns_json` (C4)

`GET/PUT /api/alm/boards/{id}` 응답에 세 필드가 더해졌다(기존 `columns`는 그대로):

```json
{
  "columnMode": "mapped",
  "columns": [{ "id": "col-1a2b3c4d", "status": "inprogress", "name": "진행", "statuses": ["inprogress", "review"], "wipLimit": 3 }],
  "resolvedColumns": [{ "id": "col-1a2b3c4d", "name": "진행", "statuses": ["inprogress", "review"], "wipLimit": 3 },
                      { "id": "col-9f8e7d6c", "name": "끝", "statuses": ["done"], "wipLimit": null }],
  "unmappedStatuses": ["todo"]
}
```

- `columnMode: "status"`(구 형식): 열 = 상태 1:1, `columns`는 예전처럼 상태별 이름·WIP 덮어쓰기만. `resolvedColumns`는 워크플로
  상태 전부를 order 순으로(id = 상태 id), `unmappedStatuses`는 빈 목록.
- `columnMode: "mapped"`: `PUT`의 `columns`에 **`statuses[]`가 하나라도 있으면** 매핑 형식이고 모든 열에 있어야 한다.
  열 하나에 여러 상태, 상태는 한 열에만(`상태 하나는 한 열에만 넣을 수 있습니다: done`), 없는 상태 400. 열 `id`는 비우면 서버가
  붙인다. 어느 열에도 없는 상태는 `unmappedStatuses`이고 **그 상태의 이슈는 `GET /boards/{id}/issues`에 나오지 않는다**.
  워크플로에서 빠진 상태는 읽을 때 열에서 뺀다. 구 형식으로 되돌리려면 `statuses` 없는 열 목록을 보낸다.
- 열에 놓을 때의 대상 상태(기획 C4 "가용 전환 중 첫 번째")는 화면이 고른다 — 열의 `statuses` 중 `GET .../transitions`에서
  `available`인 첫 번째로 `move`를 부른다.

### 보드 이슈의 크기 규칙 — `GET /boards/{id}/issues`

- **칸반 14일 규칙**: 완료 분류(kind=complete) 상태이면서 해결일(없으면 수정 시각)이 14일보다 오래된 이슈는 빠진다(지라 칸반
  기본 동작). 지운 것이 아니다 — 검색·AQL에는 그대로 나온다. 스크럼(활성 스프린트)에는 이 규칙이 없다.
- **상한 2000**: 두 종류 모두 보드 순서(sortOrder, key)로 앞 2000건만 읽는다. 본문은 예전 그대로 배열이고, 자르기 전 건수를
  `X-Total-Count` 헤더로 준다(칸반은 14일 규칙을 적용한 뒤의 수). 헤더 값이 본문 길이보다 크면 잘린 것이다.

### 도메인 이벤트(서비스 내부)

`event/domain/` — `IssueCreatedEvent`·`IssueUpdatedEvent`(`changedFields`)·`IssueTransitionedEvent`(`fromStatus`·`toStatus`·
`fromKind`·`toKind`·`transitionId`·`actorId`·`at`)를 Spring `ApplicationEventPublisher`로 변경 트랜잭션 **안**에서 낸다.
커밋된 것에만 반응하려면 `@TransactionalEventListener(phase = AFTER_COMMIT)`(DB를 다시 쓰면 `REQUIRES_NEW`). 자동화 규칙
엔진이 여기에 붙는다. 실시간 스트림(아래)을 위해 2026-10-24에 `IssueDeletedEvent`(`archived` — 삭제·보관)·`IssueRestoredEvent`
(보관 해제)·`IssueRankedEvent`(필드 변경 없이 순서만 바뀐 이동·랭크)·`SprintChangedEvent`(created·updated·started·completed·deleted)가
더해졌고 `IssueCreatedEvent`·`IssueUpdatedEvent`에 변경 뒤 `version`이 붙었다. 새 이벤트는 자동화 트리거가 아니다. 서비스 간 이벤트는 그대로 아웃박스(V26) → Redis Streams다. 스킴 변경 이관은 사용자의 전환이 아니라
발행하지 않는다.

## AQL — 조건을 조합하는 이슈 질의어

JQL의 구조(필드 연산자 값 · AND/OR/NOT · 괄호 · IN · `~` · 상대 날짜 · ORDER BY)를 따르되 **한국어 필드
별칭**을 받는다. 실행은 DB(JPA Criteria)로 하고 OpenSearch를 쓰지 않는다. 파서는 손으로 짠 재귀 하강이며
(`search/aql/`), **프론트 `store/aql/`가 같은 문법·같은 AST를 만든다** — 아래 AST JSON이 그 계약이다.

### 문법

```
query   := clause? ("ORDER BY" order ("," order)*)?
clause  := term (("AND" | "OR") term)*          -- AND가 OR보다 강하게 묶인다
term    := "NOT" term | "(" clause ")" | cond
cond    := field op value
         | field ("IN" | "NOT IN") "(" value ("," value)* ")"
         | field ("IS" | "IS NOT") "EMPTY"
op      := "=" | "!=" | "~" | "!~" | "<" | "<=" | ">" | ">="
value   := string | number | ident | function
order   := field ("ASC" | "DESC")?
```

- 키워드와 필드명·별칭은 **대소문자를 가리지 않는다**. 방향을 안 쓰면 `ASC`다.
- 공백·특수문자가 있는 값은 따옴표로 감싼다(`"진행 중"`). 낱말 전체가 수일 때만 숫자로 읽으므로
  `2026-09-06`·`-7d`는 낱말이다.
- 빈 질의는 전체 + 기본 정렬(`updated DESC`)이다. 정렬은 언제나 `id ASC`로 마무리해 페이지가 흔들리지 않는다.
- 상대 날짜는 `-7d` `+2w` `-1M` `+1y`(일/주/월/년), 함수는 `now()` `startOfDay(±n)` `endOfDay(±n)`
  `startOfWeek(±n)` `endOfWeek(±n)` `startOfMonth(±n)` `endOfMonth(±n)` `startOfYear(±n)` `endOfYear(±n)`.
  경계는 **Asia/Seoul** 기준이고 주의 시작은 월요일이다.

### 필드

| 필드 | 별칭 | 타입 | 값 |
|---|---|---|---|
| `project` | 프로젝트 | enum | 키(`ALM`) 또는 이름 |
| `key` | 키 | text | `ALM-12`. `~`로 부분 일치 |
| `type` | 타입, 유형 | enum | 레지스트리 id 또는 이름(작업/스토리/버그/에픽/하위 작업) |
| `status` | 상태 | enum | 상태 id 또는 이름 |
| `statusCategory` | 상태분류 | enum | `new`/`active`/`complete` 또는 할 일/진행 중/완료 |
| `priority` | 우선순위 | enum(순서) | id 또는 이름. `priority >= high`는 "high 이상으로 중요" |
| `assignee` | 담당자, 담당 | user | 이름·이메일·local-part·숫자 id·`currentUser()`·`EMPTY` |
| `reporter` | 보고자 | user | 위와 같음(`EMPTY`는 없다 — 보고자는 항상 있다) |
| `labels` | 라벨 | multi | `labels IN ("a","b")`, `labels = a`, `IS EMPTY` |
| `component` | 컴포넌트 | multi | 이름 또는 id |
| `sprint` | 스프린트 | enum | 이름·id, `EMPTY`(백로그), `openSprints()` |
| `fixVersion` | 수정버전, 버전 | enum | 이름 또는 id, `EMPTY` |
| `resolution` | 해결 | enum | `DONE`/`WONT_DO`/`DUPLICATE`/`CANNOT_REPRODUCE`(완료·하지않음·중복·재현불가), `EMPTY`(미해결) |
| `parent` | 상위, 상위항목 | key | `ALM-3` 또는 id, `EMPTY` |
| `created` / `updated` / `due` | 생성일 / 수정일 / 마감일 | date | 절대·상대·함수 |
| `resolved` | 해결일 | date | 절대·상대·함수, `EMPTY`(미해결). 해결 사유가 **처음** 붙은 시각(V23) |
| `estimate` | 예상시간 | number | 시간(h) |
| `text` | 텍스트, 내용 | text | `~`만 — 제목+설명 |
| `summary` | 요약, 제목 | text | `~` 포함, `=` 정확(대소문자 무시) |
| `archived` | 보관 | bool | 기본 false. `archived = true`로 보관함 검색 |

정렬 가능: `created` `updated` `due` `resolved` `priority` `key` `status` `summary` `assignee` `estimate`.
`key`는 문자열이 아니라 프로젝트+이슈 번호로 센다(`ALM-9`가 `ALM-10`보다 앞).

### 항상 걸리는 세 가지

1. **접근 범위** — 볼 수 있는 프로젝트 조건을 언제나 AND로 더한다. 못 보는 프로젝트는 이름조차 풀리지
   않는다(`프로젝트를 찾을 수 없습니다`).
2. **보관 제외 기본** — `archived`를 한 번도 쓰지 않은 질의는 보관된 이슈를 뺀다. 쓰면 그 조건이 대신한다.
3. **부정 연산자는 빈 값을 제외** — `!=`·`NOT IN`·`!~`는 JQL 그대로다. `assignee != 2`에 담당자
   미지정 이슈는 **안 들어간다**. 넣으려면 `assignee != 2 OR assignee IS EMPTY`로 명시한다.
   집합 여집합인 `NOT (…)`은 다르다 — `NOT labels = backend`는 라벨 없는 이슈를 **포함**한다.
   JQL도 필드 연산자와 `NOT` 연산자를 이렇게 가르고, 여기도 그대로 따른다.

### 이름을 id로 푸는 규칙

- 상태·타입·우선순위는 설정 레지스트리, 프로젝트는 키/이름, 컴포넌트·스프린트·버전은 이름이다.
  이름이 **여럿에 맞으면 전부**를 IN으로 넓힌다(컴포넌트·스프린트·버전 이름은 프로젝트 안에서만 유일하다).
- **사람 이름은 프로젝트 조건과 무관하게** 푼다. 부분 일치는 하지 않는다 — 정확한 표시 이름, 이메일,
  이메일 local-part, 숫자 id, `currentUser()`(JWT `sub`)만 본다. 같은 이름이 둘이면 IN으로 넓힌다.
- org에는 **표시 이름으로 찾는 창구가 없고**(`LookupMembers`는 이메일과 local-part만 본다) 전원을 훑는
  창구도 없다. 그래서 표시 이름은 이슈에 실제로 등장하는 담당자·보고자 id를 `GetMembers`로 읽어 그 안에서
  맞춘다. 이슈에 한 번도 안 나온 사람은 어차피 검색 결과에도 없다.
- 못 찾으면 400이다(빈 결과가 아니다). org를 못 읽었으면 **503**이다 — "그런 사람 없다"로 바꿔 말하지 않는다.

### 오류 계약

문법·해석 오류는 **400**이고 공통 `{"error"}`에 두 값을 더한다.

```json
{ "error": "필드를 모릅니다: statuss", "position": 0, "expected": [] }
```

- `position`은 0부터 세는 입력 오프셋이다 — 프론트 에디터가 그 자리에 밑줄을 긋는다. **틀린 것을 가리킨다**:
  모르는 필드는 필드 자리(`statuss = done` → 0), 못 쓰는 연산자는 연산자 자리(`priority ~ high` → 9),
  값 형식 오류는 값 자리(`due > yesterday` → 6).
- `expected`는 그 자리에 올 수 있었던 것이고, 모르면 빈 배열이다.
- 대표 문구: `연산자를 모릅니다: ==` · `값이 필요합니다` · `괄호를 닫아야 합니다` ·
  `따옴표를 닫아야 합니다` · `필드를 모릅니다: …` · `'~'는 텍스트 필드에만 쓸 수 있습니다 (priority)` ·
  `'>'는 날짜·숫자 필드에만 쓸 수 있습니다 (status)` · `날짜 형식이 아닙니다: yesterday` ·
  `상태를 모릅니다: …` · `사용자를 찾을 수 없습니다: …` · `정렬할 수 없는 필드입니다: project`.

### AST JSON — 프론트와의 계약

`POST /api/alm/issues/query/validate`가 `ast`로 돌려주는 모양이다. 프론트 `store/aql/parser.ts`가
같은 입력에 **글자까지 같은 JSON**을 만들어야 한다(서버 쪽 기준은 `AqlParserTest`).

두 가지가 규칙이다.

1. **필드는 쓴 그대로 담는다.** 별칭(`상태`→`status`)·소문자 정규화는 해석 단계가 한다 — 파서는 필드 표를
   몰라도 된다.
2. **같은 종류의 이항 연산자는 평탄화한다.** `a AND b AND c`는 자식 셋인 `and` 하나이고, 자식이 하나면
   감싸지 않는다.

노드는 `and`/`or`(`children`) · `not`(`child`) · `compare`(`field`,`operator`,`value`) ·
`in`(`field`,`negated`,`values`) · `empty`(`field`,`negated`)이고, 값은
`{"type":"string"|"ident"|"number","value":…}` 또는 `{"type":"function","name":…,"args":[…]}`다.

벡터 1 — `status = "진행 중" AND assignee = currentUser()`

```json
{
  "where": {
    "kind": "and",
    "children": [
      {"kind": "compare", "field": "status", "operator": "=", "value": {"type": "string", "value": "진행 중"}},
      {"kind": "compare", "field": "assignee", "operator": "=", "value": {"type": "function", "name": "currentUser", "args": []}}
    ]
  },
  "orderBy": []
}
```

벡터 2 — `project = ALM AND (priority >= high OR due <= +3d) ORDER BY due ASC, priority DESC`

```json
{
  "where": {
    "kind": "and",
    "children": [
      {"kind": "compare", "field": "project", "operator": "=", "value": {"type": "ident", "value": "ALM"}},
      {
        "kind": "or",
        "children": [
          {"kind": "compare", "field": "priority", "operator": ">=", "value": {"type": "ident", "value": "high"}},
          {"kind": "compare", "field": "due", "operator": "<=", "value": {"type": "ident", "value": "+3d"}}
        ]
      }
    ]
  },
  "orderBy": [
    {"field": "due", "direction": "asc"},
    {"field": "priority", "direction": "desc"}
  ]
}
```

`in`·`empty`·`not`이 섞인 나머지 벡터(§6 3~7번)의 AST는 `AqlParserTest`에 문자열 그대로 박혀 있다.

### 요청·응답

```jsonc
// POST /api/alm/issues/query
{ "aql": "project = ALM AND status != 완료 ORDER BY due ASC", "page": 0, "size": 50 }
// → 기존 검색과 같은 이슈 shape + echoedAql (size는 최대 200)
{ "items": [ /* IssueResponse */ ], "page": 0, "size": 50, "total": 12,
  "echoedAql": "project = ALM AND status != 완료 ORDER BY due ASC" }

// POST /api/alm/issues/query/validate  → 문법·필드·연산자만 본다(값이 실재하는지는 실행 때 확인)
{ "aql": "상태 = 완료 ORDER BY due" }
{ "ok": true, "fields": ["status", "due"], "ast": { /* 위 shape */ } }
{ "ok": false, "error": "괄호를 닫아야 합니다", "position": 14, "expected": [")"] }

// GET /api/alm/issues/query/fields  → 자동완성 사전
{ "fields": [ { "name": "status", "aliases": ["상태"], "kind": "ENUM",
                "operators": ["=", "!=", "IN", "NOT IN"], "sortable": true, "emptyAllowed": false,
                "values": [ { "id": "inprogress", "name": "진행 중" } ] } ],
  "functions": [ { "name": "currentUser", "signature": "currentUser()",
                   "fields": ["assignee", "reporter"], "description": "지금 로그인한 사람" } ],
  "keywords": ["AND", "OR", "NOT", "IN", "NOT IN", "IS", "IS NOT", "EMPTY", "ORDER BY", "ASC", "DESC"] }
```

사용자 후보는 사전에 넣지 않는다 — 프론트가 `/api/org/members`로 따로 받는다.

### 질의 상한

되돌아오지 않는 재귀와 무한정 큰 질의를 파서 앞에서 막는다 — 안 막으면 `((((…`가 `StackOverflowError`로
터져 500이 된다.

| 상한 | 값 | 걸리면 |
|---|---|---|
| AQL 문자열 | 4000자 | 400 `AQL은 4000자 이하여야 합니다`(요청 검증이라 `position` 없음) |
| 중첩 깊이(괄호·`NOT`) | 50단계 | 400 `너무 깊게 중첩됐습니다 (최대 50단계)` |
| 절 개수 | 200개 | 400 `조건이 너무 많습니다 (최대 200개)` |
| 페이지 크기 | 200 | 넘기면 200으로 깎는다 |

`~` 검색에서 사용자가 친 `%`와 `_`는 **글자 그대로**다. LIKE 와일드카드로 새지 않게 이스케이프하므로
`text ~ "%"`가 전체를 매치하지 않고 `_`가 아무 한 글자로 번지지 않는다.

### 텍스트 검색 인덱스

`text`(서버 검색)와 AQL `~`는 대소문자를 무시한 부분일치다. 길이마다 타는 인덱스가 다르고 결과의 뜻은 같다.

| 검색어 | 인덱스 |
|---|---|
| 세 글자 이상 | `pg_trgm` GIN(V42) — 확장을 못 만드는 DB에서는 건너뛰고 순차 스캔 |
| 두 글자 | `issue_text_gram`(V51) — 이어진 두 글자 배열 + GIN. 확장이 필요 없다. 조건은 `issue/TwoCharSearch` |
| 한 글자 | 없음(순차 스캔) |

`issue_text_gram`은 트리거가 채운다 — 이슈 생성과 제목·설명이 실제로 바뀐 수정에서만 돈다(보드 이동·랭크에는 안 돈다).
애플리케이션은 이 테이블에 쓰지 않는다. V50(순서 번호 벌리기)·V51(기존 이슈 풀기)이 전 이슈를 한 번씩 돌아 이슈 10만 건이면 첫 기동이 몇 분 늦다. 그동안 이슈 읽기는 된다.

### 한계

- 해결일(`resolved`)은 **해결 사유가 처음 붙은 시각**이다. 사유를 다른 사유로 바꾸는 것(완료 → 중복)은
  다시 해결한 것이 아니라 시각을 건드리지 않고, 해결을 풀면 비워진다. V23 이전부터 해결돼 있던 이슈는
  마지막 수정 시각으로 백필했으므로 그만큼 근사치다.
- 비어 있을 수 있는 정렬 키(`resolved`·`due`·`assignee`·`estimate`)에서 빈 값이 앞에 오는지 뒤에 오는지는
  DB가 정한다 — AQL이 따로 고정하지 않는다.
- `validate`는 값을 해석하지 않는다. `status = 없는상태`는 검증을 통과하고 실행에서 400이 난다.
- 표시 이름 해석의 후보는 이슈에 등장하는 사용자 1000명까지다.
- 보관함 검색을 위해 `issue` 테이블을 읽기 전용 엔티티(`AqlIssueRow`)로 한 번 더 매핑한다.
  `Issue`에는 `@SQLRestriction("archived_at is null")`이 걸려 있어 Criteria가 보관된 행을 못 본다.

## 저장 필터

사이드바에 꽂아 두는 내 검색. 스마트 검색 문자열이거나 AQL이며 무엇을 저장했는지는 `kind`가 말한다.
정본은 서버(`saved_filter`, V24)이고 소유자 본인만 고친다. `shared`(V28, F-12)면 조직 전체가 보고 실행한다(결과는 보는 사람 권한).

| 메서드 | 경로 | 설명 |
|---|---|---|
| `GET` | `/api/alm/me/filters` | 내 필터 목록(이름 순) |
| `POST` | `/api/alm/me/filters` | 생성 — `{name, kind, query}` → 201 |
| `PUT` | `/api/alm/me/filters/{id}` | 수정 — `{name?, kind?, query?}`, 보낸 항목만 바뀐다 |
| `DELETE` | `/api/alm/me/filters/{id}` | 삭제 → 204 |

응답은 `{id, name, kind, query, createdAt, updatedAt}`이다(`ownerId`는 내보내지 않는다).

- **소유 격리**: 남의 필터를 지목하면 403이 아니라 **404**다 — 있다는 사실 자체를 알리지 않는다.
- **이름**: 1~60자, 한 사람 안에서 유일하다. 겹치면 409 `{"error": "같은 이름의 필터가 있습니다"}`.
  DB 유니크(`owner_id`, `name`)가 같은 문장으로 뒤를 받친다.
- **종류**: `smart` 또는 `aql`. 그 밖이면 400 `필터 종류는 smart 또는 aql입니다`.
- **질의**: 1~4000자. `kind`가 `aql`이면 저장할 때 문법을 검사해 틀리면 400
  `{error, position, expected}`로 거절한다(검색과 같은 오류 계약) — 못 여는 필터를 꽂아 두고 누를 때마다
  400을 보느니 저장을 막는다. 값 해석(그런 상태가 실재하는가)은 검색과 마찬가지로 실행할 때 한다.
  `kind`만 `aql`로 바꿔도 이미 저장돼 있던 문자열이 검사 대상이다.

## 계획 필드·플래그 (V30, 웨이브 D2·D3)

이슈 응답(`IssueResponse`)에 네 필드가 붙는다(뒤에 추가, 하위 호환).

| 필드 | 타입 | 뜻 |
|---|---|---|
| `startDate` | `"yyyy-MM-dd"` 또는 null | 시작일. 마감일보다 늦으면 400 `시작일은 마감일보다 늦을 수 없습니다`(DB CHECK가 뒤를 받친다) |
| `storyPoints` | number 또는 null | 스토리 포인트 0~9999, 소수 첫째 자리(0.5 가능) |
| `flagged` | boolean | 플래그(막힘) |
| `triageState` | `"PENDING"`·`"SNOOZED"` 또는 null | 트리아지 대기열(V35). 보류 시각이 지났으면 PENDING |

- **쓰는 길 — `planning`**: 생성·수정 요청에 `planning: {startDate?, storyPoints?}`. `details`("보내면 통째로 교체")와 달리
  **키를 보낸 것만** 바뀐다(생략=그대로, null=비우기) — 이 필드를 모르는 옛 클라이언트의 저장이 값을 지우지 않는다.
  필드 구성(스킴 `fields`)에 `startDate`·`storyPoints`가 추가돼 15종이다(필수로 걸면 생성 때 `시작일은 필수입니다`).
- **플래그 — `PUT /api/alm/issues/{id}/flag`** `{flagged: true, comment?: "이유"}` → 이슈. EDIT. **version을 올리지 않는다**
  (보드 이동과 같은 규칙 — 보드에서 플래그를 켰다고 열어 둔 편집 폼이 409가 되지 않는다. PUT 본문에 없는 값이라 오래된
  폼 저장이 되돌리지도 않는다). 이유를 주면 `플래그 추가: …` 코멘트가 남는다. 일괄 편집 `changes.flagged`도 된다.
- **AQL**: `startDate`(별칭 `시작일`, DATE), `storyPoints`(`스토리포인트`·`포인트`, NUMBER), `flagged`(`플래그`·`막힘`, BOOL),
  `triage`(`트리아지`, BOOL — 대기열 이슈), `hasCommits`(`커밋있음`·`커밋`, BOOL — V41 커밋 연결이 하나라도 있는가, EXISTS라 커밋 수만큼 행이 불지 않는다, 2026-11-01).
  시작일·포인트는 `IS EMPTY`·정렬 가능. 자동완성 사전(`/query/fields`)에 그대로 실린다
  — 프론트 목업 평가기도 같은 필드를 더한다.

```json
POST /api/alm/projects/7/issues
{ "title": "로그인 개선", "details": { "dueDate": "2026-11-10" },
  "planning": { "startDate": "2026-11-01", "storyPoints": 3 } }
```

### 추정 합계·속도

| 메서드 | 경로 | 권한 | 설명 |
|---|---|---|---|
| `GET` | `/api/alm/projects/{projectId}/estimation/summary` | VIEW | 진행 중·예정 스프린트(번호 순) + 백로그의 합계. 트리아지 대기열은 빠진다 |
| `GET` | `/api/alm/projects/{projectId}/reports/velocity?unit=points&limit=7` | VIEW | 최근 완료 스프린트의 속도(`unit` = points 기본·hours·count, `limit` 최대 20) |

```json
{ "projectId": 7, "groups": [
  { "sprintId": 12, "name": "Sprint 3", "state": "ACTIVE", "issueCount": 8, "completedCount": 3,
    "storyPoints": 21, "completedStoryPoints": 8, "unestimatedCount": 2, "estimateHours": 30.5, "completedEstimateHours": 10 },
  { "sprintId": null, "name": "백로그", "state": null, "issueCount": 14 } ] }

{ "projectId": 7, "unit": "points", "average": 17.5,
  "sprints": [ { "sprintId": 11, "name": "Sprint 2", "completedAt": "2026-10-20T09:00:00Z", "committed": 24, "completed": 18 } ] }
```

- 완료 판정은 서버 워크플로의 완료 의미(complete)다. `committed` = 완료 시점 범위(완료분 + 스프린트 완료 처리로 그 순간 이월된
  이슈 — 이력 시각이 `completedAt`과 같은 것). 값은 **지금의 추정치**로 센다(추정 변경 이력은 남기지 않는다). 번다운은 지금처럼
  프론트가 변경 이력으로 그리고, 포인트 기준은 이슈 응답의 `storyPoints`로 고른다.

## 저장된 보기 (V31, 웨이브 D1)

필터(스마트·AQL) + 표시 옵션을 이름 붙여 저장한다. 공유 모델은 저장 필터(F-12)와 같은 결 — **질의와 표시 옵션만** 공유하고
결과는 여는 사람이 자기 권한으로 다시 실행한다. 다른 점은 공유 범위가 조직 전체가 아니라 **프로젝트**(Linear 팀 보기)라는 것.

| 메서드 | 경로 | 권한 | 설명 |
|---|---|---|---|
| `GET` | `/api/alm/me/views?projectId=` | 인증 | 내 개인 보기(프로젝트 지정 시 그 프로젝트 것만) |
| `GET` | `/api/alm/projects/{projectId}/views` | VIEW | 프로젝트 공유 보기(먼저) + 그 프로젝트의 내 개인 보기, 각각 이름 순 |
| `GET` | `/api/alm/views/{id}` | 내 것 또는 프로젝트 VIEW | 단건. 그 밖은 404 |
| `POST` | `/api/alm/views` | personal: 인증(프로젝트 지정 시 VIEW) / project: EDIT | 만들기 → 201 |
| `PUT` | `/api/alm/views/{id}` | 만든 사람(공유면 지금 EDIT) 또는 프로젝트 ADMIN | 보낸 항목만, `expectedVersion` 필수(어긋나면 409). `clearFilter: true`로 필터 지우기 |
| `DELETE` | `/api/alm/views/{id}` | 같음 | 204 |

```json
{ "id": 31, "name": "막힌 이슈", "scope": "project", "projectId": 7, "ownerId": 42, "mine": true, "canEdit": true,
  "layout": "board", "filter": { "kind": "aql", "query": "flagged = true" },
  "display": { "groupBy": "assignee", "subGroupBy": "none", "orderBy": "storyPoints", "orderDirection": "desc",
               "properties": ["key", "status", "assignee", "storyPoints"], "showSubIssues": true, "showEmptyGroups": false },
  "version": 1, "createdAt": "2026-10-24T09:00:00Z", "updatedAt": "2026-10-24T09:00:00Z" }
```

- `scope`: `personal`(만든 사람만, 남이 지목하면 404) · `project`(그 프로젝트 VIEW 모두). 프로젝트는 만든 뒤 바꾸지 않는다.
  볼 수 있는 남의 공유 보기를 고치면 403, 공유 보기를 비공개로 돌리는 것은 만든 사람만.
- 표시 옵션은 닫힌 어휘다 — `groupBy`/`subGroupBy`: none·status·assignee·priority·sprint·epic·label·type·component·fixVersion
  (하위 그룹은 그룹과 달라야 한다), `orderBy`: manual·priority·status·updated·created·due·startDate·storyPoints·estimate·title·key,
  `properties`: key·type·status·priority·assignee·reporter·labels·components·sprint·fixVersion·due·startDate·storyPoints·estimate·
  flagged·parent·created·updated. 모르는 값은 400, 비운 항목은 기본값으로 채워 **항상 전부 있는 모양**으로 응답한다.
- `layout`: list·board. 필터 규칙은 저장 필터와 같다(`kind` smart·aql, aql은 저장 때 문법 검사 → 400 `{error, position, expected}`).

## 트리아지 (V35)

Linear식 대기열 — 일반 워크플로 **밖**에서 새로 들어온 이슈를 받는다. 새 상태 분류를 만들지 않는다(kind 3개 고정) — 대기열은
`issue.triage_state`이고 그동안 상태는 워크플로 첫 '할 일'이다.

**들어오는 길(정의)**: ① 트리아지를 켠 프로젝트에서 **편집 권한이 없는 열람자**가 만든 이슈(`EXTERNAL`) — 트리아지가 꺼져 있으면
예전처럼 403, ② 편집자가 생성 요청에 `triage: true`를 주거나 기존 이슈를 `POST /issues/{id}/triage`로 보낸 이슈(`MANUAL`).
대기열 이슈는 스프린트에 들어가지 않고 **보드·백로그(`/projects/{id}/issues`)·추정 합계에서 빠진다**. 검색·AQL에는 나온다(`triage = true`).
API·가져오기(CSV)로 만든 이슈는 일반 생성이다(편집 권한 기준). 이메일 수신 경로는 아직 없다.

| 메서드 | 경로 | 권한 | 설명 |
|---|---|---|---|
| `GET` | `/api/alm/projects/{projectId}/triage/settings` | VIEW | `{projectId, enabled, pending, snoozed}` |
| `PUT` | `/api/alm/projects/{projectId}/triage/settings` | ADMIN | `{enabled}` — 꺼도 남은 대기열은 처리할 수 있다 |
| `GET` | `/api/alm/projects/{projectId}/triage?state=pending` | VIEW | 대기열(들어온 순서), 이슈 배열. `state` = pending(기본)·snoozed·all |
| `POST` | `/api/alm/issues/{issueId}/triage` | EDIT | 대기열로 보내기(완료된 이슈는 400, 스프린트에서 빠진다) |
| `POST` | `/api/alm/issues/{issueId}/triage/accept` | EDIT | `{status?, assigneeId?, priority?, comment?}` — 지정 상태(기본 첫 '할 일')로 백로그 끝. 완료 의미 상태로는 400 |
| `POST` | `/api/alm/issues/{issueId}/triage/duplicate` | EDIT(+원본 VIEW) | `{duplicateOfIssueId, comment?}` — "중복" 링크 + 해결 DUPLICATE + 첫 완료 상태 |
| `POST` | `/api/alm/issues/{issueId}/triage/decline` | EDIT | `{comment?}` — 해결 WONT_DO("하지 않음") + 첫 완료 상태 |
| `POST` | `/api/alm/issues/{issueId}/triage/snooze` | EDIT | `{until}` — 미래, 최대 1년. 지나면 다시 PENDING |

대기열에 없는 이슈를 처리하면 400 `트리아지 대기열에 없는 이슈입니다`. 권한 서비스 불능은 대기열로 새지 않고 503이다.

## 자동화 규칙 (V36·V37)

프로젝트 단위 "트리거 → 조건(AQL) → 액션"(지라 Automation 패턴). 관리·이력 조회는 **프로젝트 ADMIN**만.

| 메서드 | 경로 | 설명 |
|---|---|---|
| `GET`·`POST` | `/api/alm/projects/{projectId}/automation/rules` | 목록(만든 순) / 만들기 → 201 (프로젝트당 100개) |
| `GET`·`PUT`·`DELETE` | `/api/alm/automation/rules/{ruleId}` | 단건 / 통째로 고치기(`expectedVersion`, 어긋나면 409) / 지우기(이력도) |
| `GET` | `/api/alm/automation/rules/{ruleId}/runs?limit=50` | 규칙의 최근 실행(최신 순, 최대 200) |
| `GET` | `/api/alm/projects/{projectId}/automation/runs?limit=50` | 프로젝트 감사 로그 |

```json
{ "name": "끝나면 막힘 해제", "enabled": true, "allowRuleTrigger": false,
  "trigger": { "type": "ISSUE_TRANSITIONED", "fromStatuses": [], "toStatuses": ["done"] },
  "condition": "flagged = true",
  "actions": [ { "type": "SET_FIELD", "field": "flagged", "value": false },
               { "type": "COMMENT", "body": "완료되어 플래그를 내렸습니다" },
               { "type": "NOTIFY", "recipients": ["assignee"], "userIds": [7], "message": "완료 처리됐습니다" } ] }
```

응답은 위 항목 + `id, projectId, disabledReason, actorId, createdBy, nextRunAt, lastRunAt, consecutiveFailures, version, createdAt, updatedAt`.
실행 이력 한 줄: `{id, ruleId, projectId, issueId, issueKey, triggerType, outcome, depth, actionsRun, message, startedAt, finishedAt}` —
`outcome`은 SUCCESS·FAILED·LOOP_BLOCKED·RATE_LIMITED. 조건에 안 맞아 건너뛴 실행은 남기지 않는다. 보존 30일.

- **트리거**: `ISSUE_CREATED` · `ISSUE_TRANSITIONED`(`fromStatuses`/`toStatuses`, 비우면 아무 상태) · `FIELD_CHANGED`(`fields` 하나 이상 —
  title·description·type·status·priority·assignee·parent·sprint·dueDate·startDate·storyPoints·estimate·resolution·fixVersion·labels·
  components·flagged·triage) · `SCHEDULED`(`cron`, 서울 시각, 5필드 또는 6필드, **5분보다 자주 불가**, 조건 AQL 필수 = 대상 검색, 회차당 100건) ·
  `COMMIT_LINKED`(커밋이 이슈에 **새로** 이어졌을 때 — 받을 항목 없음, 재전송으로는 안 깨어난다. V41).
- **액션**(최대 10개): `SET_FIELD`(priority·dueDate·startDate·storyPoints·flagged) · `ASSIGN`(`assignee`: reporter·unassigned·user+`userId`) ·
  `COMMENT`(`body`) · `TRANSITION`(`toStatus` — 워크플로 엔진의 전환 실행을 그대로 탄다: 실행 주체로 평가한 가용 전환 중 도착 상태가 같은 첫 전환, 조건·검증·해결 규칙·후처리 포함. 갈 수 없으면 그 이유로 FAILED) · `LABELS`(`add`/`remove`) · `NOTIFY`(`recipients` assignee·reporter·watchers + `userIds`,
  `message` 200자 이하 → 인앱 알림 `type: AUTOMATION`, `detail`=문장, 메일 없음). 모르는 종류·필드·상태·우선순위는 저장 때 400.
- **실행 주체**: 마지막으로 저장한 사람(`actorId`). 액션은 **사람과 같은 서비스 경로**(권한·워크플로 전환 규칙·검증·이력·알림·이벤트)를
  그 사람 권한으로 탄다 — 권한을 잃으면 실행이 FAILED로 남는다(fail-closed). 조건 AQL도 그 사람이 볼 수 있는 범위에서만 맞는다.
- **안전장치**: ① 규칙이 만든 변경은 기본적으로 다른 규칙을 깨우지 않는다(`allowRuleTrigger: true`인 규칙만) ② 연쇄 깊이 3단계
  (`platform.alm.automation.max-depth`) ③ 같은 연쇄 안 같은 (규칙, 이슈)는 한 번(핑퐁 차단) — ②③은 LOOP_BLOCKED로 남는다
  ④ 규칙당 분당 30회(`rate-per-minute`) — 넘으면 RATE_LIMITED + 자동 비활성 ⑤ 연속 5회 실패(`max-failures`) — 자동 비활성(권한 서비스
  불능 503은 규칙 잘못이 아니라 세지 않는다) ⑥ 한 실행의 액션은 한 트랜잭션(하나라도 실패하면 전부 되돌림) ⑦ 실행은 커밋 뒤
  별도 스레드 풀(2개, 대기열 500 — 가득 차면 FAILED로 남김)이라 사람의 요청을 기다리게 하지 않는다. 자동으로 꺼진 규칙은 `disabledReason`이 있고,
  켜서 저장하면 지워진다. 예약 회차는 조건부 UPDATE로 한 노드만 돈다.
- 트리거는 같은 프로세스 안의 도메인 이벤트(`event/domain`: `IssueCreatedEvent`·`IssueUpdatedEvent(changedFields)`·`IssueTransitionedEvent`,
  커밋 뒤 `@TransactionalEventListener`)에 붙는다. Redis Streams 이벤트(아웃박스)와 별개다.

## 실시간 동기화 — 프로젝트 SSE 스트림 (2026-10-24, Linear식)

보드·백로그·목록을 열어 둔 사람에게 남의 변경을 바로 알린다. **무효화 신호만** 보낸다 — 무엇이(id·종류) 어느 version으로 바뀌었는지.
본문(제목·설명·필드 값)은 싣지 않는다. 받는 쪽이 REST로 다시 읽고, 그 REST가 권한을 거른다.

`GET /api/alm/projects/{projectId}/stream` (VIEW — 없으면 403, 휴지통·없는 프로젝트 404, org 불능 503. 판정은 스트림을 열기 **전**이고
오류 본문은 `Accept: text/event-stream`이어도 `{"error"}` JSON이다). EventSource는 Authorization 헤더를 못 실으니 프론트는 fetch
스트리밍으로 붙는다(agent-service 사무실 스트림과 같은 방식).

```text
retry:3000
:connected

id:1729760000000-0          ← 연결 시점의 스트림 위치(없으면 id 줄 없음)
event:ready
data:{"projectId":7,"replayed":0,"reset":false,"heartbeatSeconds":15}

id:1729760001234-0
event:issue
data:{"type":"issue.updated","projectId":7,"issueId":123,"issueKey":"ALM-12","version":5,"changedFields":["assignee","storyPoints"],"actorId":42,"at":"2026-10-24T03:00:01.234Z"}

id:1729760002000-0
event:issue
data:{"type":"issue.transitioned","projectId":7,"issueId":123,"issueKey":"ALM-12","version":6,"changedFields":["status","resolution"],"actorId":42,"at":"…"}

id:1729760003000-0
event:issue
data:{"type":"issue.ranked","projectId":7,"issueId":124,"issueKey":"ALM-13","sprintId":12,"version":3,"actorId":42,"at":"…"}

id:1729760004000-0
event:sprint
data:{"type":"sprint.completed","projectId":7,"sprintId":12,"version":3,"actorId":42,"at":"…"}

:hb                          ← heartbeat(주석 줄, 15초)
```

| `type` | 언제 | 받는 쪽이 할 일 |
|---|---|---|
| `issue.created` · `issue.restored` | 생성(단건·CSV·복제·트리아지) · 보관 해제 | `GET /issues/{id}` 또는 목록 재조회 |
| `issue.updated` | 필드 변경(`changedFields` — 어휘는 `IssueDomainEventPublisher.CHANGED_FIELDS`). 플래그·보드 이동처럼 version을 올리지 않는 변경도 있다. 커밋 연결(V41)은 `changedFields: ["development"]`(이 어휘 밖, version 불변) | 들고 있는 version보다 크거나 `changedFields`가 화면에 걸리면 재조회 |
| `issue.transitioned` | 상태가 바뀐 변경(`changedFields`에 status) — 한 변경 = 한 신호 | 보드 열 재배치 |
| `issue.ranked` | 필드 변경 없이 순서만(같은 열 재정렬·같은 스프린트/백로그 안 랭크). `sprintId`(null=백로그) 그룹 전체가 다시 매겨졌다 | 그 그룹 순서 재조회 |
| `issue.deleted` · `issue.archived` | 삭제 · 보관함으로(version 없음) | 화면에서 뺀다 |
| `sprint.created`·`updated`·`started`·`completed`·`deleted` | 스프린트 수명주기. 완료·삭제가 옮긴 이슈는 이슈마다 신호를 내지 않는다 | 스프린트 목록 + 보드·백로그 재조회 |
| `reset` (`{projectId, reason: gap·overflow}`) | 이어 줄 수 없다(재생 창 밖·저장소 초기화·형식 아닌 id) 또는 느린 소비자 대기열이 넘쳤다 | 화면 전체 재조회 |
| `revoked` (`{projectId}`) | 5분마다 VIEW를 다시 보는데 잃었다 → 보낸 뒤 닫는다(org 불능이면 판정 보류) | 스트림 재연결 안 함, 화면 갱신 |

- `actorId`는 변경한 사람이다(사이클 자동 생성은 0). 자기 변경 메아리는 받는 쪽이 거른다. 커밋된 변경만 흐른다(롤백·400·409는 신호 없음).
- **재연결**: 마지막으로 받은 `id`를 `Last-Event-ID` 헤더(또는 `?lastEventId=`)로 보내면 그 다음부터 **그 프로젝트 신호만** 재생하고
  `ready.replayed`에 수를 싣는다. 재생 창은 스트림 MAXLEN(근사 10000건, 전 프로젝트 합)이고 한 번에 훑는 상한은 1000건 — 넘으면 `reset`.
  연결은 30분이면 서버가 닫는다(새 토큰으로 재연결 — 권한도 그때 다시 본다).
- **상한**: 사용자당 5개, 노드당 500개 — 넘으면 429 `{"error"}`(`Retry-After: 30`). 구독자별 대기열 100건 — 넘치면 대기열을 `reset` 하나로
  바꾼다. 한 번의 전송이 20초 넘게 끝나지 않으면(TCP 창이 찬 클라이언트) heartbeat 틱이 끊고 자리를 돌려준다. 전송은 구독자별 직렬 가상 스레드라
  느린 구독자 하나가 다른 구독자를 막지 않는다.

**노드 간 팬아웃 — Redis Streams 전용 스트림 `alm:realtime:v1`.** compose의 alm-backend는 지금 1노드(`container_name`)지만, 늘려도 맞게 만든다:
커밋 뒤(`AFTER_COMMIT`) 단일 발행 스레드가 XADD(MAXLEN ~10000) → 노드마다 마지막으로 본 id부터 XREAD BLOCK(소비 그룹 없음 — 모든 노드가 모든
신호를 받는다) → 자기 구독자에게. 근거:
1. 확정 결정이 "서비스 간 이벤트는 Redis Streams"다 — 새 브로커·pub/sub을 들이지 않는다.
2. pub/sub은 끊긴 사이 신호가 사라지지만 Streams는 엔트리 id가 **노드와 무관한 단일 순서**라 SSE `id`로 그대로 쓰고, 재연결이 다른 노드로
   가도 XRANGE로 이어 준다.
3. 기존 아웃박스 스트림(`platform:events:v1`)은 쓰지 않는다 — 1초 폴링·재시도를 거치는 정본 이벤트(검색 색인)라 화면 지연이 길고, 신호 어휘
   (changedFields·순위·스프린트)가 proto `EventEnvelope`에 없다. 화면 전용 어휘로 공유 proto를 넓히지 않는다. 신호는 잃어도 재조회로 복구되므로
   best-effort다: Redis에 못 적으면 그 노드 구독자에게만 id 없이 건넨다(경고 로그).
4. `platform.alm.realtime.fanout=local`이면 한 JVM 안 고리 버퍼(같은 id 형식) — 테스트·Redis 없는 단일 노드용.

게이트웨이 `alm-stream` 라우트(`/api/alm/projects/*/stream`)가 응답 타임아웃을 끄고(-1) CB `alm`(TimeLimiter 꺼짐)을 공유한다 — 불능이면
일반 alm과 같은 503. nginx는 `location ~ ^/api/alm/projects/[0-9]+/stream$`에서 버퍼링을 끄고 읽기 타임아웃 1h. 서버도 `X-Accel-Buffering: no`.

## 사이클 — 스프린트 자동화 (V39, Linear Cycles)

프로젝트 계획 설정 `GET`·`PUT /api/alm/projects/{projectId}/planning-settings` (읽기 VIEW, 쓰기 ADMIN). 행이 없으면 기본값(`version` 0) —
**기존 프로젝트 동작은 바뀌지 않는다**(자동 생성 끔·이월 백로그).

```json
{ "projectId": 7,
  "sprintAutomation": { "autoCreateNext": true, "lengthDays": 14, "cooldownDays": 2, "defaultCarryOver": "next" },
  "estimationScale": "tshirt", "customValues": [], "tshirtPoints": { "XS": 1, "S": 2, "M": 3, "L": 5, "XL": 8 },
  "allowedPoints": [1, 2, 3, 5, 8], "version": 3 }
```

- `PUT`은 **보낸 항목만** 바뀐다(`sprintAutomation` 안도 키별로), `expectedVersion` 필수(처음이면 0, 어긋나면 409). 범위: 길이 1~90일,
  쿨다운 0~30일, `defaultCarryOver` next·backlog.
- **완료 시 자동 생성**: 스프린트를 완료할 때 다른 예정(PLANNED) 스프린트가 없고 `autoCreateNext`면 다음 스프린트를 만든다 — 이름은 완료한
  스프린트 이름의 끝 숫자 + 1(`Sprint 3` → `Sprint 4`, `결제 7` → `결제 8`, 끝이 숫자가 아니면 `Sprint N`), 예정 시작일 = 완료일(서울) +
  쿨다운, 예정 종료일 = 시작일 + 길이 − 1. 이관 선택과 무관하게 만든다.
- **미완료 이관 대상**: `moveUnfinishedToSprintId`(스프린트) > `moveUnfinishedTo`(`backlog`·`next` — 새 필드) > 설정 `defaultCarryOver`.
  `next`인데 다음 예정 스프린트가 없고 자동 생성도 꺼져 있으면 백로그. 옛 클라이언트(아무것도 안 보냄)는 설정이 없으면 예전처럼 백로그다.
- 완료 응답은 기존 스프린트 필드 그대로(펼쳐서) + `carryOver`:

```json
{ "id": 12, "state": "DONE", "completedAt": "2026-10-24T09:00:00Z", "…": "…",
  "carryOver": { "target": "sprint", "sprintId": 13, "movedCount": 4, "nextSprintId": 13, "nextSprintAutoCreated": true } }
```

## 추정 척도 (V39)

`estimationScale`: `fibonacci`(0·1·2·3·5·8·13·21) · `tshirt`(XS·S·M·L·XL → 포인트, 기본 1·2·3·5·8, 크기 순으로 커지게 고칠 수 있다) ·
`linear`(기본 — 제한 없는 수직선 0~9999, 소수 첫째 자리, V30 그대로) · `custom`(`customValues` 1~20개, 0~9999·소수 첫째 자리·중복 불가,
오름차순으로 저장). **`story_points`(NUMERIC)는 그대로 숫자다** — T셔츠도 매핑한 숫자를 저장하므로 합계·속도(`/estimation/summary`·
`/reports/velocity`)는 늘 숫자로 센다. 화면은 `tshirtPoints`로 숫자 → 크기 라벨을 붙인다.

- 이슈 생성·수정(일괄 편집·자동화 SET_FIELD 포함)에서 포인트가 **바뀔 때만** 척도를 본다 — 밖이면 400
  `스토리 포인트 4은(는) 이 프로젝트의 추정 척도(피보나치)에 없습니다 — 허용: 0, 1, 2, 3, 5, 8, 13, 21`. 척도를 바꿔도 손대지 않은 옛 값은
  그대로 저장된다(다른 필드만 고치는 PUT이 막히지 않는다).
- `allowedPoints`가 null이면 제한 없음(linear). 다른 척도로 바꿔도 `customValues`·`tshirtPoints`는 남아 되돌리면 그대로다.

## 알림 인박스 (V40, Linear Inbox)

| 메서드 | 경로 | 설명 |
|---|---|---|
| `GET` | `/api/alm/notifications/inbox?filter=&cursor=&limit=` | `{items, nextCursor, unreadCount}`. `filter` = all(기본)·unread·mentions·assigned·automation·snoozed·archived, `limit` 1~100(기본 50) |
| `POST` | `/api/alm/notifications/{id}/snooze` | `{until}` — 미래, 1년 뒤까지. 보관한 알림은 400 |
| `DELETE` | `/api/alm/notifications/{id}/snooze` | 미루기 취소(원래 자리로) |
| `POST` | `/api/alm/notifications/{id}/archive` · `/unarchive` | 보관(삭제 대신)·해제 |
| `POST` | `/api/alm/notifications/bulk` | `{ids: [..최대 200], action: read·unread·archive·unarchive}` → `{updated, unreadCount}`. 남의 id는 조용히 건너뛴다 |

- 정렬은 `sortAt`(처음엔 생성 시각) 내림차순, 같으면 id 내림차순 — 커서는 그 키셋(`<epoch 마이크로초>_<id>`, 불투명 문자열로 다룬다; 잘못되면 400).
- **미루기**: 미루는 동안 all·unread·종류 필터와 배지(`unreadCount`)에서 빠지고 `snoozed`에만 보인다. 해제 시각이 지나면 **그 시각 자리(맨 위)에
  읽지 않은 알림으로** 돌아온다(미룰 때 읽지 않음으로 바뀐다). `snoozedUntil`이 과거면 "미루기에서 돌아온" 알림이다.
- 보관한 알림은 `archived`에만 보인다. 남의 알림 단건 처리는 403 `본인 알림만 … 수 있습니다`.
- 알림 응답(`NotificationResponse`)에 `snoozedUntil`·`archivedAt`이 뒤에 붙었다(하위 호환). 옛 `GET /api/alm/notifications`(최신 100건)도
  인박스 첫 쪽과 같은 규칙을 따른다(보관·미뤄 둔 것 제외).

## 개발 기록 — 커밋 연결 (V41, 2026-10-25)

git 커밋을 수집해 **메시지 안 이슈 키**로 이슈에 잇는다(지라 Development 패널). 인증은 다른 API와 같은 JWT다 — 사람은 PAT
(게이트웨이가 JWT로 교환, 스코프 `alm:write`), AI 직원은 agent-service MCP `link_commits`(페르소나 토큰). 커밋 메시지 키워드로
상태를 바꾸는 기능은 없다(`fixes PLAT-12`도 연결만 한다).

**저장소 등록** — `PUT /api/alm/projects/{projectId}/settings/repositories`(프로젝트 ADMIN, PAT는 `admin` 스코프도 필요 — 게이트웨이
관리 경로 표의 `/api/alm/projects/*/settings/**`), `GET`은 VIEW. 보낸 목록이 곧 등록 상태다(최대 20).

```json
{ "repositories": [ { "name": "alm-backend", "url": "https://github.com/chanho4702/alm-backend", "defaultBranch": "main" } ] }
→ [ { "id": 3, "name": "alm-backend", "url": "https://github.com/chanho4702/alm-backend", "defaultBranch": "main" } ]
```

URL은 정규화해 저장·대조한다: 호스트 소문자, 끝 `/`·`.git` 제거, SSH `git@host:owner/repo.git` → `https://host/owner/repo`.
계정 정보(`https://token@…`)·`?`·`#`는 400. `name` 생략 → `owner/repo`, `defaultBranch` 생략 → `main`.

**수집** — `POST /api/alm/dev/commits`

```json
{ "repository": "https://github.com/chanho4702/alm-backend", "branch": "main",
  "commits": [ { "sha": "<16진 40자 또는 64자>", "message": "feat: 커밋 연결 [PLAT-12]

Refs: PLAT-13",
                 "authorName": "chanho", "authorEmail": "c@x.com", "authoredAt": "2026-10-25T03:00:00Z",
                 "branch": "main", "url": null } ] }
→ { "repository": "https://github.com/chanho4702/alm-backend", "received": 1, "stored": 1, "duplicates": 0, "skipped": 0,
    "invalid": 0, "linksCreated": 1,
    "results": [ { "sha": "…", "shortSha": "3dc8bbc", "status": "STORED", "reason": null, "commitId": 41,
                   "linked": [ { "issueId": 12, "issueKey": "PLAT-12" } ], "alreadyLinked": [],
                   "skipped": [ { "issueKey": "PLAT-13", "reason": "NO_PERMISSION" } ] } ] }
```

- **키 파싱**(`IssueKeyParser`): **등록된 프로젝트 키만** 키다(`UTF-8`·`ISO-8601`은 무시, 결과에도 안 싣는다). 대소문자 무시(→ 대문자),
  번호 앞 0 제거, 영숫자·`_`에 붙은 것은 아니다(`xPLAT-1`·`PLAT-1a`). `[PLAT-12]`·`(PLAT-12)`·`Refs: PLAT-12`·`fixes PLAT-12`·
  `feat/PLAT-12-login` 모두 잡는다. 프로젝트 키에 `-`가 들 수 있어 `-`로 이어진 접두에서 **가장 긴 등록 키**를 고른다(`MY-APP-3`).
  메시지당 20개.
- **권한**: 연결은 키가 가리키는 이슈 프로젝트의 **EDIT**로 프로젝트마다 한 번 판정한다. 안 되는 키만 `skipped`에 이유와 함께 —
  `ISSUE_NOT_FOUND`(없는·보관된 이슈, 휴지통 프로젝트) · `NO_PERMISSION` · `PROJECT_ARCHIVED`. 커밋 행은 이어진 이슈가 있거나
  저장소를 등록한 프로젝트 하나에 EDIT가 있을 때만 저장한다 — 아니면 `SKIPPED` + `NO_LINKABLE_ISSUE`. org 불능은 **요청 전체 503**
  (한 트랜잭션이라 아무것도 남지 않는다 — 빈 결과로 삼키지 않는다).
- **멱등**: 커밋 (저장소, sha)·연결 (이슈, 커밋) 모두 `ON CONFLICT DO NOTHING`. 같은 묶음 재전송은 `DUPLICATE`·`alreadyLinked`이고
  활동·이벤트도 다시 나가지 않는다. 커밋 행은 불변(처음 받은 제목·브랜치가 남는다).
- **형식**: 커밋마다 판정 — sha(전체 16진)·`message`·`authoredAt` 없음, 같은 요청 안 sha 중복, 잘못된 `url` → 그 커밋만 `INVALID` +
  `reason`(문장). 요청 전체 400: 저장소 URL 오류, 커밋 0건·500건 초과. 제목은 첫 줄(300자), 본문은 빈 줄 건너뛴 20줄·2000자.
  `url` 생략 → `<저장소>/commit/<sha>`.
- **새 연결이 생긴 이슈마다**: 활동 `commit_linked`(“커밋 N건 연결: abc1234, …”) 한 줄, 실시간 `issue.updated`
  `changedFields: ["development"]`(version 불변 — 화면 전용 값, 자동화 `FIELD_CHANGED` 어휘 아님), 자동화 트리거 `COMMIT_LINKED`.

**이슈 개발 정보** — `GET /api/alm/issues/{issueId}/development`(VIEW)

```json
{ "issueId": 12, "issueKey": "PLAT-12",
  "summary": { "commits": 3, "repositories": 1, "pullRequests": 1, "lastCommitAt": "2026-10-22T01:00:00Z" },
  "commits": [ { "id": 41, "source": "COMMIT", "repositoryName": "chanho4702/alm-backend", "repositoryUrl": "https://github.com/…",
                 "sha": "…", "shortSha": "3dc8bbc", "title": "…", "message": "본문 앞부분", "authorName": "…", "authorEmail": "…",
                 "authoredAt": "…", "branch": "main", "url": "https://github.com/…/commit/…", "issues": null },
               { "id": null, "source": "WEB_LINK", "sha": "0123456…", "shortSha": "0123456", "title": "…", "url": "…", … } ],
  "truncated": false,
  "pullRequests": [ { "id": 5, "url": "https://github.com/…/pull/9", "title": "PR", "createdBy": 7, "createdAt": "…", "state": "MERGED" } ] }
```

수집 커밋은 작성 시각 최신 순(최대 200, 넘으면 `truncated`). 기존 웹 링크와 통합한다: `kind=PR` → `pullRequests`(MCP `link_pr`),
`kind=COMMIT`(워커 run 종결 시 커밋 파서가 붙이던 옛 연결) → `source: "WEB_LINK"`로 수집 커밋 뒤에(같은 URL의 수집 커밋이 있으면 뺀다).

**프로젝트 최근 커밋** — `GET /api/alm/projects/{projectId}/commits?cursor=&limit=`(VIEW) → `{ items: [CommitView…], nextCursor }`.
대상 = 이 프로젝트가 등록한 저장소의 커밋 ∪ 이 프로젝트 이슈(보관 제외)에 이어진 커밋, `(authoredAt, id)` 최신 순 키셋.
항목의 `issues`는 이어진 이슈 중 **호출자가 볼 수 있는 프로젝트 것만**. `nextCursor`가 null이면 끝, 깨진 커서는 400.

AQL `development`/`hasCommits` 필드는 아직 없다.

### 저장소 웹훅 (V44, 2026-11-07)

push 후 사람이 `sync-commits.ps1`을 돌리지 않아도 되게, GitHub·GitLab이 보내는 웹훅을 받아 **위 수집 계약에 그대로 넣는다**
(새 커밋 모델 없음 — `DevCommitService.ingest`와 PR은 `issue_web_link kind=PR`).

| 이벤트 | 처리 |
|---|---|
| GitHub `push` · GitLab `Push Hook` | `refs/heads/*`의 커밋 목록 → `ingest`(브랜치 = ref). 태그 push·브랜치 삭제·커밋 없는 push는 `IGNORED`. GitHub는 한 push에 최대 2048건, GitLab은 20건만 싣는다 — 넘친 커밋은 스크립트가 메운다 |
| GitHub `pull_request` · GitLab `Merge Request Hook` | **제목과 원본 브랜치 이름**의 이슈 키 → PR 웹 링크(제목 `#7 …`/`!7 …`). 본문의 언급은 잇지 않는다. 모든 action에서 멱등 |
| GitHub `ping` | 저장소 대조만 → `PING` |
| 그 밖의 이벤트 | `IGNORED`(200) |

**관리**(프로젝트 ADMIN, JWT·PAT `admin` 스코프)

- `GET /api/alm/projects/{projectId}/settings/webhooks` → `{ encryptionConfigured, webhooks: [{ id, repositoryUrl, provider, payloadPath, payloadUrl, actorId, createdAt, secretRotatedAt, lastDeliveryAt, lastEvent, lastOutcome, lastMessage, recentDeliveries: [{ deliveryId, event, outcome, message, receivedAt }] }] }` — 시크릿은 싣지 않는다.
- `POST …/settings/webhooks` `{ repositoryUrl, provider: "GITHUB"|"GITLAB" }` → `{ webhook, secret }`. **등록된 저장소만**(아니면 400). 이미 있으면
  경로(`payloadPath`)는 그대로 두고 시크릿만 재발급한다 — `secret`(16진 64자)은 이 응답에서 한 번만 보인다.
- `DELETE …/settings/webhooks/{webhookId}` → 204. 저장소 목록 교체(`PUT …/settings/repositories`)에서 빠진 저장소의 웹훅도 함께 지워진다.

**수신** — `POST /api/alm/webhooks/{github|gitlab}/{publicId}`, **JWT 없음**(서비스·게이트웨이 permitAll, 게이트웨이 IP당 10 r/s·순간 30).

1. 경로의 웹훅이 없거나 제공자가 다르면 404.
2. 인증 — GitHub `X-Hub-Signature-256: sha256=<HMAC-SHA256(secret, 받은 바이트 그대로)>`, GitLab `X-Gitlab-Token` = 시크릿. 둘 다 상수 시간 비교. 틀리면 **401**.
   Content type은 `application/json`만(415), 본문은 `ALM_WEBHOOK_MAX_BODY_BYTES`(기본 5 MiB, nginx 5m)까지(413).
3. 본문의 저장소(`repository.html_url`·`project.web_url`, 정규화)가 웹훅의 저장소와 다르면 **422** — 한 저장소의 시크릿으로 다른 저장소 커밋을 넣지 못한다.
4. 전달 멱등 — GitHub `X-GitHub-Delivery`(필수, "Redeliver"도 같은 값), GitLab `Idempotency-Key`·`X-Gitlab-Event-UUID`(없으면 멱등 없이 수집 멱등만).
   전달 기록은 처리와 **한 트랜잭션** — 처리한 전달의 재전송은 `DUPLICATE`, 실패한 전달(예: org 불능 **503**)은 남지 않아 재전송하면 다시 처리된다. 웹훅마다 최근 100건 보존.
5. 처리 주체 = **시크릿을 마지막으로 발급한 관리자**(`actorId`) — 연결 권한은 PAT 수집과 같다(키마다 대상 프로젝트 EDIT, 없으면 그 키만 `NO_PERMISSION`으로 건너뜀).

응답은 `{ outcome: PROCESSED|IGNORED|PING|DUPLICATE, message }`(오류는 `{error}`). 마지막 결과(`REJECTED`·`FAILED` 포함)는 웹훅 행의 `last*`에 남아 화면에 뜬다.

**비밀값** — 시크릿은 HMAC 검증에 원문이 필요해 해시로 둘 수 없다 → `ALM_SETTINGS_ENC_KEY`(32바이트 hex) AES-256-GCM 암호문만 저장한다
(org-service `ORG_SETTINGS_ENC_KEY`와 같은 규칙). 키가 없으면 발급만 400이고 나머지는 그대로, 형식이 틀리면 기동하지 않는다, 키를 바꾸면
수신이 503이 된다(재발급 필요). `ALM_WEBHOOK_PUBLIC_URL`을 주면 `payloadUrl`이 채워지고, 없으면 화면이 브라우저 오리진 + `payloadPath`로 보여 준다.

**호스팅에 등록하기** — 외부(GitHub.com·GitLab.com)가 그 URL에 **도달할 수 있어야** 한다. 사내망 전용 설치면 리버스 프록시·터널이 필요하고,
nginx는 `localhost`가 아닌 Host를 301로 돌리므로(GitHub는 리다이렉트를 따라가지 않는다) 공개 호스트명을 `server_name`에 넣어야 한다.
GitHub: 저장소 Settings › Webhooks › Add webhook — Payload URL, Content type `application/json`, Secret, 이벤트 "Pushes"·"Pull requests".
GitLab: Settings › Webhooks — URL, Secret token, "Push events"·"Merge request events".

### 저장소 폴링 동기화 (V45, 2026-11-07)

들어오는 연결이 막힌 설치(폐쇄망)에서도 커밋·PR/MR이 이슈에 붙게, ALM이 Git API를 주기적으로 읽는다. 웹훅이 놓친 이벤트의 안전망도 겸한다.
수집은 웹훅과 **같은 경로**(`ingest`·PR 웹 링크)라 같은 커밋·PR이 양쪽에서 와도 한 번만 남는다.

**설치 스위치** `ALM_SCM_SYNC` = `webhook` | `polling` | `both`(기본). `polling`이면 웹훅 수신 경로가 404이고 웹훅 발급은 400,
`webhook`이면 폴링 등록이 400이다. 모르는 값이면 기동하지 않는다. 저장소별로는 `enabled`로 폴링만 끈다.

| 대상 | API 주소 기본값 | 인증 |
|---|---|---|
| github.com | `https://api.github.com` | `Authorization: Bearer <토큰>`(classic·fine-grained PAT, GitHub App 설치 토큰) — 저장소 읽기(contents·pull requests) |
| GitHub Enterprise Server | `<오리진>/api/v3` | 같음 |
| gitlab.com · self-managed | `<오리진>/api/v4` | `PRIVATE-TOKEN`(개인·프로젝트·그룹 토큰, `read_api`) |

한 번의 실행: 기본 브랜치 커밋(`since` = 커밋 시각 커서 − 1시간 겹침, 첫 실행은 14일, 첫 쪽 ETag `If-None-Match` — 304면 "변경 없음")
→ PR/MR(**`updated_at` 오름차순 키셋** — 오래된 것부터 차례로 따라잡는다) — 제목·원본 브랜치의 키로 PR 링크 + **상태 OPEN·MERGED·CLOSED**
(`PullRequestView.state`, 웹훅도 채운다) → 열린 PR/MR의 커밋(브랜치 = 원본 브랜치). 쪽 상한(기본 5쪽)을 넘는 오래된 커밋은 `sync-commits.ps1`로 메운다.

- **PR/MR 커서**(V47) — **시각만** 둔다(`pulls_cursor`; API가 같은 `updated_at` 안의 순서를 보장하지 않아 번호로 동점을 깨지 않는다,
  `pulls_cursor_number`는 쓰지 않는다). 커서와 같은 시각(경계)의 항목은 매번 다시 처리하고(수집·PR 링크가 멱등), 커서 뒤 항목이
  `max-pull-requests`(30)건에 닿으면 **다음 시각 묶음이 시작될 때** 멈춘다 — 같은 시각 묶음은 상한을 넘어도 끝까지(한 실행 안전 상한 500건).
  커서는 끝까지 처리한 마지막 묶음의 시각으로만 전진하고, 남으면 1분 뒤 이어 읽는다. GitHub 목록에는 시각 필터가 없어 쪽 힌트(`pulls_page`)에서
  한 쪽 겹쳐 시작하고, 시작 쪽이 비었거나 첫 항목이 커서 이상이면(경계 묶음이 앞쪽에서 시작했을 수 있다) 물러서서 다시 본다(물러서다 예산을 다 쓰면 줄인 쪽을 힌트로 남겨 다음 실행이 잇는다).
  경계 묶음을 다시 처리하느라 예산을 다 써서 다음 시각 묶음이 미완이면, 막힘이 아니라 커서를 경계 바로 뒤(+1ms)로만 옮겨 다음 실행이 그 묶음을
  처음부터 읽는다. GitLab은 `updated_after`(커서 시각, 이상 비교)로 거른다. 다 따라잡았을 때만 "가장 최근 갱신 1건" 탐침의 ETag를 남겨, 다음 실행이 304면 목록을 읽지 않는다.
  **한계** — 같은 시각 PR/MR 묶음이 한 실행의 쪽 예산(10쪽 × 50)·안전 상한(500)보다 크면 그 시각을 지나 **강제로 전진**한다(WARN 로그,
  마지막 결과 "동일 시각 PR이 너무 많아 일부를 건너뛰었을 수 있음") — 나머지 PR 갱신이 영원히 막히는 것보다 낫다. 빠진 것은 웹훅(both)·다음 갱신이 메운다.
  응답 본문까지 포함한 데드라인(요청 20초)이 있어 본문을 멈춘 서버가 폴링 스레드를 붙잡지 못한다.
- **주기·백오프** — `ALM_SCM_POLL_INTERVAL`(기본 5m, 1분 이상). 실패하면 주기 × 2^실패 횟수(`ALM_SCM_MAX_BACKOFF` 6h까지), 실패한 실행은 커서를 움직이지 않는다.
- **레이트 리밋** — 429·`Retry-After`·`x-ratelimit-remaining`/`ratelimit-remaining` 0이면 reset 시각까지 미룬다(`RATE_LIMITED`).
- **중복 실행 방지** — 행 임대(`lease_owner`·`lease_until`, 15분). 조건부 UPDATE로 잡은 인스턴스만 돈다. 만료는 저장소마다 잡는 순간부터, 실행 중 단계마다 갱신하고, 완료 기록은 행 잠금 + 임대 토큰이 아직 내 것일 때만(잃었으면 결과를 버린다). 주기 실행은 자기 스레드 하나(`ALM_SCM_SCHEDULER_ENABLED`, 기본 켬).
- **SSRF 가드** — API 주소의 호스트는 저장소 URL 호스트 또는 `api.<호스트>`만(사내 Git의 사설 IP는 본래 대상이라 막지 않는다). 요청은 그 오리진으로만,
  리다이렉트는 따라가지 않고(3xx는 실패), 다음 쪽 링크도 같은 검사, 연결 5초·요청 20초, 응답 5 MiB 상한.
- **토큰** — 웹훅 시크릿과 같은 `ALM_SETTINGS_ENC_KEY` AES-256-GCM 암호문만 저장, 어떤 응답에도 싣지 않는다. 수집 주체 = 토큰을 마지막으로 넣은 관리자(키별 EDIT).

**관리**(프로젝트 ADMIN)

- `GET /api/alm/projects/{projectId}/settings/scm-sync` → `{ syncMode, webhooksEnabled, pollingEnabled, schedulerActive, encryptionConfigured, pollIntervalSeconds, repositories: [{ id, repositoryUrl, provider, apiBaseUrl, enabled, actorId, createdAt, tokenUpdatedAt, lastRunAt, lastSuccessAt, lastOutcome(OK·RATE_LIMITED·FAILED), lastMessage, nextRunAt, rateLimitedUntil, failureCount, running }] }`
- `PUT …/settings/scm-sync` `{ repositoryUrl, provider?, apiBaseUrl?, token?, enabled? }` — 등록된 저장소만, 처음엔 `token` 필수. 이미 있으면 **PATCH 의미**(보내지 않은 필드는 그대로 — 같은 제공자면 저장된 API 주소 유지). 새로 만들 때 제공자를 비우면 github.com·gitlab.com만 짐작한다. 제공자·API 주소가 바뀌면 커서를 버린다.
- `DELETE …/settings/scm-sync/{syncId}` → 204(수집한 커밋·연결은 남는다). 저장소 등록에서 빠지면 함께 지워진다.
- `POST …/settings/scm-sync/{syncId}/run` — 요청 안에서 한 번 돌리고 상태를 돌려준다. 실행 중·레이트 리밋 대기면 409.

## 이슈 키·브랜치 이름 규칙

git 브랜치 이름은 프론트가 만든다(백엔드 API 없음). 백엔드가 보장하는 재료:

- **이슈 키** = `<프로젝트 키>-<번호>`. 프로젝트 키는 영문으로 시작하는 2~12자 `[A-Za-z][A-Za-z0-9_-]{1,11}`를 **대문자로** 저장하고, 번호는
  프로젝트 안 1부터 증가한다. 키는 불변이다(이동·이관해도 바뀌지 않는다) — 브랜치에 박아도 된다.
- **제목 슬러그**(프론트 규칙, 여기 고정): 제목을 소문자로 바꾼 뒤 `[a-z0-9]` 밖 글자를 `-`로 바꾸고, 연속 `-`는 하나로, 앞뒤 `-`는 지운다.
  **음역하지 않는다** — 한글·기호만 남는 제목이면 슬러그가 비고 브랜치는 키만 쓴다. 길이는 슬러그 40자까지(단어 중간이면 그 앞 `-`에서 자른다).
  - `로그인 개선 (OAuth2)` → `alm-12-oauth2` · `검색 속도 개선` → `alm-12` · `Fix N+1 in board` → `alm-12-fix-n-1-in-board`
  - 형식: `[<접두>/]<키 소문자>-<슬러그>`. 키 부분은 git 참조 규칙에 걸리는 글자가 없다(영숫자·`_`·`-`).
- **접두**(V43, 2026-11-01): 프로젝트 설정 `branchPrefix`(`GET/PUT /projects/{id}/settings/development`, 쓰기 ADMIN). 행이 없으면 접두 없음·version 0.
  앞뒤 공백·끝 `/`는 지우고, 영숫자·`. _ - /` 50자 이하만 받는다 — `/`로 시작·`//`·`..` 금지, `/`로 나눈 각 부분은 `.`·`-`로 시작하거나 `.`·`.lock`으로 끝날 수 없다(400, 문구는 프론트 `branchPrefixError`와 같다).

## OpenAPI

`GET /v3/api-docs`가 이 서비스의 OpenAPI 3.1 스펙(JSON)을 낸다. springdoc(`springdoc-openapi-starter-webmvc-api`)이
컨트롤러 주석에서 뽑아내며, Swagger UI는 싣지 않는다 — 사람이 읽는 문서는 myFront 생성기가 이 JSON을
받아 `/docs/`의 "API 레퍼런스" 트리로 만든다.

- **토큰 없이 읽힌다.** `SecurityFilterChain`에서 `/v3/api-docs/**`만 permitAll이다. 게이트웨이와 nginx가
  `/v3`를 라우팅하지 않으므로 클러스터 안에서만 보인다.
- **주석 규약.** 컨트롤러에 `@Tag(name, description)`(name은 영문 리소스명, description은 한국어 한 줄),
  엔드포인트마다 `@Operation(summary)`, 뜻이 드러나지 않는 파라미터에 `@Parameter(description)`,
  주요 DTO 필드에 `@Schema(description, example)`. 한 컨트롤러가 여러 리소스를 담는 협업·설정은
  메서드마다 태그를 나눠 붙이고, 그 설명은 `config/OpenApiConfig`가 한 번에 준다.
- **공통 오류.** `OperationCustomizer`가 규칙대로 붙인다 — 세 서비스(wiki·alm·org)가 같은 규칙을 쓴다.
  스키마는 `{"error": "메시지"}`(`PlatformError`)로 common-starter의 오류 계약과 같다.

  설명 문구는 세 서비스가 글자 그대로 공유한다(2026-09-05 확정) — `OpenApiConfig.ERROR_DESCRIPTIONS`에
  모아 두었고 `OpenApiDocsTest`가 상수와 실제 스펙 양쪽을 검사한다.

  | 상태 | 설명 문구 | 붙는 오퍼레이션 | 개수 |
  |------|----------|----------------|------|
  | 400 | 요청 검증 실패 | 요청 본문(`@RequestBody`·`MultipartFile`)이 있는 것 | 48 |
  | 401 | 인증 실패 — 토큰 없음·만료·무효 | 전부 | 124 |
  | 403 | 권한 없음 | 전부 | 124 |
  | 404 | 대상 없음 | 경로 변수가 있는 것 | 94 |
  | 409 | 버전 충돌 — expectedVersion 불일치 | `expectedVersion`을 받는 PUT | 4 |
  | 503 | 권한 서비스(org) 불능 | org gRPC로 권한을 판정하는 것 | 102 |

  **400은 본문을 받는 엔드포인트를 기준으로 붙인 것이지, 400이 날 수 있는 모든 경로를 빠짐없이 적은 목록이 아니다.**
  읽는 사람이 본문을 잘못 보내 실제로 400을 만들 수 있는 자리를 표시한 것으로 읽어야 한다 — 예를 들어
  잘못된 쿼리 파라미터 타입도 400이 되지만 문서에는 적지 않는다.

  503은 `GrpcPermissionClient`가 org 불능(UNAVAILABLE·DEADLINE_EXCEEDED)에서 던지는
  `ServiceUnavailableException`이다. alm은 프로젝트 권한이든 전역 관리자 판정이든 같은 클라이언트를 타므로
  503이 기본이고, org를 부르지 않는 26개(대시보드·개인 설정·배너 읽기·내 알림·저장 필터·레지스트리 읽기)만
  `@NoOrgDependency`로 표시해 뺀다. 이 표식은 문서 전용이며 보안 통제가 아니다.

  springdoc은 기본값으로 예외 핸들러가 다루는 상태를 모든 오퍼레이션에 복사하므로(GET에도 404·409가 달린다)
  `springdoc.override-with-generic-response: false`로 끈다.
- **게이트.** `OpenApiDocsTest`가 스펙 200·태그와 요약 누락 0건·내부 전용 경로 부재·전역 `bearerAuth`를 검증한다.

## 전역 관리자 판정 (2026-09-05)

**판정 주체는 org-service 하나다.** 전역 관리자는 org의 `GLOBAL`/`ADMIN` grant이며, gRPC
`CheckPermission(GLOBAL, ADMIN)`으로 묻는다. 그 전에는 Keycloak realm 역할 `ADMIN`(JWT `roles`)으로
따로 판정했다 — 같은 사람에 대해 wiki와 ALM이 서로 다른 답을 낼 수 있는 구조였다. **JWT 역할은 이제
인가에 쓰지 않는다.** 판정 규칙과 grant 모델은 `platform-backend/README.md`의 "org-service > 권한 모델"
절이 정본이다.

**최초 관리자는 `PLATFORM_BOOTSTRAP_ADMIN_ID` 시드**(org-service `BootstrapAdminSeeder`)로 생긴다.
ALM에는 부트스트랩 경로가 없다.

> ⚠️ **로컬에서 관리 화면이 전부 403이면 대개 이것이다.** compose는
> `PLATFORM_BOOTSTRAP_ADMIN_ID:-1`로 1을 주입해 사용자 1이 재기동마다 GLOBAL ADMIN으로 복구되지만,
> `gradlew :org-service:bootRun`으로 직접 띄우면 값이 비어 있어 **아무도 시딩되지 않는다.** dev-offset
> 클러스터로 개발할 때는 org-service 실행에 이 값을 지정하거나, `POST /api/org/grants`로 직접 넣는다.

### 응답 계약

| 상황 | 상태 | 본문 |
|---|---|---|
| grant 없음 · 사유 불명 | `403` | `{"error":"전역 관리자만 할 수 있습니다"}` |
| `denied_reason=PENDING` | `403` | `{"error":"승인 대기 중인 계정입니다"}` |
| `denied_reason=SUSPENDED` | `403` | `{"error":"정지된 계정입니다"}` |
| `denied_reason=DEACTIVATED` | `403` | `{"error":"비활성된 계정입니다"}` |
| org-service 불능(`UNAVAILABLE`·`DEADLINE_EXCEEDED`) | `503` | `{"error":"권한 서비스에 연결할 수 없습니다"}` |

`denied_reason`(common-proto 0.16.0)은 **거부 사유이지 장애 신호가 아니다** — 모르는 값은 일반 거부로
다룬다(값은 앞으로 늘 수 있다). 장애는 gRPC 상태 코드로만 판단하며 `503`이다. 프론트가 이 `503`을
"권한 없음"으로 그리면 org가 죽은 동안 관리자에게 "당신은 관리자가 아니다"라고 거짓말하게 된다.
프로젝트 권한(`VIEW`/`EDIT`/`ADMIN`)도 같은 구분을 따른다: 계정 상태로 막힌 것이면 위 문구를,
권한만 모자라면 `ADMIN 권한이 필요합니다 (project N)`를 준다.

판정은 30초 캐시된다(`GrpcPermissionClient`). grant 회수뿐 아니라 **계정 정지·비활성도 그만큼 늦게**
반영된다.

### 계정 상태 격리

권한 판정은 프로젝트를 건드리는 경로만 지킨다 — 레지스트리·스킴 읽기처럼 grant를 묻지 않는 전역 읽기는
org REST가 막아 둔 승인 대기 계정에게도 열려 있었다(2026-09-05 실측). `AccountStatusInterceptor`가
`/api/alm/**` 전체에서 요청자의 org 계정 상태를 확인하고 `PENDING`·`SUSPENDED`·`DEACTIVATED`면 위 표와
같은 문구로 403을 낸다. 상태는 `GetMembers([me])`로 읽고 30초 캐시한다(그만큼 반영이 늦다).
**org에 아직 그 사람이 없으면 통과**시킨다 — member 행은 첫 org 호출 때 생기고 ALM이 먼저 불릴 수 있어서,
없는 것을 막으면 정상 사용자가 미러링 순서에 따라 무작위로 차단된다(org gRPC의 규칙과 같다).
org 불능은 `503`이고, 그 밖의 조회 실패는 warn만 남기고 통과시킨다(org 버그를 "계정 정지"로 말하지 않는다 —
권한이 필요한 경로는 그때도 fail-closed로 닫힌다). actuator 헬스체크는 이 게이트를 타지 않는다.

### 전역 관리자 전용 엔드포인트 (26개)

읽기는 로그인이면 되고 아래 쓰기만 막힌다 — 레지스트리·스킴은 모든 프로젝트가 함께 보는 값이다.
(애너테이션은 25개다: `AdminController`는 클래스 단위로 걸려 두 엔드포인트를 덮는다.)

| 메서드 | 경로 | 설명 |
|---|---|---|
| `GET` | `/api/alm/admin/audit` | 감사 로그 |
| `GET` | `/api/alm/admin/stats` | 시스템 현황 |
| `PUT` | `/api/alm/admin/banner` | 공지 배너 저장(읽기 `GET /api/alm/banner`는 인증만) |
| `POST`/`PUT`/`DELETE` | `/api/alm/settings/categories[/{id}]` | 상태 카테고리 — `POST /{id}/move` 포함 |
| `POST`/`PUT`/`DELETE` | `/api/alm/settings/statuses[/{id}]` | 상태 |
| `POST`/`PUT`/`DELETE` | `/api/alm/settings/link-types[/{id}]` | 링크 타입 — `POST /{id}/move` 포함 |
| `POST`/`PUT`/`DELETE` | `/api/alm/settings/priorities[/{id}]` | 우선순위 — `POST /{id}/move` 포함 |
| `POST`/`PUT`/`DELETE` | `/api/alm/settings/issue-types[/{id}]` | 이슈 타입 — `POST /{id}/move` 포함 |
| `POST`/`PUT`/`DELETE` | `/api/alm/settings/schemes[/{id}]` | 설정 스킴 — `POST /{id}/default` 포함 |

프로젝트 설정 쓰기(`PUT /api/alm/projects/{id}/settings/*`)는 전역 관리자가 아니라 **그 프로젝트의
ADMIN**이다.

## 서비스 경계

```text
gateway-server ──REST/JWT──▶ alm-backend ──JPA──▶ PostgreSQL
                                  │
                                  ├─gRPC──▶ org-service (권한 판정 · 사용자 디렉터리)
                                  ├─XADD──▶ Redis Streams (커밋 이후 이벤트)
                                  └◀─gRPC── search-service (이슈 원문 조달)
```

- 권한 판정은 `VIEW < EDIT < ADMIN`이며, org-service 장애를 권한 없음으로 오인하지 않는다.
  `UNAVAILABLE`·`DEADLINE_EXCEEDED`는 REST `503`으로 응답한다. 프로젝트 권한과 전역 관리자
  (`GLOBAL`/`ADMIN`) 둘 다 org-service가 판정한다 — "전역 관리자 판정" 절을 볼 것.
- 알림 메일 주소도 org-service가 원장이다(`GetMembers`). 조회는 **커밋 뒤 발송 스레드**에서 하고
  수신자가 여럿이면 한 번에 묻는다 — 쓰기 트랜잭션이 남의 서비스를 기다리지 않는다. 못 읽으면
  개인 설정의 주소 스냅샷으로 폴백하고, 그것도 없으면 그 한 통을 생략한다. 비활성·정지된 계정에는
  스냅샷 주소가 남아 있어도 보내지 않는다.
- **메일 발송도 org-service가 한다**(2026-09-07 플랫폼 메일 설계). ALM은 SMTP를 모르고
  `POST /internal/org/mail`(헤더 `X-Internal-Token`, 본문 `{to, subject, text, html?, source:"alm"}`)로
  넘긴다. 202 `{accepted, disabled}`가 정상 응답이고, `disabled: true`(관리자가 메일을 끔)는 실패가
  아니라 "나가지 않음"으로 따로 구분한다. 받는 사람은 한 요청에 100명까지이며 넘기면 400이라
  소비자가 100건씩 나눠 부른다. 메일 서버 설정·자격증명·재시도·발송 로그·보낸 사람 주소는
  전부 org의 메일 설정이 정본이고, 관리자가 화면에서 끄면 세 서비스가 함께 꺼진다. 채널이 살아
  있는지는 `GET /internal/org/mail/status`(60초 캐시)가 알려 주며 개인 설정 응답의 `mailConfigured`가
  그 값이다. 허브가 답하지 않아도 이슈 저장과 알림함은 그대로다.
- 이벤트에는 이슈 본문을 싣지 않는다. 변경과 같은 트랜잭션에서 아웃박스(`event_outbox`, V26)에
  한 줄 적고, 커밋 뒤 워커가 id 순으로 XADD한다(at-least-once, 같은 eventId로 재시도). 요청 경로는
  Redis를 기다리지 않고, Redis 장애 중 커밋된 이벤트도 지수 백오프로 재시도된다. 최대 시도를 넘긴 행은
  `last_error`와 함께 남고(오류 로그), 그때의 색인은 관리자 재색인으로 복구한다.
- 첨부 한도는 `ALM_MAX_ATTACHMENT_MB` 하나다. 요청 한도는 multipart 경계·헤더 몫 1MB를 더해 파생되고,
  초과는 413 `{"error": "첨부 파일은 20MB까지 올릴 수 있습니다"}`다.
- gRPC `AlmContentService`는 search-service 전용이다. 컨테이너 배포에서는 호스트에 포트를
  공개하지 않는다.
- 없는 이슈의 gRPC 응답은 `NOT_FOUND`, 참조가 깨진 고아 이슈는 `FAILED_PRECONDITION`이다.

## 이관 내부 API

`/internal/alm/import/projects/{projectId}/**`는 migration-service만 부르는 내부 경로다(게이트웨이 라우트 없음, 공개 문서 제외).
원본 id 매핑 `alm_import_origin`의 유일 제약이 재실행 중복을 막고, 마지막으로 가져온 값과 견줘 사람이 고친 필드는 덮지 않는다.
이관은 알림·이벤트·자동화·웹훅을 내지 않는다. 계약 예시는 `src/test/resources/fixtures/alm-import-api/`이며 migration-service와 바이트가 같아야 한다.

## 환경 변수

| 변수 | 기본값 | 용도 |
|---|---|---|
| `ALM_DB_URL` | `jdbc:postgresql://localhost:5433/almdb` | PostgreSQL 연결 |
| `ALM_DB_USERNAME` / `ALM_DB_PASSWORD` | `keycloak` / `keycloak` | DB 자격증명 |
| `AUTH_JWKS_URI` | `http://localhost:9000/.well-known/jwks.json` | JWT 공개키 |
| `PLATFORM_ISSUER` / `PLATFORM_AUDIENCE` | `http://localhost:9000` / `platform-api` | JWT 검증 계약 |
| `ORG_GRPC_HOST` / `ORG_GRPC_PORT` | `localhost` / `9131` | 권한 판정(프로젝트·전역 관리자)과 사용자 디렉터리 |
| `ALM_GRPC_ENABLED` / `ALM_GRPC_PORT` | `true` / `9121` | 콘텐츠 조달 gRPC |
| `PLATFORM_GRPC_TOKEN` | (빈 값) | 서비스 간 gRPC 토큰(P-01). org 호출 메타데이터 `x-internal-token`에 싣고, 콘텐츠 gRPC 서버는 이 값으로 검사한다. 플랫폼 공용 1개 |
| `PLATFORM_GRPC_AUTH_MODE` | `monitor` | 콘텐츠 gRPC 서버의 토큰 검사: `off`·`monitor`(통과+경고)·`enforce`(거부) |
| `REDIS_HOST` / `REDIS_PORT` / `REDIS_DB` | `localhost` / `6379` / `0` | 이벤트 스트림 |
| `EVENTS_ENABLED` / `EVENTS_STREAM` | `true` / `platform:events:v1` | 이벤트 발행 설정 |
| `EVENTS_OUTBOX_POLL_DELAY` / `EVENTS_OUTBOX_BATCH_SIZE` | `1s` / `100` | 아웃박스 워커 주기·배치 |
| `EVENTS_OUTBOX_MAX_ATTEMPTS` / `EVENTS_OUTBOX_BASE_BACKOFF` / `EVENTS_OUTBOX_MAX_BACKOFF` | `20` / `1s` / `5m` | 발행 재시도(지수 백오프) |
| `EVENTS_OUTBOX_RETENTION` | `7d` | 발행된 아웃박스 행 보존 기간 |
| `EUREKA_URI` | `http://localhost:8761/eureka` | 로컬 서비스 등록 |
| `ALM_TRASH_RETENTION_DAYS` | `60` | 휴지통 보존 기간 — 이 기간이 지난 프로젝트를 자동으로 영구 삭제 |
| `ALM_TRASH_PURGE_CRON` / `ALM_TRASH_PURGE_ENABLED` | `0 0 3 * * *` / `true` | 자동 비우기 시각·스위치(인스턴스가 여럿이면 한 곳에서만) |
| `ORG_INTERNAL_URI` | `http://localhost:9130` | 플랫폼 메일 허브(org-service)의 내부 API 주소 |
| `ALM_IMPORT_TOKEN` | (비어 있음) | 이관 엔진(migration-service)이 부르는 `/internal/alm/import/**`의 `X-Internal-Token`. 비면 이 경로를 전부 거부한다. `신,구` 쉼표 목록이면 회전 |
| `ALM_IMPORT_MAX_ATTACHMENT_BYTES` | `1073741824` | 이관 첨부 하나의 상한(스트리밍 저장이라 화면 업로드 20MB 상한과 따로 둔다) |
| `ORG_INTERNAL_TOKEN` | (비어 있음) | 내부 API 토큰(`X-Internal-Token`). 비면 이메일 알림 채널이 꺼진다(알림함만 남음) |
| `ALM_PUBLIC_URL` | `http://localhost/alm` | 메일 본문 이슈 링크의 기본 주소 |
| `platform.alm.automation.enabled` | `true` | 자동화 리스너 스위치(설치 단위로 통째로 끈다) |
| `platform.alm.automation.max-depth` / `rate-per-minute` / `max-failures` | `3` / `30` / `5` | 자동화 안전장치(연쇄 깊이·규칙당 분당 실행·연속 실패) |
| `platform.alm.automation.threads` / `queue` / `async` | `2` / `500` / `true` | 자동화 실행 풀(테스트는 async=false) |
| `platform.alm.automation.schedule-polling-enabled` / `schedule-poll-delay` / `schedule-batch` | `true` / `60s` / `100` | 예약 규칙 폴러(인스턴스가 여럿이어도 회차는 한 노드만) |
| `ALM_REALTIME_FANOUT` | `redis` | 실시간 스트림 노드 간 팬아웃 — `redis`(Redis Stream) · `local`(한 JVM) |
| `ALM_REALTIME_STREAM` / `ALM_REALTIME_MAX_LEN` | `alm:realtime:v1` / `10000` | 신호 스트림 키·재생 창(근사 MAXLEN) |
| `ALM_REALTIME_PER_USER_CAP` / `ALM_REALTIME_GLOBAL_CAP` | `5` / `500` | 연결 상한(사용자당·노드당, 넘으면 429) |
| `platform.alm.realtime.heartbeat` / `timeout` / `recheck-interval` | `15s` / `30m` / `5m` | heartbeat·연결 수명·권한 재확인 주기 |
| `platform.alm.realtime.queue-capacity` / `replay-limit` / `write-stall` | `100` / `1000` / `20s` | 구독자 대기열(넘치면 reset)·재생 상한·전송 정체 끊기 |

## 테스트와 배포

```powershell
.\gradlew.bat test      # 컨트롤러·gRPC·Flyway 스키마 검증
.\gradlew.bat bootJar   # build/libs/app.jar
docker build -t alm-backend .
```

`schema/` 아래 테스트(`FlywaySchemaValidationTest`, 마이그레이션 백필 검증, `PostgresWritePathSmokeTest`)는
Testcontainers PostgreSQL 16 + Flyway(`ddl-auto=validate`)로 돌므로 Docker가 필요하다. 나머지 컨트롤러 테스트는
빠른 H2 + Hibernate DDL이라 PG 전용 동작(시각 null 파라미터 타입, 부분 유니크 인덱스, 재귀 CTE, 네이티브 방언)은
`PostgresWritePathSmokeTest`가 맡는다 — PG에서만 다른 경로를 고치면 거기에 한 줄을 더한다. CI의 `./gradlew build`가
둘 다 돌린다.
`Dockerfile`은 런타임 전용이며 먼저 `bootJar`를 실행해야 한다. `docker` 프로필에서는 Eureka
등록을 끄고 stdout에 ECS JSON 로그를 출력한다.

## 디렉터리 구조

```text
src/main/java/com/platform/almbackend/
├─ project/      프로젝트 REST·서비스·DTO
├─ issue/        이슈 REST·서비스·DTO — IssueService(CRUD)·IssueRankService(이동·랭크)·IssueImportService(CSV)·
│                IssueBulkService(일괄 편집)·IssueSearchService(검색·집계)·IssueLocks/IssueRankGroups(잠금·순서열)
├─ collab/       댓글·워크로그(CollaborationService)·이슈/웹 링크(IssueLinkService)·활동 기록(IssueActivityService)
├─ settings/     레지스트리(RegistryController)·스킴(SchemeController)·프로젝트 설정(ProjectSettingsController)
├─ search/aql/   AQL 렉서·파서·해석·Specification
├─ view/         저장된 보기(V31) — 필터 + 표시 옵션
├─ estimation/   추정 합계·속도 리포트
├─ triage/       트리아지 REST·생성 관문(TriageAdmission) — 처리는 issue/IssueTriageService
├─ automation/   자동화 규칙·실행기·예약 폴러(V36·V37)
├─ dev/          개발 기록 — 저장소 등록·커밋 수집·이슈 키 파싱·개발 정보(V41)
├─ realtime/     프로젝트 SSE 스트림 — 허브·Redis Streams 팬아웃·도메인 이벤트 → 무효화 신호
├─ planning/     프로젝트 계획 설정(V39) — 사이클(스프린트 자동화)·추정 척도
├─ permission/   org-service gRPC 권한 어댑터
├─ grpc/         search-service용 AlmContentService
├─ event/        이벤트 아웃박스 + 커밋 이후 Redis Streams 발행 워커
├─ domain/       Project·Issue 엔티티와 값 타입
├─ repository/   JPA 저장소
├─ security/     JWT audience 검증
└─ common/       예외·공통 응답 처리
```
