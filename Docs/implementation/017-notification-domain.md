# 017. 알림 도메인 구현

2026-12-01 KST · 상태 **로컬 구현·핵심 6개 사용자 작성·묶음 리뷰·관련 재검증 완료**. 사용자 실행 코드를 보존하고 임시 학습 표식·주석 처리한 대기 예외·불필요한 import와 들여쓰기를 정리했다. 원격 PR/CI는 아래 게시 기록과 인계를 따른다.

[확정 계획](plan/017-notification-domain.md#execution-summary) · [직접 작성](#guided-coding) · [PowerShell 직접 테스트](#manual-tests) · [적용 설명](../explanations/notification-domain.md)

<a id="baseline"></a>

## 작업 기준과 보존

- 최신 [PR #17](https://github.com/y0y00700/group-purchase/pull/17)의 병합과 main `0fe6fb7ebfed25b8976651eff938f4a65ea1bdce`를 확인했다. [main CI](https://github.com/y0y00700/group-purchase/actions/runs/46431048469)와 PR 최종 head `4f9f54ff9e3c84f9fb06fdb857c395f0ab711c54`의 [CI](https://github.com/y0y00700/group-purchase/actions/runs/46423590728)는 착수 조회 때 모두 completed/success였다.
- 실제 로컬은 `feat/group-purchase-saga`/`4f9f54f`였고 미커밋 문서 5개만 있었다. 원본·binary patch·status·볼륨 목록은 `.tmp/017-preexisting/aa30269f33f6418c95652a9c52621f4a/`에 복사했다. fetch와 ancestor 검사 후 위 main에서 `feat/notification-domain`을 만들었다. 기존 016 사용자 실행 소스는 수정하지 않았다.
- 사용자의 이번 구현 요청으로 독립 서비스·Python/SQLite 수신기·기한 억제와 모든 검토 보완을 채택했다. 계획의 11월 30일 검토 문구는 당시 이력이다.
- 014~016 named volume·기존 `.tmp`·진단·사용자 문서를 보존했다. 이번 Compose는 `group-purchase-017`의 별도 PostgreSQL/Kafka/PG/SQLite 볼륨을 사용한다. 어느 단계에서도 `down -v`, offset reset, Flyway clean/repair로 이력을 건너뛰지 않았다.
- 사용자 작성·리뷰·재검증과 문서 정리를 마쳤다. PR 게시 후 최종 head/Checks와 당시 확인한 상태만 기록하며 CI 완료 대기·반복 조회를 하지 않는다.

## 기준 구현

[notification-service](../../services/notification-service/src/main/java/com/example/notification/NotificationApplication.java)는 기존 `notification` DB/`notification_app`만 사용한다. `domain/application/interfaces/infrastructure/config` 경계를 두고 Gateway 업무 라우트·로그인 API를 추가하지 않았다. Config/Eureka·8084의 loopback 호스트 포트·readiness DB 검사·info 소비 상태·기본 지표를 연결했다. 외부 수신기는 Config/Eureka/Kafka/업무 DB에 의존하지 않는 [Python 표준 라이브러리 앱](../../infrastructure/notification-mock/receiver.py)이며 호스트 포트는 8085다.

- 알림 전용 decoder는 `context.groupPurchaseId/participationId`, payload의 안내 ID를 연결한다. 결제 ID·환불 ID·sequence를 요구하지 않으며 v1 sequence는 금지한다. 네 종류·JSON signed 64-bit 양수·정확한 본인 상세 경로·UUID·UTC 마이크로초·두 시각의 null 쌍을 검사한다. 개시 안내만 시각 필수다. Inbox business_id는 안내 ID, sequence는 SQL NULL이다.
- Inbox 완료·안내·최초 렌더링/외부 요청·전달 작업·파티션 진행은 한 PostgreSQL 트랜잭션으로 저장한다. 커밋 뒤 Kafka 위치를 반영한다. HTTP는 별도 작업자가 DB 잠금 밖에서 호출하므로 대역 장애가 정상 의뢰의 Inbox 완료를 막지 않는다.
- 메시지 ID와 원본 바이트 지문, 안내 ID와 업무 튜플을 각각 대조한다. `ON CONFLICT DO NOTHING` 뒤 두 키를 재조회해 동일 입력과 실제 업무 충돌을 구분한다. 알려진 불변 사실만 지문에 넣고, 재접수 때 기존 템플릿/요청은 다시 만들지 않는다.
- 안내 → 전달 → 시도 순으로 잠근다. `FOR UPDATE SKIP LOCKED`로 한 건씩 선점하며 PostgreSQL `clock_timestamp()`의 60초 실행권과 UUID token으로 외부 시작·다음 동작·결과를 fencing한다. 이전 실행자의 늦은 응답/저장은 현재 상태를 덮지 못한다.
- 전달 상태는 READY/IN_FLIGHT/RETRY_WAIT/ACCEPTED/EXPIRED/SUSPENDED다. 최초 POST, 실제 POST 불명은 LOOKUP, GET 404 확인 후에는 **POST를 먼저 영속화**한다. 예산 소진·종료·재선점도 그 동작을 이어받는다. 시작 기록 커밋이 예산을 소진해 실제 송신을 전혀 못 한 경우도 구분해 POST로 복구한다.
- 단조 시계의 3초 총 HTTP 예산은 조회+POST+본문 전체를 포함한다. 바이트 크기/UTF-8/JSON 중복 키/후행 토큰과 receipt의 고정 키·업무 연결·SHA-256·receipt UUID·시각·상태를 검증한다. redirect와 자동 POST 재전송을 막고, 고정 요청 바이트를 유지한다.
- 로컬 기한만으로 EXPIRED를 저장하지 않는다. 수신기가 기존 receipt를 먼저 확인하고, 신규 건에만 잠금 획득 뒤의 판정 시각과 D를 비교한다. D 전 수신·응답 유실·D 후 복구는 ACCEPTED다. D 후 신규 판정은 안내 효과 없는 EXPIRED receipt다. 다른 세 종류는 자동 만료하지 않는다.
- SQLite는 Python 3.12+의 `autocommit=True`, SQL `BEGIN IMMEDIATE/COMMIT/ROLLBACK`, WAL, 연결별 synchronous=FULL/foreign_keys=ON/busy_timeout=1000을 명시하고 실제 적용값을 확인한다. DB/WAL/SHM을 같은 named volume에 보존한다. busy/I/O 오류는 503이며 409/만료로 바꾸지 않는다.
- `gp.notification.requests.dlt.v1`과 기존 코드가 사용하던 `gp.payment.commands.dlt.v1`을 초기화·크기 분기·Kafka 프로브에 추가했다. DLT는 3파티션·7일·4 MiB다. 기존 토픽 ID/업무 payload는 보존한다. malformed/업무 충돌 원본과 HALTED 파티션은 DLT 전송 뒤에도 보류한다.

migration은 V1 스키마·V2 Inbox·V3 안내/전달/시도·V4 명시적 사실 컬럼과 미송신 예산 기록이다. 초기 제품 기동에서 이미 적용한 V3을 지우거나 고치지 않기 위해 V4를 추가했다. nullable T0/D·amount/currency/detailPath는 DB 제약으로도 보존한다. 기존 공동구매/결제 migration은 바꾸지 않았다.

성사 안내는 공동구매 성사 사실이며 수신자 개인의 구매 확정이 아니다. 취소/무산 안내도 환불 완료를 뜻하지 않는다. 모든 문구는 과거 사실과 현재 본인 상세 확인을 안내하며 결제 접수 가능 여부를 보장하지 않는다. 실제 업체·연락처·읽음·018 운영 재개/재처리·019 전체 관측·020~021 전체 부하/최종 정리는 이번 범위 밖이다.

<a id="http-request-flow"></a>

## HTTP 요청 흐름

아래는 검증한 현재 사용자 실행 코드의 흐름이다. 기준 구현과 사용자 코드의 실행 바이트코드 및 최종 제품 JAR가 같음을 확인했다.

```mermaid
sequenceDiagram
    actor Buyer as 구매자
    participant G as Gateway/공동구매
    participant K as Kafka
    participant N as notification-service
    participant DB as 알림 PostgreSQL
    participant R as HTTP 수신기/SQLite
    Buyer->>G: 기존 참여/결제/취소 API (세션·CSRF)
    G->>G: 업무 결정 + 대상별 NotificationRequested Outbox 커밋
    G->>K: gp.notification.requests.v1 (groupPurchaseId)
    K->>N: v1 봉투 (결제 ID/sequence 없음)
    N->>DB: Inbox + 안내 + 고정 요청 + READY + 진행 위치
    DB-->>N: 로컬 COMMIT
    N->>K: 완료한 next offset commit
    N->>DB: 안내→전달 선점, 외부 시작 기록 COMMIT
    N->>R: POST /deliveries (Authorization: Bearer)
    R->>R: BEGIN IMMEDIATE → 키/업무 대조 → 신규 시 D 판정 → COMMIT
    R-->>N: 201 (최초) / 200 (기존) + receipt
    N->>DB: 키·지문·시각 검증, 유효 token이면 ACCEPTED/EXPIRED
    Note over N,R: HTTP 중 DB 잠금 없음 / 409·잘못된 receipt는 SUSPENDED
```

```mermaid
sequenceDiagram
    participant W as 알림 작업자
    participant DB as 알림 DB
    participant R as 수신 원장
    W->>DB: POST 시작 기록, next_action=LOOKUP 커밋
    W->>R: 같은 안내 키·최초 요청 POST
    R->>R: D 전 ACCEPTED COMMIT
    R--xW: 커밋 후 응답 유실 / 프로세스 종료
    W->>DB: 불명 재시도 보존 (또는 실행권 만료)
    Note over W,R: D 경과 / 새 JVM 재선점
    W->>R: GET /deliveries/{notificationId}?channel=TEST_HTTP
    alt 원장에 기존 receipt 존재
        R-->>W: 기존 ACCEPTED (D 전 판정 시각)
        W->>DB: 검증 후 ACCEPTED, 로컬 시각으로 덮지 않음
    else 404
        R-->>W: 404
        W->>DB: next_action=POST 커밋
        Note over W,DB: 예산 소진·종료 뒤에도 다음 실행은 POST
        W->>R: 같은 키·저장 요청 POST
        R->>R: 기존 receipt 우선 / 신규만 D 이상이면 EXPIRED COMMIT
        R-->>W: 유효 ACCEPTED 또는 EXPIRED receipt
        W->>DB: 유효 실행권 아래 결과 확정
    end
```

<a id="final-results"></a>

## 검증 근거와 한계

기준 소스·JAR·테스트/XML·프로세스 로그·제품 원장 대사는 `.tmp/017-baseline/`에 보존한다. 사용자 원본·리뷰·새 실행·정리/동일성 근거는 `.tmp/017-user-review/8371b898533c498e9c50d5be069e7e71/`에 있다. 초기 실패 로그도 삭제하지 않으며 새 실행과 재사용을 구분한다.

| 구분 | 실제 실행 / 근거 |
|---|---|
| 기준 알림 Java | **통합 20개 + receipt 계약 3개 통과**, 실패/오류/skip 0. `.tmp/017-final-tests.log`, `.tmp/017-receipt-tests.log`, 보존 XML `.tmp/017-baseline/tests/` |
| Python/SQLite | **6개 통과**. `.tmp/017-python-tests.log`. 실제 쓰기 잠금 busy·지연 FK에 따른 SQL COMMIT 실패/ROLLBACK·동시 16회 동일 접수·업무 충돌·D 경계·WAL 재오픈 |
| 관련 회귀 | MessageCodec 11 + KafkaContractIntegration 1 + PaymentContract 10 = **22개 새 실행**. `.tmp/017-regression.log`. `build -x :notification-service:test`의 다른 UP-TO-DATE 결과는 새 실행으로 세지 않음 |
| 격리 제품 | **16개 검사 묶음**, 최종 **안내/전달/독립 receipt 각 37건**. `.tmp/017-baseline/product/results.json` 11개 + `recovery/results.json` 5개, `.tmp/017-product.log`와 `.tmp/017-recovery.log` |
| 제품 격리 | 제품 JAR의 probe/JUnit/Testcontainers 제외, 실제 Inbox/HTTP 포함 검사. receiver 이미지에는 제어 스크립트/제어 secret 없음. 제어는 검증 override의 읽기 전용 mount로만 추가 |

### 사용자 작성 후 새 검증과 기존 근거 재사용

- 여섯 본문의 Java 토큰·문자열/SQL text block 내용을 묶음 대조했다. 로직 오류는 없었고, 사용자 실행 코드는 그대로 유지했다. 불필요한 application→config import 한 개와 들여쓰기·임시 학습 주석/대기 예외만 정리했다. 정리 후 세 소스는 기준 소스와 일치한다.
- 사용자 원본으로 `:notification-service:test :notification-service:verifyNotificationIsolation --rerun-tasks --no-daemon`을 실행했다. 통합 20 + receipt 계약 3 = **23개 새 실행 통과**, 실패/오류/skip 0이다. 실제 HTTP EOF·기한 경합·두 JVM·경계별 종료·느린 404/본문 예산 검사도 이 20개에 들어 있다.
- Python/SQLite 6개도 새 실행 통과했다. 사용자 코드 새 실행은 합계 **29개**다. 로그는 `user-tests.log`, `python-tests.log`, 보존 XML은 위 리뷰 디렉터리의 `tests/`다.
- 정리 뒤 `build -x :notification-service:test -x :group-purchase-service:test -x :payment-service:test --no-daemon`으로 패키징·나머지 check·제품/probe 격리를 확인했다. 제외한 테스트나 UP-TO-DATE 결과를 이 빌드의 새 실행 성공으로 세지 않는다.
- 세 클래스의 `javap -c -p` 결과가 기준/사용자 원본/정리 후 모두 같다. 알림·공동구매·결제·회원 제품 JAR도 기준과 SHA-256까지 같고 수신기/실행 설정/검증 도구의 제품 동작도 바뀌지 않았다. 따라서 아래 기존 제품 16묶음·37 receipt, 영향 회귀 22개와 016의 유효 근거를 재사용했다. 이 검사를 이번에 전부 다시 실행했다고 표시하지 않는다.
- 비교·테스트 수·제품 해시는 리뷰 디렉터리의 `review.json`/`validation.json`·세 버전 `*.javap.txt`·`final-build.log`에 있다. 보존한 014~017 볼륨과 진단은 유지했고, 이번 테스트가 만든 임시 컨테이너는 종료됐다.

제품 근거의 구체 범위:

- 실제 Gateway에서 016 업무를 만들고 네 종류 28건(개시 전 취소/무산 null 포함)을 decoder→handler→DB→HTTP→독립 원장까지 대사했다. 기존 회차/참여 연결과 취소·미결제 수신자의 문구를 검사했다.
- 실제 Kafka 소비 JVM을 Inbox 커밋 뒤 Kafka commit 전에 `halt(71)`로 끝냈다. DB 완료 위치와 Kafka의 이전 위치를 확인하고 제품 재시작/재전달 후 안내·수신 효과가 하나임을 대사했다.
- 실제 제품 EOF, 수신기 SQLite 커밋 후 응답 전 SIGKILL, 두 실제 Windows 제품 JVM, Kafka 장애 중 이미 적재한 전달, 수신기 프로세스 장애와 정상 Inbox 완료를 확인했다.
- 첫 제품 실행은 DB 장애를 넣기 전에 짧은 전달이 끝나 검증 도구의 IN_FLIGHT 대기가 실패했다. 제품 실패로 세지 않았다. 조회/POST를 검증 전용 제어로 지연시키도록 고친 뒤, 저장한 활성화/동일 볼륨을 사용해 남은 DB·불변·DLT·전체 down/up 검사를 별도 재개했다. 원본 로그를 지우지 않았으며 하나의 전체 실행이 exit 0이었다고 표시하지 않는다. 보완 후 `.tmp/017-recovery.log`는 전체 성공이다.
- 보완한 실제 DB 중단/복구에서는 in-flight HTTP와 살아 있는 Windows 제품 JVM을 확인했다. 이 프로젝트의 업무 DB들은 한 PostgreSQL 컨테이너의 별도 DB이므로 해당 검사는 물리 DB 서버 장애다. Kafka·수신기는 별도로 유지했다.
- 고정 요청/수신 원장을 유지한 검증 전용 로컬 전달 재실행과 실제 EOF 전후에 공동구매/회차의 T0/D·수량·참여·결제·환불 필드를 대사했다. `recovery/business-invariance.json`의 before/after는 같다. 원래 receipt를 먼저 별도 저장했고 재실행 후 동일 receipt로 복구했다. 이 격리 SQL fixture는 018 운영 API 구현이 아니다.
- 알림/결제 명령 DLT 각각에서 3파티션·7일·4 MiB, 실제 ACK 위치, DLT의 원본 bytes와 HALTED 원본 파티션을 확인했다. `final-inbox.json`에 실제 파티션/원본/ACK 위치를 보존했다.
- 전체 Compose down/up 후 37 receipt·토픽 ID·DB 소비 위치·HALTED 상태가 같다. 상시 12개 healthy와 kafka-init exit 0을 확인했다. 최종에는 일반 down으로 컨테이너를 종료했고 017 named volume 4개와 기존 014~016 named volume 9개를 보존했다(`final-volumes.json`).
- PostgreSQL 계정 경계는 `.tmp/017-postgres-boundary.log`에서 네 소유 DB·12개 교차 접근 거절·12개 SET ROLE 거절 등을 새로 확인했다. 최종 Kafka 프로브는 `.tmp/017-kafka-probe-final.log`의 `KAFKA_CHECKS_OK`, 상세 `.tmp/kafka/57cadc7dbb5b42f9aacd1c64e7240434/`에 있다. 첫 프로브는 병렬 PostgreSQL 검사 임시 client를 상시 서비스로 오인한 inventory 경합으로 실패했고, client 종료 후 순차 재실행했다. 업무 토픽/offset을 변경해 해결하지 않았다.
- Windows 제품 JAR와 컨테이너에서 꺼낸 JAR는 SHA-256 `b7181fb88c17f0305ba018f49a32ba00ba126bc21ddfebe8074d16f291a68ab2`로 같다. 기본 소비 DISABLED를 활성화 전에 관찰했고, 최종 info/health/낮은 cardinality 지표·Gateway 비공개 404는 `runtime-probes.json`에 남겼다.

초기 컴파일/SQL·제품 조립에서 발견한 nullable SQL 타입·DLT 설정 빈 누락·검증 마운트 경로·shell CRLF는 수정했다. 초기 실패와 최종 성공 로그를 별개로 보존한다.

Java 통합 검사는 실제 PostgreSQL·Python HTTP 원장·여러 Java 자식 프로세스를 사용한다. 네 종류/null의 decoder→handler→DB, 중복/동시 접수·양쪽 유일 키 충돌·접수 트랜잭션 롤백, 토픽 ID/보존 시작 불일치 안전 중단, 실제 EOF·D 전후 판정/커밋, 느린 HTTP 본문 총 예산, 느린 GET 404 뒤 예산 소진 후 POST, 404 저장 뒤 종료·재선점, 두 JVM·실행권 만료/이전 결과 fencing, 외부 시작/응답 후/결과 커밋 후 종료, 접수 커밋 뒤 종료·재접수, 2xx/3xx/4xx/5xx와 잘못된 receipt를 검사했다. 실제 기한 동일 판정은 Python의 고정 clock 원장 테스트이고 실제 지연 HTTP의 D 전후 경합은 Java 통합 테스트다.

기존 016의 전체 승인/환불·재모집·수량 확보·Gateway 인증 회귀는 해당 소스/migration을 바꾸지 않아 기존 218개 유효 근거와 장애 대사를 재사용한다. 이것을 이번에 218개 모두 새 실행했다고 세지 않는다. 새 제품 실행은 017에서 실제로 생성/관찰한 부분만 센다. 실제 사용자의 도착/읽음, 실제 업체의 멱등성, 다른 물리 서버의 시계 오차·디스크 하드웨어 장애 보장은 검증 범위가 아니다. 토픽 ID/retention gap 판정은 실제 DB의 복원 범위 검사이며, 기존 운영 토픽을 삭제하거나 보존 데이터를 일부러 유실시키지 않았다.

<a id="guided-coding"></a>

## 핵심 6개 사용자 작성 이력

6개를 동시에 준비한 뒤 사용자가 모두 작성했다. 묶음 리뷰·사용자 코드 새 실행·실행 바이트코드/제품 동일성 검사를 마쳤고, 임시 LEARN 표식·대기 예외·참고 정답 주석을 정리했다. 현재 작성 대기는 없다. 아래는 최종 활성 소스의 메서드 링크다.

| Step | 완료한 소스 바로가기 | 역할·호출 흐름 |
|---|---|---|
| 1 | [JdbcNotifications.compare · 작성/리뷰 완료](../../services/notification-service/src/main/java/com/example/notification/infrastructure/JdbcNotifications.java) | accept의 INSERT 경합 뒤 호출. 안내 ID/업무 튜플/불변 사실을 대조해 동일 입력만 기존 작업으로 인정 |
| 2 | [JdbcNotifications.accept · 작성/리뷰 완료](../../services/notification-service/src/main/java/com/example/notification/infrastructure/JdbcNotifications.java) | InboxProcessor→NotificationHandler가 같은 업무 트랜잭션 안에서 호출. 안내/최초 요청/READY 작업의 원자적 접수 |
| 3 | [JdbcNotifications.start · 작성/리뷰 완료](../../services/notification-service/src/main/java/com/example/notification/infrastructure/JdbcNotifications.java) | 작업자가 HTTP 전에 호출. 안내→전달 잠금, token·기한·예상 동작 확인, 외부 시작/다음 LOOKUP 기록 커밋 |
| 4 | [HttpReceiver.receipt · 작성/리뷰 완료](../../services/notification-service/src/main/java/com/example/notification/infrastructure/HttpReceiver.java) | HTTP 200/201 본문에서 호출. 고정 입력·SHA-256·D·상태 대조로 유효 수신/만료만 확정 |
| 5 | [JdbcNotifications.finish · 작성/리뷰 완료](../../services/notification-service/src/main/java/com/example/notification/infrastructure/JdbcNotifications.java) | HTTP 관찰 또는 예산 종료 뒤 호출. fencing으로 늦은 저장 차단, receipt/미확인/중단·최초 실패/시도·다음 시각 영속화 |
| 6 | [RunNotifications.one · 작성/리뷰 완료](../../services/notification-service/src/main/java/com/example/notification/application/RunNotifications.java) | 1초 스케줄 라운드에서 호출. due/만료 실행권 재선점→총 예산→시작 기록→조회/POST→영속 재시도 연결 |

기준 본문/제품은 `.tmp/017-baseline/`, 사용자 원본·검증·정리 이력은 위 리뷰 디렉터리에 보존했다. 동작 설명은 [알림 도메인 설명](../explanations/notification-domain.md)에 유지한다.

<a id="manual-tests"></a>

## PowerShell 직접 테스트

### 준비와 자동 검증

Windows Docker Desktop, Python 3.12+(실행 3.13), Java 21, PowerShell이 필요하다. 5432/55433/9092/8000/8080~8085/8761/8888 포트는 아래 전용 스택만 사용한다. 비밀값은 파일/자식 환경으로 주입하며 명령 인자나 화면에 출력하지 않는다.

현재 활성 코드는 여섯 구간 사용자 작성·리뷰·관련 재검증을 마친 상태다. 아래 명령은 현재 소스로 실행할 수 있다. 기존 검증 스택의 HALTED 이력은 유지하며, 전체 제품 시나리오 재현은 새 검증 프로젝트/출력 경로를 사용한다.

```powershell
Set-Location 'C:\Users\권민혁\Desktop\공부\개인프로젝트\group-purchase'
$env:JAVA_HOME = "$env:USERPROFILE\.jdks\ms-21.0.12.1"
.\gradlew.bat :notification-service:check :member-service:bootJar :group-purchase-service:bootJar :payment-service:paymentProbeJar --no-daemon
if ($LASTEXITCODE -ne 0) { throw 'Build/test failed' }
python -m unittest discover -s infrastructure/notification-mock -p test_receiver.py -v
if ($LASTEXITCODE -ne 0) { throw 'SQLite contract failed' }
.\scripts\prepare-local-secrets.ps1
```

기대: 알림 Java 23개·Python 6개 통과, 제품/probe 격리 성공. 사용자 실행 코드의 새 검증 근거는 위 기록을 따른다.

### 새 검증 스택에서 정상·실패·복구 전체 재현

기존 `group-purchase-017`의 원장/HALTED 이력은 보존한다. 새 실행은 새로 명명한 검증 프로젝트로 구분한다. 이는 운영 이력 유실을 초기화로 우회하는 절차가 아니다. 기존 스택은 먼저 `down`만 수행해 포트를 비우고, 업무/PG/Kafka/SQLite 볼륨은 유지한다.

```powershell
$base = @('-f', 'compose.yml', '-f', 'infrastructure/pg-mock/compose-verification.yml', '-f', 'infrastructure/notification-mock/compose-verification.yml')
docker compose -p group-purchase-017 @base down
$project = 'group-purchase-017-manual-' + [guid]::NewGuid().ToString('N').Substring(0,8)
$out = '.tmp/017-manual/' + $project
docker compose -p $project @base config --quiet
docker compose -p $project @base up --build --wait --wait-timeout 240
if ($LASTEXITCODE -ne 0) { throw 'Compose failed; inspect logs without deleting volumes' }
python scripts/check-notification.py --project $project --output $out --lifecycle
if ($LASTEXITCODE -ne 0) { throw 'Verification failed; preserve logs and state' }
Get-Content "$out/results.json"
```

검증 도구는 기존 Gateway의 판매자/구매자 API로 실제 업무를 만든다. 원본 이력과 토픽 ID를 먼저 대조한 뒤 `from-origin`을 명시하고 세 소비자를 활성화한다. 기본 Compose/config의 소비는 false다. 네 실제 안내·null·문구·DB/receipt 지문을 대사하고, 격리 도구로 접수 후 Kafka commit 전 종료·실제 EOF·수신기 커밋 후 SIGKILL·두 실제 제품 JVM·Kafka/DB/수신기 장애·DLT 전송·전체 down/up을 재현한다.

기대 결과는 `results.json`의 PASS와 같은 수의 내부 안내/전달/독립 receipt다. DLT 검사 끝에는 알림/결제 명령 partition 2가 의도적으로 HALTED다. DLT 전송 성공을 소비 위치 건너뛰기로 해석하지 않는다. 보류 이력은 018의 근거 있는 운영 복구 대상으로 남기며 reset/볼륨 삭제로 해제하지 않는다. 같은 테스트 스택에서 전체 시나리오를 반복하지 않고 새 검증 프로젝트와 출력 경로를 쓴다.

### 안내·receipt 직접 조회

```powershell
Invoke-RestMethod 'http://127.0.0.1:8084/actuator/info'
Invoke-RestMethod 'http://127.0.0.1:8084/actuator/health/readiness'
$rows = Get-Content "$out/notification-rows.json" -Raw | ConvertFrom-Json
$id = $rows[0].id
$api = (Get-Content secrets/notification_mock_api_credential -Raw).Trim()
$headers = @{ Authorization = "Bearer $api" }
Invoke-RestMethod "http://127.0.0.1:8085/deliveries/${id}?channel=TEST_HTTP" -Headers $headers
# 원장/지문의 대응은 같은 실행의 아래 파일에서 확인한다.
Get-Content "$out/receipt-ledger.json"
docker compose -p $project @base exec -T notification-mock python -c "import sqlite3; d=sqlite3.connect('/data/receipts.sqlite'); print(d.execute('PRAGMA journal_mode').fetchone()); print(d.execute('select state,count(*) from deliveries group by state').fetchall()); d.close()"
Remove-Variable api,headers
```

정상 receipt는 고정 notificationId/channel·requestSha256·receiptId·decidedAt·ACCEPTED/EXPIRED를 가진다. 비인증 조회는 401, 기존 키의 다른 입력 POST는 409, 대역 장애는 내부 RETRY_WAIT/LOOKUP이며 Inbox 완료는 유지된다. 기한 지난 개시 안내를 로컬 EXPIRED로 만들지 않으며, 유효 원장 receipt만으로 ACCEPTED/EXPIRED를 복구한다. 상세 D 전/동일/후·느린 404·실행권 종료 경계는 위 23개 Java/6개 Python 검사에 들어 있다.

### 종료와 복구

```powershell
# 테스트가 만든 활성화 설정은 이 프로젝트의 이력과 함께 보존한다.
$activation = Get-Content "$out/activation.json" -Raw | ConvertFrom-Json
$notification = Get-Content "$out/notification-activation.json" -Raw | ConvertFrom-Json
foreach ($config in @($activation,$notification)) {
  foreach ($property in $config.PSObject.Properties) { Set-Item "Env:$($property.Name)" $property.Value }
}
docker compose -p $project @base down
# 원장 재확인은 같은 토픽 ID/볼륨으로 재기동한다. 소스를 재빌드할 필요는 없다.
docker compose -p $project @base up -d --no-build --wait --wait-timeout 240
Invoke-RestMethod 'http://127.0.0.1:8084/actuator/info'
docker compose -p $project @base down
foreach ($config in @($activation,$notification)) {
  foreach ($property in $config.PSObject.Properties) { Remove-Item "Env:$($property.Name)" -ErrorAction SilentlyContinue }
}
```

프로세스가 중간에 끝나면 출력 폴더·marker·activation·원장/offset을 먼저 확인한다. 검증 스크립트의 finally는 전용 호스트 JVM만 종료하고 활성화 이력을 저장한다. 제품 작업은 60초 실행권 만료 뒤 같은 키로 복구한다. 서비스 준비 확인과 Windows JAR·격리 자동 명령은 실제 실행 근거를 따르며, 미래의 사용자 재작성 코드·다른 PC·IntelliJ 링크 클릭 자체를 미리 검증한 것으로 표시하지 않는다.

<a id="pull-request"></a>

## PR 게시 기록

2026-12-01 `feat/notification-domain`을 main 대상으로 [PR #18](https://github.com/y0y00700/group-purchase/pull/18)을 생성했다. 구현 커밋은 `c09418897a2e1b4a62520a6e62a13290c6fcfa1e`이고 인계의 후속 커밋을 포함한 최신 head는 PR을 따른다. [Checks](https://github.com/y0y00700/group-purchase/pull/18/checks)의 원격 성공은 미확정이며, 게시 후 CI 완료 대기나 반복 조회는 하지 않는다.
