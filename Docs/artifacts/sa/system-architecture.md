# 시스템 구조 (실제 구현 기준)

2026-12-06 KST · 기준 소스 `eae36ca`. Spring 앱 8개(config-server, eureka-server, api-gateway, member, group-purchase, payment, notification, pg-mock), Python 수신기 2개, PostgreSQL 2개 인스턴스, Kafka 1개, 관측 3개(Prometheus, Alertmanager, Grafana)로 구성된다. 각 그림 아래 표의 근거 파일과 대조했다.

<a id="runtime"></a>

## ① 업무 실행 경로

[SVG](system-architecture.svg) · [원본](system-architecture.mmd)

![업무 실행 경로](system-architecture.svg)

| 번호 | 경로 · 프로토콜 | 인증 · 경계 | 근거 |
|---|---|---|---|
| ① | 클라이언트 → Gateway `:8000` HTTP | 세션 쿠키 `GP_SESSION`, 상태 변경 요청은 `X-CSRF-TOKEN`. 허용 목록에 없는 경로·메서드는 404 | [라우트](../../../config-repo/api-gateway.yml) |
| ② | Gateway → member `POST /internal/auth/check` | `X-Internal-Caller: api-gateway`·`X-Internal-Credential`(member용)로 세션·CSRF·역할을 위임 확인. 401/403이면 업무 서비스를 호출하지 않음 | [MemberAuthClient](../../../infrastructure/api-gateway/src/main/java/com/example/apigateway/MemberAuthClient.java) |
| ③ | Gateway → 대상 서비스 `lb://` | 클라이언트 `Cookie`·`Authorization`·CSRF 헤더를 지우고 **대상별 내부 credential**과 `X-Authenticated-Member-Id`·`X-Authenticated-Roles`를 붙임 | [AuthRouteFilter](../../../infrastructure/api-gateway/src/main/java/com/example/apigateway/AuthRouteFilter.java) |
| ④⑦ | 공동구매·결제 → Kafka | 업무 변경과 같은 DB 트랜잭션에 Outbox 저장, 발행기가 별도로 발행. 결제 명령·결과 key는 `paymentAttemptId` | [Outbox 계약](../../implementation/012-outbox-publishing.md) |
| ⑤⑧⑨ | Kafka → 소비 서비스 | Inbox와 업무 변경을 **DB COMMIT한 뒤** 다음 offset commit. 실패 원본은 DB에 보존하고 해당 파티션만 보류 | [소비 계약](../../implementation/013-message-consumption-reliability.md) |
| ⑥ | payment → pg-mock HTTP | Bearer(`pg_mock_api_credential`)·`Idempotency-Key`(`approval:ID`/`refund:ID`). PG 원장과 결제 DB는 각자 COMMIT, 분산 트랜잭션 없음 | [015 결과](../../implementation/015-payment-domain.md) |
| ⑩ | notification → notification-mock HTTP | Bearer(`notification_mock_api_credential`), `POST /deliveries`·`GET /deliveries/{id}?channel=TEST_HTTP` | [017 결과](../../implementation/017-notification-domain.md) |

Gateway 공개 라우트(요약):

| 대상 | 경로 | 정책 |
|---|---|---|
| member | `GET /api/auth/csrf`, `POST /api/auth/login`, `POST /api/auth/logout`, `GET /api/members/me` | member 정책 |
| group-purchase | `GET /api/group-purchases/ping`, `GET /api/group-purchases`, `GET /api/group-purchases/{id}` | 공개 |
| group-purchase | 판매자 목록·상세·등록·수정·게시 (`/api/group-purchases/mine…`, `POST/PUT …`) | SELLER |
| group-purchase | 참여 신청·목록·상세·취소, **결제 접수** `POST /api/participations/{id}/payment-attempts`, 결제 상세 `GET /api/payment-attempts/mine/{id}` | BUYER |
| group-purchase / payment / notification | `/api/operations/{service}/**` (GET, POST) | OPERATOR |

결제 접수도 공동구매 서비스가 받는다. 결제 서비스와 알림 서비스는 외부에 운영 API만 열고, 업무 요청은 Kafka로만 받는다. Gateway의 관리 포트 `:9000`(health·metrics)은 공개 업무 포트 `:8000`과 분리돼 있고, 일반 실행에서는 호스트에 열지 않는다([인프라](../infrastructure/local-compose.md#ports)).

Kafka 토픽은 [토픽 목록](../../../infrastructure/kafka/topics.txt)의 6개(파티션 3, 복제 1)다.

| 토픽 | 발행 | 소비 그룹 | 실패 보관(DLT) 발행 |
|---|---|---|---|
| `gp.payment.commands.v1` | group-purchase Outbox | `payment-commands-v1` | payment → `gp.payment.commands.dlt.v1` |
| `gp.payment.results.v1` | payment Outbox | `group-purchase-service.payment-results.v1` | group-purchase → `gp.payment.results.dlt.v1` |
| `gp.notification.requests.v1` | group-purchase Outbox | `notification-service.requests.v1` | notification → `gp.notification.requests.dlt.v1` |

알림 서비스는 Kafka로 발행하지 않는다. 소비 활성화는 일반 기동에서 기본으로 꺼져 있고(`*_INBOX_ENABLED=false`), 020 실행기가 topic ID와 함께 명시적으로 켠다([runbook](../../runbook.md#general)).

<a id="platform"></a>

## ② 설정·서비스 발견

[SVG](platform-config-discovery.svg) · [원본](platform-config-discovery.mmd)

![설정·서비스 발견](platform-config-discovery.svg)

- eureka-server, api-gateway와 업무 서비스 4개는 `spring.config.import: configserver:…`(optional 아님)로 **시작할 때** Config Server가 필요하다. Compose도 이들을 config-server `healthy` 뒤에 시작한다([기동 의존성](../infrastructure/local-compose.md#startup)).
- 업무 서비스 4개는 Eureka에 등록하고, Gateway는 등록하지 않고 레지스트리만 조회해 `lb://` 라우팅에 쓴다(`register-with-eureka: false`).
- pg-mock은 Config·Eureka를 쓰지 않는 독립 대역이며, 결제 서비스는 고정 URL `http://pg-mock:8082`로 호출한다.
- 시작 조건과 실행 중 장애는 다르다. 실행 중 Config Server·Eureka 중단의 실제 영향은 [020 장애 재현](../../implementation/020-full-system-verification.md#final-evaluation)과 [004 Gateway](../../implementation/004-api-gateway.md)의 검증 범위를 따른다.

<a id="observability"></a>

## ③ 관측·운영 알림

[SVG](observability-alerting.svg) · [원본](observability-alerting.mmd)

![관측·운영 알림](observability-alerting.svg)

- Prometheus는 Eureka 발견 없이 **정적 대상 11개**를 15초마다 직접 수집한다: Spring 앱 8개(`/actuator/prometheus`, 앱별 Bearer scrape credential, Gateway는 `:9000`), Prometheus 자신, Alertmanager, 운영 알림 수신기(read credential). [prometheus.yml](../../../infrastructure/observability/prometheus/prometheus.yml)
- 운영 알림 경로는 **Prometheus → Alertmanager → 운영 알림 수신기(SQLite)**뿐이다. Kafka나 017 업무 알림(notification-service → notification-mock)과 섞이지 않는다. [alertmanager.yml](../../../infrastructure/observability/alertmanager/alertmanager.yml)
- Grafana는 Prometheus만 데이터소스로 읽고 익명 접근을 끈다.

<a id="data-ownership"></a>

## 데이터 소유권

각 서비스는 자기 DB에만 접속한다(서비스별 계정·secret). 테이블·FK·논리 참조는 [데이터 모델](../erd/data-model.md)이 소유한다.

## 관련

- [대표 요청·복구 시퀀스](request-and-recovery-flows.md)
- [로컬 Compose 인프라](../infrastructure/local-compose.md)
- 설계 의도: [아키텍처](../../design/architecture.md), [결제·메시지](../../design/payment-and-messaging.md), [실행·관측](../../design/operations.md)

[산출물 안내](../README.md)
