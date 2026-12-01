# 018. 운영 복구 API 계획

작성일 2026-12-01 KST · 상태 **완료: 추천 구성·A/B/C 로컬 구현, 핵심 6개 사용자 작성·묶음 리뷰/관련 재검증·임시 표식 정리**.

<a id="execution-summary"></a>

## 실행 요약

- 목표: 각 서비스의 미완료·중단·소비 보류를 운영자가 조회하고, 원인 수정 후 같은 식별자로 복구하며 근거와 이력을 남긴다.
- 출발점: 001~017 로컬 구현·관련 검증·핵심 사용자 작성/리뷰 완료. 018의 신규 핵심 6개도 사용자 작성·리뷰/관련 재검증을 마쳤다.
- 사용자가 추천 구성과 A/B/C 전체 구현을 요청했다. 기준 구현·관련 검증·제품 대사와 여섯 사용자 작성/리뷰·관련 재검증을 마쳤다. 실제 검증 수준과 미실행 조합은 결과에 기록한다.
- 착수 시 PR #18 병합·main/head CI 성공을 확인해 `origin/main`에서 `feat/operational-recovery-api`를 만들었다. 실제 SHA/Checks·검증 수준/예외·제품/원장 근거는 [018 결과](../018-operational-recovery-api.md#final-results)를 따른다. 사용자 작성 검증 후 PR #19을 생성했다. 최종 PR/head/Checks는 인계를 따른다.
- 포함 A: 서비스별 조회, OPERATOR/세션/CSRF·내부 신뢰, 멱등 접수·감사 이력·복구 회차.
- 포함 B: 현재 담당 소비자에 의한 실패 원본 재처리·무효 원본의 근거 있는 종결·정확한 한 원본 이후 재개.
- 포함 C: 중단 Outbox·DLT 전송·PG 작업·Saga 정리·알림 전달의 재예약과 진행 조회.
- 제외: 임의 상태 덮어쓰기·새 ID로 대체 발행·일괄 오프셋 reset, 서비스 간 DB 접근, 운영 UI·실제 업체 연동.
- 019 전체 관측/Alertmanager 전달·020 전체 부하/대사·021 최종 CI/재현 문서의 경계를 유지한다. 이번 변경의 장애·제품·권한 검증은 018에 포함한다.
- 기존 합의: [8.15~8.20](../../design/payment-and-messaging.md#section-8-15)의 영속 요청·현재 담당자·실행권·DB 시간·복구 회차·종결 근거를 유지한다.
- 추천: 중앙 복구 서비스 없이 공동구매·결제·알림 서비스가 자기 DB와 운영 API를 소유하고 Gateway의 서비스별 고정 경로로 전달한다.
- 추천: `/api/operations/{service}` 아래 조회·접수·회차 재개·적용 전 철회 API를 둔다. service는 `group-purchase/payment/notification`만 허용한다.
- 추천: 원본은 `REPROCESS_SOURCE/TERMINATE_SOURCE`, 중단 작업은 대상별 `RESUME_*`로 구분한다. 원본 복구와 재예약의 완료 의미도 구분한다.
- 추천: 원본 위치·failure ID·안정적인 `hold_version`으로 대상을 고정한다. owner 변경에도 증가하는 기존 `state_version`을 보류 버전으로 그대로 쓰지 않는다.
- 추천: 요청·회차·실행 ID를 구분하고 한 파티션/대상에 미종료 운영 요청 하나만 허용한다. SUSPENDED도 미종료다.
- 추천: 소비 복구 단계는 `PENDING → DB_APPLIED → OFFSET_CONFIRMED → RESUMED → COMPLETED`, 자동 복구 상태는 별도로 둔다.
- 추천: 실행권 60초·잔여 20초 이하 단계 경계 갱신, DB 트랜잭션 5초·Kafka API 5초를 초기값으로 둔다.
- 추천: 회차당 실패 5회·진행 없는 인수 5회·실행 가능한 무진행 시간 10분이면 영속 중단한다. 재시작/인수로 초기화하지 않는다.
- 외부 HTTP·Kafka 대기 중 DB 잠금을 유지하지 않는다. 실제 승인/환불·알림 효과는 기존 작업자·고정 키·원장 확인으로 추적한다.
- 종결은 정상 Inbox 성공과 별도 기록이다. DLT·오류·원본을 보존하며 결제/환불·수량·T0/D를 임의로 변경하지 않는다.
- 기존 017의 결제 명령/알림 partition 2 HALTED·원장·named volume은 근거 있는 복구 검증 대상으로 보존한다. 삭제·reset으로 대체하지 않는다.
- 기준 구현/필수 검증 후 핵심 6개 동시 준비 → 사용자 작성 → 묶음 리뷰/관련 재검증 → 임시 표식 정리까지 완료 기준이다.
- 추천값·예정 검증은 실행 성공으로 세지 않는다. 실제 결과는 구현 후 같은 번호의 결과 문서가 소유한다.
- [A/B/C별 완료 조건·안전한 검증 사례](#verification)와 [실행 결과의 사례 연결/검증 한계](../018-operational-recovery-api.md#final-results)를 함께 본다. 상세 설계와 기존 사용자 코드·원본/원장은 보존했다.

<a id="starting-point"></a>

## 현재 코드에서 확인한 출발점

2026-12-01 로컬 head `6f55e5d78e877bfad1a5712b49834298713479e8`의 정적 확인이다. 원격/컨테이너 상태를 새로 검증한 결과가 아니다.

| 현재 근거 | 018에서 연결할 내용 |
|---|---|
| [JdbcInbox](../../../services/group-purchase-service/src/main/java/com/example/grouppurchase/inbox/infrastructure/JdbcInbox.java)의 `restorePartition`은 owner token·state_version 증가 | 재할당에도 유지되는 보류 버전 추가. 실제 할당 인수와 주기 메타데이터 확인 분리 |
| 같은 클래스 `eligible/begin`은 HALTED 거절·일반 처리 5회 한도 | 운영 실행권·회차를 검사하는 별도 진입점. 일반 횟수를 삭제하거나 단순 ACTIVE 전환으로 우회하지 않음 |
| [InboxConsumerLoop](../../../services/group-purchase-service/src/main/java/com/example/grouppurchase/infrastructure/messaging/InboxConsumerLoop.java)의 poll 스레드가 consumer 조작 | 같은 스레드에서 운영 단계 수행. HTTP 스레드는 영속 접수만 담당 |
| [Inbox 스키마](../../../services/notification-service/src/main/resources/db/migration/V2__inbox.sql)의 원본·소비 위치·owner·DLT | 서비스별 운영 요청/회차/실행/종결을 추가하고 기존 원본 재사용 |
| [Gateway 인증 필터](../../../infrastructure/api-gateway/src/main/java/com/example/apigateway/AuthRouteFilter.java)는 BUYER/SELLER 정책·공동구매 credential | OPERATOR 정책·대상 서비스별 credential 선택 추가. 외부 신원 헤더 제거 유지 |
| [회원 Role](../../../services/member-service/src/main/java/com/example/member/domain/member/Role.java)·DB·인증 응답에 OPERATOR 존재 | 새 역할 체계 없이 [기존 명시적 관리 도구](../../../scripts/member-tool.py) 사용 |
| [공동구매 신원 검사](../../../services/group-purchase-service/src/main/java/com/example/grouppurchase/web/GatewayIdentityInterceptor.java)의 요구 역할 enum은 BUYER/SELLER | OPERATOR를 추가하고 운영 경로에서 호출자·역할 최종 검사 |
| [결제](../../../services/payment-service/src/main/java/com/example/payment/config/SecurityConfiguration.java)·[알림](../../../services/notification-service/src/main/java/com/example/notification/config/SecurityConfiguration.java)은 업무 HTTP 기본 거절 | 운영 경로만 검증한 Gateway 호출·신원·OPERATOR로 허용 |
| [결제 작업](../../../services/payment-service/src/main/resources/db/migration/V4__payments.sql)·[Saga 작업](../../../services/group-purchase-service/src/main/resources/db/migration/V6__purchase_saga.sql)·[알림 전달](../../../services/notification-service/src/main/resources/db/migration/V3__notifications.sql)에 상태/선점/이력 존재 | SUSPENDED 재예약과 운영 이력을 원자 연결. 외부 키·입력·커서·다음 동작 유지 |
| 017 [제품 검증](../017-notification-domain.md#final-results)의 원본/DLT/HALTED 보존 | 실제 보존 자료에서 위치·바이트·주입 근거를 대조한 후 API 처리. 문서만 보고 무조건 종결하지 않음 |

<a id="scope"></a>

## 범위·구성과 대안

추천은 기존 세 업무 서비스 내부의 `operations/domain`, `operations/application`, `operations/interfaces`, `operations/infrastructure`다. 도메인은 HTTP·JDBC·Spring Security에 의존하지 않으며 접수·재개·종결 조건을 표현한다. 어댑터는 기존 Inbox/작업자의 트랜잭션에 연결한다. 기존 서비스 전체 패키지 재편·공유 업무/메시징 모듈 추출은 범위에 넣지 않는다.

| 대안 | 비용·판단 |
|---|---|
| SQL/Kafka CLI 직접 해제 | 권한·대상 버전·멱등 접수·복구 이력의 일관성이 부족해 제품 복구 수단으로 채택하지 않음 |
| 중앙 복구 서비스·통합 DB | 조회는 편하지만 업무 DB 소유권·여러 서비스 원자성·자격 증명 관리가 늘어 초기 보류 |
| 소유 서비스 API·Gateway 고정 라우트 | 서비스별 구현 비용이 있지만 현재 DB/작업자 경계와 일치해 추천 |

서비스 간 통합 목록/원자적 복구는 제공하지 않는다. 관련 ID로 서비스별 기록과 PG/수신 원장을 대조하며 다른 업무 DB 계정을 사용하지 않는다. 무효성·필요 업무 누락 여부를 입증할 수 없거나 이력이 유실된 경우에는 보류 유지도 정상 결과다.

<a id="api-contract"></a>

## API·권한·감사 계약

Gateway의 `/api/operations/{service}`가 기준이다. 각 서비스는 자기 service 값만 수용하며 경로·HTTP 메서드를 허용 목록으로 고정한다. `/internal/**`, Actuator, 임의 서비스명/URL로 우회 전달할 수 없다.

| 메서드·하위 경로 | 결과 |
|---|---|
| `GET /work-items?kind=&state=&cursor=&limit=` | 종류별 미완료·중단 목록. kind 필수, 기본 20·최대 50, `(createdAt,id)` 정렬·필터에 결합한 커서 |
| `GET /work-items/{kind}/{id}` | 상태·버전·업무 ID·다음 일정·오류·선점 만료·관련 요청/이력. PG 작업은 종류+business ID |
| `GET /partitions?state=&cursor=&limit=` | 자기 소비 그룹/역할의 보류·복구 중·OFFSET_GAP, 다음/실패 위치·holdVersion·담당/설정 상태 |
| `GET /failures/{failureId}` | 원본 위치·해석 가능한 업무 ID·오류·DLT 위치·원본 SHA-256·관련 요청/종결 |
| `GET /failures/{failureId}/source` | 별도 접근 감사 후 원본 다운로드. key/value·헤더 중복/순서·timestamp/epoch를 손실 없는 Base64 자료로 반환 |
| `POST /requests` | 요청·첫 회차·접수 이력 원자 저장. `202`·request ID·Location, 실제 실행은 기다리지 않음 |
| `GET /requests?state=&cursor=&limit=` · `GET /requests/{requestId}` | 요청·회차 한도/오류·단계·실행 이력·대상 업무 진행 |
| `POST /requests/{requestId}/resumptions` | 중단된 같은 요청에 새 회차 추가, `202`·cycle ID. 완료 단계 유지 |
| `POST /requests/{requestId}/withdrawals` | DB 적용 전 중단 요청만 철회. 보류/이력 유지. 철회 완료는 원본 해결이 아님 |

목록에는 원본 바이트를 싣지 않는다. 다운로드는 단일 원본·013 실제 저장 한도·no-store·다운로드 형식을 사용하고 원본을 HTML/로그로 렌더링하지 않는다. 정상 API 응답/로그에 세션·credential·secret을 넣지 않는다. 실패 원본에는 외부에서 받은 비정상 데이터가 포함될 수 있어 원본 접근 감사도 보존한다.

기존 회원 서비스의 현재 세션·계정 상태·OPERATOR 확인을 사용하고 모든 POST는 CSRF를 검증한다. Gateway가 외부 `X-Authenticated-*`·`X-Internal-*`를 제거한 뒤 검증 신원과 **대상 서비스별 서로 다른** credential을 전달한다. 결제/알림에는 Gateway 호출용 secret을 추가하며 PG/수신기 credential을 재사용하지 않는다. 서비스도 호출자·credential·단일 유효 신원 헤더·OPERATOR를 검사한다.

운영 역할은 기존 `member-tool.py`의 명시적 절차로 부여한다. 일반 회원이 스스로 운영 역할을 정하는 API는 없다. 역할 제거/계정 비활성화/로그아웃은 다음 API 호출부터 반영한다. 이미 접수한 요청은 서비스 실행권으로 이어가며 세션 만료로 업무를 롤백하지 않는다. 재개·철회 등 새 조작에는 현재 권한을 다시 확인한다.

### 입력·멱등성·오류

모든 POST는 기존 `Idempotency-Key` 규격을 따른다. 소유 서비스 안에서 `(actorId, operation, key)`를 유일하게 저장하고 API 경로·대상·작업·예상 버전·사유·근거를 정규화해 비교한다. actor/시각은 서버 기록이다. 같은 키/같은 내용은 고정 접수 응답과 같은 request/cycle/withdrawal ID, 다른 내용은 409다. 재응답 전 현재 권한을 확인하고 최신 진행은 Location에서 조회한다.

요청은 `action,target,expectedVersion,reasonCode`·사유·수정/종결 근거를 받는다. 원본 target은 `failureId,consumerGroup,consumerRole,topic,topicId,partition,offset,holdVersion` 전부를 대조한다. 다른 작업은 종류·고정 ID·recoveryVersion을 대조한다. UUID/정수 범위·서비스/작업 조합·중복 JSON 키·본문 32 KiB 상한을 검사하며 알 수 없는 입력 필드는 거절한다. 사유 1~1000자, 근거 최대 10개·참조당 512자·SHA-256/확인 결과를 제한된 구조로 받는다. 입력한 URL/경로를 서버가 임의로 열지 않는다.

400 형식 오류, 401 미인증, 403 CSRF/권한/호출자 거절, 404 자기 서비스에 없는 대상, 409 키/버전/미종료 요청 충돌·허용되지 않는 행위, 503 접수 DB/인증 확인 불가다. 기존 Gateway 502/504 분류도 유지한다. 접수 뒤 실행 오류는 요청 상태에 남긴다. 응답 유실은 같은 키로 확인하며 새 업무 ID로 대체하지 않는다.

<a id="actions"></a>

## 대상별 동작과 완료 의미

| action · 대상 | 조건·보존할 내용 | 운영 요청 완료 |
|---|---|---|
| `REPROCESS_SOURCE` · 실패 원본 | HALTED·정확한 원본/보류 버전. 같은 bytes·역할·업무 ID로 기존 decoder/handler 실행 | Inbox·업무·필요 Outbox 커밋 + 해당 원본 위치 정리 + 후속 재개. 외부 업무 완료와 별개 |
| `TERMINATE_SOURCE` · 실패 원본 | 같은 보류 대상·아래 무효성/업무 누락 없음 근거 | 별도 종결 커밋 + 원본 하나만 넘긴 위치 정리 + 재개 |
| `RESUME_OUTBOX` · 공동구매/결제 | SUSPENDED·유효 선점 없음. ID/key/envelope/sequence·시도 이력 유지 | READY 재예약과 요청 결과 원자 저장, `RETRY_SCHEDULED`. PUBLISHED와 구분 |
| `RESUME_DLT` · 세 서비스 실패 보관 | DLT_BLOCKED·같은 원본/전송 이력. 크기/원인 미수정이면 재중단 | 전송 재예약. DLT_STORED/원본 복구/파티션 해제와 구분 |
| `RESUME_PAYMENT` · 승인/환불 작업 | SUSPENDED·기존 pg_key/입력/external_started·결과/원장 확인 유지 | 기존 PG 작업자 READY 예약. 승인/환불 결과를 운영 API에서 생성하지 않음 |
| `RESUME_SAGA` · 공동구매 정리 | SUSPENDED·같은 task/round/종류/cursor·현재 업무 상태 검사 | 기존 Saga 작업 예약. 이미 처리한 참여 반복 금지 |
| `RESUME_NOTIFICATION` · 알림 전달 | SUSPENDED·고정 안내/요청/기한/next_action·시도/receipt 유지 | 기존 전달 예약. ACCEPTED/EXPIRED는 검증한 수신 원장만 근거 |

자연 진행 중 READY/RETRY_WAIT/IN_FLIGHT·미완료 UNKNOWN은 조회하며 강제 실행을 겹치지 않는다. PUBLISHED/FINISHED/ACCEPTED/EXPIRED 재개는 거절한다. 살아 있는 선점을 운영 API가 빼앗지 않는다. 외부 시작 가능성이 있으면 기존 조회/같은 키 복구를 유지하고, 이미 영속화한 `next_action=POST` 등을 무조건 LOOKUP으로 초기화하지 않는다.

OFFSET_GAP·토픽 ID/파티션 수 불일치·보존 시작보다 앞선 미완료 위치는 **조회·근거 확인 후 보류 유지**다. earliest/latest·새 소비 그룹·토픽 재생성·볼륨 삭제로 해제하는 API는 없다. 원본/구간과 정당한 업무를 입증할 수 없는 이력 유실까지 018 완료로 표시하지 않는다. 현재 할당·토픽·보존 범위가 유효한 HALTED가 이번 자동 실행 경계다.

### 무효 원본 종결 근거

원본 위치·전체 원본 SHA-256·생산자/검증 시나리오 근거·관련 업무 상태·필요한 승인/환불/결과 반영의 누락 여부·확인자/시각을 저장한다. 근거 종류는 `CONTROLLED_TEST_RECORD`(격리 검증의 무효 주입 원본)와 `PRODUCER_INVALID_RECORD`(생산 측에서 무효 확인)로 제한하는 것을 추천한다. 생산/주입 기록과 업무 대사 자료를 각각 연결한다.

서버는 자료·원본 일치·자기 DB의 관련 미완료/충돌을 검사한다. 타 시스템 사실을 입력 문자열로 자동 증명했다고 취급하지 않으며 운영자의 명시 확인과 근거 원본이 필요하다. 관련 유효 업무가 남거나 결과 불명이 확인되면 거절한다. 해석 불가·업무 행 없음·재시도 소진·오래됨·DLT 성공만으로 종결하지 않는다. 영향이 불명확하면 보류한다.

종결은 해당 위치의 별도 disposition이다. 원본 수정·정상 Inbox 성공 기록을 만들지 않는다. 이미 정상 처리된 원본과 모순되는 종결은 거절한다. 재전달 시 원본 지문까지 대조해 같은 위치의 종결 적용만 잇는다.

<a id="storage"></a>

## 저장 모델·버전·잠금

각 소유 DB의 `app` 스키마에 다음 기록을 추가한다. 서비스 간 FK/트랜잭션은 없다. 기존 migration은 수정하지 않고 신규 V 번호는 구현 착수 때 최신 상태에 맞춘다.

| 기록 | 주요 필드·제약 |
|---|---|
| `operation_requests` | request ID·actor/action·정규화 target/지문·최초 버전·current cycle·phase/status/version·고정 접수 응답·시각/원인. 원본은 failure FK/위치/지문 연결 |
| `operation_idempotency` | actor/operation/key PK, 입력 지문과 request/cycle/withdrawal·고정 응답. 접수 작업과 원자 저장 |
| `operation_cycles` | request/cycle number 유일, 사람·사유/수정 근거·회차 한도·실패 수·무진행 인수/시간·다음 시각·최종 진행. 한 활성 회차만 허용 |
| `operation_executions` | 실행 ID·request/cycle·owner token·선점/기한/끝 시각·시작/종료 단계·결과/오류. 인수마다 새 ID |
| `operation_audit_events` | actor/request/cycle/execution·접수·민감 원본 접근·재개·철회·단계·중단·종결. 변경/삭제 API 없음 |
| `inbox_source_dispositions` | group/role/topic ID/partition/offset 유일, failure FK·원본 지문·TERMINATED 근거/request/actor/time. 일반 Inbox 성공과 분리 |

요청 status는 `QUEUED/RUNNING/RETRY_WAIT/WAITING_DEPENDENCY/SUSPENDED/COMPLETED/REJECTED_STALE/WITHDRAWN`으로 두고, phase와 분리한다. 중단·대기는 도달한 phase를 잃지 않는다. 재예약 요청은 DB 적용/COMPLETED를 한 트랜잭션에 저장하며 offset 단계가 없다. 성공 결과 코드 `SOURCE_REPROCESSED/SOURCE_TERMINATED/RETRY_SCHEDULED`로 의미를 구분한다.

미종료 대상 키에 partial unique index를 둔다. 소비 복구는 `(group,topicId,partition)`을 공유해 재처리/종결 동시 실행을 막는다. SUSPENDED도 미종료여서 같은 요청을 재개하거나 안전하게 철회하기 전 다른 요청은 거절한다. DLT 재예약은 별도 실패 보관 대상 키를 쓰며 종결을 변경하지 않는다. COMPLETED/WITHDRAWN/적용 전 REJECTED_STALE만 슬롯을 해제한다.

파티션에는 `hold_version`, `recovery_request_id`, `RECOVERING` 상태를 추가한다. hold_version은 새 실패/위치·보류 원인 변경·해결에 증가하며 같은 실패의 운영 재시도·owner 교체에는 유지한다. 기존 state_version은 행 변경 경합 제어에 유지한다. DB 적용 전에는 최초 holdVersion을, 적용 뒤에는 요청이 저장한 적용 후 버전/근거를 검사한다. 자기 변경·재할당을 무조건 최초 버전 충돌로 처리하지 않는다.

기존 `failure_offset >= next_offset` 제약은 일반 HALTED/RETRY_WAIT에 유지하고 RECOVERING에는 별도 제약을 둔다. DB 적용 뒤에는 `next_offset=F+1`·DB_APPLIED·RECOVERING·원본 연결을 함께 저장해 Kafka 정리 전 일반 소비를 막는다. `eligible/begin/restore/refreshWaiting` 모두 RECOVERING을 인식한다. 시작 복원에서도 이 상태의 위치를 일반 자동 복원 커밋으로 먼저 넘기지 않는다.

재예약 대상에는 `recovery_version bigint`를 추가하고 선점/결과/중단/재예약 등 운영 판단에 영향을 주는 전이마다 증가시킨다. DLT는 실패 행의 DLT 전송 상태 버전을 사용한다. 최초 expectedVersion으로 접수/실행 직전 검사하고 적용 뒤에는 요청에 저장한 결과로 복구한다. 일반 worker 선점과 운영 재개는 같은 대상 행에서 경합한다.

잠금 순서는 소비에서 `partition → request → cycle/execution → failure/disposition → 기존 업무 순서`다. 소비 요청의 재개/철회도 같은 순서를 따른다. 작업 재예약은 `request → cycle/execution → 기존 worker 잠금 순서`다. 대상 행을 잡은 뒤 요청을 역순으로 잠그지 않는다. 알림 notification→delivery, Saga purchase/round→task, Outbox stream/message 등 기존 순서를 지킨다. 후보 조회는 오래 잠그지 않고 선점 시 재검사한다.

실행권 확인·업무/단계 변경·이력은 같은 짧은 트랜잭션으로 저장한다. 같은 행 잠금에 인수도 경합시키고 현재 claim ID/기한·owner·대상 버전·회차 활성 상태를 검사한다. 최종 조건부 반영 시 만료 등 조건이 깨지면 업무 변경을 포함해 롤백한다. 실패/완료 표시도 같은 제한이다. [PostgreSQL 행 잠금](https://www.postgresql.org/docs/18/explicit-locking.html)을 조합한 정합성은 프로젝트 통합 테스트로 확인한다.

<a id="consumer-recovery"></a>

## 소비 복구 단계와 위치 정리

HTTP 스레드는 접수만 한다. 기존 poll 스레드가 자기 할당의 요청을 읽고 poll 사이 운영 단계 하나만 진행한다. 같은 파티션 일반 record와 겹치지 않고, 정상 파티션/그룹 참여가 계속되도록 운영 처리량을 제한한다. [KafkaConsumer의 스레드 제약·position/committed 구분](https://kafka.apache.org/41/javadoc/org/apache/kafka/clients/consumer/KafkaConsumer.html)에 따른 설계다.

| 단계 | 실행·저장·중단 후 복구 |
|---|---|
| PENDING | 현재 assignment·토픽 ID/개수·보존 범위·원본/holdVersion·기존 처리/종결을 확인. 원본은 소유 DB에서 읽고 bytes/지문 대조 |
| 실행권 확보 | 유효한 기존 실행권이 없거나 안전한 해제 기록이 있을 때 새 ID 확보. owner token 변경만으로 미만료 실행권 무시 금지 |
| DB_APPLIED | 운영 전용 attempt로 기존 decoder/handler 실행. Inbox·업무·필요 Outbox·운영 단계·소비 위치 원자 저장. 종결은 별도 disposition/근거·단계·위치 원자 저장 |
| OFFSET_CONFIRMED | DB 잠금 해제 후 현재 담당자가 DB 근거/안전 위치와 Kafka committed 대조. 필요한 범위만 commitSync하고 재확인 |
| RESUMED | 현재 assignment/실행권·정리 위치 재확인 후 seek/resume. 메모리 효과이므로 재시작/인수 때 다시 수행 |
| COMPLETED | 재개 관찰과 요청 결과 저장, 파티션 ACTIVE·실패 연결 해제·holdVersion 증가. 다음 poll부터 정상 소비 |

실패 위치 F·반영 후 N=F+1의 원본 지문/업무 또는 종결 근거가 일치해야 한다. offset 숫자가 연속이라는 가정은 하지 않는다. F가 DB의 연속 완료 경계 이후 최초 미처리 record임을 기존 소비 근거로 확인하고, 더 앞의 실제 미처리 원본이 있으면 중단한다. API 입력으로 임의 N을 받지 않는다.

committed<N 또는 없음이면 토픽/보존 범위·DB 완료 근거를 재확인해 N만 커밋한다. 이미 N이면 업무를 반복하지 않는다. committed>N은 그 위치까지 **연속 완료/종결 근거**가 입증될 때만 유지하고 그렇지 않으면 OFFSET_GAP으로 보류한다. 더 큰 커밋을 N으로 되돌리거나 미처리 건을 건너뛰지 않는다. position만으로 커밋 성공을 판단하지 않는다.

커밋 응답 유실/재할당 오류는 성공으로 단정하지 않는다. 현재 담당자가 DB·committed를 다시 대조한다. DB_APPLIED 뒤에는 이미 반영한 업무/종결을 반복하지 않는다. 일반 재수신도 disposition을 먼저 대조해 종결한 malformed 원본을 decode 실패로 다시 보류하지 않게 한다. DB에 저장한 RESUMED만으로 새 assignment에서 재개를 생략하지 않는다.

revoked에서는 새 운영 단계 중단과 조건부 안전 해제를 시도하고, lost에서는 새 커밋/재개를 하지 않는다. 해제 불명은 기한까지 기다린다. 새 owner는 저장 근거에서 이어간다. 30초 메타데이터 확인은 실제 할당 인수와 분리해 owner/실행권을 불필요하게 교체하지 않는다. [재할당 콜백의 차이](https://kafka.apache.org/41/javadoc/org/apache/kafka/clients/consumer/ConsumerRebalanceListener.html)를 따른다.

DB와 Kafka는 원자 커밋이 아니다. 소유권 상실을 아직 관측하지 못한 짧은 DB 처리가 먼저 커밋할 수 있다. 파티션 행 경합·처리/종결 유일성으로 새 owner의 이중 효과를 막으며 DB token으로 Kafka 세대까지 원자 제어하거나 외부 효과를 물리적으로 취소한다고 주장하지 않는다.

```mermaid
sequenceDiagram
    actor O as 운영자
    participant G as Gateway/회원 인증
    participant A as 소유 서비스 운영 API
    participant D as 소유 DB
    participant C as 현재 담당 poll 스레드
    participant K as Kafka
    O->>G: POST 요청 (세션·CSRF·멱등 키)
    G->>G: 현재 OPERATOR·대상 credential 확인
    G->>A: 검증 신원·내부 호출자
    A->>D: 요청 + 첫 회차 + 이력 COMMIT
    A-->>O: 202 + Location
    C->>D: 대상·owner·실행권 확인/선점
    C->>D: 재처리 또는 별도 종결 + DB_APPLIED COMMIT
    C->>K: committed 확인·필요한 N만 commit
    C->>D: OFFSET_CONFIRMED
    C->>K: 현재 담당 확인·seek/resume
    C->>D: ACTIVE + COMPLETED COMMIT
    O->>A: GET 요청/대상 진행
    A-->>O: 원본 복구·외부 업무 진행 구분
```

다이어그램은 예정 설계다. 구현 결과에는 실제 검증한 HTTP 흐름을 넣는다.

<a id="lease-budget"></a>

## 실행권·한도·수동 재개

운영 실행권은 PostgreSQL `clock_timestamp()`·`timestamptz(6)` 기준이다. 행 잠금 획득 **후** 얻은 DB 시각으로 만료를 재검사하고 한 판정의 시각은 한 번 읽어 재사용한다. 대기 전 시각/앱 서버 시각으로 만료 실행권을 부활시키지 않는다. [DB 시각 함수 차이](https://www.postgresql.org/docs/18/functions-datetime.html)는 이 선택의 근거이며 실행권 제어는 별도 통합 검증 대상이다.

| 초기 추천값 | 적용 |
|---|---|
| 실행권 60초 | 단계 경계 잔여 20초 이하일 때 아직 유효한 같은 ID/owner만 60초로 갱신. 진행 없는 별도 heartbeat 연장 금지 |
| DB 5초 / statement 4초 / lock 2초 | 기존 Inbox 기준 유지. 최종 반영 때 권한·기한·회차 재검사 |
| Kafka API 5초 / poll 500ms | poll 사이 운영 단계 하나, 외부 PG/수신기 HTTP를 소비 단계에 넣지 않음 |
| 실패 5회 / 무진행 인수 5회 / 실행 가능 무진행 10분 | 하나라도 도달하면 회차 SUSPENDED·원본/도달 단계/이력 유지 |
| 운영 단계 재시도 1·2·4·8·16초 | 0~20% 무작위 차이와 nextAt 영속화. 일반 소비/Outbox/PG/알림 정책과 별개 |

회차는 첫 접수·사람의 명시 재개에서만 만든다. 실행 ID 교체/재시작/재할당은 같은 회차다. 일반 Inbox 5회 누적을 보존하며 운영 attempt에 request/cycle을 연결해 별도 회차 예산을 적용한다. 일반 횟수를 0으로 덮거나 기존 시도를 삭제하지 않는다.

시도 시작/예산 예약을 먼저 영속화한다. 결과 저장 전 죽으면 새 담당자가 처리/종결/커밋 근거와 미완료 시도를 대조해 중단 이력으로 닫는다. 확보/갱신은 실질 진행이 아니며 반복 인수 한도를 초기화하지 않는다. DB_APPLIED·OFFSET_CONFIRMED·실제 재개/완료처럼 단계가 앞으로 바뀔 때만 진행으로 센다.

명확한 공통 DB/Kafka 장애는 `WAITING_DEPENDENCY`로 구분한다. 개별 예산은 조정 이력으로 환원하되 원래 기록을 삭제하지 않는다. DB가 꺼져 저장할 수 없으면 새 업무/소비 위치 변경을 멈추고 복구 후 미확정 트랜잭션부터 대조한다. 공통 장애는 원본 무효 근거가 아니다.

무진행 시간은 현재 담당자가 실행 가능하고 공통 장애가 아닌 구간만 DB 시각으로 누적한다. 최대 5초 간격의 관측 구간을 누적하고 긴 미관측/재시작 공백을 임의로 실행 가능 시간에 더하지 않는다. 누적값은 재시작으로 초기화하지 않는다. 전체 wall age·소유자 부재 시간도 별도 조회한다. 예산 조정/진행 반영은 같은 회차·현재 실행권 조건으로 저장한다.

코드/입력/근거 충돌은 즉시 SUSPENDED다. 적용 전 다른 실패/버전으로 바뀐 것이 확정되면 REJECTED_STALE로 끝내고 새 실패에 적용하지 않는다. 적용 뒤에는 최초 버전 차이로 폐기하지 않고 저장된 적용 근거에서 잇는다. SUSPENDED·공통 의존 대기·담당자 없음·제품 소비 DISABLED를 구분한다.

수동 재개에는 현재 requestVersion/cycle·대상/도달 단계·원인 수정 근거를 요구한다. 잠금 아래 중단·유효 실행권 없음·대상 유효성을 확인해 이전 회차를 닫고 새 회차 하나를 추가한다. 이력·누적값·완료 단계 유지, 회차 한도는 서버 설정이며 요청자가 무제한으로 지정하지 않는다. 중복 키/동시 재개는 한 회차만 만든다.

행위 변경이 필요하면 **DB_APPLIED 전** SUSPENDED·유효 실행권 없음인 요청만 철회한다. requestVersion·원본/보류 버전·사유를 검사해 WITHDRAWN/감사를 원자 저장하고 보류는 유지한다. 새 근거의 종결 등은 이후 새 요청이다. 적용 뒤 철회/행위 변경은 거절하고 같은 요청의 위치 정리를 마친다.

중단/장기 대기는 기존 Actuator의 낮은 cardinality 지표·구조화 로그·운영 조회에 노출한다. request/업무 ID는 로그에 두고 메트릭 라벨로 쓰지 않는다. 외부 운영 알림 전달은 019의 Kafka 비의존 경로에서 완성한다.

<a id="implementation-order"></a>

## 구현 묶음과 핵심 6개 직접 작성

| 묶음 | 구현·해당 묶음의 검증 |
|---|---|
| A 조회·권한·영속 접수 | 세 서비스 migration/조회·Gateway OPERATOR/서비스별 secret·세션/CSRF·멱등 접수·회차/감사. 위조/직접 접근·동시 요청·응답 유실 검증 |
| B 원본 복구·종결·파티션 재개 | holdVersion/RECOVERING·운영 전용 처리·종결·poll 연결·실행권/한도·정확한 위치·중단/재할당. 보존 HALTED의 실제 근거 확인과 복구 |
| C 중단 작업 재개·제품 검증 | Outbox/DLT/PG/Saga/알림 재예약·기존 worker 연결, Compose/Windows JAR·의존 장애·회귀·직접 테스트/설명/결과 기록 |

A/B/C는 한 018의 세부 순서다. 승인된 구현 범위를 단계별 확인 질문으로 다시 나누지 않는다. 기준 구현·필수 검증 뒤 아래 6개를 동시에 준비한다. 사용자 작성·묶음 리뷰·관련 재검증·임시 표식 정리 전에는 전체 완료로 표시하지 않는다.

| Step | 핵심 구간·학습 목적 | 예정 위치 |
|---|---|---|
| 1 | 멱등 접수·대상 버전·충돌 요청 직렬화 | operations/application·소유 DB 저장 어댑터 |
| 2 | DB 시간 실행권 확보/인수·반영 시 권한 재검사 | operations/infrastructure의 실행권 저장 |
| 3 | 원본 재처리의 Inbox/업무/Outbox/진행 원자성 | InboxProcessor 운영 진입점, 세 서비스 같은 계약 |
| 4 | 무효 종결 근거·별도 disposition·정확한 위치 | operations/domain 정책·소비 저장 어댑터 |
| 5 | committed 대조·현재 담당자·중단 후 단계 복구 | 기존 InboxConsumerLoop 운영 단계 |
| 6 | 같은 요청의 새 회차·동시 재개·한도/이력 보존 | operations/application 수동 재개·저장 |

예정 파일은 설계에서 만들지 않는다. 실제 Step은 구현 결과 문서에 최종 파일·클래스/메서드·상대 소스 링크를 각 행에 제공한다. 기존 사용자 작성 코드를 보존하고 검증한 기준 구현만 참고 주석으로 전환한다.

### 변경 예정 파일

- 세 서비스의 `src/main/java/.../operations/**`, 신규 Flyway migration·관련 테스트. 도메인의 DDD 의존 방향 유지.
- 세 서비스 기존 `JdbcInbox/InboxProcessor/InboxConsumerLoop`·실패/재수신 처리와 대상 worker·Outbox/DLT의 버전/재예약 연결.
- Gateway `AuthRouteFilter/AuthCheckFailure`·라우팅/인증 테스트, 공동구매 신원 검사와 결제/알림 보안 경계.
- `config-repo`·서비스 local/docker 설정·`compose.yml`·secret 준비 도구: 대상별 Gateway credential·실행 한도. 기존 볼륨·토픽 ID·소비 기본 비활성 유지.
- `scripts/check-operations.py` 등 격리 검증·진단 도구, 필요한 테스트 source set. 검증 도구가 제품 JAR에 포함되지 않게 검사.
- `.github/workflows/`의 관련 check/이미지 검증 누적. 최종 전체 통합 021과 구분하고 이번 관련 CI를 미루지 않음.
- `Docs/implementation/018-operational-recovery-api.md` 결과/PowerShell 직접 테스트/실제 HTTP 시퀀스, `Docs/explanations/operational-recovery-api.md` 적용 설명, 짧은 인계·목록.

<a id="verification"></a>

## 검증·완료 기준

아래는 A/B/C의 완료 조건과 검증 기준이다. 각 행의 실제 실행/재사용 근거와 아직 실행하지 않은 조합은 [018 구현 결과](../018-operational-recovery-api.md#final-results)에서 구분한다. 이 기준 표 자체를 실행 성공 근거로 세지 않는다.

### 공통 준비·보존 조건

1. 착수 시 사용자 작성 코드·미커밋 변경·기존 migration checksum과 보존 자료 위치를 기록한다. 기존 직접 작성 본문을 비우거나 되돌리지 않고 신규 migration만 추가한다. 핵심 6개 학습 구간은 새로 검증한 구현에서 준비한다.
2. 017 named volume·토픽 ID/파티션 수·소비 그룹·실패 원본/DLT·업무/PG/SQLite 수신 원장·T0/D/수량을 먼저 대조한다. 백업은 일관성을 확보한 정지 상태 또는 해당 저장소의 안전한 백업 방식으로 별도 보관하며, 검증을 위해 원본 볼륨에 덮어 복원하지 않는다. secret·원본·원장 덤프는 Git/일반 로그에 싣지 않는다.
3. 새 실패 주입·프로세스 강제 종료·응답 유실·DB/Kafka/PG/수신기 장애·offset 경계 조작은 **별도 Testcontainers/독립 검증 스택과 테스트 ID**에서 수행한다. 기존 017 보존 스택의 중단 원본과 섞거나 그 원장을 초기화하지 않는다.
4. 보존 스택은 `final-inbox.json`·주입 기록·실제 바이트·업무/외부 원장으로 target과 복구 행위를 확정한 뒤 API로 한 대상씩 처리한다. 정상 원본은 원인 수정 후 재처리, 무효가 입증된 원본만 종결한다. 불명·이력 유실은 보류하고 사유를 남긴다. 새 스택의 성공으로 기존 보류 복구를 대신하지 않는다.
5. 소비 기본 false·기존 활성화 조건을 유지한다. 볼륨 삭제, 토픽 재생성, 새 소비 그룹, earliest/latest, 일괄 offset reset, 일반 시도/원장 삭제를 검증의 준비·정리·복구 수단으로 쓰지 않는다. 격리 자원만 식별해 정리하고 보존 스택의 원래 실행/소비 설정을 유지한다.

<a id="verification-a"></a>

### A · 조회·권한·요청/이력

| 항목 | 완료 조건 | 안전한 검증 사례와 기대 결과 |
|---|---|---|
| A1 소유권·조회 | 세 서비스가 자기 DB만 조회하고 종류/상태·버전·관련 요청·담당자·DISABLED/의존 대기/중단을 구분한다. 기본 20·최대 50, 정렬/필터에 결합한 cursor를 지킨다 | 격리 DB에 여러 상태와 같은 생성 시각의 대상을 준비해 페이지를 순회한다. 안정된 자료에서 누락/중복이 없고, 다른 종류/필터의 cursor·limit 51은 400, 자기 서비스에 없는 대상은 404다. 목록에 원본 bytes가 없다 |
| A2 외부 경로·세션·CSRF | 고정 `/api/operations/{service}`의 세 서비스만 전달한다. GET도 현재 세션/활성 계정/OPERATOR, 모든 POST는 CSRF를 검사한다 | 테스트 운영자·BUYER/SELLER로 GET과 접수/재개/철회를 각각 호출한다. 미인증 401, 권한/CSRF 오류 403, 운영자 정상 요청만 허용한다. 역할 제거·비활성·로그아웃 다음 호출부터 거절하며 잘못된 서비스/메서드·내부/Actuator 경로는 전달하지 않는다 |
| A3 내부 신뢰 | Gateway가 외부 신원/내부 헤더를 제거하고 대상별 credential을 설정한다. 소유 서비스도 caller·credential·단일 유효 신원·현재 OPERATOR를 검사한다 | 위조·중복 신원/credential 헤더, 타서비스 credential, 직접 서비스 접근을 시도한다. 위조 권한으로 접수/조회가 되지 않고 유효 내부 신뢰가 없는 요청은 403이다. 정상 Gateway 경로와 기존 구매 API 회귀를 함께 확인한다 |
| A4 원본 접근·입력 | 단일 원본 다운로드만 손실 없는 Base64·SHA-256·no-store·접근 감사로 제공한다. 본문/필드/형식 제한과 서버 측 actor/시각을 지킨다 | null/빈 값·중복/순서 있는 headers·timestamp/epoch를 가진 격리 원본을 내려받아 전체 지문과 대조한다. 감사 저장 불가 시 원본을 내주지 않는다. 알 수 없는 필드·중복 JSON 키·32 KiB 초과·잘못된 사유/근거는 400이며, 근거 URL/경로는 서버가 열지 않는다. 응답/로그에 secret·세션·원본 렌더링이 없다 |
| A5 영속 접수·멱등성 | 요청/첫 회차/멱등 응답/감사를 원자 저장한다. 같은 actor/operation/key·같은 입력은 같은 202·ID·Location, 다른 입력은 409다. 파티션/대상당 미종료 요청 하나다 | 접수 COMMIT 후 HTTP 응답을 격리 프록시에서 유실시켜 같은 키/본문으로 재전송한다. 요청/회차/접수 감사는 한 번만 생긴다. 두 JVM·두 운영자의 재처리/종결 동시 요청은 한 요청만 접수하고 나머지는 충돌한다. 오래된 버전은 409, DB/인증 확인 불가 시 503이며 부분 접수나 업무 효과가 없다 |
| A6 회차·철회·추적 | request/cycle/execution을 구분하고 변경/삭제 API 없는 이력으로 연결한다. 재개/철회는 최신 권한·requestVersion/cycle·근거를 다시 검사한다 | 중단 요청을 같은 키/다른 키로 동시에 재개해 새 활성 회차가 하나인지 확인한다. 적용 전·유효 실행권 없음인 중단 요청만 철회되고 보류는 유지된다. 재개/철회 경합은 한쪽만 적용, DB_APPLIED 이후 철회는 409다. 권한이 제거되면 멱등 재응답도 거절하고 이미 접수된 실행은 서비스 실행권으로 이어간다 |

<a id="verification-b"></a>

### B · 원본 재처리·종결·파티션 재개

| 항목 | 완료 조건 | 안전한 검증 사례와 기대 결과 |
|---|---|---|
| B1 대상 고정·담당자 | failure/group/role/topic ID/partition/offset/holdVersion·전체 지문이 일치한다. HTTP는 접수만 하고 현재 담당 poll 스레드가 처리한다 | 격리 HALTED에 재할당·30초 메타데이터 관찰·새 실패 전환을 각각 일으킨다. 관찰만으로 owner/실행권을 바꾸지 않고 실제 인수는 이전 실행을 차단한다. 같은 실패/회차는 유지하고 적용 전 다른 실패로 바뀌면 REJECTED_STALE, DISABLED는 자동 활성화/완료되지 않는다 |
| B2 원본 재처리 | 같은 원본/업무 ID로 기존 decoder/handler를 호출한다. Inbox·업무·필요 Outbox·운영 attempt/단계·next_offset·RECOVERING을 원자 저장한다. 일반 5회 이력은 유지한다 | 일반 5회 소진 원본의 원인을 수정해 운영 회차로 재처리한다. 트랜잭션 중 실패는 전부 롤백, DB_APPLIED 뒤 재시작은 저장 근거에서 이어가 업무 효과가 한 번이다. 원본/DLT/일반 시도는 삭제하지 않고 운영 attempt만 request/cycle과 연결한다 |
| B3 근거 있는 종결 | 생산/통제 주입 근거와 별도 업무 대사·전체 지문·확인자/시각·명시 확인이 있어야 한다. 별도 disposition으로 원본 하나를 종결한다 | 격리 무효 주입 원본만 충분한 근거로 종결한다. malformed·업무 행 없음·DLT 성공만 제시하거나 미확정 승인/환불·관련 유효 업무·지문 불일치가 있으면 거절한다. 정상 Inbox 성공/업무 효과는 생기지 않고 재전달은 같은 위치/지문 disposition을 확인한다. 불명은 HALTED 유지다 |
| B4 정확한 위치 | 실패 F에 대해 DB 근거로 N=F+1을 정한다. committed 확인·필요 커밋·재확인 뒤 실제 seek/resume을 수행한다. skip/되감기 없이 DB_APPLIED → OFFSET_CONFIRMED → RESUMED → COMPLETED로 잇는다 | 격리 Kafka에 실패 앞뒤 실제 record와 숫자상 offset 공백을 둔다. committed 없음/<N은 N만 커밋, =N은 업무 재실행 없음, >N은 그 위치까지 연속 완료 근거가 있을 때만 유지한다. 근거 없음은 OFFSET_GAP, 토픽 ID/파티션 수 불일치·보존 유실은 보류하며 position만으로 성공 판단하지 않는다 |
| B5 종료·재할당·늦은 결과 | DB 잠금 밖에서 Kafka 호출하며 단계마다 현재 assignment·owner·실행권을 검사한다. 재시작/인수 후 저장된 RESUMED와 무관하게 실제 재개를 다시 수행한다 | 격리 두 JVM에서 접수 직후·선점 후·DB COMMIT 전후·offset COMMIT 전후/응답 유실·resume 후 완료 저장 전에 실제 프로세스를 종료한다. 새 owner가 저장 근거/committed로 이어가고 이전 실행자의 늦은 완료/실패/해제는 진행을 덮지 못한다. revoked는 조건부 안전 해제, lost는 새 commit/resume 없이 중단한다 |
| B6 실행권·한도 | 잠금 획득 후 DB 시각으로 60초 실행권을 검사하고 유효한 같은 실행만 단계 경계 잔여 20초 이하에서 갱신한다. 실패 5회·무진행 인수 5회·실행 가능 무진행 10분 중 하나면 영속 중단한다 | 격리 DB 잠금 대기로 기한을 넘기고 앱 시각 차이·반복 crash/인수를 재현한다. 만료 실행권은 갱신/업무 반영되지 않고 최종 조건 실패 시 전체 롤백한다. 재시작·안전 해제·새 회차가 과거 이력/누적값/완료 단계를 지우지 않으며 무진행 heartbeat만으로 계속 살아남지 못한다 |
| B7 의존 장애·진행성 | DB/Kafka 공통 장애는 WAITING_DEPENDENCY와 예산 조정 이력으로 구분한다. 실행 가능 관측 구간만 무진행 시간으로 세고 정상 파티션 poll/heartbeat를 계속한다 | 격리 DB/Kafka를 중단·복구하고 담당자 부재/재시작 공백을 만든다. DB 불가 중 새 업무/위치 변경을 멈추고 복구 후 미확정 결과부터 대조한다. 공통 장애와 긴 미관측 공백이 개별 실패/무진행으로 잘못 소모되지 않으며 정상 파티션은 계속 처리된다 |

<a id="verification-c"></a>

### C · Outbox·DLT·결제·Saga·알림 재예약

공통 완료 조건은 대상의 최신 recoveryVersion·중단 상태·유효 선점 없음을 잠금 아래 검사하고 **기존 작업 재예약 + 운영 요청 COMPLETED/RETRY_SCHEDULED + 이력**을 원자 저장하는 것이다. 일반 worker와 같은 대상 행에서 경합한다. 아래 다섯 종류 각각에서 동시 요청/일반 worker 선점·COMMIT 뒤 응답 유실·재시작을 검증한다. 이미 적용한 요청은 재예약을 반복하지 않고 고정 응답/저장 결과로 확인한다. 자연 진행 중 READY/RETRY_WAIT/IN_FLIGHT·미완료 UNKNOWN과 완료 대상은 강제 재개하지 않는다.

| 항목 | 완료 조건 | 안전한 검증 사례와 기대 결과 |
|---|---|---|
| C1 Outbox | 공동구매/결제의 SUSPENDED만 READY로 예약하며 message ID/key/envelope/stream sequence·시도 이력을 보존한다 | 격리 발행 오류를 수정해 같은 요청을 반복/동시 접수한다. 예약 전후 필드가 같고 다음 메시지가 순서를 추월하지 않는다. 발행 응답 유실/재시작으로 같은 메시지가 다시 전달되어도 Inbox 업무 효과는 하나다. RETRY_SCHEDULED와 실제 PUBLISHED를 따로 확인한다 |
| C2 DLT | 세 서비스의 DLT_BLOCKED 전송만 같은 실패 원본/전송 식별자·이력으로 예약한다. 원본 해결·종결·파티션 해제와 독립이다 | 격리 크기/전송 원인을 수정한 뒤 재예약하고 전송 결과를 확인한다. 미수정이면 재중단하며 원본/DLT 이력은 남는다. DLT_STORED가 되어도 원본 HALTED는 유지된다. 응답 유실로 물리적 중복 전송이 가능하더라도 같은 실패와 연결되고 업무 재처리/해제 근거로 쓰지 않는다 |
| C3 결제 | SUSPENDED 승인/환불 작업을 기존 PG worker에 예약한다. pg_key·최초 입력·external_started·next_action·결과/이력을 유지하고 운영 API가 승인/환불 사실을 생성하지 않는다 | 격리 PG 원장 반영 후 HTTP 응답을 실제 유실시켜 중단/재개한다. 기존 조회/같은 키 복구가 이어지고 승인·환불 각각 원장 효과 하나, 금액/입력 동일이다. 미확정 결과를 새 키 재승인/환불로 우회하지 않고 업무 결과/Outbox와 PG 원장을 대조한다 |
| C4 Saga | SUSPENDED 정리 task의 ID/round/종류/cursor·이미 반영한 결과와 현재 업무 조건을 보존한다 | 격리 여러 참여 중 일부 처리 뒤 중단·재예약한다. 저장 cursor에서 이어가 이미 처리한 참여/환불/안내 의뢰를 중복 생성하지 않는다. T0/D·수량·회차/성사·무산 정책을 임의 변경하지 않고 최종 업무/Outbox·결제 결과를 대조한다 |
| C5 알림 | SUSPENDED 전달을 기존 안내 ID·고정 수신 요청/키·기한·next_action·시도/receipt로 예약한다. ACCEPTED/EXPIRED는 검증한 수신 원장에 근거한다 | 격리 SQLite 수신 원장 반영 뒤 응답 유실, 기한 전후 재개와 수신기 장애를 재현한다. 기존 POST/LOOKUP 진행을 지키고 안내/수신 효과 하나·기한 연장 없음·같은 receipt다. UNKNOWN/완료 작업 강제 재개는 거절하고 원장 불명은 완료로 꾸미지 않는다 |

### 묶음별 통과와 018 전체 완료 판단

- **A 통과:** A1~A6의 정상/거절/동시성 근거와 자기 DB 원자 저장·감사가 있다. A만으로 원본 복구나 외부 업무 완료를 주장하지 않는다.
- **B 통과:** B1~B7과 A의 권한/접수 경계를 함께 충족한다. 재처리는 SOURCE_REPROCESSED, 종결은 SOURCE_TERMINATED로 구분하고 정확한 위치 정리·실제 재개까지 확인한다. 원인 불명/이력 유실 보류는 사유와 남은 조치를 기록하며 해결 성공으로 세지 않는다.
- **C 통과:** C1~C5의 재예약 원자성·중복 효과 방지와 실제 worker 진행을 대조한다. RETRY_SCHEDULED는 예약 완료이며 PUBLISHED/DLT_STORED/PG 결과/Saga 완료/수신 결과와 각각 구분한다. PG/수신기 장애에서는 고정 키·입력·진행을 보존하고 기존 정책으로 복구한다.
- **018 전체 완료:** 실제 Gateway→세 서비스·Compose 전체 기동/재시작·Windows 제품 JAR·관련 구매/결제/알림 회귀·검증 probe의 제품 제외를 확인한다. 보존 스택의 복구 전후 원본/원장/토픽 ID를 대조하고 예상 변경만 설명한다. 핵심 6개 동시 준비 → 사용자 작성 → 묶음 리뷰/관련 재검증 → 임시 표식 정리, 결과/직접 테스트/적용 설명까지 마친다. 019~021 완료를 대신하지 않는다.

구현 결과에는 각 사례 ID(A1~C5)·실행 명령/환경·소스와 제품 JAR SHA-256·요청/회차/실행 ID·대상 버전/지문·전후 단계/committed·감사/업무/외부 원장 대사·예상/실제 결과를 연결한다. 새 실행/재사용 근거·최초 실패/수정/재검증·미검증/남은 보류·원격 상태를 구분한다. 원본 전문·credential을 결과 본문에 복사하지 않는다.

PowerShell 직접 테스트에는 작업 디렉터리·secret/운영자 준비·로그인/CSRF·조회/멱등 접수/진행 조회·주요 거절·복구 전후 대사·안전한 종료/복구를 복사 가능한 명령으로 제공한다. 이 표는 검증 기준이며 실제 실행 근거는 [018 구현 기록](../018-operational-recovery-api.md)이 소유한다.

[구현 목록](../README.md) · [MVP 잔여 범위](roadmap.md#mvp-status) · [프로젝트 인계](../../handoff.md)
