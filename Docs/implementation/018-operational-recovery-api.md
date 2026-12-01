# 018. 운영 복구 API 구현 기록

2026-12-01 KST · **추천 구성·A/B/C 로컬 구현, 핵심 6개 사용자 작성·묶음 리뷰/관련 재검증·임시 표식 정리 완료**. 실제 실행과 재사용 근거, 미실행 조합은 아래에서 구분한다. 019~021은 구현하지 않았다.

[확정 계획](plan/018-operational-recovery-api.md) · [적용 설명](../explanations/operational-recovery-api.md) · [짧은 인계](../handoff.md)

<a id="starting-point"></a>

## 착수·보존 근거

- `AGENTS.md`, 최신 인계, 018 실행 요약과 상세 계약, 단계별 진행/직접 작성 규칙을 먼저 확인했다. 사용자가 추천 구성과 A/B/C 전체를 채택했다.
- 착수 시 [PR #18](https://github.com/y0y00700/group-purchase/pull/18) 병합을 확인했다. main `b5f35876cbbbb912f1e3c616807966c69ffd0daf`의 [CI 성공](https://github.com/y0y00700/group-purchase/actions/runs/46608718045), 이전 head `6f55e5d78e877bfad1a5712b49834298713479e8`의 [CI 성공](https://github.com/y0y00700/group-purchase/actions/runs/46604175181)을 확인한 뒤 `origin/main`에서 `feat/operational-recovery-api`를 만들었다.
- 미커밋 문서 5개와 원래 status/patch는 `.tmp/018-preexisting/0cafdd80cade4375a84df40c5d76b6c4/`에 보존했다. 사용자가 작성한 기존 실행 메서드를 비우거나 기존 Flyway migration을 고치지 않았다.
- 기동 전 017 PostgreSQL/Kafka/PG/SQLite named volume 4개를 `.tmp/018-preexisting/volumes/`에 읽기 전용 마운트로 압축 보관했다. 원본 볼륨·토픽 ID·소비 그룹·원본/DLT·원장을 삭제하거나 reset하지 않는다.
- 017 보존 스택과 Testcontainers 새 검증을 구분한다. `.tmp/017-baseline/final-inbox.json`, 기존 `scripts/check-notification.py`의 통제된 무효 주입, 실제 원본, 업무/PG/수신 원장을 서로 대조한다.

<a id="implementation"></a>

## 실제 적용

| 묶음 | 소유 코드와 동작 |
|---|---|
| A | 각 서비스의 `operations/domain/application/interfaces/infrastructure`; 자기 DB의 영속 요청·회차·실행권·멱등 응답·감사. Gateway 고정 서비스 경로와 OPERATOR 검사, 서비스별 credential, 기존 세션/CSRF/현재 회원 검사 |
| B | 보류 버전과 owner 버전 분리, 원본 전체 지문·다운로드 감사, 운영 전용 Inbox 진입, 별도 종결 disposition, 현재 담당 poll 스레드의 DB/offset/재개 단계 |
| C | SUSPENDED Outbox/PG/Saga/알림, DLT_BLOCKED 전송을 기존 ID·입력·키·다음 동작·커서·이력으로 예약. 운영 완료 `RETRY_SCHEDULED`와 실제 외부 업무 완료를 구분 |

조회·접수 경로는 `/api/operations/{group-purchase|payment|notification}`다. 허용 목록 밖 서비스·내부 경로·메서드는 전달하지 않는다. 외부 신원/내부 헤더는 Gateway에서 제거하고 검증한 신원과 대상 서비스 credential을 설정한다. 소유 서비스는 caller·단일 credential·단일 회원 ID·현재 OPERATOR 신원을 다시 검사한다.

`operation_requests/cycles/executions/idempotency/audit_events`, `inbox_source_dispositions`, 운영 attempt의 request/cycle 연결을 신규 migration으로 추가한다. 조회 보강은 별도 후속 migration으로 분리해 최초 적용한 migration의 checksum을 보존한다. 원본과 DLT, 일반 5회 시도는 유지한다.

원본 복구 단계는 `PENDING → DB_APPLIED → OFFSET_CONFIRMED → RESUMED → COMPLETED`다. HTTP 스레드는 접수만 한다. poll 스레드는 한 번에 운영 단계 하나를 진행하고 중단 요청 때문에 다른 대상이 굶지 않도록 실행 가능한 요청을 확인한다. 실제 assignment 인수와 30초 메타데이터 관찰을 분리한다.

DB 반영에는 Inbox/업무/필요 Outbox 또는 별도 종결과 `next_offset=F+1`, RECOVERING, 요청 진행이 함께 들어간다. Kafka 호출 중 DB 잠금을 잡지 않는다. `committed < N/없음`이면 N만 커밋하고 다시 읽어 확인한다. `=N`은 재처리하지 않는다. `>N`의 연속 완료를 증명할 수 없으면 OFFSET_GAP으로 보류하며 되감지 않는다. 적용 후 재시작은 저장된 근거에서 이어가고 실제 seek/resume을 다시 수행한다.

실행권은 잠금 후 DB 시간으로 검사한다. 60초 실행권·잔여 20초 단계 경계 갱신, 5초 트랜잭션/4초 statement/2초 lock, 실패 5회·무진행 인수 5회·관찰된 실행 가능 무진행 10분을 사용한다. 안전하게 해제한 인수도 진행이 없으면 예산을 소모한다. 예산·이력·완료 단계는 재시작이나 사람의 새 회차에서 삭제하지 않는다.

종결은 무효 생산/주입 근거와 별도 업무 대사, 전체 원본 SHA-256, 명시 확인이 필요하다. 해석 불가·업무 행 없음·DLT 성공만으로 종결하지 않는다. 로컬 관련 업무가 있거나 영향이 불명확하면 거절한다. 종결을 일반 Inbox 성공으로 위장하지 않으며 재전달 시 위치와 전체 지문을 먼저 대조한다.

<a id="final-results"></a>

## 실행 결과

아래는 **작성 구간을 비우기 전 활성 기준 구현**의 결과다. `.tmp/018-baseline/source/`와 `guided-reference/`에 활성 소스, `manifest.json`에 소스/제품 해시, `guided.json`에 여섯 본문 지문을 보존했다. 당시 작성 대기 전환의 근거이며, 사용자 작성 후 새 실행은 아래 별도 절에서 기록한다.

| 근거 | 실제 상태 |
|---|---|
| 착수 CI | PR #18 merged, main/head CI success. 018 구현의 원격 CI 결과가 아님 |
| 최초 회귀 | 공동구매 전체 실행 및 결제 기존 회귀를 `.tmp/018-baseline/first-run/`에 보존. 결제 새 테스트가 PG Mock V1까지 classpath에서 읽어 초기화 실패한 것을 확인하고 소유 migration의 filesystem 경로로 수정 |
| 집중 검증 | `.tmp/018-baseline/focused/`: 공동구매 운영 19+HTTP 4, 결제 운영 17+HTTP 4, 알림 운영 17+HTTP 4, Gateway 8, 총 73개 실패/오류/skip 0. 후속 변경의 최종 검증과 구분 |
| 최초 재예약 검사 | Saga 기대 안내 수를 10으로 잘못 둔 테스트 실패를 `.tmp/018-baseline/first-work-run/`에 보존. 기존 정책은 대상 12명이며 업무 구현을 바꾸지 않고 테스트 기대값을 수정 |
| 최종 DDD/권한/복구 실행 | `.tmp/018-baseline/ddd-final/`: 공동구매 HTTP 5·운영 26·Kafka 프로세스 1·Outbox 1·Saga 1, 결제 HTTP 5·운영 24·실제 PG 1, 알림 HTTP 5·운영 24. **93개, 실패/오류/skip 0**. Kafka 프로세스 1개 내부의 실제 종료/대체 JVM 시나리오 6개를 별도 JUnit 6개로 중복 계산하지 않음 |
| 마지막 poll 게시 순서 수정 | 시작 중인 poll에 어댑터를 전달하는 필드를 volatile로 게시하고 store→recovery 순서로 설정. 실제 Kafka/대체 JVM 6경계 재실행 성공: `publication-kafka/`. 트랜잭션 COMMIT 제어 record로 생기는 숫자 offset 공백 추가 1개 성공: `publication-final/`의 XML/`018-offset-gap.log`. **앞의 93개와 다른 추가 사례 1개**, 반복 6경계는 성공 수에 더하지 않음 |
| 관련 회귀/패키징 | `related/`의 Inbox 20·알림 21·receipt 계약 3, `focused/`의 Gateway 8 및 `first-run/`의 기존 구매/결제 회귀를 변경 영향에 따라 재사용. 최종 `build -x ...:test`와 제품/probe 격리 성공(`018-build-final.log`); 제외/UP-TO-DATE 테스트를 새 실행으로 세지 않음 |
| 실제 제품 | `publication-final/018-publication-product.log`: Gateway→세 서비스 권한/위조/CSRF·인코딩 별칭 거절·기존 공개/판매자 조회, 실제 일반 5회 실패 뒤 원본 재처리, F+1 확인 뒤 후속 record 1회 처리, LOOKUP/EOF 동일 receipt, Windows 제품 JVM 4개, Compose 전체 down/up 모두 통과. 실제 DB/Kafka 장애 후 같은 접수 요청의 재개 근거는 `product/results.json`의 첫 장애 요청에 보존 |
| 제품/보존 원장 | 기존 결제 partition 2 offset 3과 알림 partition 2 offset 7을 근거 있는 별도 disposition으로 종결. 기존 원본/DLT/일반 시도 유지, 실제 토픽 ID 3개 유지, 구매 수량/기한과 PG **10건** 동일, 기존 SQLite **37건** 각각 동일. 새 통제 fixture **7건**이 추가돼 최종 **44건**. `final-state.json`의 모든 파티션 ACTIVE·운영 요청 10개 COMPLETED |
| 종료 | `018-stop.log`와 `stopped-volumes.json`: 017 스택 down, 기존 named volume 4개 유지. 볼륨 삭제·토픽 재생성·offset reset 없음 |
| 당시 직접 작성 전환 | LEARN-01~06 동시 준비와 대기 예외 6개를 마련한 뒤 `:group-purchase-service:compileJava` 성공(`018-guided-compile.log`). 이 시점에는 기능 테스트/제품 재빌드를 하지 않고 사용자 작성 대기로 인계했음. 현재 여섯 본문은 아래 새 검증까지 완료 |
| 인계 문서 검사 | 관련 문서의 상대 링크 183개 실제 파일 확인, 여섯 참고/입력 표식과 기준 보존 지문 확인, PowerShell 코드 블록 구문 검사·`git diff --check` 통과. IntelliJ에서 링크를 직접 클릭한 검증은 아님. 작업 제품/probe JVM은 종료됐고 기존 IDE/Gradle 프로세스는 유지 |


기준 제품 JAR는 Windows와 Docker 이미지에서 SHA-256이 각각 같았다. 이 표는 주석 전환 전 기준 산출물의 해시다. 사용자 작성/정리 후 제품 해시는 아래 새 결과와 구분한다.

| 제품 | 기준 SHA-256 |
|---|---|
| 공동구매 | `26e01f08f410a3fb688e7591a0167d35bead92cf1a737bb0edeac100e0827c49` |
| 결제 | `87787d25714f96527cf8099eb68c23da6a66ee5f21799babfa87b2257ed4ecfa` |
| 알림 | `2f5650a52e98a30ebb28c2ce2d85ed006abb7109c0382789c029d143a27ebfbf` |
| Gateway | `2d55913a502fd9787a75ae0614acc296b01c4c55e2bbbc8df377a4773450aae3` |

활성 소스·테스트·설정 집합의 지문은 `96e85fbe9cfc42606d7278c8e7d2f57c168455f13d68adf5031e7d7d3a198382`다. 상세 파일별 지문과 요청/회차/단계·migration checksum은 `manifest.json`, `final-state.json`, `product/`의 대상별 원본/근거/대사 JSON과 `kafka-process-*/`의 경계별 committed 기록에서 확인한다. 이 로컬 자료는 원본·원장·secret 제외 정책에 따라 커밋하지 않는다.

### 계획 사례와 검증 연결

| 계획 ID | 실제 근거·검증 범위 |
|---|---|
| A1/A4 | 세 서비스 `OperationsIntegrationTests`의 cursor/limit/종류 결합, 손실 없는 원본 headers/null/timestamp/epoch·접근 감사. `OperationsHttpTests`의 JSON/크기/신원 거절 |
| A2/A3 | [Gateway 테스트](../../infrastructure/api-gateway/src/test/java/com/example/apigateway/GatewayAuthIntegrationTests.java), 세 서비스 HTTP 테스트, 실제 제품 `security()`/`native_products()`. URI 필터와 해석된 MVC 매핑의 두 경계, 위조/다른 서비스 credential/역할 제거/비활성/CSRF 검사 |
| A5/A6 | [공동구매 운영 테스트](../../services/group-purchase-service/src/test/java/com/example/grouppurchase/OperationsIntegrationTests.java) 및 결제/알림 동명 테스트: 고정 멱등 응답·다른 본문·미종료 슬롯·동시 운영자·재개/철회·적용 후 거절. 접수 응답 유실은 반환값을 버린 뒤 재요청하는 저장 경계 검사이며 실제 HTTP 유실 프록시 검사는 아님 |
| B1/B2/B3 | 동일 테스트의 owner/hold·일반 5회 보존·전체 롤백·별도 종결/재전달·불충분 근거 거절. 실제 017 원본 2개 종결과 제품의 유효 알림 재처리를 별도로 대사 |
| B4/B5 | [실제 Kafka 프로세스 테스트](../../services/group-purchase-service/src/test/java/com/example/grouppurchase/OperationsKafkaProcessTests.java): 접수 후/commit 전후/resume 전후/완료 전 종료와 대체 JVM, 앞뒤 실제 record 및 제어 record 숫자 공백. DB 선점/commit 전후 실제 JVM 종료·두 JVM 경합은 공동구매 운영 테스트. commit 확인 응답 유실·늦은 결과/lost/revoked·근거 없는 큰 committed는 상태 있는 Kafka MockConsumer 검사와 구분 |
| B6/B7 | 세 서비스 운영 테스트의 잠금 후 DB 시각·만료·실패/인수/무진행 한도·안전 해제·의존 장애 예산 환급·과거 실패 보존. 실제 제품 DB/Kafka 중단/복구는 접수된 동일 요청으로 진행 |
| C1/C2 | [Outbox 재예약/worker 테스트](../../services/group-purchase-service/src/test/java/com/example/grouppurchase/OutboxIntegrationTests.java)에서 같은 envelope/sequence/시도 후 PUBLISHED. 각 서비스 운영 테스트에서 DLT_BLOCKED→READY, 동일 원본/전송 이력·HALTED 유지. 기존 일반 worker의 발행/응답 유실·재시작 근거와 재예약 경계 검사를 함께 사용 |
| C3 | [결제 운영 테스트](../../services/payment-service/src/test/java/com/example/payment/OperationsIntegrationTests.java)와 [실제 PG 승인/환불 EOF](../../services/payment-service/src/test/java/com/example/payment/PaymentIntegrationTests.java)의 원래 pg_key·입력·조회/결과/Outbox 및 PG 원장 1회 효과 |
| C4 | [Saga 재예약 테스트](../../services/group-purchase-service/src/test/java/com/example/grouppurchase/SagaIntegrationTests.java)의 같은 task/cursor·12명 처리·안내 중복 없음·최종 상태/Outbox 대사 |
| C5 | [알림 운영 테스트](../../services/notification-service/src/test/java/com/example/notification/OperationsIntegrationTests.java), 기존 알림/receipt 회귀, 실제 제품 LOOKUP 유지와 SQLite 반영 후 EOF·동일 receipt/기한·전체 재시작 대사 |

소스 실행·강제 종료/offset 공백은 별도 Testcontainers 자원에서 수행했다. 제품 알림 fixture와 EOF/의존 장애 검사는 기존 017 보존 스택에 **서로 다른 새 ID**로 실행했다. 기존 원장/원본은 지우지 않았으며 위 7건 증가는 이 실행 이력이다. 계획의 새 fixture를 별도 스택으로 나누는 준비 조건과 다른 부분을 기록한다. 사용자 작성 후에는 `group-purchase-018` 전용 스택에서 제품 검증 전체를 새로 실행하고 down했다. 기존 017 볼륨/원장에는 추가 기록하지 않았다. 원격 `operations-smoke`도 같은 분리를 사용하며 실제 원격 상태는 PR Checks를 따른다.

### 최초 실패·수정과 검증 한계

인코딩 URI 별칭의 권한 우회를 먼저 재현(`encoded-alias-reproduction.log`)하고, 원시 URI 필터 외에 실제 선택된 MVC 매핑에서도 신뢰를 확인하도록 수정했다. 세 서비스 HTTP/실제 제품/Windows JVM 재검증이 통과했다. DDD 경계도 `Controller → RecoveryOperations → domain repository/query port → JDBC/Kafka adapter`로 정리했고 HTTP 상태 매핑은 infrastructure/web에 뒀다.

초기 PG migration classpath 충돌과 Saga 대상 수 기대값 오류 외에, 검증 도구의 `api` 이름 충돌·불변 설정 Map 수정·Gateway 의존 timeout의 504 기대값·재시작 discovery 대기 부족을 수정했다. 실패 로그는 `.tmp/018-product-*-expectation.log`, `018-product-first-tool-failure.log`, `018-kafka-process-first-harness-failure.log`에 보존했다. 장애 당시 이미 접수된 요청을 새 ID로 대체하지 않고 같은 요청에서 이어갔다.

HTTP 응답 유실 프록시, 모든 C 종류 각각의 운영 접수+일반 worker+두 JVM+응답 유실 조합을 한꺼번에 실행한 검증은 없다. 위 표의 저장 경계·기존 worker·실제 PG/수신기/프로세스 근거를 구분해 재사용했다. 사용자 직접 PowerShell 로그인 입력은 자동 실행하지 않았고 명령 구문만 검사했다. 실제 HTTP는 제품 검증 스크립트로 실행했다. 사용자 여섯 본문은 아래 새 실행으로 검증했다. 원격 CI 완료는 로컬 성공과 구분하며 PR Checks를 따른다.

<a id="ci-diagnosis"></a>

### PR #19 CI 실패 원인 확인 · 2026-12-01 KST

사용자 요청으로 head `b5b6781569e19523053dbd2ec7856455009266cb`의 [CI 실행 46658328695](https://github.com/y0y00700/group-purchase/actions/runs/46658328695)을 확인했다. 로컬 head도 같다. 5개 job 중 Build and test·Isolated operational recovery API가 실패했고 Images and Compose·알림·Saga 3개는 성공했다.

| 실패 작업 | 확인한 근거·원인 | 필요한 수정 |
|---|---|---|
| [Build and test](https://github.com/y0y00700/group-purchase/actions/runs/46658328695/job/142680735710) | Gateway 테스트 20개 중 `RoutingIntegrationTests.rejectsMissingAndUnsupportedRoleConfiguration` 하나가 113행에서 실패했다. [테스트 설정](../../infrastructure/api-gateway/src/test/resources/application.yml)은 role-invalid에 OPERATOR를 사용하지만 018은 OPERATOR를 지원한다. [필터](../../infrastructure/api-gateway/src/main/java/com/example/apigateway/AuthRouteFilter.java)는 해당 fixture에 운영 service/path가 없어 404로 거절하는데 기존 검사는 403/INVALID_ROUTE_POLICY를 기대한다. | 미지원 역할 fixture를 실제 미지원 값으로 변경하고, 기존 OPERATOR 허용/구매자 거절 검사를 유지한다. 제품에서 OPERATOR 지원을 제거하는 수정은 필요하지 않다. |
| [Isolated operational recovery API](https://github.com/y0y00700/group-purchase/actions/runs/46658328695/job/142680735129) | 원본 재처리·실제 DB/Kafka 장애 복구·알림 LOOKUP/EOF/receipt 1회 검사는 PASS 뒤 `native payment` readiness 100초 대기에서 실패했다. artifact의 `native-payment.log`는 **Unable to access jarfile .../payment-service-0.0.1-SNAPSHOT.jar**다. [워크플로](../../.github/workflows/ci.yml)의 해당 job은 paymentProbeJar만 만들고 payment bootJar를 빠뜨렸다. Docker 내부 빌드는 runner의 build/libs에 제품 JAR를 만들지 않는다. | 해당 job 빌드 목록에 `:payment-service:bootJar` 추가. native 검사 전 JAR 존재/프로세스 종료를 확인하면 실패 원인도 즉시 드러난다. |

원격 artifact `15494098413`은 `.tmp/018-ci-diagnosis/46658328695/evidence.zip`에 보존했다. 12월 1일 진단 당시에는 제품/테스트/실행 설정 수정·빌드·재실행·push 없이 원인만 확인했다. 후속 수정과 검증은 아래를 따르며 기존 로컬 성공을 원격 성공으로 대체하지 않는다.

### CI 실패 두 원인 수정·로컬 검증 · 2026-12-02 KST

사용자의 push 요청으로 위 두 수정만 반영했다. Gateway의 role-invalid 테스트 설정을 `UNSUPPORTED_ROLE`로 바꾸고, operations-smoke의 runner 빌드 명령에 `:payment-service:bootJar`를 추가했다. 기존 OPERATOR 허용/구매자 거절 검사와 제품 실행 로직은 유지했다. 착수 때 PR #19 open·head `b5b6781`, main `b5f3587`의 네 Checks 성공과 기존 head의 두 실패/세 성공을 다시 확인했다.

PowerShell 작업 디렉터리는 프로젝트 루트다. 실제 실행한 명령은 다음과 같다.

```powershell
.\gradlew.bat :api-gateway:test :member-service:bootJar :api-gateway:bootJar :group-purchase-service:bootJar :group-purchase-service:verifyOperationsIsolation :payment-service:bootJar :payment-service:paymentProbeJar :notification-service:notificationProbeJar :notification-service:bootJar --rerun-tasks --no-daemon
```

**BUILD SUCCESSFUL·30개 작업 새 실행**, Gateway 인증 8·오류 분류 2·라우팅 10으로 **20개 새 테스트 통과**, 실패/오류/skip 0이다. 결제 제품/검증 JAR 각각의 존재와 회원·Gateway·공동구매·결제·알림 제품 JAR 5개의 ZIP CRC·실행 manifest·검증 패키지 격리도 확인했다. 기존 XML/UP-TO-DATE를 새 실행으로 세지 않았다.

근거는 `.tmp/018-ci-fix-20261202/validation.log`, `gateway-xml/`, `gateway-summary.json`, `products.json`이다. 이번에는 Compose 전체 lifecycle·다른 업무 테스트를 다시 실행하지 않았다. 제품 코드 변경 없이 테스트 설정/빌드 목록을 고친 범위의 검증이며 새 원격 CI 성공을 뜻하지 않는다.

사용자도 Java 21과 기존 Gradle 환경에서 위 명령을 실행할 수 있다. 정상 결과는 BUILD SUCCESSFUL, Gateway 20개 성공과 `services/payment-service/build/libs/payment-service-0.0.1-SNAPSHOT.jar`·`payment-service-0.0.1-SNAPSHOT-payment-probe.jar` 생성이다. 별도 서비스 기동/업무 데이터 변경이 없어 실행 후 서비스 종료·원장 복구는 필요하지 않다. 런타임 직접 테스트는 [기존 절차](#manual-tests)를 따른다. 수정 커밋의 최종 head·당시 Checks는 PR/인계에서 관리하고 push 후 CI 완료를 기다리거나 반복 조회하지 않는다.

## 사용자 작성·묶음 리뷰 결과

사용자 원본·전체 status/patch를 `.tmp/018-user-review/9fae3a7723084ae8b1b66f3a2414384d/user-original/`에 보존했다. 여섯 본문의 실행 토큰(SQL/문자열 포함)이 기준과 같고 로직 오류는 없었다. Step 5의 `return true` 뒤에 남은 작성용 예외는 도달 불가능 문장을 만드는 임시 표식이므로 제거했다. 나머지 학습 안내/주석 처리 예외와 한 칸 들여쓰기만 정리했고 사용자가 작성한 실행 로직은 유지했다.

| 확인 | 실제 결과 |
|---|---|
| 새 사용자 코드 실행 | 공동구매 운영 HTTP 5·운영 통합 26·실제 Kafka 프로세스 2·Outbox 1·Saga 1·Inbox 20 = **55개, 실패/오류/skip 0**. 실제 Kafka 2개에는 여섯 종료/대체 JVM 경계와 제어 record offset 공백이 포함됨 |
| 명령 | `./gradlew.bat :group-purchase-service:test --tests '*Operations*Tests' --tests '*OutboxIntegrationTests.operator*' --tests '*SagaIntegrationTests.D01_operator*' --tests '*InboxIntegrationTests' --console=plain` |
| 패키징/격리 | `build -x :group-purchase-service:test -x :payment-service:test -x :notification-service:test -x :api-gateway:test` 성공, 제품/probe 격리 통과. 제외/UP-TO-DATE 테스트는 새 실행 수에 더하지 않음 |
| 기준 동작 대조 | 공동구매 제품 **165개 클래스 전체**의 `javap -c -p` 출력 동일. 소스 토큰도 네 사용자 파일 전체가 기준과 같음. 공동구매/결제/알림/Gateway **제품 JAR 4개 SHA-256 모두 기준과 동일**하며 Docker 이미지 안의 JAR도 Windows 제품과 동일. 유효한 앞선 제품/회귀 근거 재사용 |
| 새 격리 제품 | 새 `group-purchase-018`에서 실제 Gateway→세 서비스 권한/CSRF/위조/인코딩 별칭 거절, 일반 5회 뒤 원본 재처리·DB/Kafka 중단 후 동일 요청, LOOKUP/EOF 원장 1회, Windows 제품 JVM 4개, Compose 전체 down/up 통과. 전용 output의 새 요청/회차/원장과 기존 017의 44건을 구분 |
| 보존/종료 | 017 스택은 기동하지 않았으며 기존 4개 볼륨 유지. 격리 018도 down하고 새 4개 볼륨 보존. 삭제/reset/기존 원장 초기화 없음 |
| 근거 | `.tmp/018-user-review/9fae3a7723084ae8b1b66f3a2414384d/review.json`, `test-results/`, `018-user-tests.log`, `018-user-build.log`, `baseline-javap.txt`, `user-javap.txt`, `manifest.json`, `product/`, `product-stopped.json`. 임시 LEARN/대기 예외 0개 |

사용자 정리 후 소스 집합 SHA-256: `43ee23c5b03c0a1b518d86d62b8ce3338508d13c7ef3ed413640788d68486220`. 테스트 파일 세 개의 빈 줄 공백 4곳만 추가 정리했으며 실행 토큰은 그대로다. 정리 전 검증 파일과 전후 지문은 `tested-source-before-whitespace/`와 manifest의 `cosmeticWhitespace`에 보존했다.

스테이징 검사에서는 이미 적용·검증한 신규 SQL의 CRLF와 끝 빈 줄 바이트를 보존했다. 기본 whitespace 검사에 표시된 줄끝/EOF 형식은 `git -c core.whitespace=cr-at-eol,-blank-at-eof diff --cached --check`로 구분해 확인했으며 이 검사는 통과했다. 기능이나 migration checksum을 바꾸는 정리는 하지 않았다.

| 제품 | 사용자 작성/정리 후 SHA-256 |
|---|---|
| `group-purchase-service-0.0.1-SNAPSHOT.jar` | `26e01f08f410a3fb688e7591a0167d35bead92cf1a737bb0edeac100e0827c49` |
| `payment-service-0.0.1-SNAPSHOT.jar` | `87787d25714f96527cf8099eb68c23da6a66ee5f21799babfa87b2257ed4ecfa` |
| `notification-service-0.0.1-SNAPSHOT.jar` | `2f5650a52e98a30ebb28c2ce2d85ed006abb7109c0382789c029d143a27ebfbf` |
| `api-gateway-0.0.1-SNAPSHOT.jar` | `2d55913a502fd9787a75ae0614acc296b01c4c55e2bbbc8df377a4773450aae3` |

기존 기준 93개·추가 공백 1개와 이번 55개는 서로 다른 실행 시점이다. 반복/재사용을 합쳐 새 테스트 수로 부풀리지 않는다. 원격 PR/CI는 이 로컬 검증과 별개다.

<a id="guided-coding"></a>

## 핵심 6개 직접 작성 완료

아래 여섯 메서드를 사용자 작성 후 묶음 리뷰·관련 재검증했다. 참고/입력 표식과 임시 예외는 정리했으며 링크는 현재 활성 구현을 연다. 기존 사용자 코드에 새 작성 공백을 만들지 않는다.

| Step | 실제 소스 바로가기·작성 위치 | 확인할 핵심 |
|---|---|---|
| 1 | [OperationsStore.accept · Step 1](../../services/group-purchase-service/src/main/java/com/example/grouppurchase/operations/infrastructure/OperationsStore.java) | actor/operation/key 멱등 응답, 파티션/대상 버전, 미종료 슬롯, 첫 회차/감사 원자 저장 |
| 2 | [OperationsStore.guard · Step 2](../../services/group-purchase-service/src/main/java/com/example/grouppurchase/operations/infrastructure/OperationsStore.java) | 잠금 후 DB 시간, 현재 cycle/execution/owner/기한 검사와 유효 실행권의 단계 경계 갱신 |
| 3 | [InboxProcessor.applyRecovery · Step 3](../../services/group-purchase-service/src/main/java/com/example/grouppurchase/inbox/infrastructure/InboxProcessor.java) | 호출자가 소유한 운영 트랜잭션에서 기존 decoder/register/handler 실행. 바깥 적용 트랜잭션과의 원자성 |
| 4 | [RecoveryCommand.requireTerminationEvidence · Step 4](../../services/group-purchase-service/src/main/java/com/example/grouppurchase/operations/domain/RecoveryCommand.java) | 무효 생산 근거·대사 확인·전체 지문·업무/정상 처리 충돌 검사 |
| 5 | [RecoverPartition.one · Step 5](../../services/group-purchase-service/src/main/java/com/example/grouppurchase/operations/infrastructure/RecoverPartition.java) | 할당/토픽/보존 범위, 단계별 DB·committed 대조, 정확한 N, 실제 seek/resume, 늦은 callback fencing |
| 6 | [OperationsStore.manual · Step 6](../../services/group-purchase-service/src/main/java/com/example/grouppurchase/operations/infrastructure/OperationsStore.java) | 같은 요청의 새 회차와 철회, 현재 요청 버전/회차, 유효 선점 없음, 동시 멱등 재개, 도달 단계/이력 유지 |

여섯 Step은 모두 완료했다. 사용자 원본과 기준은 위 로컬 근거에 보존하며 현재 소스는 활성 구현이다.

<a id="manual-tests"></a>

## PowerShell 직접 테스트

**준비:** 사용자 작성/리뷰·관련 재검증을 마친 현재 소스, Java 21/Python/Docker Desktop, 기존 `secrets/`, 보존된 named volume. `.tmp`의 보존 자료와 원장은 Git에 올리지 않는다.

작업 디렉터리:

```powershell
Set-Location 'C:\Users\권민혁\Desktop\공부\개인프로젝트\group-purchase'
.\scripts\prepare-local-secrets.ps1
.\gradlew.bat :group-purchase-service:bootJar :payment-service:bootJar :notification-service:bootJar :api-gateway:bootJar :member-service:bootJar :payment-service:paymentProbeJar :notification-service:notificationProbeJar
if ($LASTEXITCODE -ne 0) { throw 'Build failed' }
```

소비는 기본 false다. 보존 스택에서는 새 토픽/그룹/earliest/latest로 바꾸지 않고 검증에서 남긴 실제 토픽 ID와 활성화 자료를 읽는다. 자료가 없거나 토픽 ID가 바뀌었으면 중단하고 원인을 조사한다.

```powershell
$activation = Get-Content '.tmp/018-baseline/product/activation.json' -Raw | ConvertFrom-Json
$activation.PSObject.Properties | ForEach-Object { Set-Item -LiteralPath ('Env:' + $_.Name) -Value $_.Value }
$env:COMPOSE_PROJECT_NAME = 'group-purchase-017'
$env:COMPOSE_FILE = 'compose.yml;infrastructure/pg-mock/compose-verification.yml;infrastructure/notification-mock/compose-verification.yml'
docker compose up -d --build --wait --wait-timeout 240
```

명시적인 운영자 준비와 로그인. 아래 도구는 기존 계정을 기본 보존하며 비밀번호를 argv에 넣지 않는다. 새 login ID를 사용하고 숨김 입력에 비밀번호를 제공한다.

```powershell
python scripts/member-tool.py ops018_manual --roles OPERATOR
$login = Get-Credential -UserName ops018_manual -Message '운영자 비밀번호'
$session = New-Object Microsoft.PowerShell.Commands.WebRequestSession
$csrf = Invoke-RestMethod 'http://localhost:8000/api/auth/csrf' -WebSession $session
$headers = @{ 'X-CSRF-TOKEN' = $csrf.token }
$loginBody = @{ loginId = $login.UserName; password = $login.GetNetworkCredential().Password } | ConvertTo-Json
Invoke-RestMethod 'http://localhost:8000/api/auth/login' -Method Post -WebSession $session -Headers $headers -ContentType application/json -Body $loginBody
$loginBody = $null
$csrf = Invoke-RestMethod 'http://localhost:8000/api/auth/csrf' -WebSession $session
$headers['X-CSRF-TOKEN'] = $csrf.token
$base = 'http://localhost:8000/api/operations/notification'
Invoke-RestMethod "$base/partitions?limit=20" -WebSession $session
Invoke-RestMethod "$base/work-items?kind=NOTIFICATION&limit=20" -WebSession $session
Invoke-RestMethod "$base/requests?limit=20" -WebSession $session
```

정상 기대값은 `200`, 원본을 포함하지 않는 목록, `consumerStatus`, 상태/버전/관련 요청이다. 목록의 nextCursor는 같은 종류/필터에만 사용하고 최대 limit은 50이다. 017의 두 원본이 근거 있게 종결된 뒤 보류 목록이 비어 있는 것은 정상이다.

원본 조회/접수 예시. **실제로 HALTED인 한 원본과 현재 원인 수정/무효성 대사 자료를 확인한 뒤** 요청 파일을 작성한다. 임의 ID/버전/offset을 만들어 실행하지 않는다. 운영 API는 증거 참조의 URL/경로를 열어 주지 않는다.

```powershell
$holds = Invoke-RestMethod "$base/partitions?state=HALTED" -WebSession $session
if ($holds.items.Count -eq 0) { Write-Host '현재 HALTED 없음: 새 복구 요청 불필요' }
# HALTED가 있을 때만 실제 실패 ID를 선택한다.
# $failureId = $holds.items[0].failure_id
# $failure = Invoke-RestMethod "$base/failures/$failureId" -WebSession $session
# Invoke-RestMethod "$base/failures/$failureId/source" -WebSession $session | ConvertTo-Json -Depth 20
# source 다운로드 자체도 감사 이력에 기록된다.

# 검토한 JSON을 operations-request.json에 저장한 경우:
# $headers['Idempotency-Key'] = [guid]::NewGuid().ToString('N')
# $body = Get-Content .\operations-request.json -Raw
# $accepted = Invoke-RestMethod "$base/requests" -Method Post -WebSession $session -Headers $headers -ContentType application/json -Body $body
# $same = Invoke-RestMethod "$base/requests" -Method Post -WebSession $session -Headers $headers -ContentType application/json -Body $body
# $accepted.requestId -eq $same.requestId  # True: 응답 유실도 같은 키/본문으로 확인
# Invoke-RestMethod ('http://localhost:8000' + $accepted.location) -WebSession $session
```

접수 성공은 `202`이며 같은 request/cycle/Location을 재응답한다. 원본 `COMPLETED`는 해당 원본 처리/종결과 정확한 위치 정리를 뜻한다. 재예약 `COMPLETED/RETRY_SCHEDULED`는 기존 worker 예약만 뜻하며 PG/수신 원장의 실제 완료와 대조한다. 중단 요청은 최신 GET의 version/current_cycle과 수정 근거로 `/requests/{id}/resumptions`에 접수한다. 적용 전 중단 요청의 `/withdrawals`는 보류를 해제하지 않는다.

원인을 수정한 **SUSPENDED 알림 하나**를 직접 재예약하는 요청은 아래처럼 실제 조회 버전을 사용한다. 대상이 없으면 새 요청을 만들 필요가 없다. 입력할 ID와 사유는 운영자가 확인한다.

```powershell
Invoke-RestMethod "$base/work-items?kind=NOTIFICATION&state=SUSPENDED" -WebSession $session
$notificationId = Read-Host '원인을 수정하고 대사한 중단 알림 ID'
$work = Invoke-RestMethod "$base/work-items/NOTIFICATION/$notificationId" -WebSession $session
if ($work.state -ne 'SUSPENDED') { throw '현재 중단 대상이 아님' }
$reason = Read-Host '원인 수정과 원장 대사 내용'
$body = @{
    action = 'RESUME_NOTIFICATION'
    target = @{ kind = 'NOTIFICATION'; id = $notificationId }
    expectedVersion = $work.recovery_version
    reasonCode = 'CAUSE_FIXED'
    reason = $reason
} | ConvertTo-Json -Depth 8
$headers['Idempotency-Key'] = [guid]::NewGuid().ToString('N')
$accepted = Invoke-RestMethod "$base/requests" -Method Post -WebSession $session -Headers $headers -ContentType application/json -Body $body
$same = Invoke-RestMethod "$base/requests" -Method Post -WebSession $session -Headers $headers -ContentType application/json -Body $body
if ($accepted.requestId -ne $same.requestId) { throw '멱등 응답 불일치' }
Invoke-RestMethod ('http://localhost:8000' + $accepted.location) -WebSession $session
Invoke-RestMethod "$base/work-items/NOTIFICATION/$notificationId" -WebSession $session
```

직후에는 요청이 실행 대기일 수 있다. 운영 요청의 `RETRY_SCHEDULED`와 알림 작업의 실제 `ACCEPTED/EXPIRED`, 동일 ID의 수신 원장 receipt를 각각 확인한다. 기존 보존 대사는 `Get-Content .tmp/018-baseline/final-state.json -Raw | ConvertFrom-Json`과 원본별 `product/` 기록을 사용한다.

주요 거절을 확인한다. PowerShell의 HTTP 오류는 예상 결과이며 응답 status/code를 확인한다.

```powershell
# 세션 없음: 401
try { Invoke-RestMethod "$base/partitions" } catch { $_.Exception.Response.StatusCode }
# 잘못된 종류/크기/커서: 400
try { Invoke-RestMethod "$base/work-items?limit=51" -WebSession $session } catch { $_.Exception.Response.StatusCode }
# 외부 위조 내부 헤더로 소유 서비스 직접 호출: 403
try { Invoke-RestMethod 'http://localhost:8084/api/operations/notification/partitions' -Headers @{ 'X-Internal-Caller'='api-gateway'; 'X-Internal-Credential'='forged'; 'X-Authenticated-Roles'='OPERATOR' } } catch { $_.Exception.Response.StatusCode }
# 허용되지 않은 Gateway 내부 경로: 404
try { Invoke-RestMethod 'http://localhost:8000/api/operations/notification/internal/auth/check' -WebSession $session } catch { $_.Exception.Response.StatusCode }
```

BUYER/SELLER 또는 역할 제거는 403, POST CSRF 누락은 403, 같은 키/다른 본문·오래된 버전·완료 작업 재개·근거 부족은 409, DB 접수 불가는 503을 기대한다. 임의 reset/ACTIVE 덮어쓰기는 복구 절차가 아니다.

자동으로 새 복구/EOF/의존 장애를 재현할 때는 위 보존 017 스택을 먼저 `docker compose down`으로 종료하고 **018 전용 스택**에서 실행한다. 사용자 작성 후 같은 전용 프로젝트와 고유 output으로 이 제품 검증을 실제 실행했다. 아래 output은 사용자가 별도로 재현할 때 사용할 위치다.

```powershell
# 017의 activation 환경을 018로 가져오지 않는다.
$activation.PSObject.Properties | ForEach-Object { Remove-Item -LiteralPath ('Env:' + $_.Name) -ErrorAction SilentlyContinue }
$env:COMPOSE_PROJECT_NAME = 'group-purchase-018'
# COMPOSE_FILE은 위 두 검증 override 구성을 유지한다.
docker compose up -d --build --wait --wait-timeout 240
if ($LASTEXITCODE -ne 0) { throw 'Isolated startup failed' }
python scripts/check-operations.py --project group-purchase-018 --output .tmp/018-manual/product --lifecycle
if ($LASTEXITCODE -ne 0) { throw 'Preserve evidence and inspect the same request' }
docker compose down
```

정상 결과는 PASS 로그와 `.tmp/018-manual/product/results.json`의 실제 요청/원장 대사다. 장애 중 Gateway는 인증 확인의 timeout으로 504 또는 의존 불가 503을 반환할 수 있으며 복구 뒤 동일 요청 ID/단계에서 이어간다. `--current`는 **같은 전용 스택과 같은 output**의 `activation.json`이 존재하고 실제 토픽 ID가 일치할 때만 사용한다. 새 스택의 빈 원장을 원래 017 원장 대사로 취급하지 않는다.

검증 스크립트의 생성 fixture·장애 주입은 명시적인 격리 스택에서만 실행한다. `--preserved-017`은 보존된 두 무효 원본의 **최초** 복구 대사 전용이며 이미 종결한 뒤 반복 실행하지 않는다. 새 장애 검사와 보존 원본 대사를 혼동하지 않는다. 실제 실행한 명령과 성공 여부는 위 최종 결과 표를 따른다.

종료는 볼륨을 남긴다. 실패하면 요청/회차/원본/원장과 로그를 먼저 보존하고 같은 요청의 단계에서 조사한다.

```powershell
docker compose down
# -v, volume rm, offset reset, 토픽 재생성은 사용하지 않는다.
$activation.PSObject.Properties | ForEach-Object { Remove-Item -LiteralPath ('Env:' + $_.Name) -ErrorAction SilentlyContinue }
Remove-Item Env:COMPOSE_PROJECT_NAME, Env:COMPOSE_FILE -ErrorAction SilentlyContinue
$headers = $null; $login = $null; $session = $null
```

<a id="http-request-flow"></a>

## 대표 HTTP 흐름

기준 구현과 사용자 작성 후 검증한 활성 구현의 흐름이다.

```mermaid
sequenceDiagram
    actor O as 운영자
    participant G as Gateway
    participant M as 회원 인증
    participant A as 소유 서비스 API
    participant D as 소유 DB
    participant C as 현재 담당 poll 스레드
    participant K as Kafka
    O->>G: POST requests (session, CSRF, key, target/evidence)
    G->>M: 현재 계정/OPERATOR/CSRF 확인
    alt 미인증 또는 권한/CSRF 오류
        M-->>G: 인증/권한 거절
        G-->>O: 401 또는 403, 접수 없음
    else 유효 운영자
    M-->>G: 검증한 회원 ID와 역할
    G->>A: 허용 경로 + 대상 전용 credential + 신원
    A->>D: 멱등 응답/대상/버전 확인, 요청+첫 회차+감사 저장
    alt 버전/근거 충돌 또는 DB 접수 불가
        A-->>O: 409 또는 503, 부분 접수 없음
    else 원자 접수 성공
    A-->>O: 202, request/cycle, Location
    C->>D: assignment owner, DB 시간, 현재 회차/실행권 검사
    C->>D: 원본 재처리 또는 별도 종결 + DB_APPLIED 원자 저장
    C->>K: committed 대조, 필요한 N만 commit, 재확인
    C->>D: OFFSET_CONFIRMED
    C->>K: 현재 할당에서 seek(N), resume
    C->>D: ACTIVE, COMPLETED, 감사
    O->>G: GET Location
    G->>A: 현재 권한 다시 확인한 조회
    A-->>O: 운영 진행/외부 업무 진행 구분
    end
    end
```

재예약은 API 접수 후 운영 worker가 같은 대상 행과 요청을 잠그고 READY/PENDING 예약과 `RETRY_SCHEDULED`를 원자 저장한다. 실제 PG/수신기 HTTP 호출은 기존 worker의 고정 키와 원장 대사로 진행한다.

<a id="handoff"></a>

## 다음 작업

사용자 여섯 본문 작성·묶음 리뷰/관련 재검증·임시 표식 정리를 마쳤다. PR/최종 head/당시 Checks는 [짧은 인계](../handoff.md)를 따른다. push/PR 뒤 CI 완료 대기·반복 조회를 하지 않으며 019~021은 별도 요청 전 착수하지 않는다.
