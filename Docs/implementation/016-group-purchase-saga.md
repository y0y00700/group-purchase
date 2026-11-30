# 016. 공동구매 Saga 구현 기록

2026-11-30 KST · **로컬 구현·핵심 6개 사용자 작성·묶음 리뷰·재검증·임시 표식 정리 완료**. 추천 구성의 A/B/C 전체 범위를 완료했으며 원격 CI는 로컬 근거와 구분한다.

[계획](plan/016-group-purchase-saga.md#execution-summary) · [인계](../handoff.md) · [적용 설명](../explanations/group-purchase-saga.md)

<a id="final-results"></a>

2026-11-30 [PR #17](https://github.com/y0y00700/group-purchase/pull/17)을 생성했다. 구현 커밋은 `5650ad13757b61bb80ddbc41d4cea473d9fca473`이며 후속 인계 커밋을 포함한 최종 head는 PR을 따른다. [Checks](https://github.com/y0y00700/group-purchase/pull/17/checks)의 결과는 로컬 검증과 별개이며 게시 후 완료 대기/반복 조회는 하지 않는다.

## 사용자 코드 리뷰와 최종 검증

2026-11-30 사용자 작성 원본을 `.tmp/016-user-review/JdbcSaga.user-original.java`에 보존하고 여섯 구간을 함께 리뷰했다. 핵심 로직 오류는 없었다. 기준 구현과의 토큰 차이는 SQL 텍스트 블록의 일률적인 추가 들여쓰기였으며, 컴파일한 `javap -c -p -s -constants` 결과도 기준과 같았다. 실행 코드를 유지하면서 학습 표식·주석 처리한 대기 예외·불필요한 들여쓰기만 정리했다. 정리한 전체 JdbcSaga 소스는 보존한 동작 기준 소스와 일치한다.

- 사용자 실행 코드로 Saga 24개(정상/취소·환불/기한·재모집/복구·실제 JVM 종료), 기존 HTTP 12개, 이전 2개를 캐시 없이 **38개 새 실행**해 실패/오류/skip 0을 확인했다(`.tmp/016-user-review/tests.log`, `tests/`, `test-summary.json`). 테스트 기대값을 낮추거나 작성 대기 예외를 성공으로 처리하지 않았다.
- 유효 전체는 **218개**다. 이번 사용자 리뷰에서 새 실행한 38개와 영향 없는 기존 180개를 구분한다. 이 재사용에는 결제 31·Gateway 18·기타 50 및 공동구매 81개가 포함된다. 비직접작성 소스·설정·검증 도구는 기준 manifest와 같고, 정리 후 JdbcSaga도 기준 소스와 같다.
- 정리 후 `build -x :group-purchase-service:test -x :payment-service:test`로 패키징·나머지 check·제품/probe 격리를 검사했다. 이 명령의 제외된 두 테스트를 새 성공으로 세지 않는다. 재사용하는 테스트의 실제 성공 근거와 새 실행 38개를 함께 판단한다.
- 기존 실제 PG·EOF·두 JVM·의존 장애·전체 Compose 근거는 같은 실행 코드/제품 산출물의 근거로 재사용한다. 소스·실행 바이트코드·두 제품 JAR의 SHA-256까지 기준과 일치함을 확인했고, 새 제품 장애 검증을 또 실행했다고 표시하지 않는다. 최초 기준 검증은 아래 이력에 보존한다.
- 사용자 원본/정리 기록·바이트코드 비교·새 XML·빌드 로그·해시는 `.tmp/016-user-review/`에 있다. 현재 활성 코드에는 LEARN/작성 대기 예외나 중복 정답 주석이 없다. 미커밋 계획 원본·기존 볼륨·secret/진단 제외 정책을 보존했다.

## 변경과 경계

착수 시 PR #16 merged, main `2e0dd45d215dda32c9a4e6631c3779ce6137d92e`와 PR head `5593e4550fd7e7dda68dfa535d9cd534ecd67bc9`의 CI 성공을 확인했다. [main 실행](https://github.com/y0y00700/group-purchase/actions/runs/46379588538) · [PR head 실행](https://github.com/y0y00700/group-purchase/actions/runs/46376280400). 이 main에서 `feat/group-purchase-saga`를 만들었다. 착수 전 문서 5개와 tracked patch는 `.tmp/016-preexisting/`에 보존했다. 사용자 리뷰/PR 착수 때도 PR #16 merged와 같은 최신 main·head CI 성공을 재확인했다. 새 016의 PR/최종 head·Checks는 인계 및 PR을 따른다. 게시 뒤 CI 완료 대기나 반복 조회를 하지 않는다.

- `saga/domain/application/interfaces/infrastructure`에 정책·결과 사실 검증·트랜잭션 진입·구매자 HTTP·JDBC 조정을 추가했다. 도메인은 Java 타입만 사용한다. 공동구매 서비스는 PG HTTP나 결제 DB를 조회하지 않는다.
- 최초 120% 모집과 부족분 재모집, 공통 T0/D, 대상별 `NotificationRequested`, 전량 확보와 서버 결정 금액, 고정 승인 시도/환불 ID를 저장한다. 현재 모집 합계는 회차가 소유하며 예전 `recruited_quantity`는 보존한 이전 자료다.
- 결제 결과 Inbox에서 `context.refundId`를 전달한다. 실제 승인·환불 두 핸들러가 필수이며 금액/KRW/연결/기한/필수 null/PG 근거를 대조한다. 미상 업무·모순된 최종 사실은 기존 Inbox 보류/DLT 경로를 사용한다.
- `paid + HELD <= base`를 DB 제약과 공동구매 잠금으로 지킨다. UNKNOWN은 확보를 유지한다. 유효 승인은 확보를 결제로 전환하고, 취소·기한 외 성공은 확보 해제와 전액 환불 의뢰를 함께 저장한다.
- 성사/마감/무산 결정과 대상별 정리를 나눈다. DB 실행권 60초, 커서, 예정 시각, 실행·실패 이력과 재시도를 저장한다. 현재 실행권을 검사한 짧은 트랜잭션으로 최대 50대상/10초 시작 예산을 사용한다. 영속 대기 순서로 50개 이후의 공동구매도 스캔한다. 조회가 복구를 시작하지 않는다.
- 결제 서비스는 잠금 후 DB 시각이 D 이상이고 외부 시작 전이면 `STOPPED_BEFORE_APPROVAL`로 종료한다. 새 V5에 기한 차단 근거를 보존한다. 시작 기록이 있으면 같은 PG 키 LOOKUP/필요시 POST 복구를 계속한다.
- 공동구매 V6은 기존 V1~V5를 변경하지 않는다. 과거 집계 불일치 시 이전을 중단하고, 정상 게시/참여/키 응답과 시각을 보존해 최초 회차로 연결한다. 꽉 찬 모집도 migration에서 소급 개시하지 않는다.
- 소비는 기본 비활성이다. 두 토픽 ID·3파티션·from-origin과 소유 이력을 확인한 뒤 명시 활성화한다. Kafka 장애는 의도적 기능 비활성과 구분한다. 저장된 취소·마감·정리 작업은 소비 비활성에도 보존/진행한다.
- 실제 알림 전달은 017, 보류 업무의 운영 재개·재처리 API는 018이다. 016에 임시 성공 핸들러나 운영용 우회 API를 만들지 않았다.

<a id="http-request-flow"></a>

## HTTP 요청 흐름

사용자 작성·리뷰·재검증을 마친 현재 활성 구현의 흐름이다.

```mermaid
sequenceDiagram
    actor B as 구매자
    participant G as Gateway
    participant M as 회원 서비스
    participant S as 공동구매 서비스
    participant D as 공동구매 DB
    participant K as Kafka
    participant P as 결제 서비스
    participant PG as PG Mock
    B->>G: POST /api/participations/{id}/payment-attempts<br/>GP_SESSION·X-CSRF-TOKEN·Idempotency-Key·빈 본문
    G->>M: 내부 인증·현재 BUYER 권한·CSRF 확인
    alt 세션/CSRF/역할 거절
        G-->>B: 401/403 (공동구매 업무 호출 없음)
    else 보호 라우트 통과
        G->>S: 내부 호출 자격 증명·인증 회원 ID/역할
        S->>D: 본인 소유권 확인·공동구매→회차→참여→시도 잠금
        alt 타인/미존재
            S-->>B: 404·no-store
        else 기존 성공 키/미완료 시도
            D-->>S: 저장한 최초 202 또는 기존 시도 ID
            S-->>B: 202·Location·no-store
        else 신규 조건/기한/전체 수량 검사
            alt 닫힌 기한/부족한 수량
                S-->>B: 409 (키/확보/Outbox 모두 롤백)
            else 접수 가능
                S->>D: 시도·HELD·집계·승인 Outbox·202 응답 함께 커밋
                S-->>B: 커밋 후 202·paymentAttemptId·Location
            end
        end
    end
    D->>K: Outbox 발행 (시도 ID key)
    K->>P: 승인/중단/환불 명령
    P->>PG: 고정 키 승인·조회·전액 환불 (결제 DB 업무)
    PG-->>P: 실제 결과·실제 완료 시각
    P->>K: 결제 DB 결과 Outbox
    K->>S: 실제 승인/환불 결과 핸들러
    S->>D: Inbox·사실 대조·확보 전환/해제·결정/환불 의뢰 함께 커밋
    B->>G: GET/HEAD /api/payment-attempts/mine/{id}
    G->>M: 현재 세션/BUYER 확인
    G->>S: 본인 상세 조회
    S-->>B: 200·no-store·미완료 Retry-After: 2<br/>HEAD는 빈 본문
```

```mermaid
sequenceDiagram
    actor B as 구매자
    participant G as Gateway
    participant M as 회원 서비스
    participant S as 공동구매 서비스
    participant D as 공동구매 DB
    participant W as 복구기
    participant P as 결제 서비스
    B->>G: POST /api/participations/{id}/cancel<br/>세션·CSRF·멱등 키·빈 본문
    G->>M: 현재 인증/BUYER/CSRF 확인
    G->>S: 보호된 내부 호출
    S->>D: 공동구매→회차→참여→시도 잠금·소유권/성사 확인
    alt 성사가 먼저 커밋됨
        S-->>B: 409 PURCHASE_ALREADY_CONFIRMED
    else 취소가 먼저 수락됨
        S->>D: 참여 제외·필요한 중단 또는 고정 환불/Outbox·최초 200 커밋
        S-->>B: 200 (환불 완료를 뜻하지 않음)
        D->>P: Kafka/Outbox로 중단 또는 전액 환불
        P-->>S: 늦은 승인 또는 실제 환불 결과
        S->>D: 늦은 승인은 환불 의뢰·실제 REFUNDED만 완료 반영
    end
    W->>D: DB 시각 D 확인·CHECKING_RESULTS/정리 작업 저장
    W->>D: 실행권·커서별 짧은 정리, UNKNOWN 확보 유지
    alt 필요한 승인 결과 확인 완료·최종 기한 전
        W->>D: 유효 결제 유지·부족분만 새 모집 회차
    else 최종 기한 후
        W->>D: EXPIRED 결정·전체 정리/전액 환불 의무 저장
    end
```

## 기준 구현 검증 이력

원시 로그·XML과 소스/산출물 해시는 `.tmp/016-baseline/`에 보존한다. A→B→C를 별도 실행한 뒤 변경 영향 회귀·수명·제품 검증을 진행했다. 유효 테스트는 **218개, 실패/오류/skip 0**이다. 이번 새 실행은 공동구매 119·결제 31·Gateway 18로 168개이며, 변경 없는 회원 14·PG 25·Config 3·Eureka 8의 50개는 Gradle UP-TO-DATE 결과를 재사용했다.

| 근거 | 실제 결과 |
|---|---|
| A 정상 DB 검증 | 7개. 자동 개시/공통 기한/안내, 멱등 재현/시도 재사용, 접수·개시 롤백, 98/100의 두 전량 요청 경합과 수량 초과 구분, 성사/대상 정리 |
| B 취소/환불 DB 검증 | 6개. UNKNOWN 확보, 늦은 승인, 고정 환불, 역순/충돌, 보상 롤백, refundId/실제 Inbox 보류 |
| C 기한/재모집 DB 검증 | 7개. D-1µs/D/D+1µs·지연 스케줄러·늦게 도착한 유효 승인·부족분 재모집·최종 무산·실행권/커서·정리 실패/재시도·기능 비활성 |
| D 실제 JVM 종료 | 4개 테스트에서 접수/결과/결정/대상 정리 커밋 전후 총 8지점 abrupt halt. 별도 probe JAR·재시작/재전달·수량/커서 대사 통과 |
| 데이터 이전 | 2개. 새 DB는 전체 통합 검증에서 적용. V5 데이터/만석/지난 기한/기존 키 응답·시각 보존, 불일치 이전은 실제 PostgreSQL에서 중단 |
| 기존 공동구매 영향 회귀 | 유효 전체 119개에 포함. 신청/취소/권한/키, Outbox 13·Inbox 20과 기존 강제 종료/DB 응답 유실·Kafka/DLT/소유권 근거를 새 실행. 옛 집계 기대값과 V3 준비 코드를 V6 경계에 맞게 보완 |
| 결제 서비스 | 31개. 새 V5 진단 이력·신규 외부 시작 기한 차단·두 실행자 경합·이미 시작한 작업의 D 후 LOOKUP/실제 늦은 승인, 기존 실제 DB/Kafka/PG HTTP 회귀 |
| Gateway | 18개 새 실행. 구매자 라우트와 별도로 실제 제품의 로그인/CSRF/소유권/HEAD/메서드·보호 캐시 경계를 HTTP로 검사 |
| 새 소스 보완 후 | 안내 대상 JDBC fetch size 50과 순번/원본 쌍 추적을 보완한 뒤 Saga 24개를 다시 실행. `.tmp/016-baseline/saga-final.log`·`saga-final/` |
| 제품 수명/장애 | `product-final/results.json`의 12개 PASS: 두 공동구매 제품 JVM, 승인/환불 실제 EOF→같은 키 LOOKUP, Kafka/PG/DB 분리 장애·복구, 제품 재시작·토픽 진행 위치 보존. PG 원장의 승인/환불 건수·금액 대사 |
| 최신 제품 추가 HTTP | 최신 JAR/이미지로 8개 PASS. A/B/C·새 취소 후 실제 늦은 승인 보상·최종 무산 시 실제 PG 환불까지 통과(`product-complete/results.json`). 각 성공 건의 DB 수량·PG 원장 건수/금액 대사 |
| 패키징/격리 | `package-contract-final.log` 성공(최종 null 계약 보완 후). 이미 실행한 두 서비스 test task를 명시 제외한 `build -x :group-purchase-service:test -x :payment-service:test`로 나머지 check·제품 JAR·probe 격리를 확인. 테스트 생략을 테스트 성공 근거로 쓰지 않음 |
| 작성 대기 전환 당시 | LEARN-01~06을 함께 준비하고 `:group-purchase-service:bootJar :group-purchase-service:verifyKafkaIsolation` 통과(`guided-compile.log`). **컴파일/격리 확인이며 빈 본문의 기능 테스트 통과를 뜻하지 않는다.** |

전체 Compose down/up에서도 10서비스 healthy·init exit 0, 공동구매/승인/환불 사실과 금액·토픽 ID·활성 진행 위치를 보존했다(`full-restart.log`, `full-restart/before.json`, `after.json`). 최신 Gateway 게시/신청/취소/키/역할·호출자 신뢰 회귀와 fixture 정리도 통과했다(`gateway-legacy-final.log`). 마지막에 016 Compose를 `down` 종료하고 named volume 3개·014/015 볼륨·원시 진단을 보존했다. host JVM/EOF 프록시는 도구가 종료했다.

최초 10서비스 이미지는 저장소 Dockerfile로 빌드했다(`compose-up.log`). 이후 검증을 마친 두 업무 JAR는 원본 Dockerfile과 같은 runtime 단계로 이미지에 재조립했다. 이 마지막 조립은 Java를 다시 컴파일한 근거로 세지 않는다. 호스트 JAR와 이미지 `/app/app.jar`의 SHA-256은 공동구매 `3ea2a34dde44378e7d4fdbd38c58043e53c1da2912956e21270b74cdd263597d`, 결제 `2990890685f6e6a163037be386ad58b33e8eef738d8601cf656ea5ef93fa1412`로 각각 일치한다. 이미지 ID/조립 파일은 `images/manifest.json`과 같은 폴더에 있다. 제품에 saga/inbox/outbox/payment/crash probe·JUnit·Testcontainers가 섞이지 않음을 검사했다. 이전 optional runtime-probe JAR는 이번 산출물 동일성/수명 검증 근거로 쓰지 않는다.

첫 전체 실행의 옛 `recruited_quantity` 기대값 실패는 수정 후 Outbox 13개로 재검증했다. `full-gp` 118개 중 이 1개 실패를 포함한 과거 XML 자체를 성공으로 세지 않는다. 수정한 Outbox 13개와 최종 Saga 24개로 해당 클래스 XML을 교체한 `valid-results/`의 공동구매 유효 수는 119개다. 두 Gradle test 실행이 같은 결과 폴더를 건드린 초기 실행은 근거에서 제외했다. 최종 통합 XML/합계는 `valid-results/summary.json`이다. 관련 검사 통과 뒤 변경 없는 테스트를 다시 전체 반복하지 않았다.

실제 늦은 승인 제품 검증에서 015의 PG PENDING 결과가 `UNKNOWN`이면서 `pgOperationId=null`, `failureCode=null`일 수 있음을 확인했다. 공동구매 검증기가 failureCode를 필수로 보던 오류를 수정하고, 승인/환불 UNKNOWN의 null 회귀를 포함한 Saga 24개를 다시 통과시켰다(`saga-contract-final.log`). 보류됐던 원본은 `contract-fix/before.json`에 보존했다. **격리 016 검증 DB에서 원인이 수정된 그 원본 한 건만 같은 offset 8로 재시도 가능하게 표시**했고 next_offset·성공 기록은 직접 바꾸지 않았다. 실제 핸들러가 원본을 커밋해 failure를 RECOVERED로 바꾼 뒤 늦은 승인·환불까지 진행했다. `after.json`에서 원본/DLT 불변, 원본 messageId 처리 1회, 정상 offset 전진, 취소 후 실제 승인·전액 환불과 수량 대사를 확인했다. 이 제한된 검증 fixture는 운영 재개 API가 아니며 일반 환경의 자동 보류 해제도 추가하지 않았다. 운영 복구 API는 018이다.

정상 흐름의 최초 목표는 12명×10개, 98/100 경합은 59명(3·3·나머지 2개)의 실제 신청으로 검사했다. 같은 구매자의 10% 한도를 넘기는 fixture를 쓰지 않았다. 안내는 수신자별 한 메시지이며 실제 JDBC 커서를 사용한다. 이 MVP 검증을 최대 규모 부하 검증으로 해석하지 않으며 부하/관측의 019/020 범위를 유지한다.

변경 없는 014/015의 PG 내부 구현·계약 등은 기존 결과가 기준이다. 이번에 다시 실행한 항목은 새 근거로 구분한다. 새 원격 CI 성공, 최대 규모 부하, 실제 알림 전달, 운영 재개 API를 검증했다고 표시하지 않는다. IntelliJ 소스 링크는 파일 존재를 검사하며 실제 IDE 클릭과 구분한다.

<a id="guided-coding"></a>

## 핵심 6개 직접 작성 완료 이력

아래 여섯 메서드를 함께 준비한 뒤 사용자가 작성했고, 묶음 리뷰·관련 38개 새 검증을 마쳤다. 실행 코드를 보존해 임시 학습 표식과 주석 처리된 대기 예외를 정리했다. 현재 소스는 정상 실행 가능한 완료 코드다. 원본과 기준 소스는 각각 user-review와 baseline에 남겨 작성 이력을 보존한다.

| Step | 실제 파일/메서드 | 확인할 핵심 |
|---|---|---|
| 1 | [JdbcSaga.open · Step 1 작성 완료](../../services/group-purchase-service/src/main/java/com/example/grouppurchase/saga/infrastructure/JdbcSaga.java) | 마지막 신청/복구에서 한 번만 개시, DB T0·min 기한·대상별 안내 원자성 |
| 2 | [JdbcSaga.request · Step 2 작성 완료](../../services/group-purchase-service/src/main/java/com/example/grouppurchase/saga/infrastructure/JdbcSaga.java) | 소유권→키 재현→기존 시도→조건/기한/전량 확보·Outbox·202 |
| 3 | [JdbcSaga.result · Step 3 작성 완료](../../services/group-purchase-service/src/main/java/com/example/grouppurchase/saga/infrastructure/JdbcSaga.java) | 사실 대조·UNKNOWN 유지·유효 승인 전환·취소/기한 외 보상·성사 |
| 4 | [JdbcSaga.cancel · Step 4 작성 완료](../../services/group-purchase-service/src/main/java/com/example/grouppurchase/saga/infrastructure/JdbcSaga.java) | 성사와 취소 순서·미확정 중단·PAID의 고정 전액 환불 |
| 5 | [JdbcSaga.drive · Step 5 작성 완료](../../services/group-purchase-service/src/main/java/com/example/grouppurchase/saga/infrastructure/JdbcSaga.java) | DB 시각으로 모집/회차/최종 마감 판단, 필요한 미확정 결과와 무산 결정 |
| 6 | [JdbcSaga.step · Step 6 작성 완료](../../services/group-purchase-service/src/main/java/com/example/grouppurchase/saga/infrastructure/JdbcSaga.java) | 대상 잠금 뒤 실행권 검사·커서/정리/새 회차의 원자성·재시작/이전 실행자 차단 |

핵심 오류를 사용자 대신 고쳐 작성 결과를 바꾸는 일은 없었다. 로직 차이 없는 들여쓰기와 임시 주석만 정리했으며, 정리 전후 실행 바이트코드 및 제품 동일성을 확인했다. 다음 단계에서도 새 핵심 구간은 같은 작성·묶음 리뷰·재검증 규칙을 따른다.

<a id="manual-tests"></a>

## PowerShell 직접 테스트

PowerShell 7·Java 21/JAVA_HOME·Python 3·Docker Desktop Linux containers가 필요하다. 현재 소스는 사용자 작성·리뷰·재검증을 마친 활성 코드다. 아래 명령 예제 전체를 수동으로 실행했다고 주장하지 않으며, 실제 실행한 검증 도구·명령은 검증 절의 로그를 따른다.

### 빌드와 격리 환경

```powershell
Set-Location 'C:\Users\권민혁\Desktop\공부\개인프로젝트\group-purchase'
./gradlew.bat build :payment-service:paymentProbeJar --console=plain
$env:COMPOSE_PROJECT_NAME = 'group-purchase-016-manual'
$env:COMPOSE_FILE = 'compose.yml;infrastructure/pg-mock/compose-verification.yml'
# secrets/는 기존 로컬 준비 절차를 따른다. 기존 비밀값을 덮어쓰지 않는다.
docker compose config --quiet
docker compose up --build --wait --wait-timeout 240
python -u scripts/check-saga.py --project group-purchase-016-manual --lifecycle --output .tmp/016-manual
```

포트 5432/55433/8888/8761/8000/8080/8081/8082/8083/9092가 비어 있어야 한다. 기존 검증 프로젝트가 실행 중이면 해당 프로젝트를 `down`으로 종료한 뒤 새 격리 프로젝트를 쓴다. `down -v`는 사용하지 않는다. `secrets/`, 014/015 볼륨, 과거 Kafka 메시지를 삭제하지 않는다.

`check-saga.py`는 활성화 전 명령/결과 이력·결제 DB의 시도 ID를 공동구매 시도와 대조하고 두 토픽 ID를 고정한다. 모르는 이력이 있으면 실패한 상태로 보존한다. `latest`로 이동하거나 미상 결과를 성공 처리하지 않는다. 015의 임의 시도 메시지를 넣는 도구를 이 활성 환경에 섞지 않는다.

도구는 실제 로컬 회원 도구로 구매자 12명/판매자 1명을 만들고 Gateway 로그인·모집·접수·조회·취소를 실행한다. `results.json`은 테스트 ID/대사 결과, `activation.json`은 비밀값 없는 소비 설정을 보존한다. 계정·DB·메시지도 남긴다. 반복 실행은 새 UUID 업무를 사용한다.

### 소비 설정을 재사용해 재기동

```powershell
$activation = Get-Content .tmp/016-manual/activation.json -Raw | ConvertFrom-Json
$activation.PSObject.Properties | ForEach-Object {
    [Environment]::SetEnvironmentVariable($_.Name, [string]$_.Value, 'Process')
}
docker compose up -d --no-deps --wait group-purchase-service payment-service
```

전체 보존 재기동은 위 활성 설정을 적용한 상태에서 `docker compose down` 후 `docker compose up -d --no-build --wait --wait-timeout 240`으로 실행한다. 같은 named volume·토픽을 사용하고 기존 시도/환불 ID를 본인 GET으로 다시 확인한다. 새 DB/새 토픽으로 바꾸면 재시작 검증이 아니다.

고정 설정은 `PURCHASE_INBOX_ENABLED=true`, `PURCHASE_RESULT_TOPIC_ID`, `PURCHASE_RESULT_PARTITIONS=3`, `PURCHASE_INBOX_BOOTSTRAP_MODE=from-origin`과 대응하는 `PAYMENT_INBOX_ENABLED`, `PAYMENT_COMMAND_TOPIC_ID`, `PAYMENT_COMMAND_PARTITIONS=3`, `PAYMENT_INBOX_BOOTSTRAP_MODE=from-origin`이다. 기본 비활성 환경은 새 회차/시도 생성에 `PAYMENT_PROCESSING_DISABLED`를 적용한다. 이미 커밋한 의무를 지우는 설정이 아니다.

### 요청을 직접 관찰하기

아래는 별도 로컬 계정/세션을 만드는 예제다. 이미 가진 검증용 계정은 재사용할 수 있다. 공개 회원가입 API는 없다.

```powershell
python scripts/member-tool.py my016buyer --roles BUYER
# 암호는 도구의 숨김 입력으로 제공한다.
$base = 'http://localhost:8000'
$session = [Microsoft.PowerShell.Commands.WebRequestSession]::new()
$csrf = Invoke-RestMethod "$base/api/auth/csrf" -WebSession $session
$login = @{ loginId='my016buyer'; password=(Read-Host '테스트 암호' -MaskInput) } | ConvertTo-Json
Invoke-RestMethod "$base/api/auth/login" -Method Post -WebSession $session `
    -Headers @{'X-CSRF-TOKEN'=$csrf.token} -ContentType 'application/json' -Body $login
Remove-Variable login
$csrf = Invoke-RestMethod "$base/api/auth/csrf" -WebSession $session
$headers = @{'X-CSRF-TOKEN'=$csrf.token; 'Idempotency-Key'=[guid]::NewGuid().ToString()}
# 현재 로그인한 구매자가 가진, 열린 회차의 참여 ID를 사용한다.
$participationId = '<본인 참여 UUID>'
$response = Invoke-WebRequest "$base/api/participations/$participationId/payment-attempts" `
    -Method Post -WebSession $session -Headers $headers
$response.StatusCode # 202
$response.Headers.Location
$attempt = $response.Content | ConvertFrom-Json
Invoke-RestMethod "$base$($attempt.detailPath)" -WebSession $session
Invoke-WebRequest "$base$($attempt.detailPath)" -Method Head -WebSession $session
# 같은 키는 완료/취소/마감 후에도 최초 202와 동일한 ID·Location을 재현한다.
Invoke-WebRequest "$base/api/participations/$participationId/payment-attempts" `
    -Method Post -WebSession $session -Headers $headers
$cancelHeaders = @{'X-CSRF-TOKEN'=$csrf.token; 'Idempotency-Key'=[guid]::NewGuid().ToString()}
Invoke-RestMethod "$base/api/participations/$participationId/cancel" -Method Post `
    -WebSession $session -Headers $cancelHeaders
Invoke-RestMethod "$base/api/participations/mine/$participationId" -WebSession $session
```

성사 전 취소는 200이고 환불 접수와 실제 완료는 구분된다. PAID 취소는 REFUND_PENDING→REFUNDED, 미확정 취소는 CANCELLED와 기존 HELD/확인 중 시도를 함께 볼 수 있다. 이미 성사한 건은 `PURCHASE_ALREADY_CONFIRMED` 409다. 다른 구매자 조회 404, 판매자 역할 403, 로그아웃 401, CSRF 누락 403, 입력 본문/키 형식 오류 400, 신규 마감 접수 409, 확보로 인한 부족과 완료량 초과는 서로 다른 409 코드를 기대한다. HEAD는 같은 상태·보호 헤더와 빈 본문이다.

### 기한·장애·대사

```powershell
./gradlew.bat :group-purchase-service:test --tests '*SagaIntegrationTests' --tests '*SagaMigrationTests' `
    :payment-service:test --console=plain
Get-Content .tmp/016-manual/results.json -Raw | ConvertFrom-Json
Get-Content .tmp/016-manual/eof-APPROVAL.json -Raw
Get-Content .tmp/016-manual/eof-REFUND.json -Raw
docker compose ps -a
docker compose logs --tail 80 group-purchase-service payment-service
```

기한/장애 fixture는 격리 환경에 한정한다. 도구는 저장된 양쪽 기한을 조절하고 PG 미시작·회차 종료·유효 결제 유지·부족분 목표·최종 무산을 확인한다. 제품 168시간을 줄이지 않는다. JVM 커밋 8경계는 테스트 전용 JAR에서 검사하며 제품에 종료 훅/API가 없다. 실제 EOF 프록시는 PG 성공 본문을 받은 뒤 헤더 전 연결을 끊고, 복구된 승인 1건/환불 1건과 동일 금액을 대사한다. Kafka·PG·DB 중단은 `--lifecycle`에서 분리해 복구하고 별도 host JVM/프록시를 종료한다.

각 성공 업무는 공동구매 `paid/reserved`와 실제 참여/HELD 합계, PG 원장의 승인·전액 환불 건수와 금액/KRW를 대사한다. EXPIRED만으로 모든 환불이 끝났다고 보지 않는다. `activation.json`을 다시 적용해 같은 볼륨/토픽으로 기동해야 재시작 근거를 이어갈 수 있다. 보류 원인 수정 후 운영 재개는 018 범위다.

### 종료와 원복

```powershell
docker compose down
@('PURCHASE_INBOX_ENABLED','PURCHASE_RESULT_TOPIC_ID','PURCHASE_RESULT_PARTITIONS',
  'PURCHASE_INBOX_BOOTSTRAP_MODE','PAYMENT_INBOX_ENABLED','PAYMENT_COMMAND_TOPIC_ID',
  'PAYMENT_COMMAND_PARTITIONS','PAYMENT_INBOX_BOOTSTRAP_MODE','PAYMENT_WORKER_ENABLED',
  'PURCHASE_OUTBOX_POLL_MS','PAYMENT_OUTBOX_POLL_MS','PG_BASE_URL',
  'COMPOSE_PROJECT_NAME','COMPOSE_FILE') | ForEach-Object {
    [Environment]::SetEnvironmentVariable($_, $null, 'Process')
}
```

볼륨·진단·테스트 계정은 보존한다. 로컬 설명 문서는 기존 Git 제외 정책을 유지한다. 사용자 작성·리뷰·재검증·표식 정리 완료를 반영해 계획/로드맵의 016을 완료로 갱신했다.
