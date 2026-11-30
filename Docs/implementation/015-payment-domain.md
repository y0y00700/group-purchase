# 015. 결제 도메인 구현 기록

갱신일 2026-11-30 KST. [계획](plan/015-payment-domain.md#execution-summary)의 구현·핵심 6개 사용자 작성·묶음 리뷰·재검증·임시 표식 정리를 완료했다.

<a id="final-results"></a>

## 현재 상태와 기준

- 착수 때 원격을 조회해 014 [PR #15](https://github.com/y0y00700/group-purchase/pull/15) 병합, head `3d1e121`의 [CI 성공](https://github.com/y0y00700/group-purchase/actions/runs/46135873354), 최신 main `db4981b64e2f091cac3a091dd92b4422a333213d`의 [CI 성공](https://github.com/y0y00700/group-purchase/actions/runs/46147984434)을 확인했다.
- `origin/main`에서 `feat/payment-domain`을 만들었다. 기존 미커밋 문서 4개와 새 015 계획을 보존했다. 기존 main 로컬 포인터를 강제로 이동하거나 stash/reset하지 않았다.
- 결과·검증 상세는 아래에 기록한다. 2026-11-28 기준 구현의 실행 근거와 2026-11-30 사용자 코드 재검증을 구분한다.
- **핵심 6개 사용자 작성·묶음 리뷰·관련 재검증·표식 정리 완료**다. 실행 코드를 보존했으며 현재 소스에 학습용 LEARN 표식이나 작성 대기 예외가 없다.
- 2026-11-30 PR 요청으로 최신 원격을 확인했다. main은 `db4981b64e2f091cac3a091dd92b4422a333213d`로 같고 [main CI 성공](https://github.com/y0y00700/group-purchase/actions/runs/46147984434)을 재확인했다. 게시 후 원격 CI는 최종 head의 조회 당시 상태만 안내하고 기다리지 않는다.
- [PR #16](https://github.com/y0y00700/group-purchase/pull/16)을 생성했다. 구현 커밋 `f25b52e`와 후속 인계 기록을 포함한 최종 head·[Checks](https://github.com/y0y00700/group-purchase/pull/16/checks)를 안내한다. 로컬 검증 완료와 원격 CI 완료는 구분한다.

## 실제 구현과 경계

`services/payment-service`, Gradle `:payment-service`, 앱 이름 `payment`, 8083 포트를 추가했다. Config/Eureka/JDBC/Flyway/Kafka/Actuator를 연결한다. 업무 PostgreSQL의 기존 `payment` DB와 `payment_app`을 사용하며 PG Mock은 별도 DB를 유지한다. 기존 DB를 초기화하거나 다른 서비스 migration을 수정하지 않았다.

패키지는 `com.example.payment`의 `domain/application/interfaces/infrastructure/config`다. 012/013 전달 코드는 결제 소유로 복제했다. 공동구매 서비스에 대한 제품 Gradle 의존성, 다른 업무 DB 조회, 구매자 HTTP API, Gateway 라우트는 없다. 테스트만 PG Mock 프로젝트의 실제 HTTP 앱을 사용한다.

| 저장소 | 역할 |
|---|---|
| `payment_attempts` | 시도/context·불변 금액/통화/기한·중단 의사·승인 사실 |
| `payment_refunds` | 환불 ID·원승인당 전액 환불 1개·환불 사실 |
| `payment_intents` | 접수 메시지와 중단/환불 사유 이력 |
| `payment_operations` | 종류+업무 ID·고정 PG 키·시작 기록·실행권·다음 실행/오류/영속 횟수 |
| `payment_executions` | 실행 ID·회차·POST/조회·만료/결과·오류/관측 이력 |
| Inbox/Outbox/DLT | 결제 DB의 메시지 원본·처리/보류·방향별 순번·발행 재시도 |

명령 3종은 실제 핸들러로 영속 접수한다. Inbox 완료 기록·업무/중단·후속 작업·필요한 결과 Outbox는 같은 트랜잭션에 참여한다. 같은 업무의 다른 message ID는 불변 입력을 다시 대조한다. 불일치는 원본을 보관하고 파티션을 보류한다. 중단/환불의 사유 차이는 동일 업무를 이어가며 이력으로 남긴다. 다른 환불 ID로 같은 원승인을 다시 전액 환불하지 않는다.

실행기는 승인 행 → 환불 행 → 작업 순으로 잠근다. 송신 전에 외부 시작과 실행권을 커밋하고, 잠금·트랜잭션 없이 HTTP를 호출한다. `approval:{paymentAttemptId}` / `refund:{refundId}` 키를 재시작·실행권 변경에도 유지한다. GET 404는 미승인 증거가 아니므로 같은 키 POST로 복구한다. 일시 실패는 영속 횟수에 따라 1~60초+0~20% 차이, 미확정 조회는 30초 후로 예약한다. 실행권은 60초, 회차 시작 예산은 10초다.

성공·거절·중단·확인 중을 구분하고 PG의 종류/업무/원승인/금액/통화/시각을 검증한다. 타임아웃/EOF/5xx는 `UNKNOWN`, 수정이 필요한 HTTP/응답 불일치는 `UNKNOWN`과 작업 `SUSPENDED`로 보존한다. 결과와 Outbox는 같은 커밋으로 저장하며 만료/이전 실행권의 저장을 차단한다. 반복 조회의 같은 UNKNOWN은 새 메시지를 만들지 않는다. Outbox 재발행은 저장한 ID/순번/본문을 유지하므로 Kafka 중복 전달은 가능하다.

외부 시작 이전 중단만 `STOPPED_BEFORE_APPROVAL`이다. 시작 기록 후에는 송신 전 종료였더라도 결과를 조회하고 같은 키 재요청할 수 있다. 중단 이후 실제 승인이 확인되면 `APPROVED`와 실제 PG 시각을 보고한다. 수량 확보·공동구매 성사·회차/최종 기한·환불 조정은 016에 남긴다. 공동구매 결과 소비의 기본 비활성/실제 결과 핸들러 없는 활성화 거절을 유지한다.

결제 소비도 토픽 ID·최초 시작 위치를 명시해야 활성화한다. 기본 Compose는 토픽 ID가 없으므로 비활성으로 기동하며, 아래 명시 절차/검증 스크립트가 실제 핸들러를 활성화한다. 토픽 ID를 매번 자동으로 새 값으로 덮어쓰지 않는다. 이는 013의 원본 보존 경계 적용이며 새 결제 업무 규칙은 아니다.

## HTTP 요청 흐름

아래는 현재 활성 코드의 흐름이다. 사용자 코드의 실행 내용과 제품 JAR가 검증된 기준 구현과 같음을 확인했다.

```mermaid
sequenceDiagram
    participant K as Kafka 명령
    participant I as 결제 Inbox
    participant D as payment DB
    participant W as 결제 실행기
    participant P as PG Mock HTTP
    participant G as PG 전용 DB
    participant O as 결과 Outbox 발행기
    K->>I: paymentAttemptId key·v1 봉투
    I->>D: Inbox+업무+작업 원자적 커밋
    I-->>K: 커밋 후 offset 반영
    W->>D: 중단 재검사·시작/실행권 커밋
    W->>P: POST /pg/v1/approvals 또는 refunds
    Note over W,P: Authorization Bearer·Idempotency-Key·X-Request-Id
    P->>G: 독립 원장/완료 시각 커밋
    alt 정상 응답
        P-->>W: 200 SUCCEEDED/DECLINED 또는 202 PENDING
    else 실제 응답 유실/timeout/5xx
        P--xW: 완료 여부 불명
        W->>D: UNKNOWN+다음 조회+Outbox 커밋
        W->>P: GET /pg/v1/approvals/{id} 또는 refunds/{id}
        alt 404 또는 RETRYABLE_FAILURE
            W->>P: 동일 ID/키/입력 POST
        else 확인된 결과
            P-->>W: 원장 ID·실제 완료 시각
        end
    end
    W->>D: 현재 실행권 검사·결과+Outbox 커밋
    O->>D: 저장한 원본 선점
    O->>K: gp.payment.results.v1·동일 시도 key
    Note over O,K: Kafka 장애에도 DB의 작업 확인/Outbox 저장은 계속
```

PG 자격 증명은 결제 앱의 PG API 호출에만 사용한다. PG 제어 자격 증명/장애 주입 장치는 제품 결제 서비스에 주입하지 않는다. 결제 HTTP는 health만 공개하고 다른 경로는 거절한다. host 포트는 loopback, Docker 내부 앱 바인딩은 0.0.0.0이다.

## 검증 근거

2026-11-28 기준 구현으로 다음을 실행했다. 변경 없는 기존 테스트는 Gradle UP-TO-DATE 재사용과 새 실행을 구분한다. 2026-11-30 사용자 코드 재검증은 아래 별도 절에 기록한다.

| 실행 | 결과·근거 |
|---|---|
| 전체 `gradlew build` | 성공. 기존 변경 없는 161개 결과 재사용, 최초 결제 27개 새 실행. 이후 실제 늦은 HTTP/중단 동시 경합을 포함한 결제 **29개(계약 10·통합 19)** 새 실행 성공. 유효 전체 **190개**, 실패·오류·skip 0 |
| 결제 통합 | 실제 PostgreSQL/Kafka/PG HTTP, 3종 명령·2종 결과, 필수/null/선택 필드, 동시 업무 중복·입력 충돌·단일 전액 환불, Inbox/업무와 결과/Outbox의 롤백 |
| 실제 응답 유실 | 014 프록시가 PG 200/SUCCEEDED를 확인한 뒤 응답을 EOF/reset으로 끊음. 승인/환불 각각 UNKNOWN→GET 성공, operation/원장·동일 키·실행 회차와 대사 |
| 중단·실행권 | 중단 선도착/접수 후 송신 전/시작 기록 후 404/실제 동시 경합, 기한 이후 실제 승인 보고. 만료 후 새 실행자 저장과 이전 실행자의 실제 지연 HTTP 응답 차단 |
| 제품 JVM 수명 | 별도 crash JAR에서 접수 후·시작 커밋 후 송신 전·PG 성공 후 저장 전·결과/Outbox 커밋 후 실제 exit 86, 제품 JAR 재시작/자연 60초 만료로 복구. 두 제품 JVM의 공유 그룹/DB 승인·환불 통과 |
| 의존 장애 | PG 전용 DB·PG 앱·Kafka·업무 DB를 각각 중단/복구. 같은 앱에서 재시도/복구, Kafka 중단 중 이미 접수한 PG 확인·결과 Outbox 저장 통과 |
| Compose 제품 경로 | 상시 10개 healthy·topic init exit 0. 실제 명령 핸들러 활성화, 정상/거절/선행 중단/늦은 승인/중복 승인·환불/다른 전액 환불 ID 보류, 저장 Outbox와 Kafka ID·순번·본문 대사 통과. 수명+smoke **17개 PASS 기록** |
| 제품 격리/동일성 | 제품 JAR에 probe/PG Mock/JUnit/Testcontainers 미포함. Windows 빌드 제품 JAR와 Docker 이미지 JAR의 SHA-256이 `53ef4cebdcb1099ecb69d3cee41147b2e079ca2da129599ccb4738608903dbe5`로 같음 |
| 기존 경계 | Gateway routing/private paths, 인증/게시/참여/취소/멱등·호출자 신뢰 회귀 통과. DB 4개 소유권·12 cross-DB/8 시스템 DB/12 SET ROLE 거절·4 잘못된 비밀번호·5 SCRAM 확인 |
| 검증 fixture 보완 | 기존 Outbox probe가 실제 명령 토픽에 `{probe:true}`만 보내면 015 필수 payload 누락으로 보류됨을 확인. 검증 샘플에 금액/통화/기한을 추가. 관련 Outbox 통합 13+실패 정책 2개 새 실행 성공. 공동구매 제품 업무에는 결제 의뢰를 추가하지 않음 |
| 메시지 도구 회귀 | `check-kafka.py` 22개 검사, 제품 Outbox HOST 수신/원본, Inbox HOST/INTERNAL 11개 검사 통과. 검증 프로젝트 015 허용/서비스 목록 확장과 실제 공동구매 Inbox 비활성을 확인 |
| 전체 재기동/HTTP | 전체 down/up 후 payment 사실 14개·환불 2개, 토픽 ID와 HALTED 원본 위치 보존 확인. 상시 10개 healthy/init exit 0 복구. payment readiness 200, info/구매자 결제 HTTP 403 확인 |

원시 근거는 `.tmp/015-build.log`, `.tmp/015-tests-complete.log`, `.tmp/015-runtime.log`, `.tmp/015-baseline/runtime/results.json`, `.tmp/015-outbox-regression.log`, `.tmp/015-db-boundaries.log`, `.tmp/015-gateway*.log`에 보존한다. JVM 경계별 marker와 host 로그도 runtime 디렉터리에 남긴다. 검사 종료 후 host JVM과 임시 secret 복사본은 정리했다. 아래 PowerShell의 긴 절차를 통째로 실행했다고 표시하지 않으며, 실제 실행한 자동화/제품 검증과 개별 명령 예제를 구분한다.

메시지 도구의 세부 로그는 `.tmp/015-compose-kafka.log`, `.tmp/015-compose-outbox.log`, `.tmp/015-compose-inbox.log`와 각 도구가 출력한 `.tmp/kafka/`, `.tmp/outbox/`, `.tmp/inbox/`의 실행 디렉터리에 있다. 기존 014의 named volume·진단을 삭제하지 않았다. 업무 규칙·책임 경계를 재합의해야 하는 충돌은 발견하지 않았다. 토픽 ID 명시 활성화와 검증 fixture 보완은 기존 보존 규칙 및 새 payload 계약을 실행 환경에 적용한 것이다.

전체 재기동/HTTP 근거는 `.tmp/015-roundtrip.log`와 `.tmp/015-baseline/roundtrip/results.json`이다. 직접 작성 전의 소스는 `.tmp/015-baseline/source/`, source SHA-256 목록은 `source-sha256.json`, 검증 JAR는 `artifacts/`, 결제 29개 XML 결과는 `test-results/`에 보존했다. 사용자 기존 문서 5개의 착수 내용은 `.tmp/015-preexisting/`에 별도 보존했다. 이러한 로컬 근거와 설명 폴더의 Git 제외 정책을 유지한다.

2026-11-28 준비 이력: 여섯 본문을 작성 대기 예외로 전환한 당시 골격의 compileJava만 확인했다(`.tmp/015-guided-compile.log`). 이후 2026-11-30 사용자 활성 코드로 아래의 기능 검증까지 완료했다.

검증 전용 `group-purchase-015`는 최종 down으로 종료했다(`.tmp/015-down.log`). 컨테이너가 남지 않았고 named volume 3개와 모든 업무/진단은 보존했다.

## 2026-11-30 사용자 코드 재검증

- 사용자 작성 6개 본문을 리뷰해 정규화 입력 대조·접수 원자성·중단/선점 경계·PG 불명 복구·결과/Outbox·영속 재선점을 확인했다. 수정이 필요한 논리 차이는 없었다. 사용자 작성 전 원본 3개는 `.tmp/015-user-review/before-cleanup/`에 보존했다.
- 정리 후 결제 소스/설정/migration/테스트/검증 도구와 제품 Dockerfile **53개**가 `.tmp/015-baseline/source-sha256.json`의 SHA-256과 같다. 나머지 `build.gradle` 1개는 파일 끝 빈 줄만 정리했다. 기준 스냅샷의 설정/Compose/검증 도구 대조에도 실행 내용 차이가 없다. 기준 파일을 덮어쓰지 않고 사용자의 활성 코드에서 임시 표식과 들여쓰기만 정리했다.
- `:payment-service:test --rerun-tasks --no-daemon`으로 계약 10+실제 PostgreSQL/Kafka/PG HTTP 통합 19개를 새 실행했다. 실패·오류·skip 0. 승인/환불 실제 응답 유실, 중단 동시 경합, 실제 늦은 HTTP 응답, 결과/Outbox 롤백·Kafka 원본을 재확인했다.
- 전체 `gradlew build --no-daemon`, 제품/검증 JAR 격리 검사를 통과했다. 제품 JAR SHA-256 `53ef4cebdcb1099ecb69d3cee41147b2e079ca2da129599ccb4738608903dbe5` 및 crash/payment probe JAR도 기준과 같다. 유효 전체 테스트 190개 중 이번 새 실행은 결제 29개+공동구매 93개로 122개이며 변경 없는 68개는 재사용했다. XML과 로그에 실행 시점을 보존했다.
- 기본 plain JAR는 전체 build에서 새로 생성됐다. 기준 폴더의 plain JAR에는 이전 HTTP 관측 이력 코드가 남아 있어 그 해시는 재사용 근거로 쓰지 않는다. 새 plain JAR의 클래스/리소스는 현재 제품 JAR의 `BOOT-INF/classes`와 모두 같다. 제품 및 두 probe JAR의 동일성과 소스/설정 대조를 수명 검증 재사용 근거로 사용했다.
- 제품/검증 JAR·소스·설정이 동일하므로 기존 17개 수명/제품 PASS, 전체 down/up 및 HTTP 경계 2개, Compose 이미지/등록·Gateway·DB·메시지 도구 근거를 재사용했다. 관련 변경이 없어 장시간 장애 검증을 반복하지 않았다.
- 새 근거: `.tmp/015-user-review/payment-tests.log`, `build.log`, `compile-isolation.log`, `jar-comparison.json` 및 현재 `services/payment-service/build/test-results/test/`. 기준 증거와 볼륨을 보존했고 테스트용 컨테이너/프록시는 종료됐다.

<a id="guided-coding"></a>

## 핵심 6개 직접 작성 완료

2026-11-30 여섯 본문을 묶음 리뷰했다. 사용자 실행 내용이 기준 구현과 일치하고 관련 29개 테스트가 통과했다. 실행 코드는 보존하며 참고/입력 표식·대기 예외 주석·들여쓰기를 정리했다. 아래 번호는 작성 이력이며 링크는 현재 메서드를 연다.

| 순서 | 파일·메서드 | 작성할 판단 |
|---|---|---|
| LEARN-01 | [PaymentCommand.match · L26](../../services/payment-service/src/main/java/com/example/payment/domain/PaymentCommand.java) | context·금액/통화·기한·전액 환불 ID 대조 |
| LEARN-02 | [JdbcPayments.accept · L41](../../services/payment-service/src/main/java/com/example/payment/infrastructure/JdbcPayments.java) | Inbox와 같은 트랜잭션의 접수·중단·환불 작업/이력 |
| LEARN-03 | [JdbcPayments.claim · L100](../../services/payment-service/src/main/java/com/example/payment/infrastructure/JdbcPayments.java) | 잠금 순서·중단 경합·실행권·HTTP 전 시작 기록 커밋 |
| LEARN-04 | [HttpPgGateway.execute · L28](../../services/payment-service/src/main/java/com/example/payment/infrastructure/HttpPgGateway.java) | GET 복구·404/일시 실패의 동일 키 POST·전송 불명 |
| LEARN-05 | [JdbcPayments.save · L144](../../services/payment-service/src/main/java/com/example/payment/infrastructure/JdbcPayments.java) | 현재 실행권·불변 결과·결과/Outbox·다음 실행 원자성 |
| LEARN-06 | [JdbcPayments.due · L91](../../services/payment-service/src/main/java/com/example/payment/infrastructure/JdbcPayments.java) | DB 시각으로 영속 예약/만료 작업 복구·재시작/다중 앱 |

링크는 IntelliJ 호환을 위해 행 번호 조각 없는 상대 경로다. 표시문의 행 번호는 현재 메서드 선언 위치이며, 경로/행 번호를 확인했다. IntelliJ UI의 직접 클릭은 별도 검증하지 않았다.

파일 경로의 기준은 `services/payment-service/src/main/java/com/example/payment/`다. 01→06 전체 작성·리뷰·재검증과 임시 표식 정리를 마쳤으며 추가 작성 대기는 없다. 결제 동작의 적용 설명은 [학습 문서](../explanations/payment-domain.md)를 따른다.

<a id="manual-tests"></a>

## PowerShell 직접 테스트

준비: JDK 21, Docker Desktop Linux containers, Python 3, 포트 5432/55433/8080~8083/8000/8888/8761/9092 사용 가능. 현재 사용자 코드로 빌드/관련 검증을 완료했다. 아래 절차는 새 전용 프로젝트에서 실행한다. 구매자 결제 API가 아니라 전용 검증 클라이언트가 Kafka 명령을 주입하는 절차다.

### 준비와 격리 환경

```powershell
Set-Location 'C:\Users\권민혁\Desktop\공부\개인프로젝트\group-purchase'
$env:JAVA_HOME = 'C:\Users\권민혁\.jdks\ms-21.0.12.1'
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
.\gradlew.bat build :payment-service:paymentProbeJar :payment-service:crashProbeJar --no-daemon
if ($LASTEXITCODE -ne 0) { throw '빌드·테스트 실패를 먼저 확인하세요.' }
python scripts/prepare-ci-secrets.py
$env:COMPOSE_PROJECT_NAME = 'group-purchase-015-manual'
$env:COMPOSE_FILE = 'compose.yml;infrastructure/pg-mock/compose-verification.yml'
docker compose config --quiet
docker compose up --build --wait --wait-timeout 240
```

secret 준비 도구는 없는 파일만 생성하고 기존 값을 보존한다. 기존 named volume의 계정 비밀번호를 바꾸지 않는다. 기존 프로젝트가 같은 포트를 사용하면 먼저 해당 환경을 정상 종료하거나 별도 호스트/포트 설정을 사용한다. 다른 프로젝트의 volume을 지우지 않는다.

### 정상·거절·중단·전액 환불·충돌·원본 대사

```powershell
python scripts/check-payment.py --project group-purchase-015-manual --output .tmp/015-manual/smoke
```

기대: 명시 토픽 ID로 결제 명령 소비 활성화, 동일 메시지/다른 ID의 동일 업무 승인 1개·환불 1개, 확정 거절은 원장 효과 0, 중단 선도착은 외부 승인 0, 시작 이후 중단은 실제 승인 사실 유지. 다른 환불 ID의 전액 환불은 원본/파티션 HALTED로 보존되고 두 번째 환불 효과가 없다. 마지막 결과 메시지의 ID·순번·본문이 DB Outbox와 일치한다. 각 PASS와 생성 UUID는 output의 `results.json`에 기록한다. 충돌 검증은 마지막에 수행하며 보류를 자동 해제하지 않는다.

### JVM 강제 종료·두 앱·의존 장애/복구

이 절은 **smoke가 파티션을 보류하기 전의 새 전용 프로젝트**에서 실행한다. 기본 `--lifecycle`은 수명 검증 후 smoke까지 수행한다. 앞 절을 먼저 실행했다면 그 환경을 down한 뒤 새 프로젝트 이름을 사용하되, 기존 volume을 재사용하지 않는 새 이름을 선택한다.

```powershell
# 앞 절의 smoke 환경은 종료하고 새 프로젝트/volume을 사용한다.
docker compose down
$env:COMPOSE_PROJECT_NAME = 'group-purchase-015-lifecycle'
docker compose up --wait --wait-timeout 240
python scripts/check-payment.py --project group-purchase-015-lifecycle --lifecycle --output .tmp/015-manual/lifecycle
```

기대: 접수 커밋 직후·외부 시작 커밋 후 송신 전·PG 성공 후 내부 저장 전·결과/Outbox 커밋 후 JVM exit 86을 확인하고 제품 JAR로 복구한다. 실제 60초 실행권 만료를 기다리는 경우가 있다. 모든 경우 승인 효과/확정 결과 Outbox는 1개다. 두 제품 JVM이 같은 명령 그룹/DB에서 승인·환불을 처리한다. PG DB·PG 앱·Kafka·업무 DB를 각각 중단/복구한다. Kafka 중단 중 이미 접수한 업무의 PG 확인과 결과 Outbox 저장은 계속된다. 테스트는 결제 Compose 앱만 잠시 정지하고 host JVM을 사용하며 finally에서 host JVM/임시 secret 복사본을 정리한다.

실제 응답 유실·만료 실행자의 늦은 HTTP 응답·원자성 실패는 자동 통합 테스트에서도 독립 재현한다.

```powershell
.\gradlew.bat :payment-service:test --rerun-tasks --no-daemon
# 실제 EOF/reset은 014 프록시가 backend 200/SUCCEEDED를 받은 뒤 클라이언트 응답을 끊는다.
# 승인/환불 모두 UNKNOWN -> GET 확인, PG 실행/원장 하나와 대조한다.
```

### 개별 명령과 결과 확인

```powershell
$tool = 'services/payment-service/build/libs/payment-service-0.0.1-SNAPSHOT-payment-probe.jar'
$topic = (& "$env:JAVA_HOME/bin/java.exe" -jar $tool topic-id --bootstrap localhost:9092 |
  Where-Object { $_.StartsWith('{') } | ConvertFrom-Json).topicId
$env:PAYMENT_COMMAND_TOPIC_ID = $topic
$env:PAYMENT_INBOX_ENABLED = 'true'
$env:PAYMENT_INBOX_BOOTSTRAP_MODE = 'from-origin'
docker compose up -d --no-deps --wait payment-service
$id = [guid]::NewGuid().ToString()
$message = @{
  schemaVersion=1; messageType='PaymentApprovalRequested'; messageId=[guid]::NewGuid().ToString()
  correlationId=$id; occurredAt='2026-01-01T00:00:00.000000Z'; sequence=1
  context=@{groupPurchaseId=$id; participationId=$id; paymentAttemptId=$id}
  payload=@{amount=100; currency='KRW'; approvalDeadline='2026-01-01T00:00:00.000000Z'}
}
New-Item -ItemType Directory -Force .tmp/015-manual | Out-Null
$file = Join-Path (Get-Location) '.tmp/015-manual/approval.json'
[IO.File]::WriteAllText($file, ($message | ConvertTo-Json -Depth 8), [Text.UTF8Encoding]::new($false))
& "$env:JAVA_HOME/bin/java.exe" -jar $tool send --bootstrap localhost:9092 --file $file
& "$env:JAVA_HOME/bin/java.exe" -jar $tool receive --bootstrap localhost:9092 --payment $id --seconds 5
```

기대: Kafka ACK의 partition/offset, 이어 `PaymentApprovalResultReported`·`APPROVED`·`pgOperationId`·PG `approvedAt`. 기한이 지난 예제도 실제 승인 사실을 보고한다. 그 결제를 공동구매에 유효하게 반영할지와 환불 의뢰는 016의 책임이다. 기존 smoke에서 해당 key의 파티션이 보류되었다면 처리는 진행되지 않으므로 개별 실험도 새 전용 프로젝트에서 수행한다.

결제 DB와 PG 원장은 다음처럼 직접 확인한다. 제어 API는 위 verification override에서만 켜며 제품 결제 서비스에는 이 자격 증명을 전달하지 않는다.

```powershell
@'
export PGPASSWORD="$(cat /run/secrets/payment_password)"
psql -X -w -h 127.0.0.1 -U payment_app -d payment -c "SELECT payment_attempt_id,amount,result,pg_operation_id,approved_at,stop_requested FROM app.payment_attempts ORDER BY created_at DESC LIMIT 10"
psql -X -w -h 127.0.0.1 -U payment_app -d payment -c "SELECT business_id,kind,pg_key,state,retry_count,last_error_code FROM app.payment_operations"
psql -X -w -h 127.0.0.1 -U payment_app -d payment -c "SELECT payment_attempt_id,sequence,message_type,status FROM app.outbox_messages ORDER BY created_at"
'@ | docker compose exec -T postgres sh -s
$controlHeaders = @{Authorization='Bearer ' + (Get-Content -Raw secrets/pg_mock_control_credential).Trim()}
Invoke-RestMethod "http://localhost:8082/__admin/v1/transactions?paymentAttemptId=$id" -Headers $controlHeaders |
  ConvertTo-Json -Depth 10
Remove-Variable controlHeaders
```

`APPROVED`의 operation ID/완료 시각·금액/통화와 PG operation/ledger가 일치해야 한다. 정상 승인만 수행했다면 승인 ledger 1개, 전액 환불까지 했다면 승인/환불 ledger 각각 1개다. EOF/reset 후 UNKNOWN은 원장이 없다는 뜻이 아니다. `SUSPENDED`/HALTED의 원본과 진단은 보존한다.

### 종료와 복구

```powershell
docker compose ps -a
docker compose logs --no-color --tail 100 payment-service pg-mock
docker compose down
Remove-Item Env:PAYMENT_COMMAND_TOPIC_ID,Env:PAYMENT_INBOX_ENABLED,Env:PAYMENT_INBOX_BOOTSTRAP_MODE -ErrorAction SilentlyContinue
Remove-Item Env:COMPOSE_FILE,Env:COMPOSE_PROJECT_NAME -ErrorAction SilentlyContinue
```

`down`은 named volume을 보존한다. `down -v`, 토픽 삭제, 업무 테이블 truncate, HALTED/실행권 수동 변경은 이 절차에 포함하지 않는다. 원인 수정이 필요한 `SUSPENDED`/보류의 운영 재개 API는 018이며 이번 검증 도구가 자동 성공 처리하지 않는다. 다시 기동할 때 기존 토픽 ID를 확인하고 같은 ID로 명시 주입한다. 장애 검증이 중간 실패했다면 `docker compose start postgres pg-mock-postgres pg-mock kafka`로 의존성을 복구하고 제품 앱을 다시 기동한다.

## 적용 학습 문서

[결제 도메인·외부 효과 확인과 복구](../explanations/payment-domain.md). `Docs/explanations/`의 기존 Git 제외 정책을 유지한다.
