# 019. 관측 환경 완성 계획

작성일 2026-12-02 KST · 상태 **로컬 구현 완료: A/B/C·Java 5개 사용자 작성·수신기 위임 완성·묶음 리뷰/관련 재검증·임시 표식 정리 완료**.

<a id="execution-summary"></a>

## 실행 요약

- 2026-12-02 A/B/C 기준 구현·필수 검증 뒤 여섯 구간을 동시에 준비했고 사용자 Java 5개 작성·Python 수신기 AI 위임 완성·묶음 리뷰/관련 재검증·임시 표식 정리를 마쳤다. 실제 변경·검증·재사용/미검증 구분은 [019 결과](../019-observability-environment.md)가 관리한다. 아래 출발점/예정 검증은 계획 작성 당시 근거다.

- 목표: HTTP·JVM·DB 풀과 비동기 업무의 완료·미완료·적체를 Prometheus/Grafana에서 확인하고, Kafka 장애 중에도 운영 알림을 로컬 수신 원장에 남긴다.
- 2026-12-02 사용자 검토 완료. 문서의 추천 구성·초기값과 A/B/C 전체를 채택했다. 다음 구현 세션은 이 확정 계획을 기준으로 착수하며 같은 선택의 승인을 반복하지 않는다.
- 출발점: 001~018 로컬 구현·관련 검증·사용자 작성/리뷰 완료. 018은 [PR #19](https://github.com/y0y00700/group-purchase/pull/19) 병합을 2026-12-02 KST에 확인했다.
- 정적 확인 대상은 로컬 head `390d3bafda0aa3be43148f00d4e9b61fa1dfe194`다. 이번 계획 작성에서 checkout/fetch·기동·빌드·테스트·새 CI 조회는 하지 않았다.
- PR 병합 커밋은 `6631a06f2120d932e6f0287e521444f9aecd6334`다. 구현 착수 때 최신 main/PR/head CI를 확인하고 브랜치 기준을 정한다.
- 포함 A: 실행 중인 Spring 앱 8개의 Prometheus endpoint·수집 권한, Prometheus/Grafana/Alertmanager/운영 수신기와 영속 볼륨.
- 포함 B: 서비스 소유 DB의 업무 snapshot·수집 유효성, 실제 Kafka committed 기준 소비 지연, HTTP histogram과 재현 가능한 대시보드.
- 포함 C: 운영 알림 규칙·묶음·억제·재알림·해제, Kafka/DB/관측 경로 장애 검증과 해당 변경의 CI.
- 제외: Loki/ELK·Tempo/Zipkin·OpenTelemetry 수집 서버, 실제 외부 통지 채널, 업무 운영 UI, 다중 브로커/관측 서버 HA, 원격 배포.
- 020의 전체 기능·복합 장애·DB/PG 대사·k6 성능 측정과 021의 최종 CI/재현 문서·도식을 대신 완료하지 않는다.
- 기존 합의: [로그·메트릭·운영 알림](../../design/operations.md), [검증·초기 목표](../../design/verification.md#load-testing), [R-20](../../decisions/design-review.md)을 유지한다.
- 추천: 루트 Compose에 관측 구성 4개를 누적한다. Prometheus는 Docker DNS의 고정 target으로 직접 수집하고 Gateway/Eureka·회원 세션에 의존하지 않는다.
- 추천: 기존 업무 포트·health 계약을 유지하고 `/actuator/prometheus`만 서비스별 전용 읽기 credential로 보호한다. PG 업무 credential·운영자 권한을 재사용하지 않는다.
- 추천: scrape/evaluation 15초, scrape timeout 5초, DB/Kafka snapshot 15초, 수집 묶음 전체 제한 3초, snapshot stale 기준 60초.
- 추천: Prometheus 보관 7일/2GB 상한, Grafana·Alertmanager·운영 수신 원장도 named volume으로 보존한다.
- 추천: DB 지표는 원자적으로 교체하는 마지막 성공 snapshot에서 읽는다. 실패를 0건으로 만들지 않고 성공 여부·마지막 성공 시각을 별도로 노출한다.
- 추천: 개별 업무/요청/메시지/실행 ID·원본 오류 문자열·URL을 라벨에 넣지 않는다. 서비스·업무 종류·고정 상태·제한된 원인만 사용한다.
- 추천: 결제 접수부터 공동구매 결과 반영까지의 시간은 같은 서비스의 영속 시각으로 계산한다. PG 승인 시각·HTTP 응답시간·공동구매 최종 성사와 구분한다.
- 추천: 완료 건의 최근 15분 p95/p99는 DB window 집계 gauge로 제공하고 표본 수·미완료 수/최장 경과·시각 미상 건수를 함께 표시한다.
- 추천: 각 소비 서비스의 별도 Kafka Admin 관측 클라이언트가 자기 group/topic의 committed와 end offset을 읽는다. 구독·commit·seek·업무 소비자 제어는 하지 않는다.
- 추천: Alertmanager의 직접 HTTP webhook → 독립 Python/SQLite 운영 수신기로 전달한다. 017 업무 알림 서비스/수신기·Kafka·업무 DB를 경유하지 않는다.
- 추천: 알림 기본 묶음은 환경·서비스·고정 원인, 최초 대기 30초·묶음 갱신 1분·재알림 10분, `send_resolved: true`다.
- 추천: 수신기는 SQLite 커밋 후에만 2xx를 반환하고 실제 HTTP 수신 이력과 논리 알림 상태를 함께 보존한다. 전달은 중복될 수 있다.
- 기존 017/018 DB·Kafka·PG·수신 원장과 named volume은 보존하고 새 `group-purchase-019` 및 충돌 없는 포트를 사용한다.
- 기준 구현/필수 검증 → 핵심 6개 동시 준비 → 사용자 작성 → 묶음 리뷰/관련 재검증 → 임시 표식 정리까지 단계 완료 기준이다.
- 아래 파일·메서드·지표 이름은 예정 계약이다. 실제 노출 이름·명령·SHA·검증 수준은 구현 후 019 결과 문서에 기록한다.
- 구현 시 확정할 항목: 새 관측 이미지의 정확한 tag/digest·실제 노출 metric 이름·전용 검증 포트. 합의 범위 안의 구현 세부 선택으로 진행한다.

<a id="starting-point"></a>

## 현재 코드에서 확인한 출발점

| 현재 근거 | 019에서 연결할 내용 |
|---|---|
| [중앙 Actuator 설정](../../../config-repo/application.yml)은 health/info/metrics와 service/environment 공통 태그 제공 | Prometheus registry·endpoint·HTTP histogram 추가. 기존 health/readiness 의미 유지 |
| [공동구매 Outbox](../../../services/group-purchase-service/src/main/resources/db/migration/V4__outbox.sql)는 상태·생성/실패/발행 시각·시도 이력 저장 | 미발행·중단·최장 대기/실패 경과·재시도 집계 |
| [Inbox poll loop](../../../services/group-purchase-service/src/main/java/com/example/grouppurchase/infrastructure/messaging/InboxConsumerLoop.java)는 poll/commit 실패·메모리 held gauge 제공 | 영속 HALTED/OFFSET_GAP/RECOVERING과 Kafka committed lag를 별도로 제공 |
| [운영 설정](../../../services/group-purchase-service/src/main/java/com/example/grouppurchase/operations/infrastructure/OperationsConfiguration.java)은 DB를 직접 읽는 `operations.requests` gauge 제공 | 세 서비스 snapshot·유효성·미완료 경과로 확장하고 scrape 중 SQL 제거 |
| [결제 작업 스키마](../../../services/payment-service/src/main/resources/db/migration/V4__payments.sql)에 작업/시도·`first_unresolved_at` 존재 | 승인/환불 미완료·결과 불명·중단과 결과 확인 경과 집계 |
| [Saga 스키마](../../../services/group-purchase-service/src/main/resources/db/migration/V6__purchase_saga.sql)는 접수 시각이 있지만 별도 최초 결과 반영 시각은 없음 | 정확한 최종 반영 시각을 신규 migration과 기존 결과 트랜잭션에 추가 |
| [알림 설정](../../../services/notification-service/src/main/java/com/example/notification/config/NotificationConfiguration.java)은 상태·최장 미완료·HTTP 시간 제공 | 기존 지표 의미를 보존하며 snapshot 수집으로 전환하고 제한된 라벨로 정규화 |
| [PG 경계 필터](../../../infrastructure/pg-mock/src/main/java/com/example/pgmock/infrastructure/PgBoundaryFilter.java)는 경로·메서드·credential 별도 검사 | registry만 넣지 않고 전용 scrape 경로/credential을 경계 필터에서도 허용 |
| [결제 Security 설정](../../../services/payment-service/src/main/java/com/example/payment/config/SecurityConfiguration.java)은 health/운영 API 외 거절 | 결제·알림의 endpoint 노출과 실제 인가를 함께 연결 |
| [Compose](../../../compose.yml)에 실행 구성과 기존 볼륨 4개, [CI](../../../.github/workflows/ci.yml)에 기능별 smoke 존재 | 같은 실행 정의에 관측 구성 누적, 검증 전용 override·관측 CI 추가 |

이 표는 위 로컬 head의 정적 확인이다. 018의 실행 근거는 [018 결과](../018-operational-recovery-api.md#final-results)가 소유한다. 이번에는 원격 PR 병합 metadata만 새로 확인했으며 병합 main의 CI 성공·런타임 상태를 추정하지 않는다.

<a id="scope"></a>

## 범위·구성과 선택 근거

| 선택 | 추천 이유·대안 비용 |
|---|---|
| 애플리케이션 직접 scrape + 서비스별 DB snapshot | 기존 Actuator/Micrometer·DB 소유권 활용. 중앙 SQL exporter에 모든 업무 DB credential을 모으는 구성을 피함 |
| 고정 target·파일 provisioning | 현재 Compose의 단일 인스턴스 8개에 재현하기 쉬움. Eureka 기반 동적 discovery·자동 다중 인스턴스 추적은 후속 조건에서 검토 |
| 서비스별 읽기 전용 Kafka Admin 관측 | 기존 Kafka client로 자기 group 지연 확인. broker JMX exporter·별도 Kafka exporter는 JVM/broker 상세 병목이 필요해질 때 비교 |
| Prometheus rule + Alertmanager를 알림의 한 기준으로 사용 | Grafana 알림 규칙을 중복 운영하지 않고 화면과 알림 식을 같은 recording rule에 연결 |
| 독립 운영 수신기 | Kafka/업무 DB 장애와 운영 알림 전달을 분리. 017 수신 원장은 업무 전달 증거이므로 공유하지 않음 |
| DB window 지연 집계 | 프로세스 재시작·재전달에도 영속 완료 기록에서 복원. 정렬/집계 비용을 측정하며 큰 데이터에서는 영속 bucket 집계 등과 비교 |

Prometheus/Grafana/Alertmanager의 정확한 이미지 tag·digest와 Python 기반 이미지는 구현 시 공식 배포본을 확인해 파일에 고정한다. `latest`를 사용하지 않고 019 결과에 실제 버전/digest를 남긴다. 기존 Boot 4.0.9·Cloud/Kafka/PostgreSQL 버전은 유지하며 Micrometer registry는 Boot BOM을 따른다. 버전 고정과 호환성 확인은 구현 세부 작업이며 제품 버전 변경이 필요하면 영향과 근거를 먼저 정리한다.

## 실행·수집·접근 경계

```mermaid
flowchart LR
    A[Spring 앱 8개: Actuator] -->|직접 scrape| P[Prometheus]
    D[각 서비스 소유 DB] -->|주기 snapshot| A
    K[Kafka group / end offsets] -->|별도 Admin 관측| A
    P --> G[Grafana]
    P --> M[Alertmanager]
    M -->|HTTP webhook| R[운영 수신기 / 독립 SQLite]
```

화살표는 관측 데이터 흐름이다. scrape/조회 요청은 Prometheus/Grafana가 보낸다. 관측 서버와 수신기는 업무 서비스의 시작 조건이 되지 않으며, 관측 구성도 Kafka·업무 DB·Config/Eureka가 정상이어야만 시작하는 `depends_on`을 두지 않는다.

| 구성 | 수집/접근·저장 추천 |
|---|---|
| Spring target 8개 | Config 8888·Eureka 8761·Gateway 8000·회원 8081·공동구매 8080·결제 8083·알림 8084·PG Mock 8082의 Docker DNS. `/actuator/prometheus` 직접 GET |
| Prometheus | 호스트 `127.0.0.1:${PROMETHEUS_PORT:-9090}`, named volume `prometheus-data`, 7일/2GB 중 먼저 도달하는 보관 상한 |
| Grafana | `127.0.0.1:${GRAFANA_PORT:-3000}`, `grafana-data`, 익명 접근 비활성·관리자 비밀값 파일 주입, datasource/dashboard UID 고정 |
| Alertmanager | `127.0.0.1:${ALERTMANAGER_PORT:-9093}`, `alertmanager-data`, 설정/규칙 읽기 전용 마운트 |
| 운영 수신기 | 내부 9180·호스트 `127.0.0.1:${OPERATIONS_ALERT_PORT:-9180}`, `operations-alert-ledger`, `/health`·인증한 `/alerts`·페이지 제한한 조회 경로 |

- Spring 앱 8개 외에 Prometheus 자신·Alertmanager·운영 수신기의 `/metrics`도 수집한다. 수신기는 마지막 수신 시각·저장 성공/실패·HTTP 수신 수를 제한된 라벨로 노출하며 SQLite 조회를 scrape 때 동기 실행하지 않는다. 일반 JSON `/health`를 Prometheus metric으로 취급하지 않는다.
- 각 앱에 `micrometer-registry-prometheus`를 추가한다. Config/Eureka와 PG Mock의 독립 설정에도 노출을 연결하며 중앙 설정만 바꾸고 끝내지 않는다.
- 전용 scrape credential을 앱별로 발급하고 target과 Prometheus에만 파일로 주입한다. Prometheus는 `authorization.credentials_file`을 사용하고 저장소·로그·URL에 값을 쓰지 않는다.
- 앱의 전용 필터/보안 체인과 PG 경계가 정확한 경로·GET/HEAD·전용 credential을 검사한다. 인코딩/경로 별칭이 Actuator 매핑에서 인증을 우회하지 않게 canonical 경로를 검증한다. 인증 없는 scrape와 타 서비스/업무 credential은 거절하며 업무 권한·CSRF·health는 기존 계약을 유지한다.
- Gateway의 자신의 scrape와 뒤 서비스로의 프록시를 구분한다. 기존 공개/운영 고정 라우트에 Actuator 전달 경로를 추가하지 않는다. 수집 인증에는 회원 세션·인증 확인 DB 호출이 없어야 한다.
- scrape 15초·timeout 5초·rule evaluation 15초를 기본으로 한다. 앱 snapshot 작업은 별도 실행기에서 15초 fixed delay·중복 실행 없이 수행하며 DB/Kafka 수집 묶음별 전체 제한은 3초다. Kafka API와 future 대기에 남은 공통 예산을 적용한다.
- DB는 읽기 전용 트랜잭션·짧은 statement/lock/connection 획득 제한을 사용한다. 업무 row lock·쓰기·외부 대기를 묶지 않는다. scrape 시 DB/Kafka 동기 조회를 하지 않는다.
- 기존 SQL gauge인 operations/notification/DLT/PG도 관측 대상에서 snapshot으로 옮겨 DB 장애가 scrape HTTP 전체를 지연시키지 않게 한다. PG 업무 경로의 인증·기존 거래 의미는 유지한다.

<a id="metrics"></a>

## 지표 계약·수집 실패·경과 시간

아래 이름은 Micrometer의 논리 이름이다. 구현에서 `_seconds`·`_total`·`_bucket` 변환과 기존 이름 충돌을 확인해 결과 문서에 실제 Prometheus 이름을 고정한다.

| 영역 | 지표와 기준 |
|---|---|
| HTTP | 기존 요청 count/sum + histogram bucket. URI는 매핑된 route template, 없는 경로는 고정 `UNKNOWN`으로 제한. 사용자 API와 Actuator/내부 호출은 구분하며 접수·결과 조회를 별도 panel로 표시 |
| JVM/DB 풀 | 기존 JVM/GC·process CPU·Hikari active/idle/max/pending·timeout. PostgreSQL 내부 lock/쿼리 분석은 같은 조건의 SQL 근거로 연결하며 Hikari 지표를 DB 서버 전체 지표로 부르지 않음 |
| `observation.collection.*` | `success{source=db/kafka}`·`last.success.timestamp`·수집 시간·제한된 실패 원인. 마지막 성공 없음/60초 초과는 unknown/stale |
| `work.items`·`work.oldest.seconds` | 종류/상태별 DB 현재 건수와 가장 오래된 미완료의 최초 시각부터 경과. 중단도 포함하며 과거 완료 기록과 구분 |
| Outbox | 미발행 상태별 수, 생성 기준 최장 대기, 최초 실패 기준 장기 일시 장애, SUSPENDED, 저장된 retry_count 합계. retry_count 합계는 gauge이며 `rate()`하지 않음 |
| Inbox/DLT | DB의 RETRY_WAIT/HALTED/OFFSET_GAP/RECOVERING 수와 보류 경과·DLT_PENDING/DLT_BLOCKED·최장 미전송. 기존 processed/failure/commit 카운터는 프로세스 활동 지표로 구분 |
| `messaging.consumer.*` | 자기 consumer group/topic별 committed 기준 offset lag·측정 유효성·미초기화/범위 이탈 partition 수, Kafka 연결 확인. DB next_offset이나 consumer position을 committed로 대체하지 않음 |
| 결제 | APPROVAL/REFUND의 미완료/중단·UNKNOWN, `first_unresolved_at` 기준 최장 결과 불명. READY와 실제 결과 불명을 합쳐 실패로 집계하지 않음 |
| 공동구매/Saga | IN_PROGRESS/CHECKING_RESULT·HELD, REFUND_PENDING·미완료 환불·미완료/중단 task와 기한 후 정리 적체. 모집/결제 가능 시간이 남은 공동구매를 장기 장애로 보지 않음 |
| 업무 완료 | 공동구매 DB 결제 접수 건수·결과별 APPLIED 수·미완료 수, 최근 15분 완료 표본 수·소요시간 평균/최대/p95/p99, 시각 미상 수 |
| 알림 | 상태별 전달 수·최장 미완료/최초 실패 경과·ACCEPTED/EXPIRED 구분. 기존 HTTP 실행 시간과 delivery 결과는 전달 활동 지표 |
| 운영 요청 | 종류/상태별 미완료·SUSPENDED·WAITING_DEPENDENCY·최초 접수/회차 진행 경과. RETRY_SCHEDULED는 대상 외부 업무 완료로 세지 않음 |

수집 결과는 불변 snapshot 전체를 성공한 뒤 교체한다. 실패 시 이전 값을 보존하고 `success=0`으로 바꾸며 마지막 성공 시각은 유지한다. 시작 전 값은 미수집으로 표시한다. 실제 0건인 성공 snapshot만 0을 내보낸다. 대시보드/업무 alert는 최신·성공 조건을 같이 검사하고 별도의 수집 실패 alert를 띄운다. `up=1`만으로 DB/Kafka 수집 성공을 판정하지 않는다.

snapshot 집계는 자기 DB만 읽는다. 여러 쿼리는 같은 읽기 snapshot·DB 기준 시각을 사용하고 age는 DB 시각으로 계산한다. 마지막 성공 시각과 stale 판단은 관측 wall clock 차이가 반영되는 점을 기록한다. 현재 단일 인스턴스 Compose 기준으로 서비스별 DB 집계 target 하나를 둔다. 같은 DB를 보는 복제본의 gauge를 합산하지 않으며 향후 증설 때 수집 담당/target 정책을 먼저 정한다.

### 라벨·수량 제한

- 허용: `service/environment/source/kind/state/outcome/cause`, 고정 group/topic/partition, HTTP의 method/route/status 및 정해진 quantile/bucket.
- 오류는 `DATABASE/KAFKA/PG/RECEIVER/INVALID_DATA/CONFLICT/UNKNOWN` 등의 고정 집합으로 매핑한다. 원본 `error_code`·예외 메시지·사용자 입력을 그대로 태그로 넘기지 않는다. 기존 알림 결과 `code`도 이 기준으로 확인한다.
- 업무/참여/회원/요청/메시지/실행 ID·멱등키·세션·credential·PG 키는 라벨 금지다. 상세 대조는 기존 JSON 로그·018 조회 API·소유 DB를 이용한다.
- HTTP bucket은 0.05/0.1/0.25/0.5/1/2/5초와 +Inf를 시작값으로 둔다. 서버별 route 라벨 증가 상한과 실제 시계열 수를 기록한다. client summary의 p95를 서비스 간 평균하지 않는다.

### 업무 시각과 영속 집계

추천은 공동구매 서비스 신규 `V9__observation_timestamps.sql`이다. 기존 migration/checksum은 바꾸지 않는다.

1. `saga_payment_attempts.result_applied_at`: 최초 비최종 → APPLIED 반영과 같은 업무 트랜잭션에서 DB 시각을 한 번 저장한다. 중복 결과·늦은 메시지·조회·재시작으로 갱신하지 않는다. `accepted_at`부터 이 시각까지가 결제 최종 결과 반영 시간이다. `approved_at`은 PG 승인 시각이므로 대신 쓰지 않는다.
2. `saga_refunds.requested_at/result_applied_at`, `saga_tasks.created_at`: 새 요청/작업의 생성·최종 반영 시각을 같은 원칙으로 남긴다. 환불·정리의 미완료 경과를 반복 갱신되는 next_at/updated_at으로 재설정하지 않는다.
3. 기존 행은 증명할 시각이 없으면 NULL을 보존한다. migration 시각을 과거 접수/완료 시각으로 채우지 않는다. `timing_unknown` 수에 포함하며 latency 표본에서는 제외한다. 새 행에만 DB default/실제 전이로 시각을 채운다.
4. 완료 지연은 최근 15분의 `result_applied_at`을 가진 행을 소유 DB에서 집계한다. 평균/최대와 `percentile_cont`의 p95/p99는 **window gauge**다. `rate()`·quantile 합산/평균을 하지 않고 표본 0건이면 N/A다. 120초 목표 평가용 정상 APPROVED와 거절/중단을 분리한다.
5. 시각을 아는 미완료는 전체 건수·최장 경과로 함께 본다. 완료 건만의 좋은 p95로 전체 정상/성능 통과를 주장하지 않는다. 020의 실행별 최종 평가는 해당 실행 ID 집합과 DB/PG 대사가 기준이다.
6. 완료 window 조회용 인덱스·기존 상태별 count/oldest 쿼리를 확인하고 실제 SQL/실행계획·수집 시간·업무 풀 영향을 기록한다. 값싼 SQL만으로 지표가 충분한지 확인하며 새로운 범용 집계 원장/배치 플랫폼을 추가하지 않는다.

### Kafka 지연의 유효성

각 서비스의 별도 Admin client가 설정된 자기 group/topic만 읽는다. [Kafka Admin API](https://kafka.apache.org/41/javadoc/org/apache/kafka/clients/admin/Admin.html)의 group offsets와 earliest/latest offsets를 사용하고 업무 consumer의 poll thread를 막지 않는다.

- 유효한 partition에서 `latest - committed`를 계산한다. 이는 offset 거리이며 실제 업무 메시지 건수·전체 업무 미완료와 같지 않다. 트랜잭션 제어 record의 숫자 공백도 존재한다.
- group/committed 미생성, 일부 partition 응답 실패, committed가 보존 시작보다 작거나 end보다 큰 경우는 별도 unknown/gap으로 표시한다. 임의로 0을 대입하거나 음수를 0으로 잘라 정상으로 만들지 않는다.
- 일부만 성공한 수집을 전체 lag 0으로 표시하지 않는다. snapshot의 완전성/마지막 성공과 DB HALTED/OFFSET_GAP을 같이 본다. 관측 client는 group 가입·partition 재할당·offset 변경·원본 재처리를 하지 않는다.
- Kafka 장애 중 Admin 실패가 발생해도 앱 scrape·DB snapshot·Prometheus/Alertmanager/수신기는 계속 동작해야 한다. 연결 확인 지표는 broker 고가용성·전체 토픽 정합성을 증명하지 않는다.

<a id="dashboards"></a>

## 대시보드·알림 계약

Grafana datasource와 dashboard JSON을 파일 provisioning하고 환경/서비스·시간 범위를 선택하게 한다. 코드/쿼리/단위·정상 0/무표본/수집 실패를 panel 설명에 적는다. 파일 provisioning은 [Grafana 공식 방식](https://grafana.com/docs/grafana/latest/administration/provisioning/)을 따른다.

| 대시보드 | 반드시 보일 내용 |
|---|---|
| 서비스 상태 | target up·snapshot 성공/최신성·HTTP 처리량/p95/p99/5xx·JVM/GC·Hikari 사용/대기. 4xx 업무 거절과 예상 밖 오류를 나누며 020의 오류율 판정 전체를 5xx 하나로 대신하지 않음 |
| 메시지·업무 진행 | Outbox·committed lag·Inbox/DLT 보류·결제/Saga/환불·알림·운영 요청. 완료 수/지연·미완료 수/경과·시각 미상·표본 수를 함께 표시 |
| 운영 알림 경로 | firing/pending·Alertmanager 전송 실패·수신기 상태/마지막 수신·재알림/해제 기록 확인 위치. Prometheus 자체 중단은 스스로 통지할 수 없다는 한계 표시 |

초기값은 로컬 탐지 기준이며 성능 목표·업무 기한·자동 재시도 중단 조건을 바꾸지 않는다. [Prometheus alert `for`](https://prometheus.io/docs/prometheus/latest/configuration/alerting_rules/)와 [Alertmanager 묶음/재알림 설정](https://prometheus.io/docs/alerting/latest/configuration/)을 적용한다.

| 알림 | 추천 조건·지속 시간 |
|---|---|
| TargetDown / RequiredTargetMissing | 설정된 target `up=0` 또는 필수 target 시계열 누락 1분. 대상 목록 누락도 별도 검사 |
| ObservationUnavailable | 필요한 DB/Kafka snapshot 실패·미수집·마지막 성공 60초 초과가 1분 지속 |
| KafkaUnavailable | 앱 target은 살아 있고 Admin 연결 확인 실패가 1분 지속. 서비스별 관측 실패를 공통 Kafka 의존 장애로 묶음 |
| WorkSuspended / PartitionHeld | SUSPENDED·HALTED·OFFSET_GAP·DLT_BLOCKED가 30초 지속. 처리 필요 상태와 단순 count 증가 구분 |
| OutboxRetryProlonged | 최초 실패 이후 5분 이상인 미발행 작업 존재, 1분 지속. 자동 재시도는 그대로 계속 |
| WorkPendingTooLong | 미완료 결제 결과/환불/기한 후 정리/운영 요청의 최초 시각부터 5분 초과, 1분 지속. 정상 모집/승인 대기 기한은 별도 정책으로 제외 |
| ConsumerLagProlonged | 유효한 committed lag 100 초과가 2분 지속. broker 실패/unknown은 지연 0 대신 수집/의존 장애로 통지 |
| AlertDeliveryFailed | Alertmanager webhook 실패 증가·운영 수신기 down이 1분 지속. 화면/Prometheus에 남으며 수신기 장애 중 그 수신기로 전달 성공했다고 기록하지 않음 |

- 기본 `group_by=[environment,service,cause]`, `group_wait=30s`, `group_interval=1m`, `repeat_interval=10m`이다. Kafka 공통 의존 장애 route는 환경·dependency·cause로 묶고 해당 경로의 여러 서비스 alert를 한 notification에 담는다.
- 알림 label에는 현재 count/age·개별 ID를 넣지 않는다. 변하는 값은 annotation으로 둬 fingerprint가 매 평가마다 바뀌지 않게 한다.
- TargetDown 동안 같은 target의 snapshot/HTTP 증상 알림을, KafkaUnavailable 동안 같은 의존성의 lag 조회 실패/장기 retry 경고를 억제한다. 데이터 무효/영속 SUSPENDED·HALTED 등 별도 개입 알림은 숨기지 않는다. 서로 다른 원인을 광범위하게 억제하지 않는다.
- `send_resolved: true`를 명시한다. firing/repeat/resolved를 수신 이력으로 대조한다. 알림 해제는 조건 해제이며 미완료 업무 전부의 해결을 뜻하지 않는다. 수집 불능 때문에 업무 alert가 사라지면 수집 장애가 남아야 한다.
- 알림 설명에는 고정 원인·대시보드·018 조회/복구 절차를 연결한다. 자동 복구 API 호출·임의 종결·offset reset을 알림 수신기에 넣지 않는다.

## 운영 수신기의 저장·응답 계약

신규 `infrastructure/operations-alert-receiver/`에 Python 표준 HTTP/SQLite 대역을 둔다. 사용자 알림과 별도 Docker 서비스·credential·볼륨을 사용한다.

- `/alerts`는 전용 Bearer·POST·JSON·1MiB 상한·제한된 항목 수/필드를 검증한다. 수신하는 것은 Alertmanager의 고정 webhook 구조이며 본문 URL을 실행하거나 요청하지 않는다.
- 한 HTTP 수신과 각 alert의 fingerprint·startsAt·status·endsAt·허용한 labels/annotations·수신 시각을 SQLite 한 트랜잭션에 저장한 후 2xx를 반환한다. 인증/형식 오류는 4xx, 저장/lock/일시 실패는 5xx이며 성공처럼 응답하지 않는다.
- 물리 수신 이력과 `(fingerprint,startsAt)` 기준 논리 알림의 현재 상태를 구분한다. 커밋 후 응답 유실·Alertmanager 재전송·정상 repeat는 중복 물리 수신이 가능하다. 같은 alert의 중복 수신을 새 업무 장애/사람의 해결로 기록하지 않는다.
- 재시작 뒤 이력·논리 상태를 복원하며 firing 후 resolved·새 startsAt의 재발을 구분한다. 조회는 제한된 페이지·읽기 인증·no-store를 적용한다. 실제 외부 사람에게 전달한 증거로 표현하지 않는다.
- `/metrics`와 이력 조회에는 webhook 쓰기 credential과 별도의 읽기 credential을 사용한다. 인증 없는 `/health`는 생존 여부만 반환한다.
- receiver 자체 health만 업무 DB/Kafka 없이 제공한다. 수신기/Alertmanager/Prometheus 동시 중단·단일 호스트 중단을 외부에서 감시하는 구성은 범위 밖이다.

<a id="implementation-batches"></a>

## 구현 묶음·핵심 6개 직접 작성

| 묶음 | 구현·검증 단위 |
|---|---|
| A · 수집 기반 | 앱 8개 registry/인가·고정 targets·Compose 4개·secrets/볼륨·기본 JVM/HTTP/Hikari 수집. 실제 endpoint/권한·관측 구성 독립 기동 확인 |
| B · 업무 관측 | 서비스별 snapshot/유효성·영속 시각·Kafka lag·recording rules·dashboard. 실제 DB/offset 대조·재시작/중복·실패 snapshot·라벨 제한 확인 |
| C · 운영 알림 | 규칙·수신 원장·묶음/억제/repeat/resolved·실제 Kafka/DB/수신기 장애·Windows JAR/Compose·관측 CI·문서 정리 |

구조는 서비스별 `observation/application`의 읽기 포트·snapshot 모델, `observation/infrastructure`의 JDBC/Kafka/Micrometer 어댑터와 설정 연결을 추천한다. 업무 도메인에 registry·HTTP·JDBC를 추가하지 않고 기존 Saga 트랜잭션의 시각 기록만 확장한다. 기존 서비스 전체 이동·공유 업무 모듈 추출은 하지 않는다.

아래는 계획 당시 직접 작성 후보 6개다. 당시 신규 파일은 없어 이름과 연결 근거를 기록했다. 구현·동시 작성 준비·사용자 작성 및 위임 완성을 마쳤으며 최종 실제 파일/메서드 링크와 검증은 [019 결과](../019-observability-environment.md#guided-coding)를 따른다.

| Step | 직접 작성 후보·학습 목적 | 현재 연결 근거 |
|---|---|---|
| 1 | `JdbcWorkObservation.readSnapshot` · 같은 DB snapshot/시각의 건수·oldest·unknown 집계 | [Outbox 스키마](../../../services/group-purchase-service/src/main/resources/db/migration/V4__outbox.sql) |
| 2 | `ObservationCollector.refresh` · 성공한 값의 원자 교체·실패/마지막 성공 분리 | [현재 운영 gauge 연결](../../../services/group-purchase-service/src/main/java/com/example/grouppurchase/operations/infrastructure/OperationsConfiguration.java) |
| 3 | `KafkaObservationCollector.collect` · committed/end/earliest 대조·미초기화/실패의 유효성 | [현재 Inbox loop](../../../services/group-purchase-service/src/main/java/com/example/grouppurchase/infrastructure/messaging/InboxConsumerLoop.java) |
| 4 | `JdbcSaga` 결과 반영 블록 · 업무와 최초 최종 반영 시각의 원자성·중복 불변 | [JdbcSaga](../../../services/group-purchase-service/src/main/java/com/example/grouppurchase/saga/infrastructure/JdbcSaga.java) |
| 5 | `ObservationLabels.cause` · 알려진 오류/상태를 제한된 라벨에 매핑·알 수 없는 값 처리 | [현재 알림 결과 계측](../../../services/notification-service/src/main/java/com/example/notification/config/NotificationConfiguration.java) |
| 6 | `receiver.py` 수신 저장 메서드 · 커밋 후 ACK·중복 수신 이력과 논리 상태 | [기존 업무 수신기 방식 참고](../../../infrastructure/notification-mock/receiver.py), 새 운영 수신기에 작성 |

AI가 설정/연결/반복 코드와 테스트를 준비하고 기준 구현을 검증한 뒤 6개를 동시에 연다. 기존 사용자 코드는 보존한다. 작성 대기를 완료로 표시하지 않으며 재작성 검증 뒤 중복 참고 주석/임시 예외를 정리한다.

### 변경 예정 파일

- 앱 8개의 `build.gradle`, `config-repo/application.yml`·서비스별 설정, Config/Eureka/PG Mock의 자체 YAML, 앱별 scrape 인증 필터·보안 경계.
- 공동구매·결제·알림의 신규 `observation/` 패키지와 기존 operations/Inbox/DLT/알림 계측 연결, PG Mock snapshot 어댑터.
- 공동구매 `V9__observation_timestamps.sql`·`JdbcSaga`·관련 테스트. 추가 서비스 migration이 필요하면 기존 필드로 증명할 수 없는 집계 근거를 먼저 명시한다.
- `infrastructure/observability/`의 Prometheus 설정·recording/alert rules·rule tests, Alertmanager 설정, Grafana provisioning/dashboard JSON, 검증용 Compose override.
- `infrastructure/operations-alert-receiver/`의 Dockerfile·receiver/SQLite·테스트, `compose.yml`, 비밀값 준비 스크립트·`.env.example`의 포트 예시.
- `scripts/check-observability.py`, `.github/workflows/ci.yml`의 관측 검사·증거 artifact. 기존 CI 검사를 무관하게 제거/축소하지 않는다.
- 구현 후 `Docs/implementation/019-observability-environment.md`, 로컬 `Docs/explanations/observability-environment.md`·관련 설명, 인계·목록·로드맵.

<a id="verification"></a>

## 검증·완료 기준

아래는 **예정 검증**이다. 계획 작성에서 실행한 테스트가 아니며 실제 실행·모사·기존 근거 재사용·미검증을 019 결과에 구분한다.

| 검증 | 통과 조건·남길 근거 |
|---|---|
| 구성/규칙 | `docker compose config`, `promtool check config/check rules/test rules`, `amtool check-config`. 정상·경계 시간·빈 표본·target 누락·snapshot 실패·상태별 알림/억제 식 검증 |
| 실제 scrape/보안 | 앱 8개 target UP·대표 JVM/HTTP/풀 지표와 올바른 service 태그. 미인증·타 credential·다른 메서드·경로 별칭 우회 거절, 정상 scrape가 세션 생성/DB 인증 확인을 하지 않음. PG boundary·Gateway 우회·기존 OPERATOR/CSRF 회귀 |
| DB 집계 | 전용 DB에 상태/시각을 통제한 fixture와 실제 제품 API 생성 데이터로 count/oldest/window quantile/표본 수를 SQL 대조. rollback·중복 결과·재시작에서 최초 시각 불변, 과거 NULL/시각 미상 구분 |
| 수집 장애 | DB down·SQL timeout·일부 Kafka API 실패 중 endpoint가 제한 시간 내 응답, 이전 snapshot 보존·success=0/stale·수집 장애 alert. 복구 뒤 같은 앱에서 값 재수집. 정상 0건·무표본·실패를 서로 구분 |
| Kafka lag | 실제 broker의 known committed/end와 대조, 소비 정지 시 증가·복구 시 수렴. 초기 group/offset 미생성·보존 범위 밖·숫자 공백·부분 실패에서 정상 0으로 오표시하지 않음. 관측으로 commit/할당/DB 업무가 바뀌지 않음 |
| 실제 Kafka 장애·운영 통지 | 제품 API로 만든 미발행/미완료를 둔 뒤 Kafka를 중단. 앱/Prometheus/Alertmanager/수신기는 유지되고 연결 장애·장기 retry가 탐지되어 SQLite 수신 기록에 남음. Kafka 복구 후 기존 ID로 처리·지연 감소·resolved 확인 |
| 영속 중단·보류 | 통제한 무효 원본·SUSPENDED 등으로 고정 원인 묶음/개입 alert 확인. 원본/실패/DLT 이력 보존, 018 절차로 근거 있는 복구 후 해제. DB fixture와 제품 API/Kafka 실제 주입을 구분 |
| 알림 전달 | 실제 동일 원인의 여러 alert 묶음·다른 원인 분리·중복 억제·repeat·resolved를 이력/시각 대조. 최소 1회 기본 10분 repeat를 확인하며 장시간 값/경계 조합은 rule test로 보완 |
| 수신기 장애 | SQLite lock/쓰기 실패는 5xx·인증 오류 4xx·커밋 후 응답 유실 재전송은 물리 이력/논리 상태로 구분. 실제 수신기 중단→Alertmanager 실패→수신기 복구 후 여전히 firing인 alert 재전송 확인 |
| 재시작·저장 | receiver/Alertmanager/Prometheus/Grafana 재시작·Compose 전체 down/up 후 원장·설정·볼륨 유지, dashboard 재수동 설정 불필요. rule `for`/repeat의 재시작 거동은 실제 관측대로 기록 |
| 제품·환경·CI | 영향 모듈 테스트/전체 필수 build·이미지·Windows 제품 JAR의 scrape/관측 연동. test/probe의 제품 미포함 유지. 관측 CI에는 규칙 검사·수신기 계약·실제 독립 경로 smoke와 증거 artifact 연결 |

장애 시나리오의 준비/관찰 상한을 고정한다. 기본 탐지 시간은 snapshot 간격 15초 + 수집 예산 최대 3초 + scrape 최대 15초 + rule evaluation 최대 15초 + `for` + group_wait/전송 시간으로 설명하며 측정한 수신 시각을 남긴다. 장기 retry 검증은 해당 임계 5분 이후까지 기다리고 성공/복구 확인 상한도 결과에 적는다. 테스트만을 위해 기본 업무 deadline·retry/복구 한도를 바꾸지 않는다.

### 보존·검증 격리

- 착수 전에 기존 실행 프로젝트/포트/볼륨/DB 원장 위치를 확인하고 새 `group-purchase-019`의 충돌 없는 포트 override를 만든다. 기존 017/018 스택·원본·PG/SQLite 원장을 근거 없이 조작하지 않는다.
- root Compose의 고정 포트도 검증 override에서 전부 치환한다. `COMPOSE_PROJECT_NAME` 변경만으로 포트가 분리된다고 가정하지 않는다.
- 실험 데이터·대상 ID·원본·수집 시각·PromQL 응답·SQLite 원장 대조·로그는 `.tmp/019-baseline/`에 둔다. 삭제/reset으로 적체/알림을 없애지 않는다.
- 실패 진단/정리에는 정상 `down`과 볼륨 유지가 기본이다. 삭제가 필요한 새 테스트 자원은 이름·소유 프로젝트·영향을 따로 적고 기존 볼륨과 섞지 않는다.

### 사용자 직접 테스트·최종 산출물

구현 결과에 PowerShell 작업 디렉터리·도구·전용 secrets 준비·포트 override·복사 가능한 기동/조회/중단/복구/종료 명령을 제공한다. 최소 다음을 사용자가 재현할 수 있어야 한다.

1. 전체 실행 뒤 target UP·provisioned dashboard·업무 0건/미수집 표시와 scrape 권한 거절 확인.
2. 정상 결제 접수/결과 반영으로 완료·시간 표본·미완료가 바뀌는 모습과 소유 DB 대조.
3. Kafka 중단 중 별도 운영 수신기의 firing 기록, 기본 묶음/repeat 확인 후 복구/resolved와 기존 업무 완료 확인.
4. DB/수신기 각각 중단과 복구, snapshot 실패/Alertmanager 전달 실패를 성공으로 오표시하지 않는지 확인.
5. 전체 종료/재기동과 원장·대시보드·볼륨 유지 확인.

실행한 절차와 사용자 재현용 미실행 절차를 구분한다. 019 결과에 실제 scrape 인증·관측 요청의 Mermaid 시퀀스와 코드 연결·적용 설명을 추가한다. 원격 push/PR 이후에는 PR/head/Checks와 당시 확인한 상태만 안내하고 CI 완료를 대기/반복 조회하지 않는다.

018의 권한·실행권·기존 식별자·복구 회차·수량·PG/수신 원장 계약이 유지되고, A/B/C·필수 검증·핵심 6개 사용자 작성/리뷰·결과/직접 테스트/적용 설명을 마쳤을 때 019를 완료로 표시한다. 2026-12-02 사용자 검토를 완료해 진행 합의로 전환했다. 구현은 다음 구현 세션에서 이 확정 계획을 기준으로 진행한다.

## 공식 자료 확인

2026-12-02 KST에 확인했다. Spring Boot 문서는 4.0 계열을 확인했으며 프로젝트의 정확한 4.0.9와 최신 patch의 차이는 구현 시 의존성/노출 계약으로 검증한다. 아래 링크의 최신 문서가 프로젝트 버전 변경을 뜻하지 않는다.

- [Spring Boot 4.0 Actuator/Micrometer·Prometheus](https://docs.spring.io/spring-boot/4.0/reference/actuator/metrics.html)
- [Kafka 4.1.2 Admin API](https://kafka.apache.org/41/javadoc/org/apache/kafka/clients/admin/Admin.html)
- [Prometheus alert 규칙](https://prometheus.io/docs/prometheus/latest/configuration/alerting_rules/) · [rule 단위 검증](https://prometheus.io/docs/prometheus/latest/configuration/unit_testing_rules/)
- [Alertmanager routing·webhook 설정](https://prometheus.io/docs/alerting/latest/configuration/)
- [Grafana provisioning](https://grafana.com/docs/grafana/latest/administration/provisioning/)

[구현 로드맵](roadmap.md#next-implementation) · [구현 진행 기준](../README.md#workflow) · [프로젝트 인계](../../handoff.md)
