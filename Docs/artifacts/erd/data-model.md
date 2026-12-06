# 데이터 모델 (실제 migration 기준 물리 ERD)

2026-12-06 KST · 기준 소스 `eae36ca`(021 B head, 제품 코드는 main `12de561`과 같음). 이 문서는 **현재 구현된 테이블**만 그린다. 향후 구성은 넣지 않았다.

- 편집 원본은 같은 디렉터리의 `.mmd`, 열람용 출력은 같은 이름의 `.svg`다. GitHub에서는 SVG 링크를 열면 바로 보인다.
- ERD의 실선 관계는 **같은 DB 안의 실제 FK**만 뜻한다. 서비스 경계를 넘는 ID는 FK가 없는 논리 참조이며 [소유권 개요](#overview)의 점선으로만 표시했다.
- 컬럼은 migration의 최종 결과(후속 `ALTER` 반영)를 모두 적었다. 타입은 길이·정밀도를 생략했다(`varchar(128)` → `varchar`, `timestamptz(6)` → `timestamptz`). CHECK 제약은 허용 값 위주로 옆 설명에 적고, 복합 조건은 migration을 본다.
- 제외: Flyway 이력 테이블 `flyway_schema_history`(프레임워크 관리), 관측 SQL(`observation/work.sql`, 테이블을 만들지 않는 조회문).

<a id="overview"></a>

## 소유권 개요

[SVG](ownership-overview.svg) · [원본](ownership-overview.mmd)

![데이터 소유권 개요](ownership-overview.svg)

| 저장소 | 실행 위치 · 볼륨 | 접근 주체 | 근거 |
|---|---|---|---|
| member DB | `postgres` 컨테이너의 DB `member`, 스키마 `app` · `postgres-data` | member-service만(`member_app` 계정) | [V1](../../../services/member-service/src/main/resources/db/migration/V1__member_and_session.sql) |
| group_purchase DB | 같은 인스턴스의 DB `group_purchase` | group-purchase-service만 | [migration V1~V9](../../../services/group-purchase-service/src/main/resources/db/migration) |
| payment DB | 같은 인스턴스의 DB `payment` | payment-service만 | [migration V1~V7](../../../services/payment-service/src/main/resources/db/migration) |
| notification DB | 같은 인스턴스의 DB `notification` | notification-service만 | [migration V1~V6](../../../services/notification-service/src/main/resources/db/migration) |
| pg_mock DB | **별도** `pg-mock-postgres` 인스턴스 · `pg-mock-postgres-data` | pg-mock만(`mock_pg_app`) | [V1](../../../infrastructure/pg-mock/src/main/resources/db/migration/V1__pg_ledger.sql) |
| 업무 알림 수신 원장 | notification-mock 컨테이너의 SQLite `/data/receipts.sqlite` · `notification-ledger` | notification-mock만 | [receiver.py](../../../infrastructure/notification-mock/receiver.py) |
| 운영 알림 수신 원장 | operations-alert-receiver의 SQLite `/data/operations-alerts.sqlite` · `operations-alert-ledger` | operations-alert-receiver만 | [receiver.py](../../../infrastructure/operations-alert-receiver/receiver.py) |

DB와 계정은 [업무 DB 초기화](../../../infrastructure/postgres/init/010-service-databases.sh)가 서비스마다 하나씩 만들고 `PUBLIC` 권한을 회수한다. 서비스 간 테이블 공유나 DB 간 FK는 없다.

서비스 경계를 넘는 논리 참조(FK 없음):

| 값 | 저장하는 곳 | 원래 소유자 | 전달 방법 |
|---|---|---|---|
| `seller_id`, `buyer_id`, 운영 `actor_id` | 공동구매·결제·알림 DB | member `members.member_id` | Gateway가 넣는 `X-Authenticated-Member-Id` |
| `payment_attempt_id` | payment DB(PK), PG `pg_operation.payment_attempt_id` | 공동구매 `saga_payment_attempts.id` | 결제 명령 메시지 key·본문 |
| `pg_operation_id`, `approval_operation_id` | 공동구매·결제 DB | PG `pg_operation.operation_id` | PG 응답 → 결제 결과 메시지 |
| `group_purchase_id`, `round_id`, `participation_id`, `buyer_id` | notification DB | 공동구매 DB | `NotificationRequested` 메시지 |
| `notification_id` | 업무 알림 수신기 SQLite | notification DB | `POST /deliveries` 본문 |

<a id="tables"></a>

## 소유 DB별 테이블 목록

| DB | 업무 · 멱등성 | Outbox(발행) | Inbox(소비) · 운영 복구 | 도식 |
|---|---|---|---|---|
| member | `members`, `member_roles`, `SPRING_SESSION`, `SPRING_SESSION_ATTRIBUTES` | 없음 | 없음(Kafka 미사용) | [SVG](member.svg) · [원본](member.mmd) |
| group_purchase | `group_purchases`, `group_purchase_idempotency`, `purchase_rounds`, `participations`, `participation_idempotency`, `saga_payment_attempts`, `saga_refunds`, `saga_payment_idempotency`, `saga_tasks`, `saga_executions`, `saga_notifications` | `outbox_streams`, `outbox_messages`, `outbox_delivery_attempts` (결제 명령·알림 요청) | 공통 10개 | [SVG](group-purchase.svg) · [원본](group-purchase.mmd) |
| payment | `payment_attempts`, `payment_refunds`, `payment_intents`, `payment_operations`, `payment_executions`, `payment_deadline_decisions` | 같은 3개 (결제 결과) | 공통 10개 | [SVG](payment.svg) · [원본](payment.mmd) |
| notification | `notifications`, `notification_deliveries`, `notification_delivery_attempts` | **없음** — Kafka로 발행하지 않고 HTTP 전달 작업을 소유 | 공통 10개 | [SVG](notification.svg) · [원본](notification.mmd) |
| pg_mock | `pg_scenario`, `pg_operation`, `pg_ledger`, `pg_execution_attempt` | 없음 | 없음 | [SVG](pg-mock.svg) · [원본](pg-mock.mmd) |
| SQLite 2개 | 업무 수신기 `deliveries` / 운영 수신기 `receipts`, `receipt_alerts`, `alerts` | 없음 | 없음 | [SVG](receivers-sqlite.svg) · [원본](receivers-sqlite.mmd) |

<a id="inbox-and-operations"></a>

## 공통 Inbox·운영 복구 테이블 (DB별 독립)

[SVG](inbox-and-operations.svg) · [원본](inbox-and-operations.mmd)

공동구매·결제·알림 DB는 **같은 구조의 테이블 10개를 각자 따로** 가진다. 한 장으로 그렸지만 서로 다른 DB의 독립 테이블이며 서로 참조하지 않는다.

- Inbox 4개: `inbox_processed_messages`, `inbox_failures`, `inbox_partition_states`, `inbox_attempts`
- 운영 6개: `operation_requests`, `operation_cycles`, `operation_executions`, `operation_idempotency`, `operation_audit_events`, `inbox_source_dispositions`

| 차이 | group_purchase | payment | notification |
|---|---|---|---|
| Inbox migration | V5 | V3 | V2 (세 파일 내용 동일, 줄바꿈만 다름) |
| 운영 migration | V7 | V6 | V5 |
| `recovery_version` 트리거 대상 | `inbox_failures`, `outbox_messages`, `saga_tasks` | `inbox_failures`, `outbox_messages`, `payment_operations` | `inbox_failures`, `notification_deliveries` |
| 관측 시각 컬럼 추가 | V8·V9 (`saga_*`의 `result_applied_at` 등 포함) | V7 | V6 |

`inbox_partition_states.recovery_request_id`와 `inbox_attempts`의 원본 위치(group·topic_id·partition·offset)는 FK가 없는 연결이다. 원본 바이트는 `inbox_failures.raw_*`에 그대로 보존하고, 운영 재처리는 이 원본으로만 진행한다([흐름 ③](../sa/request-and-recovery-flows.md#reprocess)).

<a id="details"></a>

## 서비스별 도식

### member

![member ERD](member.svg)

`SPRING_SESSION.PRINCIPAL_NAME`은 `members`를 FK로 참조하지 않는다. 세션·속성은 Spring Session JDBC 표준 구조이며 같은 migration이 만든다.

### group_purchase

![group_purchase ERD](group-purchase.svg)

- 미종료 회차 1개(`one_current_round`), 참여당 미적용 결제 시도 1개(`one_unresolved_attempt`)는 **부분 unique 인덱스**로 강제한다.
- `outbox_messages`는 업무 테이블을 FK로 참조하지 않는다. 반대로 `saga_notifications.message_id`는 이미 저장한 알림 Outbox를 FK로 가리킨다.
- `participations.round_id`는 V6에서 추가한 nullable 컬럼이지만 V6이 기존 행을 모두 채웠다.

### payment

![payment ERD](payment.svg)

`payment_attempts.payment_attempt_id`는 공동구매가 만든 ID를 그대로 PK로 쓴다(DB 간 FK 아님). PG 호출 단위는 `payment_operations`(승인·환불 각 1건, `pg_key` unique)이고, 실행권·POST/LOOKUP 기록은 `payment_executions`가 복합 FK로 가리킨다.

### notification

![notification ERD](notification.svg)

### pg_mock

![pg_mock ERD](pg-mock.svg)

`pg_scenario`↔`pg_operation`은 양방향 복합 FK, 환불 `pg_operation`은 같은 테이블의 승인 행을 가리키며 승인 1건당 전액 환불 1건(`pg_one_full_refund`)만 허용한다. 금액 확정 사실은 `pg_ledger`에 1건씩 남는다.

### SQLite 수신 원장

![SQLite ERD](receivers-sqlite.svg)

두 SQLite는 다른 컨테이너·다른 볼륨의 별개 파일이다. 같은 그림에 둔 것은 크기 때문이며 서로 관계가 없다. 운영 알림 원장은 Alertmanager 웹훅만 저장하고 Kafka·업무 알림과 무관하다.

<a id="regenerate"></a>

## 다시 그리기

생성 방법과 검증 기록은 [산출물 안내](../README.md#regenerate)를 따른다.

[산출물 안내](../README.md) · [시스템 구조](../sa/system-architecture.md) · [인프라](../infrastructure/local-compose.md)
