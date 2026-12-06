# 대표 요청·복구 시퀀스

2026-12-06 KST · 기준 소스 `eae36ca`. 세 흐름은 구현 결과 문서의 시퀀스와 실제 코드(Gateway 필터, Saga 저장소, Inbox 소비 루프, 운영 API)를 대조해 다시 그렸다. 공통 원칙:

- **202는 결제 접수**다. 승인·공동구매 성사를 뜻하지 않는다. 취소 200도 환불 완료가 아니다.
- 각 서비스의 DB COMMIT은 독립이다. PG 호출·Kafka 발행·다른 서비스 DB를 하나의 분산 트랜잭션으로 묶지 않는다.
- 소비 쪽은 **DB COMMIT 뒤 offset commit**이다. 같은 메시지가 물리적으로 다시 와도 Inbox(`consumer_role`, `message_id`)와 업무 멱등 반영으로 한 번만 효과가 난다.
- 실패 원본을 건너뛰는 화살표는 없다. 보류된 원본은 운영 요청으로 재처리하거나 근거를 남겨 별도 종결한 뒤에만 offset이 나아간다.

<a id="payment"></a>

## ① 결제 접수 → PG 승인 → 결과 반영 → 성사 알림

[SVG](flow-payment-success.svg) · [원본](flow-payment-success.mmd)

![결제 성공 흐름](flow-payment-success.svg)

| 단계 | 확인한 구현 |
|---|---|
| 1~10 | Gateway가 `GP_SESSION`과 `X-CSRF-TOKEN`을 member `/internal/auth/check`로 확인하고, 통과하면 클라이언트 쿠키·CSRF를 지우고 내부 credential·회원 ID·역할을 붙여 공동구매로 보낸다. 실패는 업무 서비스 호출 없이 401/403 |
| 11~12 | 시도·수량 확보(`reservation=HELD`)·승인 명령 Outbox·202 멱등 응답을 한 트랜잭션에 저장 |
| 13~17 | 발행기(제품 설정 10000ms/50건)가 발행 후 `PUBLISHED`·partition/offset 기록. 결제 서비스는 Inbox·작업을 COMMIT한 뒤 offset commit |
| 18~20 | `external_started` COMMIT 뒤 PG 호출. 응답 유실·timeout이면 같은 키로 조회 후 필요할 때만 같은 POST 재시도 |
| 21~25 | 결과 Outbox → 공동구매 Inbox에서 확보 전환(`CONVERTED`)·결제 수량 집계 |
| 26~32 | 기준 수량 도달 시 `CONFIRMED`와 참여자별 `NotificationRequested`를 함께 COMMIT. 알림 서비스는 Inbox·전달 작업 COMMIT → offset commit → HTTP 전달 → receipt 검증 후 `ACCEPTED` |
| 33~35 | 결과 조회. 미완료면 `Retry-After: 2` |

근거: [016 결과](../../implementation/016-group-purchase-saga.md), [015 결과](../../implementation/015-payment-domain.md), [017 결과](../../implementation/017-notification-domain.md), [Gateway 라우트](../../../config-repo/api-gateway.yml).

<a id="refund"></a>

## ② 취소 뒤 늦은 승인 → 전액 환불

[SVG](flow-cancel-late-approval-refund.svg) · [원본](flow-cancel-late-approval-refund.mmd)

![취소·늦은 승인·환불 흐름](flow-cancel-late-approval-refund.svg)

| 단계 | 확인한 구현 |
|---|---|
| 4~5 | 공동구매 → 회차 → 참여 → 시도 순서로 잠근다. 성사가 먼저 COMMIT됐으면 409 `PURCHASE_ALREADY_CONFIRMED` |
| 6 | 신청 상태 참여는 `CANCELLED`, 진행 중 시도는 `stop_requested=true`·`CHECKING_RESULT`와 `PaymentApprovalStopRequested` Outbox를 함께 저장 |
| 11~15 | 이미 시작된 PG 승인이 성공하면 늦은 승인 결과가 온다. 공동구매는 `saga_refunds`(REQUESTED)·참여 `REFUND_PENDING`·`PaymentRefundRequested`를 한 트랜잭션에 저장(`JdbcSaga.refund`) |
| 18~20 | 결제 서비스는 `refund:ID` 키로 전액 환불. PG는 승인 1건당 전액 환불 1건만 허용 |
| 24 | 실제 `REFUNDED` 결과를 받았을 때만 참여를 `REFUNDED`로 바꾼다 |

근거: [016 결과](../../implementation/016-group-purchase-saga.md), [JdbcSaga](../../../services/group-purchase-service/src/main/java/com/example/grouppurchase/saga/infrastructure/JdbcSaga.java), [PG ledger](../../../infrastructure/pg-mock/src/main/resources/db/migration/V1__pg_ledger.sql).

<a id="reprocess"></a>

## ③ 보류 원본의 운영 재처리 → DB commit → offset

[SVG](flow-operational-reprocess.svg) · [원본](flow-operational-reprocess.mmd)

![운영 재처리 흐름](flow-operational-reprocess.svg)

| 단계 | 확인한 구현 |
|---|---|
| 1~2 | 처리 예산을 넘긴 레코드는 원본 바이트를 `inbox_failures`에 보존하고 `inbox_partition_states`를 `HALTED`로 둔다. offset N은 commit하지 않는다 |
| 5~10 | 운영자는 Gateway의 OPERATOR·CSRF 검사를 거쳐 소유 서비스의 `POST /api/operations/{service}/requests`로 요청. 멱등 응답·대상 버전 확인 후 요청·첫 회차·감사를 원자 저장하고 202 |
| 11~16 | 그 파티션을 맡은 poll 스레드가 `RECOVERING` → 원본 재처리 또는 별도 종결(`inbox_source_dispositions`) + `DB_APPLIED` COMMIT → committed offset 대조 후 필요할 때만 commit(`OFFSET_CONFIRMED`) → seek·resume → `ACTIVE`·`COMPLETED` |

운영 요청 `phase`는 `PENDING → DB_APPLIED → OFFSET_CONFIRMED → RESUMED → COMPLETED` 순서다(마이그레이션 CHECK). 근거: [018 결과](../../implementation/018-operational-recovery-api.md), [운영 migration](../../../services/payment-service/src/main/resources/db/migration/V6__operational_recovery.sql).

[시스템 구조](system-architecture.md) · [데이터 모델](../erd/data-model.md) · [산출물 안내](../README.md)
