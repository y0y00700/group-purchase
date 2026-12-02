# 019. 관측 환경 구현 기록

갱신일 2026-12-02 KST · **A/B/C 구현·검증·사용자 작성 후 묶음 리뷰·관련 재검증·임시 표식 정리 완료**. [확정 계획](plan/019-observability-environment.md#execution-summary)을 적용했다. Java 다섯 본문은 사용자 작성을 보존했고, Python 수신기는 사용자 위임에 따라 AI가 확인·완성했다. [PR #20](https://github.com/y0y00700/group-purchase/pull/20)을 게시했다. 최신 head/[Checks](https://github.com/y0y00700/group-purchase/pull/20/checks)는 [인계](../handoff.md) 및 게시 시점 응답을 따른다.

<a id="ci-fix"></a>

## 2026-12-02 CI 실패 확인·수정

사용자의 CI 확인·조치 요청으로 [실행 46891134068](https://github.com/y0y00700/group-purchase/actions/runs/46891134068)을 확인했다. 대상 PR head는 `1aa78df30c17f0fd20ecb8a7bafc3df9451646ec`, CI의 임시 merge head는 `4383f03ac640f30620aa3d142ae6dd53c2c7ff0c`다. 당시 Build and test·운영 복구·Images/Compose 세 검사는 성공했고 아래 두 검사에 실패가 있었다. 관측 lifecycle 검사는 조회 당시 진행 중이었다.

| 실패 | 확인한 원인·수정 |
|---|---|
| [Saga 제품 빌드](https://github.com/y0y00700/group-purchase/actions/runs/46891134068/job/143495239268) | root plugin classpath 해석 중 Boot buildpack/loader·Commons Compress·Spring Core의 Maven Central 다운로드가 HTTP 429로 거절됐다. Gradle task 실행 전이므로 업무 테스트 실패와 구분한다. [CI Gradle 실행기](../../scripts/ci-gradle.py)를 추가해 해당 classpath 실패와 429가 함께 있고 task가 하나도 시작하지 않았을 때만 30초/60초 후 최대 2회 재시도한다. 그 뒤에도 실패하면 원래 실패 코드로 종료한다. |
| [알림 원장 대조](https://github.com/y0y00700/group-purchase/actions/runs/46891134068/job/143495239209) | 기존 `settled()` 확인 뒤 내부 DB를 다시 읽어 새 READY 행이 끼면 아직 없는 외부 receipt를 바로 조회해 `KeyError`가 발생할 수 있었다. [알림 검사](../../scripts/check-notification.py)는 생산 이력·내부 DB·외부 원장을 한 번씩 읽은 같은 관측값으로 완료 조건과 대조를 수행한다. 만료 후에는 생산 task 완료도 먼저 확인한다. |

알림 검사는 세 ID 집합·전체 완료 상태가 일치해야 통과한다. 지문·receipt·상태·중복 검사는 그대로 엄격하게 검사하며 누락/추가 원장이 계속 남으면 150초 상한 뒤 실패한다. 실패 시 마지막 생산 ID·내부/외부 행을 `notification-audit-pending.json`에 보존한다. Kafka offset reset·원장 삭제·제품 로직 우회는 없다.

CI의 여섯 Gradle 명령을 공통 실행기로 연결하고, build-test에는 [다운로드 실패 회귀](../../scripts/test_ci_gradle.py)와 [알림 대조 경합 회귀](../../scripts/test_ci_notification_audit.py)를 추가했다. 컴파일/테스트/제품 실패나 task 실행 후의 429는 재시도하지 않는다. 의존성 버전·저장소와 사용자 작성 제품 코드는 변경하지 않았다. Gradle의 plugin 저장소와 업무 의존성 저장소는 [공식 문서](https://docs.gradle.org/current/userguide/declaring_repositories_basics.html#sec:plugin_repositories)처럼 별도 경계이며, 이번 문제는 plugin 경로가 내려받는 실제 Maven Central 응답의 429였다.

### 새 검증·재사용·한계

- Windows 회귀 11개 성공 후 실제 bash subprocess 사례를 추가했다. Linux Python 3.13 컨테이너에서 **회귀 12개 모두 성공**했다. 실제 자식 프로세스의 첫 설정 실패→재시도→성공, 최대 한도, task 시작/제품 실패 비재시도, 늦은 Inbox 행, 미소비 생산 이력·영구 추가 원장·지문 불일치·중복 거절을 포함한다.
- 집중 경합 회귀를 수정 전 `HEAD`의 audit에 적용하면 동일한 `KeyError`가 재현되고 수정한 audit는 통과한다. CI에 저장된 문제 행의 전체 DB snapshot을 복원한 재생 검증과는 구분한다.
- 실제 실패 Saga 로그를 실행기의 429 분류 조건과 대조했다. Windows Git Bash/Java 21에서 실행기를 통해 동일한 Saga 제품/probe 빌드 명령도 성공했다. **14개 Gradle 작업은 UP-TO-DATE**이며 새 Java 테스트 성공 수로 합치지 않는다.
- 새 `group-purchase-017-ci-fix-20261202`·전체 포트 override에서 실제 Gateway/세션/CSRF·Kafka·PG 결제 성사·취소/만료를 실행했다. 기존에 실패한 네 안내 종류의 정상 대조와 새 취소 도착 중 대조 3회를 모두 통과했다. 최종 **알림 31건=SQLite receipt 31건**이며 PAYMENT_OPENED 12·PURCHASE_CONFIRMED 12·BUYER_CANCELLED 4·PURCHASE_EXPIRED 3건이다. 생산 ID 집합·내부/외부 상태·원문 지문·receipt를 실제 비교했다. 런처·실행 기록·원장 대조는 `.tmp/019-ci-fix-20261202/product/`와 `notification-product.log`에 남긴다.
- 종료 시 새 전용 스택만 `down`했다. 착수 전 named volume 32개(017/018/019의 16개 포함)와 새 전용 named volume 4개를 모두 보존했고, 기존 익명 볼륨도 삭제하지 않았다. `volume-preservation.json`에 전후 목록 대조를 남긴다.
- CI의 여섯 Gradle 단계 연결·회귀 명령·diff 형식을 확인했다. 이번 변경에서 전체 Java build/기존 장기 lifecycle을 다시 실행한 것으로 표시하지 않는다. 공용 저장소의 실제 요청 제한을 로컬에서 재발시킨 것은 아니며 재시도는 Linux 자식 프로세스의 통제 응답으로 검증했다.
- 실패 job 원문·수정 전 재현·Linux 회귀·Gradle 로그와 전용 제품 검증 자료는 `.tmp/019-ci-fix-20261202/`에 보존한다. 최신 수정의 원격 성공은 새 Checks가 소유하며 push 후 완료를 대기/반복 조회하지 않는다.

### 직접 확인

작업 디렉터리는 저장소 루트다. 빠른 회귀에는 Python 3.13이 필요하고 Docker Desktop을 사용하면 Linux의 실제 bash subprocess 사례도 실행할 수 있다. 아래 두 명령을 이번 로컬 검증에서 확인했다. 일반 Windows 실행은 POSIX 전용 한 건을 skip하며 Linux 실행은 12개 모두 성공해야 한다.

```powershell
Set-Location 'C:\Users\권민혁\Desktop\공부\개인프로젝트\group-purchase'
python -m unittest discover -s scripts -p 'test_ci_*.py' -v
if ($LASTEXITCODE -ne 0) { throw 'CI regression failed' }
docker run --rm --mount "type=bind,source=$((Get-Location).Path),target=/workspace,readonly" --workdir /workspace --env PYTHONDONTWRITEBYTECODE=1 python:3.13-slim python -m unittest discover -s scripts -p 'test_ci_*.py' -v
if ($LASTEXITCODE -ne 0) { throw 'Linux CI regression failed' }
```

회귀의 fingerprint 불일치·중복·누락 사례는 테스트가 예상한 실패를 확인하므로 테스트 전체는 성공한다. 임시 파일은 테스트가 정리하고 `docker run --rm` 컨테이너도 종료된다. 기존 업무 데이터/볼륨은 이 빠른 검사에서 접근하지 않는다. 전체 제품·장애 재현은 [017 직접 테스트](017-notification-domain.md#manual-tests)의 별도 프로젝트·준비/종료 절차를 따른다. 그 전체 절차를 이번 수정에서 새로 모두 실행한 것은 아니다.

## 기준과 보존

- `feat/observability-environment`, 기준 main `6631a06f2120d932e6f0287e521444f9aecd6334`. 착수 때 fetch 및 [PR #19](https://github.com/y0y00700/group-purchase/pull/19) 병합을 확인했다.
- PR 최종 head `390d3bafda0aa3be43148f00d4e9b61fa1dfe194`의 Checks 5개 성공. 병합 main은 4개 성공, 알림 검증 1개 실패였다. 실패는 테스트 전 plugin portal에서 Boot/Commons/Spring 아티팩트를 찾지 못한 의존성 해석 단계이며 제품 테스트 실패로 해석하지 않는다. 원본 로그는 `.tmp/019-baseline/main-notification-ci.log`다.
- 기존 미커밋 연결 문서 네 개와 신규 계획을 보존했다. 이동 전 diff와 계획 사본은 `.tmp/019-baseline/planning-before.patch`, `019-plan-before.md`다.
- 기존 017/018 원본·DB/PG/SQLite 원장·named volume을 변경하지 않는다. 새 `group-purchase-019`와 [전체 포트 override](../../infrastructure/observability/compose-verification.yml)만 사용한다. 착수 때 기존 스택은 정지 상태였으며 Docker 엔진을 기동했다. 전후 자원 이름은 `.tmp/019-baseline/*before.txt`에 남긴다.

## 실제 구현

| 묶음 | 적용 |
|---|---|
| A | Spring 8개 Prometheus registry, 서비스별 전용 Bearer, 정확한 GET 경로만 허용. 세션/업무 인증 앞에서 registry를 반환하므로 scrape가 DB 인증이나 회원 세션 저장을 실행하지 않는다. 누락 credential은 503, 잘못된 credential은 401, 메서드는 405, 별칭은 404/서버 경계 4xx다. |
| A | Prometheus 15초 scrape/evaluation, timeout 5초, 7일/2GB 보관. Grafana/Alertmanager/독립 운영 수신기와 각각의 named volume. 관측 네 서비스에는 업무 인프라 `depends_on`이 없다. |
| B | 공동구매·결제·알림·PG가 자기 DB만 읽는 별도 최대 1개 연결 풀을 사용한다. 15초마다 읽기 전용 repeatable-read·하나의 SQL·DB 시각으로 수집하고, 불변 snapshot을 전체 교체한다. 실패 시 이전 값과 마지막 성공 시각을 유지하며 success=0이다. 처음 미수집/무표본은 NaN, 정상 0건은 0이다. scrape callback은 SQL을 호출하지 않는다. |
| B | 별도 Kafka Admin이 실제 group committed/earliest/end를 읽는다. group 가입·commit·seek를 하지 않는다. 부분 API 실패는 수집 실패, 미생성 commit·범위 이탈은 valid=0/unknown/gap이다. 유효한 전체 partition만 offset 거리 lag를 제공한다. |
| B | V9는 결제 결과 최초 반영·환불 요청/최초 반영·task 생성 시각과 window 인덱스를 추가한다. 기존 migration은 보존하고 기존 행의 증명할 수 없는 시각은 NULL로 둔다. 최근 15분 완료 p95/p99는 DB gauge이며 표본 수·미완료·unknown을 함께 제공한다. |
| C | 11개 alert·recording 규칙, 원인별 묶음·Kafka 공통 의존 묶음, 좁은 억제, 최초 30초/갱신 1분/반복 10분/send_resolved. 수신기는 업무 Kafka·DB·017 수신기를 사용하지 않는다. |
| C | 전용 쓰기/읽기 credential, 1MiB/64 alert 제한, SQLite 한 트랜잭션 COMMIT 후 ACK. 물리 receipt와 `(fingerprint, startsAt)` 논리 상태를 분리하고 지연 firing으로 resolved가 역행하지 않는다. 실제 사람에게 전달했다는 뜻이 아니다. |

Gateway는 기존 관리 포트 **9000**을 보존해 수집한다. 계획 표의 8000은 업무 포트이므로 수집 대상만 실제 계약에 맞췄다. 호스트의 전용 관리 조회는 19900이다. PG 업무 credential·운영자 권한·회원 세션은 scrape에 재사용하지 않는다.

HTTP bucket은 0.05/0.1/0.25/0.5/1/2/5초와 +Inf, `uri` 태그 상한은 앱별 100이다. 업무 ID/원본 오류/URL은 업무 라벨에 넣지 않는다. 기존 `operations.requests`·`notification.deliveries`·`notification.pending.oldest.seconds`·DLT/PG gauge는 snapshot 기반으로 유지하고 알림 결과의 raw code는 고정 cause로 바꾼다. Kafka client 생성 실패도 앱 시작 실패가 되지 않게 수집 스레드에서 처리한다.

관측 이미지는 공식 배포 페이지와 실제 registry 응답을 확인해 고정했다: [Prometheus 3.16.0·Alertmanager 0.35.1](https://prometheus.io/download/), [Grafana 13.3.2](https://grafana.com/grafana/download). 정확한 digest는 [Compose](../../compose.yml)가 소유한다. Boot 4.0.9·기존 Cloud/Kafka/PostgreSQL 버전은 유지했다. Docker 빌드의 Gradle 캐시는 `sharing=locked`, wrapper 다운로드 제한은 60초로 조정했다.

<a id="http-request-flow"></a>

## HTTP 요청 흐름

```mermaid
sequenceDiagram
    participant P as Prometheus
    participant F as 전용 scrape 경계
    participant R as Prometheus registry
    participant C as 주기 수집기
    participant D as 소유 DB / Kafka Admin
    C->>D: 제한 시간 안의 읽기 전용 수집
    alt 전체 성공
        C->>R: 새 snapshot·success=1·마지막 성공 시각
    else 실패
        C->>R: 이전 snapshot 보존·success=0
    end
    P->>F: GET /actuator/prometheus + 전용 Bearer
    alt 정확한 경로·GET·credential
        F->>R: 메모리 gauge/counter 읽기
        R-->>P: 200 text/plain (세션/SQL 없음)
    else 거절
        F-->>P: 401 / 404 / 405 / 미설정 503
    end
```

```mermaid
sequenceDiagram
    participant P as Prometheus 규칙
    participant A as Alertmanager
    participant R as 독립 운영 수신기
    participant S as 별도 SQLite volume
    P->>A: 고정 원인 alert / resolved
    A->>A: 묶음·억제·30초/1분/10분
    A->>R: POST /alerts + 쓰기 Bearer
    R->>R: 크기·형식·허용 필드 검사
    R->>S: receipt + receipt_alerts + 논리 상태 한 TX
    alt COMMIT 성공
        S-->>R: durable commit
        R-->>A: 200 receiptId
    else lock / 저장 / commit 실패
        R-->>A: 503 (성공 receipt 없음)
        A->>A: 실패 기록·재전송
    end
    Note over A,S: Kafka·업무 DB·017 업무 수신기를 경유하지 않음
```

<a id="final-results"></a>

<a id="verification"></a>

## 검증 근거와 한계

기준 구현 실행 근거는 `.tmp/019-baseline/`, 사용자 작성 후 새 실행·동등성 대조는 `.tmp/019-user-review/`에 보존한다. 아래 기준 구현의 전체 실행과 후속 관련 재검증을 구분하며 같은 테스트를 더해 총수를 부풀리지 않는다.

| 항목 | 실제 실행·결과 |
|---|---|
| 구성 | Compose config·Prometheus config/31 rules·Alertmanager config 통과. rule-tests 16개: 정상/경계/누락/stale/unknown/요청 실패와 최종 전송 실패의 구분 |
| 실제 수집 | 8 app target UP, 전용 credential 200/미인증·타 credential·메서드·별칭 거절, Set-Cookie 없음. 8개 실제 HTTP bucket은 0.05/0.1/0.25/0.5/1/2/5/+Inf. 검증 시점 캡처 2,817개 app 시계열(후속 oldest 호환 별칭 1개 추가 전), URI 상한 100, 업무 ID·원본 오류 라벨 검사 |
| 대시보드 | 세 dashboard의 authenticated provisioning API 확인·PromQL 30개 실제 평가. 초기 미수집 timestamp=0은 N/A로 표시하도록 age 조회도 제한 |
| DB/시각 | PostgreSQL의 정상 0·무표본·count/oldest/window quantile·legacy NULL·승인/환불 rollback/중복·첫 시각·task upgrade·SQL lock timeout 검증. 관측 집중 Java 10개 성공. 전체 build 13분 29초 성공. 루트 실행에서 354개 유효(321개 새 실행·33개 UP-TO-DATE), 후속 알림 호환 별칭/Prometheus 메모리 callback 검사 포함 알림 build 56개 성공으로 **현재 소스 유효 355개**, 실패/오류/skip 0 |
| 제품·offset | 실제 계정/역할·Gateway/세션/CSRF·공동구매 성사·소유 DB와 완료 p95·실제 세 group의 committed/end 대조. 소비를 끈 채 관측은 유지하면 lag=12, 32초 동안 commit/업무 변경 없음, 동일 group 재개 뒤 12건 반영·lag=0 |
| 초기 group·부분 실패 | 실제 초기 시계열은 valid=0·unknown=3·lag=NaN·Kafka 수집 success=1. 보존 범위 밖/미응답 partition/숫자 offset 거리·부분 Admin API 실패는 단위 검증, 제어 record 공백은 실제 Kafka 별도 프로세스 테스트로 확인 |
| Kafka/업무 DB | 실제 Kafka 중단 중 API 접수한 결제·미발행 메시지를 보존하고 세 서비스 Kafka alert가 한 묶음으로 별도 SQLite에 수신됨. 업무 DB도 중단했을 때 app 8 scrape 유지, 마지막 값/성공 시각 불변·success=0·수집 장애 수신. scrape 실측 0.0093초 |
| PG DB | 별도 PG DB 중단 중 PG scrape 200·legacy/new gauge 유지·관측 실패 수신, 같은 앱에서 DB 복구 뒤 재수집. 실측 0.0117초 |
| 재시도·알림 | 최초 실패 5분 초과 Outbox alert 실제 발화·Kafka 의존에 의한 억제 확인. 기본 repeat_interval=10m에서 **659.97초** 뒤 반복 수신. 세 alert의 fingerprint/startsAt이 동일. group_interval=1m·전송 완료 시점에 따른 지연을 포함한 실측이며 정확히 600초라고 주장하지 않음 |
| 수신기 장애 | 실제 수신기 중단 중 webhook 요청 실패 카운터 38→47, 복구 후 여전히 firing인 AlertDeliveryFailed 수신. 이후 Kafka 복구·**동일 결제 ID**의 PG 승인 원장 1건·APPLIED 시각·유효 lag=0·resolved 대조 |
| 영속 보류 | 실제 무효 envelope를 notification partition 2 offset 12에 전송해 HALTED와 실제 DLT bytes를 확인. OPERATOR의 018 근거 기반 종결 request 완료·resolved, 원본 실패/DLT 이력 보존. Gateway 503 뒤 저장 원본과 producer 파일을 대조해 같은 원본부터 재개 |
| SQLite | 8개 실제 HTTP/SQLite 테스트: busy·읽기 전용 SQLite 쓰기 실패·실제 COMMIT 실패·다중 alert 원자성·중복·해제 역행 방지·재시작·인증/크기/페이지. 실제 proxy가 backend COMMIT/ACK 후 caller 응답을 버린 EOF와 재전송도 확인 |
| 제품 JAR | Windows Java 21 제품 JAR의 직접 scrape/소유 DB snapshot 및 **별도 실제 Prometheus**의 host.docker.internal 수집 통과. 임시 port 19180/19991·고유 helper container는 종료했으며 기본 Compose target은 8개 유지 |
| 저장/독립 기동 | 관측 4개 재시작·업무 Kafka/DB/Config/Eureka 없이 관측 4개만 cold start·전체 down/up 통과. 재수동 설정 없이 dashboard 복원, 재시작 전 물리 receipt 65개 본문/ID 완전 동일·이후 87개, 과거 Prometheus sample 동일. `persistence-comparison.json` 근거 |
| SQL 비용 | 실제 전체 업무 집계 EXPLAIN ANALYZE: planning 26.536ms / execution 11.093ms, shared buffer hit 1,678. 관측 풀 max=1 실측. 장애/복구 시점 수집 max 약 0.5초 포함. 작은 019 fixture 기준이며 대용량/업무 처리량 영향·020 부하 성능을 인증하지 않음 |
| CI | 새 observability job에 receiver/rule/config·실제 독립 경로·repeat/장애/재시작·artifact 연결. 깨끗한 checkout에서 무효 원본을 생성하는 notification probe JAR도 명시적으로 빌드한다. 원격 CI 완료 여부는 로컬 검증과 분리하고 최신 PR 상태는 인계에서 관리 |

초기 실패와 수정 뒤 확인:

- 기존 DLT 두 gauge와 PG gauge의 scrape 중 SQL을 발견해 snapshot으로 옮겼다. 첫 DB 장애 실행의 scrape timeout은 성공으로 세지 않으며, 수정 뒤 8 target 유지·이전 값 보존을 새로 실측했다.
- Alertmanager 0.35.1에서 `alertmanager_notifications_failed_total`은 재시도 중 0일 수 있었다. 실제 요청 실패가 증가한 `alertmanager_notification_requests_failed_total`로 규칙/화면/검사를 수정하고 실제 수신기 장애를 다시 확인했다.
- Gateway의 notification 서비스 재발견 503과 Grafana 재시작 직후 API 준비 경쟁은 검사 상한/동일 멱등키 재시도로 보완했다. 실패 뒤 원본·offset을 초기화하지 않고 완료한 단계/기본 repeat 근거를 보존해 이어갔다. 수정 뒤 전체 `--lifecycle`을 처음부터 한 번에 다시 실행한 근거로 표현하지 않으며 각 단계 실행과 로그를 연결한다.
- 초기 build의 테스트용 secrets 경로·관측의 시작 의존·V9 migration 수 기대를 보완했다. 이미지 다운로드 10초 제한과 컨테이너 간 Gradle cache lock 충돌도 수정했다. 부하가 겹친 전체 회귀의 Kafka 제어 record 실패는 별도 실행 성공과 최종 전체 결과를 구분한다.

로그 묶음: `focused-final.log`/`focused-junit/`, `receiver-tests-final.log`, `rule-tests-final.log`, `images-final.log`·`images-dlt-fix.log`·`pg-image-final.log`, `product-final-run.log`·`product-resume.log`·`product-finish.log`·`storage-final.log`, `pg-fault.log`, `powershell-http.json`, `product/results.json`·`operations-receipts.json`·`repeat-identity.json`·`same-id-pg-recovery.json`·`held-source.json`·`held-reconciliation.json`·`aggregate-query-plan.txt`·`collection-measurements.json`·`persistence-comparison.json`.

미검증/범위: 후속 알림 oldest 호환 별칭은 registry 단위/모듈 build와 최종 이미지의 실제 scrape까지 확인했으며 해당 추가 뒤 전체 장기 제품 시나리오를 처음부터 재실행하지 않았다. Linux CI runner의 host-gateway 경로·원격 CI, 실제 외부 사람/채널 통지, 단일 호스트·관측 전체 중단의 외부 감시/HA, 다중 broker/복제본 정책, 모든 상태×복합 장애×시각 조합, 장시간 고부하·020 성능/대사, IntelliJ UI 클릭·Grafana 화면 육안 검증은 완료 근거에 포함하지 않는다. DB 실패·Kafka 부분 실패·stale·기한 경계의 일부 조합은 통제 fixture/단위 규칙으로 보완했다. `for`·repeat의 모든 재시작 시점 조합을 실측한 것은 아니다.

<a id="guided-coding"></a>

## 핵심 6개 작성·묶음 리뷰 완료

기준 구현을 검증한 뒤 여섯 구간을 동시에 준비했다. 사용자가 Java 다섯 본문을 작성했고 `receiver.py`는 AI에게 완성을 위임했다. 수신기에도 활성 본문이 있어 저장 원자성·COMMIT 뒤 ACK·재전송/해제 처리를 확인했으며 새로운 동작 변경은 필요하지 않았다. 사용자가 작성한 Java 실행 코드는 수정하지 않고 중복 참고 주석·호출/입력 표식·주석 처리된 임시 예외만 정리했다.

| Step | 실제 소스·대상 | 확인 |
|---|---|---|
| 1 | [JdbcWorkObservation.readSnapshot](../../services/group-purchase-service/src/main/java/com/example/grouppurchase/observation/infrastructure/JdbcWorkObservation.java) | 같은 DB snapshot·시각·시간제한·NULL 집계 |
| 2 | [ObservationCollector.refresh](../../services/group-purchase-service/src/main/java/com/example/grouppurchase/observation/application/ObservationCollector.java) | 전체 성공 때 원자 교체, 실패 때 이전 값/마지막 성공 시각 보존 |
| 3 | [KafkaObservationCollector.collect](../../services/group-purchase-service/src/main/java/com/example/grouppurchase/observation/infrastructure/KafkaObservationCollector.java) | 실제 committed/end/earliest·부분 실패·unknown |
| 4 | [JdbcSaga.applyApprovalResult](../../services/group-purchase-service/src/main/java/com/example/grouppurchase/saga/infrastructure/JdbcSaga.java) | 기존 업무 트랜잭션과 최초 결과 반영 시각·중복/rollback |
| 5 | [ObservationLabels.cause](../../services/notification-service/src/main/java/com/example/notification/observation/application/ObservationLabels.java) | 고정 라벨 집합·알 수 없는 코드 |
| 6 | [Ledger.persist](../../infrastructure/operations-alert-receiver/receiver.py) | 물리/논리 상태 한 TX·COMMIT 뒤 ACK·resolved 역행 방지 |

### 사용자 작성 후 새 검증

- Java 관련 테스트 **39개**: 공동구매 관측·Saga·scrape 경계 34개, 알림 라벨·호환 별칭·scrape 경계 5개. 실패/오류/skip 0. `related-tests.log`, `junit/`에 보존했다.
- 수신기 실제 HTTP/SQLite **8개** 새 실행 성공. 실제 COMMIT 실패·읽기 전용 쓰기 실패·busy·다중 alert 원자성·ACK 유실/재전송·재시작·인증/제한을 포함한다. `receiver-tests.log`.
- `assemble`과 제품/운영·Kafka·알림·결제 probe 격리 네 검사 성공. CI에 필요한 payment/notification probe JAR도 생성했다. `packaging.log`.
- Compose config, Prometheus config/31 rules, rule-tests **16개**, Alertmanager config 새 실행 성공. `prom-config.log`, `rule-tests.log`, `alertmanager-config.log`.
- 최종 소스의 공동구매·알림·운영 수신기 이미지 재빌드 및 별도 019 전체 기동 성공. `--current`로 8 app scrape/인가 경계·target UP·대시보드 3개를 새 확인했고, 소유 DB snapshot 4개 성공 및 실제 알림 oldest 별칭 `0.0`을 별도 조회했다. 기존 017/018 8개와 새 019 8개 볼륨 전부 보존했다. `images.log`, `start.log`, `current.log`·`current/`, `final-runtime.json`. 검증 뒤 `down`으로 컨테이너를 종료하고 볼륨은 유지했다.
- 다섯 Java 클래스의 `javap -c -p -constants` 결과가 검증된 제품 JAR 기준과 모두 같고 Python 전체 AST도 같다. `final-equivalence.json`, `before-code-*`/`after-code-*`가 근거다. 사용자 원문은 `initial/`, 기준 원문/해시는 `.tmp/019-baseline/reference/`·`guided-manifest.json`에 보존했다.

기준 전체 **355개** 및 동일 구현의 실제 장애/복구·659.97초 repeat·저장 보존 근거를 재사용한다. 사용자 작성 뒤 전체 build/장기 lifecycle을 새로 처음부터 완료했다고 표현하지 않는다. 소스의 임시 작성 예외·참고 표식은 남아 있지 않다. 소스 링크는 IntelliJ 호환 상대 파일 경로이며 UI 클릭 검증은 하지 않았다.

<a id="manual-tests"></a>

## PowerShell 직접 테스트

아래는 최종 소스에서 사용할 재현 절차다. 실제 실행 범위와 기존 근거 재사용은 위 검증 표 및 사용자 작성 후 새 검증을 따른다.

작업 디렉터리는 저장소 루트다. Docker Desktop Linux engine, Java 21/JAVA_HOME, Python 3.13, Docker Compose의 `!override` 지원이 필요하다. 기존 자원 삭제·offset reset·`down -v`를 사용하지 않는다. 다음 명령의 검증 상태는 위 근거 표와 최종 결과를 기준으로 읽는다.

```powershell
Set-Location 'C:\Users\권민혁\Desktop\공부\개인프로젝트\group-purchase'
& .\scripts\prepare-local-secrets.ps1
$c019 = @('-p','group-purchase-019','-f','compose.yml',
  '-f','infrastructure/pg-mock/compose-verification.yml',
  '-f','infrastructure/notification-mock/compose-verification.yml',
  '-f','infrastructure/observability/compose-verification.yml')
docker compose @c019 config --quiet
docker compose @c019 run --rm --no-deps --entrypoint promtool prometheus check config /etc/prometheus/prometheus.yml
docker compose @c019 run --rm --no-deps --entrypoint promtool prometheus test rules /etc/prometheus/rule-tests.yml
docker compose @c019 run --rm --no-deps --entrypoint amtool alertmanager check-config /etc/alertmanager/alertmanager.yml
python -m unittest discover -s infrastructure/operations-alert-receiver -p test_receiver.py -v
.\gradlew.bat build :payment-service:paymentProbeJar :notification-service:notificationProbeJar
docker compose --parallel 2 @c019 up --build --wait --wait-timeout 300
python scripts/check-observability.py --current
```

정상은 8개 app target UP, DB snapshot 4개 성공, Grafana provisioning 세 dashboard다. 앱 기본 0건은 0, 완료 지연 무표본은 N/A다. Kafka commit 미생성은 unknown/valid=0으로 보이며 소비 활성화 전 정상 lag 0으로 해석하지 않는다. [Grafana](http://localhost:19300), [Prometheus](http://localhost:19990), [Alertmanager](http://localhost:19993). Grafana 계정은 `admin`, 암호는 로컬 `secrets/grafana_admin_password` 파일이다.

```powershell
$scrape019 = (Get-Content -Raw secrets/scrape_group_purchase).Trim()
curl.exe -s -o NUL -w '%{http_code}' http://127.0.0.1:19080/actuator/prometheus
# 기대 401
Invoke-WebRequest http://127.0.0.1:19080/actuator/prometheus -Headers @{Authorization="Bearer $scrape019"} | Select-Object StatusCode
# 기대 200, Set-Cookie 없음
$expr019 = [uri]::EscapeDataString('sum(up{target_type="app"})')
Invoke-RestMethod "http://127.0.0.1:19990/api/v1/query?query=$expr019"
# 기대 value 8
python scripts/check-observability.py --lifecycle
```

마지막 명령은 실제 계정·공동구매·참여·결제·알림을 생성하고 SQL/offset 대조, Kafka/DB/수신기 중단·복구, 기본 10분 repeat, 동일 결제 ID의 후속 처리·resolved, 제품 JAR·전체 재기동까지 진행한다. 10분 repeat 때문에 장시간 실행하며 탐지/복구별 상한은 스크립트에 명시한다. 자동 테스트는 전용 프로젝트만 받으며 데이터·원장을 삭제하지 않는다.

중단 후 수동 복구/관찰:

```powershell
docker compose @c019 start postgres kafka operations-alert-receiver
$read019 = (Get-Content -Raw secrets/operations_alert_read_credential).Trim()
Invoke-RestMethod 'http://127.0.0.1:19090/receipts?after=0&limit=100' -Headers @{Authorization="Bearer $read019"}
Invoke-RestMethod 'http://127.0.0.1:19090/alerts?after=0&limit=100' -Headers @{Authorization="Bearer $read019"}
docker compose @c019 stop kafka
# snapshot 실패·KafkaUnavailable 및 별도 receipt를 관찰한다.
docker compose @c019 start kafka
# committed lag 수렴·동일 업무 처리·resolved receipt를 관찰한다.
docker compose @c019 down
# 볼륨을 보존한다. 다시 켤 때 제품 검증의 활성화 값도 복원해야 한다.
```

제품 검증의 `.tmp/019-baseline/product/activation.json`에는 topic ID와 소비 활성화 값만 저장한다. 재기동 전에 다음처럼 현재 PowerShell 프로세스에 복원한다. 기존 원본을 삭제하거나 새 offset으로 초기화하는 명령이 아니다.

```powershell
$activation019 = Get-Content -Raw .tmp/019-baseline/product/activation.json | ConvertFrom-Json
$activation019.psobject.Properties | ForEach-Object {
  [Environment]::SetEnvironmentVariable($_.Name, [string]$_.Value, 'Process')
}
docker compose @c019 up -d --wait --wait-timeout 300
python scripts/check-observability.py --current
```

잘못된 운영 수신기 쓰기/읽기 credential은 401, 형식/크기 오류는 4xx, SQLite lock·저장 오류는 503이다. 수신기 중단 중 Alertmanager 실패가 나타나며 성공 receipt가 생겼다고 해석하지 않는다. 복구 뒤 여전히 firing인 알림이 다시 수신되어야 한다. 해제는 해당 조건의 해제이며 모든 업무 완료를 뜻하지 않는다.

### 관련 재검증만 실행

```powershell
.\gradlew.bat :group-purchase-service:test --tests '*ObservationTests' --tests '*ObservationIntegrationTests' --tests '*SagaIntegrationTests' --tests '*ScrapeBoundaryTests' :notification-service:test --tests '*Observation*' --tests '*ScrapeBoundaryTests'
.\gradlew.bat assemble :payment-service:paymentProbeJar :notification-service:notificationProbeJar :group-purchase-service:verifyOperationsIsolation :group-purchase-service:verifyKafkaIsolation :notification-service:verifyNotificationIsolation :payment-service:verifyPaymentIsolation
python -m unittest discover -s infrastructure/operations-alert-receiver -p test_receiver.py -v
```

위 관련 명령은 사용자 작성 뒤 실제 실행해 성공했다. 같은 동작의 유효한 10분 repeat는 무관한 변경 없이 반복하지 않았다.

## 적용 설명과 다음 작업

[적용 설명](../explanations/observability-environment.md) · [수집 SQL](../../services/group-purchase-service/src/main/resources/observation/work.sql) · [규칙](../../infrastructure/observability/prometheus/rules.yml) · [제품 검증](../../scripts/check-observability.py) · [짧은 인계](../handoff.md).

019 로컬 구현을 완료했다. 다음 구현 범위는 020 전체 검증이며 별도 계획이 필요하다. PR/push 후에는 최종 head·Checks 링크와 당시 상태만 안내하고 CI 완료 대기·반복 조회를 하지 않는다.
