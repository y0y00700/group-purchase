# 020. 전체 흐름·장애·부하 검증

2026-12-04 KST · **로컬 구현·검증 완료: 5개 세션 모두 완료.** 완료 판정·남은 한계·최종 인계는 [020 완료 기준 평가](#final-evaluation)를 따른다. 각 세션 절의 "구현 중" 표기는 그 세션 종료 당시 상태다. 사용자 합의로 AI가 활성 구현·검증을 담당한다. 사용자 재작성 구간이나 작성 대기를 추가하지 않았다.

## 기준과 변경

착수 때 최신 PR #20 병합과 main/HEAD `1d340205b1783cae413b63615e6b945311d3cd8f`를 확인했다. #20 최종 head `e64db33`의 [CI](https://github.com/y0y00700/group-purchase/actions/runs/46897678448)는 성공, [main CI](https://github.com/y0y00700/group-purchase/actions/runs/46904292434)는 당시 진행 중이었다. 완료 대기나 반복 조회는 하지 않았다. 미커밋 계획과 문서 변경을 유지하고 `feat/full-system-verification-a`를 만들었다. 이번 세션은 로컬 변경이며 commit/push/PR 게시를 수행하지 않았다.

- [전용 Compose](../../infrastructure/verification/compose-020.yml)는 base Compose와 함께 16개 서비스의 17개 호스트 포트를 전부 교체한다. `kafka-init`을 포함해 컨테이너는 17개다. 기존 017~019 override를 중첩하지 않는다.
- [진입점](../../scripts/check-system.py)과 [실행기](../../scripts/verification020/runtime.py)는 `prepare → activate → functional → reconcile`, `resume`, `stop`을 제공한다. 프로젝트명은 `group-purchase-020-<run>`에서만 생성하며 CLI에 임의 프로젝트/Compose/포트 입력을 받지 않는다.
- 실행 manifest는 코드 SHA·dirty diff 해시·Git 미추적 도구의 소스 해시·Compose 파일/유효 환경·설정 파일 해시·버전·Docker 자원·이미지 ID/digest·볼륨 생성 시각과 명령 원장을 저장한다. 실행별 추가 manifest로 구현 중 도구 수정 전후를 구분한다. 비밀값·cookie·CSRF는 저장하지 않는다.
- 최초 활성화는 빈 전용 실행의 DB·PG·수신 원장·원본 바이트·retained origin·topic ID/3파티션·committed를 감사한 후 별도 명령으로 수행한다. 활성화 intent를 먼저 저장한다. 제품의 DB 파티션 bootstrap과 현재 committed를 확인한 재개에는 `bootstrap-mode=disabled`를 사용하며 offset을 초기화하지 않는다.
- [대사기](../../scripts/verification020/reconcile.py)는 서비스별 read-only/repeatable-read snapshot을 읽는다. DB 간 원자 snapshot은 가정하지 않는다. 최종 불일치 0인 두 관찰을 최소 30초 간격으로 얻고 생산/거래/receipt/committed 집합이 같아야 종료한다. drain 상한은 15분이며 불변식 위반은 즉시 실패한다.
- 기존 016의 `Session`·회원 준비·API fixture·정상 시나리오를 어댑터로 재사용했다. 기존 `activate()`·장애/lifecycle은 호출하지 않는다. **공동구매 Outbox 1초 강제를 가져오지 않았다.**
- [알림 probe의 Kafka 도구](../../services/notification-service/src/notificationProbe/java/com/example/notificationprobe/KafkaTool.java)는 파티션 시작/끝을 출력하고 시작 시 저장한 end까지 원본을 읽는다. 시간만 지나 일부를 읽고 성공하지 않으며 상한 초과는 실패한다. 제품 JAR에는 포함되지 않는다.
- [회귀 검사](../../scripts/test_system_verification.py)를 기존 CI build-test job에 추가했다. 장기 020 검증이나 k6를 CI 필수 job으로 추가하지 않았다.

## 실제 환경과 증거

실행 ID는 `a-20261203`, 프로젝트는 `group-purchase-020-a-20261203`, 증거 루트는 Git 제외 `.tmp/020/a-20261203/`다. 소스 변경 중 실행했으므로 최초 manifest 해시와 각 `execution-*.json`의 해시를 구분한다. 단일 깨끗한 커밋의 실행으로 표시하지 않는다.

| 대상 | 호스트 포트 |
|---|---|
| Gateway / 관리 | 20000 / 20900 |
| 공동구매 / 회원 / PG / 결제 / 알림 / 업무 수신기 | 20080 / 20081 / 20082 / 20083 / 20084 / 20085 |
| Config / Eureka / Kafka HOST | 20888 / 20761 / 20092 |
| 업무 DB / PG DB | 20432 / 20433 |
| Prometheus / Alertmanager / Grafana / 운영 수신기 | 20990 / 20993 / 20300 / 20090 |

현재 제품 설정을 유지했다. 공동구매는 Compose `APP_OUTBOX_POLL_MS=10000`, 결제도 base Compose의 기본 환경 override로 **10000ms**다. 두 Outbox maximum은 50이고 주요 업무 DB 풀 maximum은 5다. 결제 Config 파일의 1000ms와 계획의 예상 초기값은 실제 Compose 유효값과 다르다. 이 차이를 성능 튜닝으로 수정하지 않았으며 세션 4에서 반드시 같은 실제 값으로 기준을 확인한다. 알림 Config의 outbox 1000ms/50은 구성값이며 알림 서비스는 Kafka Outbox 테이블 대신 HTTP 전달 작업을 소유한다.

호스트는 Windows 11·논리 CPU 8개·물리 메모리 16,969,424,896 bytes, Docker Linux 엔진 29.8.1은 CPU 8개·메모리 8,222,576,640 bytes다. PostgreSQL 18.6·Kafka 4.1.2이며 호스트/도구와 이미지별 tag/digest는 manifest와 `execution-*`, `images-*`에 저장했다. k6는 이번 세션에서 사용하지 않았다. 같은 호스트의 자원 공유 결과이며 다중 호스트 성능 근거가 아니다.

| 파일 | 의미 |
|---|---|
| `manifest.json`, `execution-*.json`, `commands.jsonl` | 초기 실행·후속 소스/명령·비밀값 없는 환경 |
| `activation-audit.json`, `activation.json` | 활성화 이전 실제 원장/토픽/committed와 명시적 소비 설정 |
| `resume-audit.json` | 같은 볼륨/topic/소유권/저장 offset의 재개 감사 |
| `fixture.json`, `admissions.jsonl`, `race.json` | 실행 대상·HTTP 202/거절·멱등키·경합 결과 |
| `fixture-mutations.jsonl`, `session-expiry-fixture.json` | 기한/세션 fixture 단축 SQL; 업무 결과를 직접 작성하지 않음 |
| `replayed-result-*.json`, `*-ack.json` | 실제 기존 승인 결과의 물리 재전달과 위치 |
| `reconciliation-first.json`, `reconciliation-final.json` | 각 소유 DB·PG·SQLite·원본/committed 전체와 안정 대사 |
| `reconciliation-contract-review.json` | 최종 원승인/전액 환불·PG 고정 키 계약을 두 저장 snapshot에 적용한 오프라인 재검증·해시 |
| `negative-contracts.json` | 실제 최종 증거 복사본의 누락·중복·빈 대상 실패 검출 |
| `stack-*.json`, `images-*.json`, `stopped.json` | 서비스/이미지·종료·볼륨 보존 |
| `failure-*.json` | 실패 시점과 재개/종료 명령. 성공 후에도 앞선 실패를 삭제하지 않음 |

## 자동 검사

실제 명령은 아래와 같다. 각 로그는 저장소 루트 `.tmp/020-*.log`에 있다.

```powershell
.\gradlew.bat assemble :group-purchase-service:verifyKafkaIsolation :group-purchase-service:verifyOperationsIsolation :payment-service:verifyPaymentIsolation :notification-service:verifyNotificationIsolation :notification-service:notificationProbeJar --no-daemon
python -m unittest discover -s scripts -p test_system_verification.py -v
python -m unittest discover -s scripts -p 'test_ci_*.py' -v
.\gradlew.bat :notification-service:test --tests '*NotificationIntegrationTests' :notification-service:verifyNotificationIsolation --no-daemon
docker compose -p group-purchase-020-ci -f compose.yml -f infrastructure/verification/compose-020.yml config --quiet
```

- assemble·공동구매 Kafka/운영·결제·알림 제품/probe 격리 성공. UP-TO-DATE 작업을 새 테스트로 세지 않는다.
- 새 Python 대사 회귀 31개 성공. 빈 fixture·중복 fixture·HTTP 멱등키/접수 누락·거절인데 생성·수량 불일치·상품 금액 연결·PG 거래 누락/중복/무소유/금액·원승인 전액 환불/고정 키·SQLite 누락/역방향/중복/지문/연결·Kafka 원본/Inbox 누락·topic 변경·committed/보류 경계·불완전 실행 재개 거절·여러 행 JSON을 검사한다. 물리 재전달 2건과 업무 반영 1건은 구분한다.
- 기존 CI 도구 회귀 12개 중 11개 성공·1개 환경별 skip. skip을 성공 수에 더하지 않는다.
- 알림 Java 통합 21개 성공, 실패/오류/skip 0. probe 변경 후 실제 Kafka/프로세스/receipt 관련 회귀다. 처음 지정한 존재하지 않는 `*NotificationKafkaProcessTest` 필터는 `No tests found`로 실패했고, 실제 클래스 필터로 수정해 위 21개를 실행했다.

## 전체 이미지·기동 검사

`prepare --build`로 새 020 프로젝트의 전체 이미지를 빌드/기동했다. 16개 상시 컨테이너 healthy, Kafka 초기화 exit 0, 네 업무 DB 역할의 비관리 권한, 8개 앱 scrape 인증/메서드/별칭·Prometheus target UP, Grafana/운영 수신기 health를 확인했다.

발견한 검증기 문제를 같은 실행에서 수정했다. 최초 Compose `--wait` 반환 순간 `kafka-init`이 아직 running인 것을 오류로 판정했으므로 별도 `docker wait`로 실제 exit 0을 확인하도록 고쳤다. 이어 알림 DB에도 Kafka Outbox 테이블이 있다고 가정한 snapshot SQL을 알림의 실제 HTTP 전달 원장으로 수정했다. 이전 실패 파일·볼륨을 보존하고 `resume`으로 준비를 재검증한 뒤 활성화했다. 제품 코드는 변경하지 않았다.

## 실제 기능 검사

실제로 실행한 제품 명령은 다음 순서다. 앞선 실패를 숨기거나 같은 fixture를 처음부터 중복 실행하지 않았다. 최초 준비 실패 후 `resume`으로 준비를 마쳤고, 업무 5개 시나리오 완료 뒤 만료 fixture 실패는 `finish-functional`로 이어갔다. 최종 대사 파서/계약 보완 후 `reconcile`을 새로 수행했다. 마지막 `resume`은 이미 기동한 스택의 감사/소비 설정 재개 검사이며, 전체 저장 스택 down/up 장애 검증은 B12로 남겼다.

```powershell
python scripts/check-system.py prepare --run a-20261203 --build
python scripts/check-system.py resume --run a-20261203
python scripts/check-system.py activate --run a-20261203
python scripts/check-system.py functional --run a-20261203
python scripts/check-system.py finish-functional --run a-20261203
python scripts/check-system.py reconcile --run a-20261203
python scripts/check-system.py resume --run a-20261203
python scripts/check-system.py stop --run a-20261203
```

준비 `resume`과 최종 `reconcile`은 도구 수정에 따라 관련 실패/근거를 남기고 재실행했다. 전체 하위 명령·각 시각은 `commands.jsonl`과 `execution-*`가 소유한다. PowerShell 상위 로그는 `.tmp/020-a-prepare.log`, `020-a-resume-pre.log`, `020-a-activate.log`, `020-a-functional.log`, `020-a-finish.log`, `020-a-reconcile.log`, `020-a-reconcile-final.log`, `020-a-resume.log`, `020-a-stop.log`다.

아래 기능을 이번 020 프로젝트의 실제 제품에서 새로 검증했다. 공동구매 **5개**, 신규 결제 시도 **23개**, PG 승인 **23개**·전액 환불 **2개**, PG 원장 **25개**, 알림 DB/SQLite **93개**다. 정상 성사 2개·무산 2개·취소 검증 후 PAYMENT_OPEN 1개가 남고 모든 결제 시도는 APPLIED, HELD/환불 대기/미전달/Outbox 적체는 0이다.

명시적으로 기록한 결제 접수 원장은 202 **26회**(멱등 재요청 포함·신규 attempt 23개), 경합 거절 409 **1회**다. 기타 CSRF/권한/본문/경로 거절은 기능 assertion과 `results.json`의 검사 근거이며 신규 접수에 합산하지 않는다. 접수 응답 유실 실험이나 성능 p95 목표 평가는 이번 A의 새 근거가 아니다.

- 실제 Gateway 세션/CSRF·12명 구매자/판매자와 추가 경합 구매자/운영자.
- 게시·120% 모집·정상 202 접수·10건 결제 후 성사·동일 키/다른 키 재요청·타인/판매자/미인증·HEAD/메서드/CSRF.
- 결제 전 취소, 결제 후 PG 승인과 1회 전액 환불.
- 제품이 처리한 승인 기한 종료·기존 paid 유지·부족 수량 재모집·최종 무산/환불, 모집 중 직접 무산. 기다릴 기한만 owned fixture SQL로 단축하며 결과/수량/Outbox를 직접 쓰지 않는다.
- 98개 paid 다음 2개 수량 요청 두 건의 동시 경합, 서로 다른 내용의 멱등키 충돌·본문 거절, 성사 후 취소 거절.
- 운영자/구매자/판매자·공개/보호 경로·위조 신원·직접 내부 접근·로그아웃/만료. 업무 HTTP 경계는 변경하지 않았다.
- 종결 뒤 기존 승인 결과 원본을 재전달하고 승인/환불/수량의 중복 반영이 없음을 최종 대사한다. 승인 진행 중 취소와 실제 늦은 PG 결과는 B4의 새 장애/경합 검증으로 남긴다.

최초 만료 fixture는 `expiry_time`만 0으로 바꿔 접근이 유지되었으므로 실패했다. Spring Session이 읽는 `last_access_time`도 함께 0으로 설정하는 기존 008 검증 방식으로 수정한 뒤, `finish-functional`로 앞선 5개 업무 검증의 저장 근거를 확인하고 권한/만료부터 이어 실행했다. 업무 fixture를 중복 생성하지 않았다. 마지막 대사의 SQL JSON은 여러 행으로 출력될 수 있어 단일 행만 파싱하던 오류도 수정하고 회귀 검사 후 재대사했다. 두 문제 모두 검증 도구/fixture의 문제이며 제품 정책을 완화하지 않았다.

## 통합 대사 검사

HTTP 요청의 buyer/키/참여/attempt와 저장 멱등 응답·실제 신규 attempt를 연결한다. 실행 manifest 밖의 attempt/거래와 202 원장 밖의 attempt도 실패한다. 공동구매 집계의 `0 ≤ paid + reserved ≤ base`, paid 상세 합·HELD 합, 공동구매/결제 DB의 ID/금액/통화/결과·PG operation과 원승인 참조·PG ledger를 양방향 비교한다.

Saga 생산 알림 전체 ↔ 알림 DB 전달 작업 ↔ SQLite receipt 전체의 집합·유형·본문 지문·receipt 링크와 수신 상태/기한을 비교한다. Outbox 원본 바이트/키·발행 ACK 위치 ↔ Kafka 물리 원본 ↔ 소비 역할별 Inbox 원본 위치/키+본문 지문 ↔ DB 진행/committed/end를 확인한다. 중복 물리 record는 허용하지만 원장/업무 반영의 중복은 허용하지 않는다.

최종판에서 30초 이상 간격의 두 안정 관찰이 일치하고 `errors=[]`다. 상품/참여 금액·알림 생산 사실·Outbox 봉투와 저장 메타데이터까지 연결했다. 실제 최종 증거의 메모리 복사본에 PG 거래 누락·receipt 누락/무소유/중복·빈/중복 fixture·Kafka 원본 누락·committed 초과를 각각 넣은 8개 검사도 모두 실패를 검출했다.

종료 후 추가 확인한 원승인과 전액 환불의 금액/통화/승인 ID 연결, PG `approval:<attempt>`/`refund:<refund>` 고정 키의 두 계약은 회귀를 추가하고 저장된 두 안정 snapshot에 최종 대사 코드를 다시 적용해 오류 0을 확인했다. 이 오프라인 검사의 소스·증거 해시는 `reconciliation-contract-review.json`에 구분했다.

| 원장/토픽 | 최종 수치 |
|---|---|
| PAYMENT_OPENED / BUYER_CANCELLED / PURCHASE_CONFIRMED / PURCHASE_EXPIRED | 50 / 2 / 26 / 15, 총 93 receipt |
| 결제 명령 Outbox / Kafka / 결제 Inbox | 25 / 25 / 25 |
| 결제 결과 Outbox / Kafka / 공동구매 Inbox | 25 / 27 / 25 (기존 승인 결과 재전달 2건) |
| 알림 Outbox / Kafka / 알림 Inbox | 93 / 93 / 93 |
| 명령 partition 0/1/2 committed=end | 10 / 8 / 7 |
| 결과 partition 0/1/2 committed=end | 11 / 9 / 7 |
| 알림 partition 0/1/2 committed=end | 0 / 52 / 41 |

빈 알림 partition 0도 0행 성공으로 뭉개지 않고 저장 파티션 소유권·committed 0/end 0을 확인했다. 실행 전체 대상은 비어 있지 않으며 fixture 최소 대상과 정확한 ID 집합을 함께 검사한다.

## 세션 1 재사용·미검증

이번 새 실행을 이전 전체 검사의 재실행으로 합산하지 않는다. 전체 유효 Java 355개·019 장기 repeat·운영 수신 장애·프로세스 종료/운영 종결 등은 [019 결과](019-observability-environment.md#final-results), [018 결과](018-operational-recovery-api.md), [016 결과](016-group-purchase-saga.md)의 기존 근거다. 020에서는 API 정상 시나리오의 코드를 재사용하되 DB/PG/Kafka/SQLite 증거는 새 실행으로 수집한다.

이번에 실행하지 않은 항목은 B1~B12의 020 장애 주입·운영 복구·전체 저장 재기동, k6/120명 대량 fixture·분산/집중 2/5/10 RPS 6셀·성능 목표/분석/개선 비교, 외부 통지·HA·원격 CI 완료·최종 021이다. 앞선 Java 회귀에 포함된 격리 프로세스 검사를 020 B 시나리오 통과로 표시하지 않는다.

## PowerShell 직접 테스트

준비: Docker Desktop Linux 엔진/Compose 2.24.4+ (`!override` 지원), Python 3.12+, JDK 21의 `JAVA_HOME`, 기존 저장소 `secrets/`가 필요하다. 비밀값은 기존 파일로 주입하며 인자/문서/console에 붙이지 않는다. 모든 포트가 비어 있어야 한다. 실제 사용 Python 3.13.15·Compose v5.5.1·JDK 21.0.12는 manifest에 기록한다.

```powershell
Set-Location 'C:\Users\권민혁\Desktop\공부\개인프로젝트\group-purchase'
& "$env:JAVA_HOME\bin\java.exe" --version
python -m unittest discover -s scripts -p test_system_verification.py -v
.\gradlew.bat assemble :notification-service:notificationProbeJar --no-daemon

# 새 실행만: 이름을 재사용해 기존 원장 위에 fixture를 덧씌우지 않는다.
$verificationRun = 'user-' + (Get-Date -Format 'yyyyMMdd-HHmmss')
python scripts/check-system.py prepare --run $verificationRun --build
if ($LASTEXITCODE -ne 0) { throw 'prepare 실패: 증거를 확인하고 resume/stop을 선택한다' }
python scripts/check-system.py activate --run $verificationRun
if ($LASTEXITCODE -ne 0) { throw '활성화 실패: offset을 초기화하지 않는다' }
python scripts/check-system.py functional --run $verificationRun
if ($LASTEXITCODE -ne 0) { throw '기능 검증 실패: failure 파일과 원장을 보존한다' }

Invoke-RestMethod 'http://127.0.0.1:20000/api/group-purchases'
try {
    Invoke-WebRequest 'http://127.0.0.1:20000/api/operations/payment/partitions'
} catch {
    [int]$_.Exception.Response.StatusCode # 미인증 401
}
Get-Content ".tmp/020/$verificationRun/reconciliation-final.json" -Raw | ConvertFrom-Json | Select-Object errors,stableSeconds
Get-Content ".tmp/020/$verificationRun/negative-contracts.json" -Raw | ConvertFrom-Json | Select-Object -ExpandProperty checks | Select-Object corruption
```

정상은 단계별 `PASS`, 정상 접수 202·정확한 Location·no-store, 최종 `errors=[]`, 8개 손상 복사본 모두 개별 오류다. 경합은 202 하나/409 하나이며 무소유 접근·CSRF/권한·잘못된 본문/멱등키는 거절된다. 실패 검출은 실제 DB/원장 손상이 아닌 복사본에서 수행한다. 테스트 자료의 UUID·본문은 run 증거를 따른다.

기능 전체는 회원 JVM 준비와 제품 기본 poll을 포함해 수분 이상 걸린다. 이미지 최초 빌드는 캐시/네트워크에 좌우되고, 최종 drain만 최대 15분이다. CLI는 단계마다 결과를 기다리는 동기 명령이며 별도 부하를 발생시키지 않는다. 위 조합의 기본 명령은 AI가 PowerShell에서 실제 실행했다. 사용자별 새 run 이름·새 PC, 직접 `Invoke-*` 입력·IntelliJ 클릭은 별도 수동 절차다.

<a id="stop-resume"></a>

## 종료·중단·재개

```powershell
# 기존 실제 020 실행 재개: 새 from-origin 강제/offset reset 없음
python scripts/check-system.py resume --run a-20261203
# 완성된 fixture의 읽기 전용 최종 대사만 다시 수행
python scripts/check-system.py reconcile --run a-20261203
# 볼륨을 보존하는 해당 프로젝트 down
python scripts/check-system.py stop --run a-20261203

# 직접 테스트한 새 실행 종료
python scripts/check-system.py stop --run $verificationRun
```

Ctrl+C/실패는 증거를 저장하고 스택을 진단 가능하게 남긴다. A에는 fault/proxy/테스트 trigger를 활성화하는 코드가 없고, 회원/probe 자식 JVM은 동기 subprocess의 종료/timeout 범위에서 정리한다. 강제 종료 후에는 같은 run의 `manifest.json`·`activation.json`·`failure-*.json`을 확인하고 위 `resume` 또는 `stop`을 사용한다. 준비 중 실패는 소비 비활성 상태로 재개한다. 활성화 intent만 저장된 경우 원본이 여전히 비어 있고 topic이 같으면 `activate`를 다시 실행할 수 있다. 저장 파티션이 없는 활성 실행은 재개를 거절하므로 조사 없이 bootstrap을 다시 허용하지 않는다.

`resume`은 스택/소유권을 재개하며 중간에 끊긴 기능 시나리오를 처음부터 재실행하지 않는다. 앞선 정상·취소·기한·무산·98개 경합의 5개 성공 근거와 fixture가 모두 있으면 `python scripts/check-system.py finish-functional --run <run>`으로 권한·재전달·최종 대사부터 이어갈 수 있다. 그 이전의 불완전 실행은 보존·조사한 뒤 새 run으로 전체 기능을 검증한다. 완료 fixture에 `functional`을 재호출해 중복 데이터를 만들지 않는다. `down -v`, volume prune, offset reset, 원장 삭제는 제공하지 않는다. 다른 실행과 호스트 포트를 공유하므로 기존 020 스택을 먼저 `stop`해야 새 run을 준비할 수 있다.

## HTTP 흐름과 학습 문서

업무 경계는 [016 실제 HTTP 흐름](016-group-purchase-saga.md), [018 운영 HTTP 흐름](018-operational-recovery-api.md), [019 scrape 경계](019-observability-environment.md)를 유지한다. 이번 실행은 Gateway가 회원 세션/CSRF와 역할을 확인하고 서비스별 내부 credential로 위임하는 경로를 그대로 사용한다. [통합 대사 설명](../explanations/full-system-verification.md)에서 원장 간 대응과 물리 중복/업무 중복의 차이를 설명한다.

## 최종 세션 1 인계

**세션 1/A 완료, 전체 020은 구현 중**이다. 31개 새 도구 회귀·21개 알림 Java 통합·제품/probe 격리·전체 이미지/기동·실제 기능·두 안정 대사·8개 실제 증거 손상 실패 검출·활성 스택 재개 감사를 마쳤다. 최종 대사는 위 표와 같고 검증기/fixture의 네 문제는 수정·관련 재검증했다. 제품 코드는 바꾸지 않았다.

2026-12-03 00:23 KST `stop` 성공으로 컨테이너/네트워크를 내렸고 실행의 named volume **8개**를 보존했다. 시작 전 존재한 전체 volume **249개**도 모두 남아 있음을 `stopped.json`에 확인했다. 017~019 원본·offset·원장·로컬 증거를 삭제/초기화하지 않았다. `stack-before-stop.json`에는 세 소비자 enabled=true·bootstrap-mode=disabled와 공동구매/결제 10000ms의 실제 컨테이너 환경을 기록했다. 현재 활성 fault/proxy/자식 JVM은 없다.

후속 작업은 **세션 2/B1~B7만**이다. 최신 PR/main/head CI를 새로 확인한 뒤 위 `resume --run a-20261203`으로 현재 볼륨/topic/committed를 감사한다. `activation.json`은 최초 opt-in 설정이므로 저장된 from-origin 값을 raw Compose에 매번 복사하지 않는다. 이번 fixture에는 취소 검사 후 PAYMENT_OPEN 구매 1개·미신청 참여가 의도적으로 남지만 접수한 작업의 미완료나 보류 원본은 없다. B 시나리오는 새 업무 식별자로 만들고 동일 메시지/거래 키의 중단·복구 근거를 추가한다. B8~B12·k6·튜닝은 해당 세션으로 남긴다.

실행/활성화 manifest·모든 증거 위치와 재개/종료 명령은 위 절에 있다. [짧은 인계](../handoff.md)와 [설명 문서](../explanations/full-system-verification.md)도 갱신했다. 로컬 설명 문서는 기존 Git 제외 정책을 유지한다.

<a id="session-2"></a>

## 세션 2 / B1~B7 구현과 실제 검증

2026-12-03 KST. **세션 2/B1~B7 완료, 전체 020은 구현 중**이다. 착수 시 [최신 PR #20](https://github.com/y0y00700/group-purchase/pull/20) 병합과 PR head `e64db33`의 [CI 성공](https://github.com/y0y00700/group-purchase/actions/runs/46897678448), main/로컬 HEAD `1d340205b1783cae413b63615e6b945311d3cd8f`의 [CI 성공](https://github.com/y0y00700/group-purchase/actions/runs/46904292434)을 새로 확인했다. `feat/full-system-verification-a`와 기존 미커밋 변경을 유지했다. 이번에도 commit/push/PR은 수행하지 않았으며 현재 dirty 소스의 원격 CI 실행으로 위 결과를 표시하지 않는다.

[B 실행기](../../scripts/verification020/faults.py)는 새 업무 ID, 경계 marker, 실제 컨테이너 종료, 주입 원복과 각 단계의 두 안정 대사를 소유한다. 공동구매/결제의 별도 `systemProbe` source set과 `systemProbeJar`는 제품 애플리케이션 전체를 실행하고 전송·Inbox 트랜잭션·PG 성공 저장 전 경계만 관찰한다. 제품 JAR에는 probe 클래스가 없음을 ZIP 격리 검사로 확인했다. 실제 업무·HTTP·Kafka·PG 처리는 제품 코드이며 제품 main 소스나 업무 규칙을 변경하지 않았다.

공동구매/결제 Outbox는 **실제 10000ms/50**, pool·retry·lease·운영 알림 판정/전달 주기는 제품 값을 유지했다. 결제 Config의 1000ms를 적용하거나 기존 검증기의 1초 강제를 호출하지 않았다. B4의 SQL은 새 회차의 대기 기한만 단축하며 결과·수량·Outbox/Inbox를 직접 만들지 않는다. B7의 알림 전달 비활성화는 응답 유실 제어 준비 동안만 적용하고 원래 true로 복구했다.

### 실제 명령과 자동 검사

```powershell
Set-Location 'C:\Users\권민혁\Desktop\공부\개인프로젝트\group-purchase'
python scripts/check-system.py resume --run a-20261203
.\gradlew.bat :group-purchase-service:verifySystemProbeIsolation :payment-service:verifySystemProbeIsolation :group-purchase-service:verifyKafkaIsolation :group-purchase-service:verifyOperationsIsolation :payment-service:verifyPaymentIsolation :notification-service:verifyNotificationIsolation --no-daemon
python -m unittest discover -s scripts -p test_system_verification.py -v
python -m unittest discover -s scripts -p 'test_ci_*.py' -v
docker compose -p group-purchase-020-ci -f compose.yml -f infrastructure/verification/compose-020.yml config --quiet

python scripts/check-system.py faults --run a-20261203 --scenario B1
python scripts/check-system.py faults --run a-20261203 --scenario B1 --retry-failed
python scripts/check-system.py faults --run a-20261203
python scripts/check-system.py faults --run a-20261203 --retry-failed
python scripts/check-system.py resume --run a-20261203
python scripts/check-system.py faults --run a-20261203 --scenario B7 --retry-failed
python scripts/check-system.py reconcile --run a-20261203
python scripts/check-system.py audit-faults --run a-20261203
python scripts/check-system.py stop --run a-20261203
```

위 명령은 PowerShell에서 실제 실행했다. 실패 후 수정/재실행도 감추지 않았다. `resume`은 최초 Gateway health 대기 수정 후 다시 실행했고, B1은 저장한 같은 원본으로 계속했다. 전체 `faults`는 B2~B5 첫 실패까지 수행했으며 `--retry-failed`의 완료 단계 재사용 순서 수정 후 다시 호출해 B5~B7을 마쳤다. 정확한 하위 명령·시각은 `commands.jsonl`, 실행 소스 해시는 `execution-*`, `b/session-manifest-*`가 소유한다.

- Python **38개 통과**. A의 31개를 다시 실행했고 경계 증거 누락/ACK 위치/이미 완료된 Outbox/committed 초과/미완료 audit/완료 단계 재사용/이전 감사 원본 바이트 보존의 새 회귀를 포함한다. 반복 실행을 별도 테스트 개수로 더하지 않는다.
- 기존 CI 도구 회귀 12개 중 11개 통과·환경별 skip 1개. skip은 통과 수에 포함하지 않는다.
- 두 system probe와 공동구매 Kafka/운영·결제·알림 제품/probe 격리 성공. 마지막 Gradle 실행 32개 task 중 실행 10개·UP-TO-DATE 22개다. 전체 Java 355개나 A의 알림 통합 21개를 이번 새 실행으로 세지 않는다.
- Compose config 검사가 성공했다. A의 전체 이미지·기동 결과를 재사용하며 B에서는 해당 동일 제품 이미지와 별도 probe JAR를 사용했다. `b/artifacts/`에 주입에 사용한 JAR와 SHA를 보존했다.

### 시나리오별 주입·복구·대사

| 시나리오 | 실제 도달·종료·복구 근거 | 결과와 핵심 증거 (`b/` 아래) |
|---|---|---|
| B1 전송 전 / ACK 후 | Outbox transport 진입 전 또는 실제 Kafka ACK 반환 후 marker를 기록하고 전체 앱 JVM `halt(86)`. 별도 연결에서 업무/Outbox 커밋을 읽고, 전송 전 원본 없음·ACK 후 정확한 원본 위치와 미완료 Outbox를 확인. 일반 제품으로 돌아가 lease 재확보/발행 완료를 기다림 | message ID·sequence·envelope 불변, claim_count 2. ACK 후 같은 원본의 물리 재발행 1건, 업무/승인 중복 0. `B1/*-committed-original.json`, `*-recovered.json`, 경계별 `*-reconciliation-final.json` |
| B2 Inbox 커밋 후 offset 전 | 승인 진행 중 취소한 실제 승인 결과가 Inbox/업무/환불 Outbox를 함께 커밋한 직후 종료. partition 1/offset 10, DB next=11, committed=10. 소비자 중단 중 다른 결제의 미처리 결과도 실제 발행 | 새 owner token이 원래 offset 10을 `duplicate=true`로 재전달 처리. 환불 Outbox/환불 1회, 다른 미처리 원본도 최종 Inbox에 존재. `B2/commit-before-offset.json`, `original-replayed-by-new-owner.json`, `new-owner.json` |
| B3 승인 / 환불 PG 커밋 후 결제 종료 | 실제 성공 응답을 받은 뒤 PaymentStore.save 호출 전 종료. 독립 PG operation/ledger에서 성공 커밋·거래 ID를 확인 | 승인과 환불 모두 POST 실행이 EXPIRED, 기존 키의 LOOKUP이 FINISHED/SUCCEEDED. 같은 PG operation ID 각각 1건. `B3/APPROVAL-*`, `REFUND-*` |
| B4 취소·기한·늦은 결과·확정 경합 | before-pg 배리어로 제어를 준비하고 PG PENDING 원장을 확인. 진행 중 취소와 25초 회차 기한/30초 PG 처리를 각각 주입. 최종 승인 Inbox 트랜잭션이 아직 잠금을 가진 동안 실제 취소 요청의 pg_stat_activity Lock 대기를 확인 후 배리어 해제 | 결과 불명 동안 HELD 유지, 늦은 승인 결과는 RELEASED와 전액 환불. 실제 완료가 기한보다 약 15초 늦음. 확정 선행 취소 409, 취소 선행 paid=90/PAYMENT_OPEN. `B4/*-held.json`, `*-result.json`, `confirm-cancel-contention.json`, `confirm-first.json`, `cancel-first.json` |
| B5 Kafka 중단 | exited 확인 후 새 202 결제 접수. HELD·미발행 원본·실패 snapshot과 scrape를 보존. 제품 주기 그대로 세 서비스 KafkaUnavailable의 독립 SQLite receipt가 수신될 때까지 관찰 후 복구 | 120초 유지 후 receipt까지 실제 140.72초 중단. 같은 attempt/message 복구, 세 서비스 독립 firing receipt, 수량/거래 중복 0. 정확히 120초 시점에 receipt가 없었던 첫 실패는 `failed/B5-*`에 보존. `B5/kafka-outage-observations.json`, `outage-durable-work.json` |
| B6 업무 DB 중단 | PostgreSQL exited 후 120.33초 중단. 실제 접수 오류를 성공으로 세지 않고 DB snapshot 실패·살아 있는 3개 scrape 관찰. DB만 재기동 | 5개 앱의 container ID/StartedAt/PID/restart count가 모두 동일. 동일 프로세스의 풀 재연결과 신규 업무 재개. `B6/postgres-outage-observations.json`, `same-process-reconnection.json` |
| B7 PG / 업무 수신기 중단·응답 유실 | PG 120.37초, 수신기 120.38초 중단. PG transport 재시도와 UNKNOWN/HELD, Inbox와 별개인 알림 RETRY_WAIT 관찰. 새 알림의 SQLite 커밋 뒤 실제 socket 응답을 한 번 버림 | 같은 PG 키/거래로 복구하고 D 불변. 동일 receipt/지문 1건·HTTP_TRANSPORT 후 조회/재시도 완료, 업무 snapshot/기한 불변. `B7/pg-down-unknown.json`, 서비스별 `*-outage-observations.json`, `receiver-down-pending.json`, `sqlite-commit-response-loss.json` |

각 주입을 원복하고 DB/PG/SQLite·수량·Outbox/Inbox·committed/end를 최소 30초 간격의 두 안정 관찰로 대사한 뒤 다음 주입을 수행했다. B1의 두 경계, B3의 승인/환불, B4의 네 순서, B7의 PG/수신기/응답 유실도 각각 분리했다. 일부 초기 실행의 마지막 단계 뒤 전체 대사가 한 번 더 있었으나 독립 시나리오 수로 합산하지 않는다. 최종 실행기는 마지막 하위 단계의 유효한 두 관찰을 그대로 재사용한다.

### 발견·수정과 관련 재검증

1. `resume`이 Gateway restart 직후 health=starting을 오류로 판정했다. restart 뒤 실제 health를 기다리도록 고치고 같은 볼륨·topic/committed/소유권 감사를 다시 통과했다. 활성화의 from-origin을 반복하지 않았다.
2. B1 ACK 후 첫 전송을 받은 결제는 완료됐지만 Outbox lease 복구가 아직 끝나지 않을 수 있었다. 결제 완료만 기다리던 판정을 Outbox PUBLISHED/재확보 완료 대기로 바꿨다. 실패와 원본을 유지하고 같은 메시지 `461f33c2-fe8f-49e3-94c6-9bb86d83c6a3`의 순번 1, 새 offset 12, claim_count 2를 확인했다. 전송 전 완료 경계를 다시 주입하지 않았다.
3. B5 첫 120.04초 중단에서 세 서비스 알림은 약 90초에 firing이 됐지만 receipt는 약 126초 뒤에 도착했다. 15초 scrape/evaluation, `for:1m`, group_wait 30초와 실제 원장 시각을 `failed/B5-*/alert-rule-timeline.json`, `receipts-after-restoration.json`에 남겼다. 제품 임계값/주기를 완화하지 않았다. **정확히 120초 안의 수신 성공을 주장하지 않는다.** 120초를 중단 최소 길이로 두고 실제 receipt까지 최대 180초 관찰하도록 검증을 수정했으며, 앞선 결제를 대사하고 새 업무 ID로 재검증했다.
4. 실패한 후속 B가 있으면 앞선 완료 단계의 REUSE도 막던 검증기 순서를 수정했다. 관련 회귀와 실제 `--retry-failed` 재호출로 B1~B4를 재주입하지 않고 이어갔다. 실패 파일/디렉터리는 삭제하지 않았다.
5. 증거 저장은 서비스별 outage 파일과 명령별 고유 override 파일로 구분했다. B7 착수 전에 저장 경로를 수정해 PG와 수신기 관찰이 서로 덮어쓰지 않게 했다. 이후 수집된 두 파일과 단계별 실제 시간을 최종 audit에서 확인했다. 초기 override 재사용 파일의 주입 구분은 해당 경계 marker·원장·제품 로그·보존 JAR SHA를 따른다.
6. 최초 resume는 기존 실행기의 고정 이름 파일을 갱신한 뒤 보존 복사를 만들었다. 따라서 `resume-audit.json`·`stack-ready.json`·`failure-resume.json`의 **세션 1 당시 JSON 바이트 보존은 보장하지 않는다**. A의 첫/최종 대사와 negative-contracts 원본은 해시가 일치하며 기존 실패 로그도 남았다. 이후 실패는 시각별 파일로 저장하고, 현재 상태 이름을 갱신할 때 기존 바이트를 `evidence-history/`에 먼저 보존하도록 수정·회귀 검증했다.
7. 후속 상태 조회에서 검증 Python 프로세스와 Docker 엔진이 종료돼 B7 수신기 중단 도중 관측이 끊긴 상태를 확인했다. `interruption-before-engine-resume.json`에 종료 상태와 당시 RUNNING case를 보존했다. Docker Desktop 기동 뒤 `resume`으로 볼륨/topic/committed/소유권·전체 기동을 감사하고 기존 업무를 대사했다. 중단된 B7 전체를 `failed/B7-*`에 보존하고 B7만 새 ID로 재실행했다. 관측이 끊긴 중단 구간과 엔진 재기동을 통제된 120초 주입이나 B12 성공 근거로 세지 않는다. B1~B6은 재주입하지 않았다.

### 최종 통합 대사와 보존

실행 전체는 공동구매 **21개**, 결제 시도 **55개**, PG **62개**(승인 55/전액 환불 7), SQLite receipt **268개**다. B5 첫 실패와 중단된 B7에서 접수·복구한 업무도 포함하며 삭제하지 않았다. 초과 확보·중복 승인/환불·수량 이중 반영은 **0건**, 미완료/HELD/미전달/Outbox 적체는 0이고 최종 대사는 `errors=[]`다. 의도한 미신청 참여·모집/결제 회차 잔류는 접수 작업의 미완료와 구분한다.

| 토픽 | Outbox / Kafka 물리 원본 / Inbox | 최종 committed=end (partition 0/1/2) |
|---|---|---|
| gp.payment.commands.v1 | 65 / 66 / 65 | 25 / 19 / 22 |
| gp.payment.results.v1 | 68 / 70 / 68 | 25 / 21 / 24 |
| gp.notification.requests.v1 | 268 / 268 / 268 | 74 / 102 / 92 |


최종 `b/evidence-review.json`은 저장한 B1/B2 원본 경계를 다시 판정하고 B2의 다음 원본 소비, B3의 같은 거래/LOOKUP, B4의 실제 늦은 완료/잠금 경합, B5의 세 서비스 receipt, B6의 동일 앱 프로세스, B7의 실제 PG transport/알림 HTTP 유실 이력을 교차 확인했다. 미완료 시나리오를 audit로 PASS로 바꾸지 않는다. `b/final-manifest.json`과 `b/state.json`에서 최신 대사 위치를 찾는다.

세션 1의 원본 최종/첫 대사와 negative-contracts는 기존 파일 그대로이며 `session-a-preserved/`에도 보존했다. 기존 fixture/접수 원장에는 B의 새 ID를 추가했고 A를 재실행하지 않았다. 재개 감사와 현행 실행 상태 파일은 최신 관찰로 갱신하며, A 당시 종료·실패 로그/증거도 보존한다. 017~019 원본·offset·PG/SQLite·named volume을 초기화하지 않았다.

### PowerShell 직접 테스트와 중단/복구

준비·포트·secret·JDK/Python/Docker 요구는 세션 1과 같다. 아래 감사/대사/종료 조합은 AI가 PowerShell에서 실제 실행했다. 완료된 기존 run의 `faults`는 `REUSE`이며 새로운 장애 성공으로 세지 않는다. 새 주입을 직접 재현하려면 별도 새 run을 준비하고 A를 완료한 뒤 B를 선택한다. 기존 `a-20261203`에 `functional`을 다시 호출하지 않는다.

```powershell
Set-Location 'C:\Users\권민혁\Desktop\공부\개인프로젝트\group-purchase'
python -m unittest discover -s scripts -p test_system_verification.py -v
python scripts/check-system.py resume --run a-20261203
python scripts/check-system.py audit-faults --run a-20261203
python scripts/check-system.py reconcile --run a-20261203
$verificationState = Get-Content '.tmp/020/a-20261203/b/state.json' -Raw | ConvertFrom-Json
Get-Content (Join-Path '.tmp/020/a-20261203' $verificationState.lastReconciliation) -Raw | ConvertFrom-Json | Select-Object errors,stableSeconds
Get-Content '.tmp/020/a-20261203/b/evidence-review.json' -Raw | ConvertFrom-Json | Select-Object errors,outages
[int](Invoke-WebRequest 'http://127.0.0.1:20000/api/group-purchases').StatusCode # 200
try { Invoke-WebRequest 'http://127.0.0.1:20000/api/operations/payment/partitions' } catch { [int]$_.Exception.Response.StatusCode } # 401
python scripts/check-system.py stop --run a-20261203

# 새 실행 재현 예시: 사용자용 새 이름/새 PC 조합 자체는 별도 절차다.
$verificationRun = 'user-b-' + (Get-Date -Format 'yyyyMMdd-HHmmss')
python scripts/check-system.py prepare --run $verificationRun --build
python scripts/check-system.py activate --run $verificationRun
python scripts/check-system.py functional --run $verificationRun
python scripts/check-system.py faults --run $verificationRun --scenario B1
# B2..B7도 개별 선택 가능. 생략하면 완료 단계 이후를 순서대로 수행한다.
python scripts/check-system.py faults --run $verificationRun
python scripts/check-system.py reconcile --run $verificationRun
python scripts/check-system.py audit-faults --run $verificationRun
python scripts/check-system.py stop --run $verificationRun
```

각 명령의 exit code를 확인하고 실패하면 다음 주입으로 진행하지 않는다. 정상은 B1~B7 case의 `state=PASS`, 대사 `errors=[]`, `stableSeconds>=30`, 감사 오류 0, 재개 bootstrap=disabled다. Kafka 물리 중복은 가능하지만 초과 확보·중복 승인/환불·수량 이중 반영은 0이어야 한다. DB 중단의 HTTP 5xx와 실패 관찰은 기대한 장애 증거다. PG/수신기/DB는 최소 120초, Kafka는 120초 유지 후 운영 receipt까지 상한 180초를 사용한다. 앱 재기동·기본 poll/lease·각 안정 대사를 포함해 전체 B는 수십 분이 걸릴 수 있고 drain은 단계별 최대 15분이다.

```powershell
# Ctrl+C/실패 뒤 동일 run: 원복·대사만 하며 중단 시나리오를 통과시키지 않음
python scripts/check-system.py recover-faults --run a-20261203
# 원인 수정 후: B1 저장 경계는 같은 원본으로 계속, 그 밖은 원복/대사·실패 보존 후 새 ID
python scripts/check-system.py faults --run a-20261203 --retry-failed
# 강제 Python 종료 뒤에도 disarm하고 프로젝트 down. named volume 보존
python scripts/check-system.py stop --run a-20261203
python scripts/check-system.py resume --run a-20261203
```

일반 Ctrl+C/예외의 finally는 배리어를 해제하고 중단한 의존성과 변경한 앱을 기본 이미지/설정으로 복구한다. Python 강제 종료로 finally가 실행되지 않았으면 `recover-faults` 또는 `stop`을 사용한다. `stop`도 bind mount의 control을 해제한다. 활성화 manifest의 from-origin을 raw Compose에 붙이지 않는다. `resume`은 저장한 volume/topic/committed/소유권을 감사하고 disabled bootstrap으로 재개한다. `down -v`, prune, offset reset, 실패/업무 원장 삭제는 제공하지 않는다.

예외 finally 원복은 B1/B5 실패에서, 엔진 종료 뒤의 `resume`/기존 업무 대사와 새 ID 재개는 중단된 B7에서 실제 확인했다. 의도적으로 Python만 강제 종료하는 조합·새 PC의 새 run 조합 자체는 별도 수동 절차이며 새 통과로 합산하지 않는다.

<a id="session-2-handoff"></a>

### 최종 세션 2 인계

2026-12-03 18:53:24 KST `stop` 성공. 스택은 down, named volume 8개와 시작 전 249개 volume을 보존했다. 활성 주입·proxy·자식 JVM은 없으며 `b/active-fault.json`은 services=[]/controlsArmed=false다. 원본 실행은 `a-20261203`, 프로젝트는 `group-purchase-020-a-20261203`, 증거는 `.tmp/020/a-20261203/`다.

**세션 1/A와 세션 2/B1~B7 완료, 전체 020 구현 중. 다음은 세션 3/B8~B12만**이다. 최신 PR/main/head CI와 로컬 변경을 새로 확인하고 `resume --run a-20261203`으로 감사한다. `manifest.json`, `activation.json`, `b/final-manifest.json`, `b/state.json`, `b/evidence-review.json`, `b/failed/`, 원본/단계별 대사와 `stopped.json`을 먼저 확인한다. B는 새 업무 ID로 추가하며 완료 A/B1~B7을 처음부터 재실행하지 않는다.

B8의 HALTED/DLT·018 운영 재처리/종결·담당자/실행권, B9~B11 복합 장애, B12 전체 저장 down/up 보존은 이번 새 성공 근거가 아니다. 기본 스택 종료와 세션 1 재개를 B12 통과로 세지 않는다. k6·대량 데이터·6셀은 세션 4, 성능 개선·동일 조건 관련 재검증/최종 정리는 세션 5로 남긴다. 외부 통지·HA·미실행 프로세스 조합도 전수 검증으로 표시하지 않는다. [학습 설명](../explanations/full-system-verification.md)은 커밋/ACK/offset·결과 불명과 배리어·복구의 실제 적용을 누적했다.

<a id="session-3"></a>

## 세션 3 — B8~B12 구현과 실제 검증

2026-12-03 KST. **세션 3 완료(B8~B12 PASS), 전체 020은 구현 중**이다. 착수 시 최신 PR #20 merged, main/로컬 HEAD `1d340205b1783cae413b63615e6b945311d3cd8f`, PR head `e64db33`의 [CI 성공](https://github.com/y0y00700/group-purchase/actions/runs/46897678448)과 [main CI 성공](https://github.com/y0y00700/group-purchase/actions/runs/46904292434)을 새로 확인했다. `b/remote-review-session3.json`을 남겼고 기존 브랜치·모든 미커밋 변경·실행 `a-20261203`·프로젝트·named volume 8개를 유지했다. commit/push/PR은 수행하지 않았다. 위 원격 CI는 현재 dirty 소스의 검증이 아니다.

[복합 장애 실행기](../../scripts/verification020/compound.py)를 기존 B 실행기에 연결했다. A/B1~B7의 완료 단계는 재사용하며 새 업무 ID를 추가한다. 실제 018 API의 재처리·종결과 운영 원장, PG 성공/내부 저장 실패, 운영 알림의 독립 SQLite 커밋, 전체 저장 재기동을 같은 통합 대사로 연결한다. 현재 상태 JSON을 갱신할 때 `evidence-history/`에 이전 바이트를 먼저 저장하는 범위를 `b/state.json`·case·최종 manifest·fixture 등 모든 JSON으로 확장했다. 세션 1 일부 고정 감사 JSON의 기존 바이트 보존 한계는 여전히 남는다.

### 새 검사와 제품 수정

- Java **234개 통과**: 공동구매 전체 166개·결제 전체 65개·알림의 새 bootstrap 회귀 3개. 새 bootstrap 회귀는 각 서비스 3개씩 총 9개이며 위 합계에 포함된다. 알림의 기존 전체 통합 검사를 새 실행으로 합산하지 않는다. XML 원본은 `b/checks/java-20261203T1116/`에 보존했다.
- Python 대사/경계 회귀 **50개**, 운영 알림 HTTP/SQLite 수신기 **8개** 통과. 기존 CI 도구 회귀는 통과 11개·환경별 skip 1개다. Compose config와 두 system probe·기존 Kafka/운영/결제/알림 제품 격리 검사가 성공했다. 두 번째 제품 수정 후 격리 Gradle은 32개 task 중 실행 14개·UP-TO-DATE 18개다.
- 실제 B8에서 Kafka 중단 중 제품을 먼저 기동하면 Docker DNS에서 broker 주소가 사라져 `KafkaConsumer` 생성자가 실패하고 소비 스레드가 영구 종료되는 문제를 발견했다. 세 서비스의 `InboxConsumerLoop.openKafka`가 정확한 `No resolvable bootstrap urls given in bootstrap.servers` 원인만 재시도하도록 수정했다. 잘못된 설정·인증/인가 오류·offset 안전 경계는 완화하지 않았다. consumer/metadata 생성 재시도→poll, 잘못된 설정 비재시도, 재시도 중 종료를 각 서비스에서 검증했다.
- 세 제품 이미지를 다시 빌드하고 동일 볼륨·topic/committed·소유권을 감사해 disabled bootstrap으로 재개했다. 새 이미지와 수정 전 원본은 `b/session3-product-fix.json`, `stack-session3-products.json`, 실행별 소스/probe 해시를 따른다. 실제 공동구매/결제 Outbox **10000ms/50**, DB pool maximum **5**, 관측 임계값·전달 주기를 유지했다.

### 보존한 B8 실패와 재개

첫 실행은 HALTED/DLT·committed 보류·실제 운영 요청 접수 후 수신 제품 강제 재기동 직후 Gateway 504로 중단됐다. 이때 위 consumer 생성 결함도 제품 로그에서 확인했다. Kafka 복구 후 수신 제품을 명시적으로 재기동해 같은 원본·요청을 완료했고, 그 복구를 새로운 시나리오 PASS로 세지 않았다.

수정 제품의 다음 실행에서는 bootstrap 재시도와 새 담당자의 실제 요청 완료를 확인했으나, 재기동 후 Gateway 운영 경로의 502/504가 100초 관찰 상한을 넘었다. 그 뒤 새 실행도 기존 Gateway 경로 상태 때문에 HALTED 조회가 같은 상한에 걸렸다. Gateway restart 후 동일 018 API의 200을 확인했다. 실행기는 재기동 직후 PENDING 저장 진행을 소유 DB에서 확인하고, Kafka 복구 후 Gateway 경로를 갱신한 다음 실제 API로 완료·이력을 조회하도록 고쳤다. 경로 장애의 응답은 통과로 합산하지 않는다.

`b/failed/B8-*`에 세 실패 case·원본·원장·복구 근거를 보존했다. 재개 대사 중 검증 Python을 두 번 종료해 수정 버전을 적용한 사실과 PID는 `b/session3-product-fix.json`, `b/harness-adjustment-20261203T1114.json`에 기록했다. 두 종료 모두 주입이 이미 원복된 대사 구간이며 B12 성공 근거가 아니다. 자식 Kafka 조회 JVM은 유한 조회 종료를 따르고 최종 종료 시 별도 감사한다.

실패 재개는 실제 Outbox와 원본 바이트가 일치하고 이번 run이 소유하는 `NotificationRequested`만, scoped trigger 제거를 확인한 뒤 실제 018 API로 기존 ID를 재처리한다. 기존 접수 요청이 있으면 그 요청을 완료한다. 무효 원본을 자동 종결하거나 결과 불명을 실패로 바꾸지 않는다. 이전 owner의 `INTERRUPTED` 실행은 보존하고 현재 owner의 `COMPLETED`만 허용한다. 이전 owner의 완료·열린 실행을 거부하는 회귀도 추가했다.

네 번째 원본의 재처리는 실제 완료됐지만 정상 ACTIVE 파티션을 보류 전용 `/partitions` 목록에서 찾던 도구가 `StopIteration`으로 중단됐다. 담당자는 소유 DB에서 조회하도록 고쳤고 `failure-before-continuation-*`에 이전 case를 보존했다. 완료된 재처리를 재주입하지 않고 동일 원본·요청·프로세스 신원·실행 이력을 확인한 뒤 무효 원본 단계로 이어가 **B8을 완료**했다. 최초 세 실패 디렉터리와 현재 case의 실패 이력은 모두 남는다.

### B8 — HALTED/DLT와 실제 018 운영 처리

실제 취소 알림의 일반 처리 실패는 다섯 번이며, DLT의 실제 partition/offset을 읽은 시점에도 원본 partition 2/offset **94**는 HALTED·committed≤94이고 정상 Inbox/업무 반영은 없었다. 다음 실제 원본은 뒤에 보류됐다. scoped trigger를 제거한 뒤 Kafka 중단 중 실제 Gateway 운영 POST로 요청을 저장하고 같은 키의 재요청이 같은 응답임을 확인했다. BUYER 403·비로그인 401도 확인했다.

수신 제품 SIGKILL 후 제품을 먼저 기동하고 Kafka를 복구했다. `new-process-before-kafka.json`의 container ID·StartedAt·PID·restart count가 완료 시점에도 같았다. 이전 owner `3585e854…`의 실행은 `INTERRUPTED`, 새 owner `be3b58fe…`만 `COMPLETED`이며 원래 요청의 `safe_offset=95`다. 원본 ID/바이트를 유지한 재처리와 다음 실제 원본의 1회 소비를 확인했다. Kafka의 실제 컨테이너 중단은 **13.526855초**로, B8의 운영 담당자 변경 구간이며 B5/B9의 120초 주입 근거로 세지 않는다.

그 뒤 정확히 `{"broken":true}`인 통제 원본을 같은 partition 2/offset **96**에 발행했다. 원본의 message/business ID 부재·정상 Inbox 부재와 실제 PG/업무 대사를 보존하고, 뒤의 실제 원본이 보류된 것을 확인했다. `invalidConfirmed=false` 요청은 거절됐고 근거를 채운 실제 종결 요청만 `SOURCE_TERMINATED`, `safe_offset=97`, disposition 1건으로 완료됐다. 원본 failure `6278f93b…`는 **UNRESOLVED**로 남고 정상 Inbox 성공 행은 만들지 않는다. 후속 실제 원본은 1회 소비됐다.

`b/B8/`의 `recoverable-halted-dlt.json`, `reprocessed-by-current-owner.json`, `bootstrap-retry-log.json`, `invalid-halted-dlt.json`, `invalid-following-blocked.json`, `termination-proof.json`, `terminated-with-disposition.json`, `operations-history.json`이 실제 근거다. 재처리 후와 종결 후 각각 30초 이상 두 안정 대사를 마쳤고 최종 `errors=[]`다. B8 종료까지 run 전체 공동구매 25·attempt 55·업무 receipt 276이며 실패 실행의 접수 작업도 포함한다.

### B9 첫 실행에서 발견한 producer 생성 분류 결함

Kafka 최소 중단과 독립 receipt는 관찰됐지만 전체 결제 완료 대기가 실패했다. PG 승인은 기존 키로 성공했고 확보는 HELD였으나, Kafka 중단 중 먼저 기동한 결제 제품의 새 producer 생성 실패가 Outbox 영구 오류로 분류돼 원본 결과 `e888c5f0…`가 SUSPENDED였다. 이를 성공으로 세지 않으며 `b/B9/failure-before-publication-fix.json`에 원본·기한·독립 PG 거래를 보존했다.

세 서비스의 `DeliveryFailure`가 정확한 bootstrap 주소 해석 불가만 `KAFKA_BOOTSTRAP_UNAVAILABLE`로 재시도하도록 수정했다. 잘못된 설정·인증·알 수 없는 Kafka 오류는 기존 영구 오류 정책을 유지한다. 관련 검사 11개(새 분류 회귀 9개+기존 공동구매 분류 2개)가 성공했고 XML은 `b/checks/publication-20261203T1137/`에 보존했다. 앞선 Java 234개에 기존 2개 반복을 더하지 않는다. 두 번째 수정 이미지 세 개를 다시 빌드했다.

실패 재개는 PG 성공 원장·실행 소유권·원본 바이트를 확인한 뒤 실제 018 `RESUME_OUTBOX`로 기존 결과 발행만 재개한다. 신규 승인이나 결과/수량을 SQL로 만들지 않는다. 업무 작업 재개 요청은 원본 재처리와 단계가 다르므로 대사도 ACCEPTED/CLAIMED/COMPLETED를 요구하며, SOURCE 요청에는 DB_APPLIED/OFFSET_CONFIRMED/RESUMED를 추가로 요구한다. 세 서비스의 운영 요청·실행·이력을 통합 snapshot에 포함했다.

실제 재개 요청 `5a15fb86…`는 `RETRY_SCHEDULED`로 완료됐고 동일 바이트의 원본이 SUSPENDED→PUBLISHED, 기존 PG operation/원장 각각 1건으로 업무 적용됐다. 이전 실행 전체를 안정 대사한 뒤 `b/failed/B9-*`에 보존하고 새 ID로 B9을 재실행했다. 실패 실행의 제품 exited 상태는 실행 중 137을 검사했으나 원본 inspect JSON은 저장하지 않았다. 인접 명령과 실제 StartedAt이 주는 중단 구간 1.016077~2.076014초는 `product-outage-measured-bounds.json`에 명시했으며 정확한 종료 시각을 복원했다고 주장하지 않는다. 새 실행기는 SIGKILL 직후의 State/FinishedAt 원본도 저장한다.

### B9 — Kafka 중단 중 결제 제품 종료·제품 우선 기동

새 attempt `ab7b7959…`의 PG 호출 전 marker와 커밋된 payment operation/POST 실행권을 확인하고 Kafka를 중단했다. 결제 제품 SIGKILL의 **exit 137·FinishedAt 원본**을 `forced-product-exit.json`에 저장했다. 제품의 실제 중단은 **1.530275초**, 제품을 먼저 기동한 뒤 Kafka가 여전히 exited임을 확인했다.

Kafka의 주입 유지 관찰은 **135.646695초**, 컨테이너 FinishedAt→StartedAt 기준 실제 중단은 **136.840139초**다. 그 중단 중 세 서비스의 독립 운영 firing receipt를 관찰했다. 실제 Outbox는 `KAFKA_BOOTSTRAP_UNAVAILABLE`의 RETRY_WAIT로 남았다. Kafka 복구 후 기존 POST 실행은 EXPIRED, 같은 키 LOOKUP 실행은 FINISHED이며 승인 operation/원장은 각각 1건이다. 원래 승인 기한이 같고 결과는 APPROVED/APPLIED로 반영됐다.

`same-product-through-recovery.json`은 제품 우선 기동부터 Kafka 복구·추가 신규 결제 명령 처리까지 동일 container ID·StartedAt·PID·restart count임을 확인한다. 신규 명령도 실제 처리됐고 전체 두 안정 대사 `errors=[]`로 B9을 완료했다. 핵심 근거는 `b/B9/`의 `durable-before-kill.json`, `product-first.json`, `producer-retry-during-outage.json`, `before-kafka-recovery.json`, `restored-kafka.json`, `same-key-recovered.json`, `new-command-after-recovery.json`, `reconciliation-final.json`이다.

### B10 — PG 성공·응답 유실과 업무 DB 저장 실패

독립된 새 결제 두 건을 실제 PG/제품 경계에서 검증했다. `success-before-save`는 PG의 실제 성공 응답 뒤 내부 save 호출 전 배리어에서 업무 DB를 중단했다. `response-timeout`은 PG 호출 전 배리어에서 첫 응답 지연 8000ms를 준비하고 업무 DB를 먼저 중단한 뒤 호출을 진행했다. 실제 제품 read timeout은 5000ms이며 PG 원장은 성공했지만 제품의 결과는 UNKNOWN이었다. 두 경우 모두 실제 `PaymentStore.save`의 **CannotCreateTransactionException**을 `*-actual-storage-failure.json`에 기록했다. 원장을 직접 갱신해 결과를 만들지 않았다.

| 경계 | 주입 유지 관찰 | 실제 DB FinishedAt→StartedAt | 기존 시도 복구 |
|---|---:|---:|---|
| PG 성공 응답 후 save | 120.288502초 | 121.523861초 | `f73ae4fd…`, POST/EXPIRED→LOOKUP/FINISHED |
| PG 성공·응답 timeout 후 save | 120.318684초 | 121.532006초 | `d2ee79a1…`, POST/EXPIRED→LOOKUP/FINISHED |

DB부터 복구했고 두 결제 모두 기존 PG operation ID·키·승인 기한을 유지해 APPROVED/APPLIED로 수렴했다. PG 승인과 원장은 각각 1건이며 확보 조기 해제·중복 거래·수량 중복은 없었다. 첫 경계의 안정 대사를 마친 뒤 두 번째 주입을 진행했고, 두 번째 대사 후 PG 관리 설정과 결제 probe를 기본 제품으로 원복했다. 최종 수동/전체 대사에서도 원복 후 원장을 다시 확인한다. 이후 실행기는 두 번째 안정 대사를 기본 제품 원복 뒤 수행하도록 순서를 명시했다.

실제 원본·독립 원장·관찰은 `b/B10/*-pre-state.json`, `*-external-committed-db-down.json`, `*-actual-storage-failure.json`, `*-db-outage.json`, `*-storage-failure-log.json`, `*-recovered.json`, 경계별 `*-reconciliation-final.json`이다. 각 DB의 복구 State는 진행 중 동일 `restored_state`를 PowerShell 보조 호출로 수집해 `*-postgres-recovered-state.json`에 보존했고 이후 실행기에 자동 연결했다. `stopped-postgres.json`의 첫 바이트도 `evidence-history/`에 남는다.

### B11 — 운영 수신기 중단과 실제 Alertmanager 재전달

운영 수신기를 먼저 내리고 Kafka도 중단한 뒤 실제 신규 결제를 접수했다. KafkaUnavailable 세 서비스의 실제 firing과 수신기 부재를 관찰했고 Alertmanager webhook 실패 counter가 증가했다. `alertmanager-failed-delivery-log.json`에는 실제 실패/재시도 로그 11줄이 남는다. 마지막 주기 snapshot 직후와 수신기 복구 사이에 terminal 실패 counter가 증가해, 이전 snapshot만으로 실패 수신을 부정하거나 firing을 전달 성공으로 세지 않는다. 재전달 시 저장한 metrics의 `webhook/reason=other` 누적 실패는 1이다.

| 중단 대상 | 실행기 관찰 구간 | 실제 FinishedAt→첫 StartedAt |
|---|---:|---:|
| Kafka | 163.602538초 | 164.793628초 |
| 운영 수신기 | 158.561412초(기동·ready 관찰 포함) | 153.716514초 |

수신기를 먼저 기동한 뒤 Kafka가 계속 exited인 구간에서 receipt **65**가 세 서비스의 firing을 수신했다. Kafka 복구 후 receipt **69**가 같은 fingerprint/startsAt의 논리 알림 3개를 resolved로 수신했다. 각각 실제 수신 시각은 2026-12-03 **21:06:28.299811 / 21:07:44.677679 KST**다. 주기·평가 임계값·group_wait·group_interval·repeat_interval은 바꾸지 않았다. 019의 기본 10분 repeat 근거를 재사용하며 이번의 HTTP 실패 재전달을 10분 repeat 재실행으로 세지 않는다.

[수신기 관찰 래퍼](../../scripts/verification020/receiver_probe.py)는 실제 제품 `Ledger.persist` 반환 직후 다른 SQLite 연결로 해당 receipt의 전체 커밋을 확인하고 fsync한 marker를 남긴다. 그 뒤에만 원래 handler가 ACK한다. 실제 수신 7건의 commit-before-ACK 읽기가 저장됐고, 위 Kafka firing/resolved receipt도 그 안에 있다. 제품 수신기의 요청·상태·HTTP 응답·SQLite 행·전달 주기를 바꾸거나 가짜 alert를 주입하지 않았다. 별도 bind mount/command는 원복했고 이후 기본 수신기와 업무 대사도 성공했다.

`b/B11/firing-receiver-down.json`·history, `firing-redelivered.json`, `receiver-recovered-state.json`, `resolved-commit-before-ack.json`, `reconciliation-final.json`이 실제 근거다. `restored-operations-alert-receiver.json`의 마지막 시작 시각은 관찰 래퍼를 기본 command로 되돌린 재생성 시각까지 포함하므로 연속 중단 시간으로 사용하지 않는다. 위 표는 별도로 저장한 **첫 복구 State**를 따른다.

### B12 — 통제된 전체 스택 down/up과 저장 보존

첫 B12 실행(`b/failed/B12-3aba40ad0a/`)은 down 전 안정 대사 구간에서 중단했다. 이 구간에는 B12 주입이 없었다. 저장 보존 비교기가 Saga driver가 매 poll마다 정상적으로 전진시키는 `group_purchases.saga_next_at`까지 비교하므로, 해당 필드만 비교에서 제외하도록 고친 뒤 검증 Python(PID 1716)을 종료하고 수정본을 다시 불러왔다. 사유와 직전 case는 `boundary-restart-audit.json`에 있다. 중단 case는 RUNNING 그대로 보존했고 `interrupted-recovery-final.json`의 30초 안정 대사 `errors=[]`를 확인한 뒤 새 업무 ID로 재실행했다. 다른 업무 필드·기한·`purchase_rounds` 등은 계속 비교하며, 회귀 `test_restart_preservation_excludes_only_the_saga_poll_clock`가 이를 고정한다. 이 종료와 세션 2의 비계획 Docker 엔진 종료는 B12 성공으로 세지 않는다.

재실행 B12의 실제 순서는 다음과 같다.

1. `before-down-reconciliation`으로 두 번의 안정 대사를 마쳤다.
2. `pre-down.json`에 named volume 8개, 운영 receipt 69건, `activation.json` SHA-256, Prometheus 과거 시점 질의 `sum(up{target_type="app"})`=8, 프로비저닝되지 않은 Grafana annotation(id 1)과 이미지·유효 환경을 저장했다.
3. `docker compose down --timeout 30`을 실행했다(21:12:21 KST). 프로젝트 컨테이너가 0개이고 volume 목록이 같음을 확인했다.
4. 모든 컨테이너가 내려간 상태에서 Prometheus/Alertmanager/Grafana volume 파일(20/2/1361개)을 읽기 전용 `--network none` 컨테이너로 두 번 해시했고, 두 해시는 같았다(`fully-down.json`).
5. 기존 `resume`으로 같은 프로젝트·볼륨·topic ID·committed·소유권을 감사하고 **bootstrap disabled**로 재기동했다. 최초 from-origin을 raw Compose에 다시 적용하거나 offset을 초기화하지 않았다.

down부터 기동 완료·snapshot까지 실제로 **165.317086초**가 걸렸다(`same-storage-after-up.json`). 재기동 뒤 다음 항목을 down 전과 비교했고 모두 같았다.

- 서비스별 이미지·유효 환경과 `activation.json` 바이트
- 세 DB의 Outbox/Inbox
- 공동구매 업무 테이블: `saga_next_at`만 제외
- PG 거래/원장과 업무 SQLite receipt
- 알림 delivery·source disposition·failure
- 세 서비스의 018 운영 요청·실행·이력
- Kafka 원본/committed, 앞선 운영 receipt 69건 전체
- 같은 과거 시점 Prometheus 질의 결과와 Grafana annotation 행

재기동 뒤 새 결제 `d48925c2…`가 PG 승인 1건(원장 sequence 101)으로 완료됐고 구매 수량은 paid 10/reserved 0/base 100이다(`new-work-after-up.json`). 이어서 두 번의 안정 대사가 `errors=[]`, `stableSeconds=30`으로 끝났다.

### 세션 3 최종 대사와 감사

`audit-faults`로 B1~B12의 저장 경계·중단 시간·최종 계약을 읽기 전용으로 다시 판정했다. 결과는 `b/evidence-review.json`의 `errors=[]`이며 A 원본 3개(첫/최종 대사·negative-contracts)의 바이트도 그대로였다. 이 명령은 `b/final-manifest.json`(completed A·B1~B12, nextSession `4/C-measurement`)과 `b/state.json`도 갱신했고, 이전 바이트는 `evidence-history/b/`에 먼저 보존했다.

실행 전체는 다음과 같다. 실패한 B5/B7/B8/B9/B12 시도에서 접수·복구한 업무도 포함하며 삭제하지 않았다.

- 공동구매 **31개**, 결제 시도 **62개**
- PG **69개**(승인 62/전액 환불 7), 같은 종류·업무 ID의 PG 중복 0
- SQLite 업무 receipt **348개**

초과 확보·중복 승인/환불·수량 이중 반영은 **0건**이다. 세 서비스의 미완료·HELD·Outbox 적체도 0이고, Inbox 파티션 9개는 모두 ACTIVE다. 알림 failure 5건은 모두 DLT_STORED이며 그중 4건이 RECOVERED다. B8의 통제 무효 원본(offset 96) 1건만 의도대로 **UNRESOLVED**와 disposition 1건으로 남는다. 운영 요청은 알림 5건과 결제 1건이며 모두 COMPLETED다. 의도한 미신청 참여와 모집/결제 회차 잔류(PAYMENT_OPEN 18·RECRUITING 8)는 접수한 작업의 미완료와 구분한다.

| 토픽 | Outbox / Kafka 물리 원본 / Inbox | 최종 committed=end (partition 0/1/2) |
|---|---|---|
| gp.payment.commands.v1 | 72 / 73 / 72 | 28 / 20 / 25 |
| gp.payment.results.v1 | 75 / 77 / 75 | 28 / 22 / 27 |
| gp.notification.requests.v1 | 348 / 349 / 348 | 99 / 128 / 122 |

Kafka 물리 원본이 Outbox보다 많은 것은 재전송 물리 중복과, 알림 topic의 경우 B8 통제 무효 원본 1건 때문이다. 이 원본들은 Inbox 중복이나 업무 이중 반영으로 이어지지 않았다.

| 시나리오 | 주입 유지 관찰 | 실제 컨테이너 중단(FinishedAt→StartedAt) |
|---|---:|---:|
| B8 Kafka(운영 담당자 변경 구간) | — | 13.526855초 |
| B9 Kafka | 135.646695초 | 136.840139초 |
| B10 DB(save 전 / timeout 후) | 120.288502 / 120.318684초 | 121.523861 / 121.532006초 |
| B11 Kafka / 운영 수신기 | 163.602538 / 158.561412초 | 164.793628 / 153.716514초 |
| B12 전체 down→ready·snapshot | 165.317086초 | — |

B5의 Kafka 중단 140.72초는 최소 120초 유지 뒤 receipt까지 관찰한 값이다. 정확히 120초 안에 전달에 성공했다는 근거가 아니다. 이번 세션에서도 제품 Outbox 주기(10000ms/50)·DB pool 5·관측 임계값·Alertmanager 주기를 줄이지 않았다.

`stop`은 2026-12-03 21:19:39 KST에 성공했다. 프로젝트 컨테이너 0개, named volume 8개와 시작 전 249개 volume을 보존했고 `b/active-fault.json`은 services=[]/controlsArmed=false다. 종료 후 Gradle daemon을 멈췄다. `b/termination-audit-session3.json`에는 호스트 Java 0·감사 자신 외 Python 0·control 해제가 기록돼 있다.

### PowerShell 실제 명령 — 진행 기록

```powershell
Set-Location 'C:\Users\권민혁\Desktop\공부\개인프로젝트\group-purchase'
python scripts/check-system.py resume --run a-20261203
.\gradlew.bat :group-purchase-service:test :payment-service:test :notification-service:test --tests '*InboxBootstrapRetryTests' :group-purchase-service:systemProbeJar :payment-service:systemProbeJar :notification-service:notificationProbeJar :group-purchase-service:bootJar :payment-service:bootJar :notification-service:bootJar --no-daemon
docker compose -p group-purchase-020-a-20261203 -f compose.yml -f infrastructure/verification/compose-020.yml build group-purchase-service payment-service notification-service
.\gradlew.bat :group-purchase-service:verifySystemProbeIsolation :payment-service:verifySystemProbeIsolation :group-purchase-service:verifyKafkaIsolation :group-purchase-service:verifyOperationsIsolation :payment-service:verifyPaymentIsolation :notification-service:verifyNotificationIsolation --no-daemon
.\gradlew.bat :group-purchase-service:test --tests '*KafkaPublicationFailureTests' --tests '*DeliveryFailureTests' :payment-service:test --tests '*KafkaPublicationFailureTests' :notification-service:test --tests '*KafkaPublicationFailureTests' :group-purchase-service:systemProbeJar :payment-service:systemProbeJar :notification-service:notificationProbeJar --no-daemon
python -m unittest discover -s scripts -p test_system_verification.py -q
python -m unittest discover -s scripts -p 'test_ci_*.py' -q
python -m unittest discover -s infrastructure/operations-alert-receiver -p test_receiver.py -q
docker compose -p group-purchase-020-ci -f compose.yml -f infrastructure/verification/compose-020.yml config --quiet
python scripts/check-system.py faults --run a-20261203 --scenario B8
python scripts/check-system.py faults --run a-20261203 --scenario B8 --retry-failed
python scripts/check-system.py faults --run a-20261203
python scripts/check-system.py faults --run a-20261203 --retry-failed
# 사용량 제한으로 대화가 끊긴 뒤(B12 PASS 직후) 새 세션에서 이어 실행
python -m unittest discover -s scripts -p test_system_verification.py -q   # 50개 OK
python scripts/check-system.py audit-faults --run a-20261203              # B1..B12 audited
python scripts/check-system.py stop --run a-20261203
.\gradlew.bat --stop
```

같은 `--retry-failed`를 수정·복구 후 여러 번 호출했으며 정확한 실행 시각과 하위 명령은 `execution-faults-*`, `commands.jsonl`, case·실패 디렉터리를 따른다. Gradle의 위 `--tests`는 마지막 알림 test task에 적용돼 공동구매/결제는 전체를 실행했다. 결과 234개는 XML 기준이며 반복 호출을 더하지 않는다. 수동 복구의 `docker compose ... restart notification-service`, `docker compose ... restart api-gateway`도 실제 실행했고 위 실패와 구분한다.

### 세션 3 PowerShell 직접 테스트와 중단/복구

준비·포트·secret·JDK/Python/Docker 요구는 세션 1과 같다. 아래 기존 run의 감사·대사·종료 조합은 AI가 PowerShell/Bash에서 실제로 실행했다. 완료된 `a-20261203`에 `faults`를 다시 호출하면 B1~B12 모두 `REUSE`로 끝나며, 새 장애 성공으로 세지 않는다.

```powershell
Set-Location 'C:\Users\권민혁\Desktop\공부\개인프로젝트\group-purchase'
python -m unittest discover -s scripts -p test_system_verification.py -v   # Ran 50 tests ... OK
python scripts/check-system.py resume --run a-20261203                      # 볼륨/topic/committed/소유권 감사, bootstrap disabled
python scripts/check-system.py audit-faults --run a-20261203                 # PASS B1..B12 saved boundaries ...
$verificationState = Get-Content '.tmp/020/a-20261203/b/state.json' -Raw | ConvertFrom-Json
$verificationState.nextSession                                              # 4/C-measurement
Get-Content (Join-Path '.tmp/020/a-20261203' $verificationState.lastReconciliation) -Raw | ConvertFrom-Json | Select-Object errors,stableSeconds   # {} / 30
Get-Content '.tmp/020/a-20261203/b/evidence-review.json' -Raw | ConvertFrom-Json | Select-Object -ExpandProperty checks   # B1..B12 13줄
foreach ($s in 8..12) { (Get-Content ".tmp/020/a-20261203/b/B$s/case.json" -Raw | ConvertFrom-Json).state }          # PASS x5
# 018 운영 API 권한 경계: 비로그인 401
try { Invoke-WebRequest 'http://127.0.0.1:20000/api/operations/notification/partitions' } catch { [int]$_.Exception.Response.StatusCode }   # 401
python scripts/check-system.py stop --run a-20261203
docker volume ls --filter name=group-purchase-020-a-20261203 -q | Measure-Object | Select-Object Count   # 8
```

정상이면 각 명령이 exit code 0으로 끝나고 마지막 줄이 `PASS ...`다. `audit-faults`의 대표 실패는 다음과 같다.

- 미완료 case가 있으면 `B8..B12 incomplete; audit cannot grant PASS`로 실패한다.
- 최신 대사 계약이 깨지면 `Current final snapshot/manifest contract failed`로 실패한다.
- A 원본 바이트가 바뀌었으면 `A original evidence overwritten`으로 실패한다.

`resume` 전 스택이 down이면 운영 API 호출은 연결 거부가 정상이다.

B8~B12를 새로 재현하려면 별도 새 run에서 A를 완료한 뒤 시나리오를 고른다. B는 주입·관찰·안정 대사를 포함해 시나리오마다 수 분~십여 분, 전체는 1시간 이상 걸릴 수 있다. 세션 1~3에서 실제로 실행한 run은 `a-20261203` 하나이며, 사용자용 새 run 조합 자체는 미검증 절차다.

```powershell
$verificationRun = 'user-b-' + (Get-Date -Format 'yyyyMMdd-HHmmss')
python scripts/check-system.py prepare --run $verificationRun --build
python scripts/check-system.py activate --run $verificationRun
python scripts/check-system.py functional --run $verificationRun
python scripts/check-system.py faults --run $verificationRun --scenario B8   # B9..B12도 개별 선택 가능
python scripts/check-system.py audit-faults --run $verificationRun          # B1..B12가 모두 PASS여야 B12 감사까지 통과
python scripts/check-system.py stop --run $verificationRun
```

중단과 복구 방법은 다음과 같다. 세션 2와 같은 명령이다. B12가 전체 down 상태에서 중단되면 `active-fault.json`의 `fullStackDown=true`를 보고 `finally`/`recover-faults`가 `resume`으로 스택을 다시 올린 뒤 대사한다. 이 down 중 중단 경로는 코드 경로로만 있고 이번에 실제로 실행하지 않았다. 실제로 실행한 B12 중단은 down 전 경계뿐이다.

```powershell
# Ctrl+C/실패 뒤 같은 run: 주입 원복·대사만 수행하며 중단 시나리오를 통과시키지 않음
python scripts/check-system.py recover-faults --run a-20261203
# 원인 수정 뒤: 실패 case를 b/failed/에 보존하고 새 업무 ID로 재시도
python scripts/check-system.py faults --run a-20261203 --retry-failed
# Python 강제 종료 뒤: control 해제와 프로젝트 down. named volume은 보존
python scripts/check-system.py stop --run a-20261203
```

`down -v`, prune, offset reset, 실패/업무 원장 삭제는 제공하지 않는다. 활성화 manifest의 from-origin을 raw Compose에 붙이지 않는다.

<a id="session-3-handoff"></a>

### 최종 세션 3 인계

**세션 1/A, 세션 2/B1~B7, 세션 3/B8~B12가 완료됐고 전체 020은 구현 중이다.** 다음은 **세션 4/k6·대량 fixture·6셀 측정**이다.

| 항목 | 값 |
|---|---|
| 실행 | `a-20261203` |
| 프로젝트 | `group-purchase-020-a-20261203` |
| 증거 | `.tmp/020/a-20261203/` |
| 실행·활성화 manifest | `manifest.json`, `activation.json`(최초 from-origin, 재적용 금지) |
| 최신 상태 | `b/final-manifest.json`(stack=down), `b/state.json`(nextSession `4/C-measurement`), `b/evidence-review.json` |
| 최신 대사 | `b/B12/reconciliation-final.json` |
| 종료 감사 | `stopped.json`, `b/termination-audit-session3.json` |
| 실패 보존 | `b/failed/`의 B5·B7·B8×3·B9·B12 |

세션 3 종료 상태는 다음과 같다. 스택은 down이고 named volume 8개를 보존했다. 활성 주입·proxy·barrier control·자식 JVM·Gradle daemon은 없다.

의도한 보류와 잔여는 다음과 같다.

- B8 통제 무효 원본의 failure는 UNRESOLVED이고 disposition 1건이 남는다.
- 미신청 참여와 PAYMENT_OPEN·RECRUITING 회차가 남는다.
- 위 두 항목은 접수 작업의 미완료가 아니다.
- 제품 수정(`InboxConsumerLoop` bootstrap 재시도, `DeliveryFailure` bootstrap 분류)과 검증 스크립트를 포함한 모든 변경은 세션 3 종료 후 `feat/full-system-verification-a`에 커밋했다(`254250e`). push/PR은 수행하지 않았다.

**세션 4 착수점**

1. 최신 PR/main/head CI와 로컬 변경을 확인한다.
2. `python scripts/check-system.py resume --run a-20261203`로 감사·재개한다.
3. [계획의 세션 4 범위](plan/020-full-system-verification.md#session-split)에 따라 k6·120명 대량 fixture·분산/집중 2/5/10 RPS 6셀 측정을 새 ID로 추가한다. A/B를 재주입하거나 원장·offset·볼륨을 초기화하지 않는다.

성능 개선·동일 조건 재검증·최종 정리는 세션 5로 남긴다. 외부 통지·HA·사용자 새 run 조합은 전수 검증으로 표시하지 않는다.


<a id="session-4"></a>

## 세션 4 — C 측정: k6 분산/집중 6셀·최종 대사·병목 분석

2026-12-03 KST. **세션 4 완료(6셀 유효 측정·최종 대사 통과), 전체 020은 구현 중**이다. 세션 3 종료 커밋 `ff22ff1`(main `1d34020` 위 2커밋)과 기존 스택·볼륨을 그대로 이어받았다. 원격 PR/main CI는 착수 시점에 다시 조회하지 않았다. 세션 5 진행 중(2026-12-04 KST)에 PR #20 merged, main `1d34020` [CI 성공](https://github.com/y0y00700/group-purchase/actions/runs/46904292434), 로컬 브랜치 미push 상태를 확인했다. 기준 측정 중에는 제품 코드·설정을 바꾸지 않았다.

### 구현

- [k6 결제 접수 스크립트](../../scripts/k6/payment-admission.js)
  - `grafana/k6:2.3.0` 이미지를 프로젝트 네트워크에서 `--cpus 2`로 실행하고 `http://api-gateway:8000`에 요청한다.
  - 준비 운동 2분과 측정 5분은 별도 `constant-arrival-rate` scenario·cohort다. `preAllocatedVUs=maxVUs=100`, HTTP timeout 5초다.
  - iteration 하나는 미리 배정한 서로 다른 참여에 결제 접수 POST를 한 번만 보낸다. 재시도·sleep·결과 대기는 없다.
  - 응답 계약: 202, `Location`=`detailPath`, `Cache-Control: no-store`, attempt 상세 경로.
  - 측정 cohort threshold: p95<500ms, 예상 밖 오류<1%, `dropped_iterations==0`.
  - URL 태그는 고정 이름으로 바꿔 동적 ID가 메트릭 라벨이 되지 않게 한다.
  - 원장 줄에는 순번·cohort·상태·시각만 남긴다. cookie·CSRF·계정은 남기지 않는다.
- [부하 실행기](../../scripts/verification020/load.py)(`check-system.py load`)
  - 준비: 구매자 120명과 판매자 1명의 계정 풀을 쓴다. 셀마다 새 공동구매를 만들고 120%를 모집한 뒤 결제 회차를 열고 준비 안내 배출까지 마친다. 이어서 조용한 상태(Outbox·미완료 0, offset committed=end)를 확인한 뒤 k6를 시작한다.
  - 측정 중 상태 관찰은 15초 고정 주기다. SQL 적체, `docker stats`, Prometheus Hikari·CPU·heap·HTTP p95를 기록한다.
  - 결제 결과 관찰자도 함께 돈다. 대상별 2초 이상, 전체 20rps 이하이며 가장 오래 읽지 않은 대상을 먼저 읽는다.
  - 유입이 끝나면 drain을 기다린다. 상한은 15분이고, 넘으면 잔여를 저장한 뒤 최대 60분을 더 관찰한다. 30초 간격의 두 대사가 일치하면 종결한다.
- 시간 측정
  - 완료 시간은 DB의 `accepted_at → result_applied_at`이다.
  - 접수 지연은 k6 원장에서 잰다.
- 판정은 유효성을 먼저 본다. 발행=계획, 중복·누락·고갈 0, dropped 0이면 유효하다.

  | 셀 | 판정 |
  |---|---|
  | 기준 2RPS | MET / NOT_MET |
  | 증가 부하 | 불변식·drain 결과에 따라 INVARIANTS_HELD / INVARIANT_OR_DRAIN_FAILURE |
  | 무효 | INVALID_LOAD |

- [대사기](../../scripts/verification020/reconcile.py): 응답이 유실된 접수는 같은 멱등 키 조회로 확인한다(`RESOLVED`). 이 접수를 202와 같은 접수로 인정한다.
- [실행기 진입점](../../scripts/verification020/runtime.py)
  - `load --cell/--retry-failed/--improved`를 추가했다.
  - 실행 소스 해시에 k6 스크립트를 넣었다.
  - Kafka metadata 읽기 상한을 20→90초로 늘렸다. 읽기가 불완전하면 여전히 실패한다.
- Python 회귀를 50→**62개**로 늘렸다(RESOLVED 대사 2, 부하 판정·경계 iteration·분포·오류 분류).
- 계정·fixture 비밀은 Git 제외 `.tmp`의 `c/accounts.local.json`, `c/<cell>/k6-fixture.local.json`에만 둔다.

### 셀 설계

| 유입 | 요청(2분+5분) | 분산 | 집중 |
|---|---:|---|---|
| 2 RPS | 840 | 공동구매 20개 × 기준 50(모집 60) | 1개 × 기준 1000(모집 1200) |
| 5 RPS | 2100 | 20 × 120(144) | 1 × 2400(2880) |
| 10 RPS | 4200 | 20 × 240(288) | 1 × 4800(5760) |

- 수량 1, 단가 1000원이다. 구매자 한도는 기준의 1/10이다.
- 분산 셀은 공동구매를 라운드로빈으로 배정한다.
- 모든 셀이 새 업무 ID를 쓰고, A/B 원본을 다시 주입하지 않는다.

### 사전 점검과 실행기 보정

- **`pre` 셀**(10RPS·공동구매 1개·기준 400·10초+20초)
  - 결과: 발행 300/300, 중복·누락 0, 오류 0, 완료 p95 40.4초.
  - k6 2.3.0은 scenario 종료 경계에서 iteration 1개를 더 시작한다. 당시 분류로는 exhausted=2가 되어 `INVALID_LOAD`로 보존했다.
  - 이 iteration은 요청을 보내지 않는다. 이후 `beyondPlanUnsent`로 실제 고갈과 분리하고 회귀를 추가했다. 기존 `pre` 결과는 재판정하지 않았다.
- **조용한 상태 확인 결함**: 첫 시도는 committed를 end 행에서 읽어 항상 실패했다. 계정·업무 데이터를 만들기 전에 중단했고(`c/harness-adjustment-precheck-1.json`), committed 행을 읽도록 고쳤다.
- **그 밖의 보정**
  - k6 계약의 `detailPath` 기대값을 참여 경로에서 attempt 경로로 고쳤다.
  - 관찰자가 대상을 건너뛸 때마다 sleep해 지연 p95가 46초였다. 이를 고쳤다.
  - 15초 관찰 주기가 약 23초로 밀렸다. 고정 주기로 고쳤다.
  - 계정 121개 생성에 962.8초가 걸렸다(`c/accounts-cost.json`).
- **dist-10 종료 단계 실패**
  - 원인: attempt UUID 4,200개를 psql 인자 하나로 넘겨 128KiB를 넘었다(exit 126, `failure-load-20261203T145938.json`).
  - 측정·drain 결과는 이미 저장돼 있었다. 공동구매 ID로 조회하도록 고친 뒤, `DRAINED` 상태에서 종료 단계만 이어서 완료했다.

<a id="finding-round-open-504"></a>

### 발견: 대규모 결제 회차 개시가 Gateway 5초를 넘음 (한계로 문서화, 2026-12-04 합의)

- **현상**: conc-10 준비에서 5,760번째 참여 요청이 **Gateway 504**(5,109ms)를 받았다. 서버는 이미 커밋했다.
  - 회차 PAYMENT_OPEN, 참여 5,760, PAYMENT_OPENED 안내 5,760건이 모두 생성됐다.
  - 근거: `c/finding-round-open-504.json`, `c/conc-10-prep-gateway-504.log`.
- **원인**: [JdbcSaga](../../services/group-purchase-service/src/main/java/com/example/grouppurchase/saga/infrastructure/JdbcSaga.java)가 마지막 참여 요청 트랜잭션 안에서 회차를 열며 모든 안내와 Outbox 행을 쓴다. Gateway `response-timeout`은 5초(`config-repo/api-gateway.yml`)다.
- **영향**: 데이터 불변식은 깨지지 않았다. 같은 멱등 키로 다시 요청하면 커밋된 원본을 돌려준다.
- **실행기 대응**
  - fixture `call()`이 502/503/504를 같은 멱등 키로 재시도하고, 각 재시도를 `c/fixture-retries/`에 남긴다.
  - 실패한 준비는 drain·대사 후 `c/failed/conc-10-8057a12bd2`에 보존했다. 새 ID로 다시 측정했다.
  - 재측정 준비에서도 504가 한 번 재발했고 재시도로 처리됐다(15:27:24Z).
- **대안**
  - (a) 회차 개시 안내를 요청 밖의 내구성 작업으로 나눠 배치 생성한다.
  - (b) Gateway timeout을 늘린다. 문제를 숨길 뿐이다.
  - (c) 한계로 문서화한다.
- (a)는 Saga가 안내를 원자적으로 만드는 시점을 바꾸는 정책 변경이다. 사용자 합의 전에는 구현하지 않는다.
- **결정(2026-12-04 사용자 합의): (c) 한계로 문서화한다.** 제품 코드와 Gateway 설정은 바꾸지 않는다.
  - 근거: 데이터 불변식은 유지되고, 같은 멱등 키 재요청이 커밋된 원본을 돌려준다. 실제 504는 회차 하나에 참여 5,760건을 모은 conc-10·i-conc-10 준비에서만 났다(`c/fixture-retries/`의 504 기록 2건과 최초 실패 1건). 회차당 최대 2,880건인 5RPS 집중 셀과 회차당 288건인 dist-10에서는 나지 않았다. 같은 디렉터리의 503 4건은 i-dist-2 재개 직후 Eureka 캐시 문제다.
  - 남은 한계: 모집 목표를 채우는 마지막 참여 요청이 회차 개시 안내·Outbox 행을 모두 같은 트랜잭션에서 쓰므로, 참여 수에 비례해 응답이 길어진다. 대규모 회차에서는 클라이언트가 504를 받고 같은 키로 다시 요청해야 한다.
  - (a) 비동기 배치는 Saga 안내 원자성 시점을 바꾸는 별도 설계 변경으로 남긴다. 020 범위에서 구현하지 않는다.

### 측정 결과(제품 기본값: Outbox 10000ms/50, DB pool 5)

모든 셀이 유효하다.

- 발행=계획이고 중복·누락·고갈·`dropped_iterations`는 0이다.
- 예상 밖 오류·미완료·대사 오류도 0이다(30초 안정).
- 응답 유실(RESOLVED)과 업무 거절도 0이다.
- 경계 iteration은 셀마다 2개이며 요청을 보내지 않았다.

| 셀 | 판정 | 접수 p50/p95/p99 ms | 완료 p50/p95/p99/max 초 | drain 초 | 준비 초(안내 배출) |
|---|---|---|---|---:|---|
| dist-2 | **MET** | 17.7 / 22.6 / 26.8 | 7.3 / 11.8 / 14.1 / 15.8 | 24.1 | 295.3 (285.3) |
| conc-2 | **MET** | 17.2 / 22.9 / 28.8 | 10.1 / 14.4 / 14.8 / 14.9 | 24.1 | 273.0 |
| dist-5 | INVARIANTS_HELD | 16.9 / 23.2 / 29.4 | 29.6 / 39.5 / 41.7 / 43.3 | 40.6 | 657.7 |
| conc-5 | INVARIANTS_HELD | 17.0 / 22.9 / 29.8 | 27.3 / 37.0 / 39.2 / 40.6 | 40.5 | 658.9 |
| dist-10 | INVARIANTS_HELD | 17.3 / 25.8 / 33.8 | 330.6 / 488.9 / 501.9 / 509.5 | 526.9 | 1313.7 (1263.5) |
| conc-10 | INVARIANTS_HELD | 16.8 / 23.7 / 30.8 | 328.6 / 490.2 / 504.6 / 506.8 | 510.7 | 1336.2 (1283.0) |

- **기준 2RPS** 두 셀은 접수 p95<500ms, 오류<1%, 완료 p95≤120초, 불변식 0을 모두 충족했다.
- **5RPS**는 완료 p95가 120초 안이다.
- **10RPS**는 접수는 빠르지만 완료 p95가 약 490초로 포화된다. 증가 부하는 목표 통과를 강제하지 않는다.
- **관찰자 지연**: 10RPS 결과 관찰자는 20rps 상한에 걸려 관찰 지연 p95가 77.6/83.2초였다. 완료 시간은 관찰자가 아닌 DB 시각으로 재므로 판정에는 영향이 없다.
- **누적 대사**(conc-10 후): 공동구매 96, 결제 시도 14,642, receipt 26,268, PG 14,649. 초과 확보·중복 승인/환불·수량 이중 반영은 0이다.

### 병목 분석

[`analyze_load.py`](../../scripts/verification020/analyze_load.py)는 저장된 관찰만 읽어 `c/bottleneck-analysis.json`을 만든다.

| 셀 | GP Outbox 최고 | 유입 중 증가/s | 이후 감소/s | 결제 Outbox 최고 | Hikari 대기 최고 | CPU 중앙값 postgres / GP / gateway / kafka % |
|---|---:|---:|---:|---:|---:|---|
| dist-5 | 133 | 0.26 | 0.87 | 72 | 0 | 21.4 / 9.7 / 7.4 / 5.2 |
| conc-5 | 159 | 0.29 | 3.48 | 50 | 0 | 17.4 / 10.7 / 7.3 / 5.9 |
| dist-10 | 2253 | 5.41 | 4.53 | 50 | 0 | 22.2 / 13.3 / 9.2 / 3.4 |
| conc-10 | 2276 | 5.41 | 4.58 | 53 | 0 | 28.6 / 11.3 / 8.9 / 2.1 |

결론: **자원이 아니라 고정 지연·고정 묶음 Outbox 주기가 완료 시간의 병목**이다.

- **Outbox 적체**
  - 10RPS에서 공동구매 Outbox 대기가 유입 내내 초당 약 5.4건 늘었다.
  - 결제 하나가 명령 1건과 안내 등 여러 메시지를 만든다. 반면 Outbox 작업자는 `scheduleWithFixedDelay(10000ms)`마다 최대 50건만 발행한다(이론 상한 약 4.9건/s).
  - 미완료 attempt 수가 GP Outbox 대기와 거의 같았다.
- **결제 Outbox**는 50 근처에 머물렀다. 같은 구조의 영향을 받지만 공동구매 쪽이 먼저 포화된다.
- **자원**
  - DB 연결 대기(Hikari pending)는 0이다.
  - CPU 중앙값은 모두 30% 미만이다. Kafka CPU 최대 약 195%는 일시적인 spike다.
  - JVM 메모리는 서비스당 약 400~500MiB다(VM 7.658GiB).
- 같은 이유로 대량 준비의 안내 배출도 길다(dist-10 1263초).
- **대안**
  - poll 주기 단축: 제품 기본값을 바꾼다.
  - 묶음 상한 상향: 설정 검증 상한이 50이다.
  - **drain continuation**: 한 묶음이 가득 차면 다음 지연을 기다리지 않고 이어서 발행한다. 기본값은 유지된다.
  - 이벤트 기반 깨우기.
- 세션 5에서 drain continuation을 적용한다.

### 증거 위치

| 항목 | 위치 |
|---|---|
| 셀별 판정·nextSession | `c/state.json` |
| 셀 원본 | `c/<cell>/`: `case.json`, `result.json`, `k6-ledger.jsonl`, `k6-raw.json.gz`, `k6-summary.json`, `observations.jsonl`, `result-observations.jsonl`, `reconciliation-*` |
| 접수 원장·이미지 | `admissions.jsonl`, `images-C-<cell>.json` |
| 실패·재시도 | `c/failed/`, `c/fixture-retries/` |
| 로그 | `c-pre.log`, `c-cells.log`, `c-cells-2.log`, `c-conc10.log` |
| 실행 소스 해시 | `execution-load-*.json` |

### 세션 4 PowerShell 실제 명령

```powershell
Set-Location 'C:\Users\권민혁\Desktop\공부\개인프로젝트\group-purchase'
python scripts/check-system.py resume --run a-20261203
python -m unittest discover -s scripts -p test_system_verification.py -q    # 최종 62개 OK
python -u scripts/check-system.py load --run a-20261203 --cell pre          # 첫 시도: 조용한 상태 확인 결함으로 중단(데이터 없음)
python -u scripts/check-system.py load --run a-20261203                     # dist-2..conc-5 PASS, dist-10 종료 단계 exit 126
python -u scripts/check-system.py load --run a-20261203 --retry-failed      # dist-10 DRAINED→종료 PASS, conc-10 준비 504
python -u scripts/check-system.py load --run a-20261203 --cell conc-10 --retry-failed   # 실패 준비 보존 후 새 ID PASS
python scripts/verification020/analyze_load.py .tmp/020/a-20261203 --save
```

실행기 보정 사이의 재실행 시각과 하위 명령은 `commands.jsonl`과 `execution-load-*`를 따른다.

<a id="session-4-handoff"></a>

### 세션 4 인계

6셀 기준 측정이 끝났다(`c/state.json` nextSession `5/improve-and-final`). 세션 5에서 이어서 진행한다.

- 남은 작업: Outbox 병목 개선, 같은 조건 6셀 재측정, 영향받는 장애 경로 재검증.
- 열린 항목: 회차 개시 504는 합의가 필요하다.


<a id="session-5"></a>

## 세션 5 — Outbox 개선·동일 조건 6셀·장애 경로 재검증과 최종 정리

2026-12-04 KST. **세션 5 완료.** Outbox 개선, 같은 조건의 6셀 재측정, 영향받는 장애 경로 B1/B5/B9의 새 run 재검증, 회차 개시 504의 처리 합의를 마쳤다. 중간에 사용자 요청(RAM 확보)으로 한 번 스택을 내렸고, 이어진 대화에서 남은 작업을 진행했다. 사용자 직접 작성은 020 기존 합의대로 계속 제외한다.

### 제품 개선: 가득 찬 묶음 뒤 이어 발행(drain continuation)

- **변경 파일**
  - [공동구매 OutboxConfiguration](../../services/group-purchase-service/src/main/java/com/example/grouppurchase/config/OutboxConfiguration.java)
  - [결제 OutboxConfiguration](../../services/payment-service/src/main/java/com/example/payment/config/OutboxConfiguration.java)
- **동작**: 작업자는 `scheduleWithFixedDelay(pollMs)`마다 `drainRounds`를 호출한다. 한 묶음이 최대치(50)로 가득 찼으면 다음 지연을 기다리지 않고 바로 다음 묶음을 처리한다. 묶음이 비었거나 덜 찼을 때, 종료 중일 때, 인터럽트되었을 때 멈춘다.
- **유지한 것**: poll 주기 10000ms, 묶음 50, budget, DB pool 5와 발행·재시도·실패 분류 로직은 그대로다.
- 두 [OutboxPublisher](../../services/group-purchase-service/src/main/java/com/example/grouppurchase/outbox/infrastructure/OutboxPublisher.java)에 기존 종료 플래그를 읽는 `stopping()`만 추가했다.
- **회귀 테스트**: 두 서비스의 `OutboxWorkerDrainTests` 각 4개.
  - 가득 찬 묶음은 덜 찬 묶음까지 이어진다.
  - 첫 묶음이 비었거나 덜 찼으면 1회만 처리한다.
  - 종료 중이면 이어서 처리하지 않는다.
  - 인터럽트되면 이어서 처리하지 않는다.

### 검증

| 검사 | 결과 |
|---|---|
| Gradle 전체 테스트 (`:group-purchase-service:test :payment-service:test`) | 공동구매 **173개**, 결제 **72개** 통과(실패·skip 0). XML 보존: `c/checks/java-improve/` |
| bootJar·system probe JAR, 제품/probe·Kafka·운영·결제 격리 검사 | 성공 |
| Python 회귀 | 62개 OK |
| CI 도구 회귀 | 11개 통과, skip 1 |

- **이미지 재빌드**: 공동구매·결제 이미지만 다시 빌드했다.
  - 이전: GP `3ff0b710…`, 결제 `2b67ed75…`
  - 이후: GP `fab52747…`, 결제 `9c5cc922…`
  - 기록: `c/images-before-improve.txt`, `c/images-after-improve.txt`
  - `resume`은 같은 볼륨·topic·committed·소유권 감사 후 disabled bootstrap으로 통과했다.
- **실행기 보정**(`c/harness-adjustment-improve-1.json`, 제품 변경 없음)
  - 현상: 재개 직후 첫 `i-dist-2` 준비에서 공동구매 등록이 Gateway 503을 4회 받았다. Gateway 로그는 `No servers available for service: group-purchase`였다.
  - 원인: 재생성한 제품이 Gateway의 Eureka 캐시에 아직 반영되지 않았다. 업무 행은 만들어지지 않았다.
  - 조치: `resume`과 `load`가 Gateway 경유 `/api/group-purchases/ping` 200을 최대 100초 기다리게 했다.
  - 중단된 case는 `c/failed/i-dist-2-bce71f3990`에 보존하고 새 ID로 재측정했다.

### 개선 전후 비교(같은 셀 설계·같은 제품 기본값)

개선 6셀은 모두 유효하다.

- 발행=계획이고 중복·누락·고갈·dropped는 0이다.
- 예상 밖 오류와 미완료도 0이다.
- 대사 오류 0이며 30초 안정 상태를 확인했다.

| 셀 | 판정 | 접수 p95 ms | 완료 p50/p95/max 초 | drain 초 | 준비 초 | GP Outbox 최고 |
|---|---|---|---|---:|---:|---:|
| dist-2 → i-dist-2 | MET → MET | 22.6 → 23.2 | 7.3/11.8/15.8 → 8.8/13.3/13.9 | 24.1 → 24.4 | 295.3 → 152.4 | 20 → 19 |
| conc-2 → i-conc-2 | MET → MET | 22.9 → 21.8 | 10.1/14.4/14.9 → 13.4/17.6/18.2 | 24.1 → 24.2 | 273.0 → 159.4 | 19 → 19 |
| dist-5 → i-dist-5 | → INVARIANTS_HELD | 23.2 → 23.7 | 29.6/39.5/43.3 → 11.1/15.3/16.4 | 40.6 → 24.4 | 657.7 → 418.5 | 133 → 46 |
| conc-5 → i-conc-5 | → INVARIANTS_HELD | 22.9 → 23.3 | 27.3/37.0/40.6 → 13.4/17.4/18.1 | 40.5 → 24.4 | 658.9 → 397.6 | 159 → 50 |
| dist-10 → i-dist-10 | → INVARIANTS_HELD | 25.8 → 24.9 | 330.6/488.9/509.5 → 13.5/18.3/20.2 | 526.9 → 24.6 | 1313.7 → 835.1 | 2253 → 96 |
| conc-10 → i-conc-10 | → INVARIANTS_HELD | 23.7 → 34.7 | 328.6/490.2/506.8 → 11.7/15.5/17.5 | 510.7 → 24.6 | 1336.2 → 1004.9 | 2276 → 96 |

- **10RPS**: 완료 p95가 약 490초에서 15~18초로 줄었다. 유입 중 GP Outbox 증가율도 5.4/s에서 약 0으로 내려갔다. 모든 셀이 120초 목표 안이다.
- **2RPS**: 완료 시간은 거의 같다. 적체가 없어 대기는 poll 지연(최대 10초) 쪽이 지배한다. 이 개선은 적체가 있을 때만 효과가 있다.
- **자원**: CPU는 처리량이 늘면서 올랐다. 10RPS postgres 중앙값은 22~29%에서 46~57%가 됐다. Hikari 대기는 여전히 0이다.
- **결제 Outbox**: 최고 82~105로, 이어 발행 중 순간 적체가 보였다. 완료 시간에는 영향이 없었다.
- **회차 개시 504**: i-conc-10 준비에서도 1회 재발했다(17:47:36Z, 같은 키 재시도로 처리). 이 항목은 [한계로 문서화](#finding-round-open-504)하기로 합의했다.
- **누적 대사**(i-conc-10 후): 공동구매 159, 결제 시도 28,922, receipt 45,948, PG 28,929, 오류 0.
- **증거 위치**: `c/i-<cell>/`, `c/bottleneck-analysis.json`, `c/state.json`(nextSession `5/final-review`), 로그 `c-improved.log`(보정 전 실패)·`c-improved-2.log`.

<a id="session-5-fault-reverification"></a>

### 영향받는 장애 경로 재검증(새 run `r5-20261204`)

- **착수 확인(2026-12-04 KST)**: origin/main `1d34020`, main [CI 성공](https://github.com/y0y00700/group-purchase/actions/runs/46904292434). 로컬 브랜치는 main 위 4커밋(`a8fcc13`)이고 push하지 않아 head CI는 없다. 로컬 변경 없음.
- **왜 새 run인가**: 기존 `a-20261203`은 B1~B12가 PASS로 고정돼 같은 run에서 다시 주입할 수 없다(REUSE). 포트를 공유하므로 `a-20261203`은 stop 상태로 두고 새 프로젝트 `group-purchase-020-r5-20261204`를 만들었다.
- **실행 코드**: 모든 실행 manifest의 `codeSha`가 `a8fcc13`이다(drain continuation `f874091` 포함). `prepare --build`로 전체 이미지를 이 소스에서 다시 빌드했다(GP `3159e19b…`, 결제 `fe460421…`, `images-prepared.json`).
- **제품 설정**: Outbox 10000ms/50, DB pool 5를 그대로 썼다. 임계값·주기·중단 시간을 줄이지 않았다.

| 단계 | 결과 | 확인한 것 |
|---|---|---|
| prepare --build / activate | PASS | 전체 health, kafka-init, 소유권, scrape 8개, origin topic·committed 캡처 후 명시 활성화 |
| functional | PASS | A 정상·거절·경합·권한 경계·결과 재전달·음성 계약 8종·두 번의 안정 대사 |
| **B1** Outbox 커밋 경계 | PASS(18:34~18:40Z) | before-send·after-ack 모두 같은 원본(message_id·sequence·envelope)을 다시 claim해 `PUBLISHED`, claim_count 2 |
| **B5** Kafka 중단 중 Outbox | PASS(18:40~18:44Z) | Kafka 실제 중단 120.4초. 중단 중 결제 명령이 `READY`로 Outbox에 남고 운영 알림 receipt를 받았다. 복구 뒤 같은 식별자로 발행·완료 |
| **B9** Kafka 중단·결제 제품 종료 | PASS(18:44~18:49Z) | Kafka 실제 중단 125.6초 중 결제 제품 강제 종료 → 제품 우선 기동 → Kafka 복구 뒤 같은 키 결과(PG 2·실행 2)와 새 명령 처리 |
| reconcile(최종) | PASS | `b/manual-20261203T184941/reconciliation-final.json`: 오류 0, 30초 안정. 공동구매 9·참여 101·attempt 28·환불 2·PG 30·receipt 141, 두 서비스 미완료 0 |
| stop | PASS | named volume 8개 보존(두 run 모두 8개), 자식 java·k6·python 없음 |

- 시각은 UTC다(KST = +9h, 2026-12-04 03:19~03:51).
- **재사용 판단**: drain continuation은 Outbox 발행 반복만 바꾼다. 발행 경계(B1), Kafka 실패 중 재시도(B5), 제품 종료와 재기동(B9)이 직접 영향을 받아 새로 실행했다. 다른 B 경로(Inbox·PG·DB·알림·운영 API·전체 down/up)는 발행 반복 밖의 경계다. 개선 6셀(i-*)이 정상 흐름 전체와 대사를 이미 새 이미지로 지나갔다. 이 경로들은 `a-20261203`의 세션 2~3 결과를 재사용하며, drain continuation 이후 다시 주입하지 않았다.
- `audit-faults`는 B1~B12 전체 PASS를 전제로 한 감사라서 이 부분 재검증 run에는 쓰지 않았다. `r5-20261204/b/state.json`의 `nextSession=3/B8-B12`는 실행기 기본 기록이며, 이 run은 B1/B5/B9 재검증 용도로 끝났다.
- 증거: `.tmp/020/r5-20261204/`(`b/B1`, `b/B5`, `b/B9`, `b/manual-20261203T184941/`, `execution-*.json`), 로그 `.tmp/020/session5-logs/r5-*.log`.

### 세션 5 PowerShell 실제 명령

```powershell
Set-Location 'C:\Users\권민혁\Desktop\공부\개인프로젝트\group-purchase'
.\gradlew.bat :group-purchase-service:test :payment-service:test
.\gradlew.bat :group-purchase-service:bootJar :payment-service:bootJar :group-purchase-service:systemProbeJar :payment-service:systemProbeJar :group-purchase-service:verifySystemProbeIsolation :payment-service:verifySystemProbeIsolation :group-purchase-service:verifyKafkaIsolation :group-purchase-service:verifyOperationsIsolation :payment-service:verifyPaymentIsolation
python -m unittest discover -s scripts -p test_system_verification.py -q
python -m unittest discover -s scripts -p 'test_ci_*.py' -q
docker compose -p group-purchase-020-a-20261203 -f compose.yml -f infrastructure/verification/compose-020.yml build group-purchase-service payment-service
python scripts/check-system.py resume --run a-20261203
python -u scripts/check-system.py load --run a-20261203 --improved                 # i-dist-2 준비 503으로 중단(업무 행 없음)
python -u scripts/check-system.py load --run a-20261203 --improved --retry-failed  # 보존 후 6셀 PASS
python scripts/verification020/analyze_load.py .tmp/020/a-20261203 --save
python scripts/check-system.py stop --run a-20261203
.\gradlew.bat --stop
# 이어진 대화: 장애 경로 재검증(새 run). a-20261203은 stop 상태 유지
python -u scripts/check-system.py prepare --run r5-20261204 --build
python -u scripts/check-system.py activate --run r5-20261204
python -u scripts/check-system.py functional --run r5-20261204
python -u scripts/check-system.py faults --run r5-20261204 --scenario B1
python -u scripts/check-system.py faults --run r5-20261204 --scenario B5
python -u scripts/check-system.py faults --run r5-20261204 --scenario B9
python -u scripts/check-system.py reconcile --run r5-20261204
python scripts/check-system.py stop --run r5-20261204
```

### 사용자 직접 테스트(C·개선 셀)

**준비**: 세션 1과 같다. Docker Desktop, Python 3.12+, JDK 21, 기존 `secrets/`가 필요하고 호스트 포트가 비어 있어야 한다. `grafana/k6:2.3.0` 이미지는 처음 실행할 때 내려받는다.

```powershell
Set-Location 'C:\Users\권민혁\Desktop\공부\개인프로젝트\group-purchase'
python scripts/check-system.py resume --run a-20261203
# 이미 PASS인 셀은 REUSE로 끝난다(새 측정이 아님)
python -u scripts/check-system.py load --run a-20261203 --cell i-dist-2
python scripts/verification020/analyze_load.py .tmp/020/a-20261203
Get-Content '.tmp/020/a-20261203/c/state.json' -Raw | ConvertFrom-Json | Select-Object nextSession,lastReconciliation
Get-Content '.tmp/020/a-20261203/c/i-dist-10/result.json' -Raw | ConvertFrom-Json | Select-Object -ExpandProperty evaluation
python scripts/check-system.py stop --run a-20261203
```

- **기대 결과**
  - `load`는 `REUSE completed i-dist-2`를 출력한다.
  - 분석 JSON의 `i-*` 셀 `completionSeconds.p95`는 모두 120 이하다.
  - `evaluation.validLoad=true`, `invariantsZero=true`다.
- **새로 측정하려면** 새 run을 준비한다(prepare → activate → functional → load). 계정 121개 준비에만 약 16분, 10RPS 셀 하나에 30분 안팎이 걸린다.
- **주요 실패**
  - 측정 중 Ctrl+C나 실패가 나면 case가 PREPARING·LOADING·LOADED로 남는다. 같은 명령에 `--retry-failed`를 붙이면 drain·대사 후 `c/failed/`에 보존하고 새 ID로 다시 측정한다.
  - `DRAINED`이면 종료 단계만 이어서 한다.
  - `--retry-failed` 없이 다시 실행하면 `Interrupted ... preserved` assertion으로 멈춘다.
- **종료와 복구**: `stop`은 named volume을 보존한다. `down -v`, prune, offset reset을 쓰지 않는다.

### 사용자 직접 테스트(장애 경로 재검증)

**준비**: 위와 같다. 두 run은 포트를 공유하므로 한 번에 하나만 올린다. 먼저 `docker ps`에 `group-purchase-020-` 컨테이너가 없는지 확인한다.

```powershell
Set-Location 'C:\Users\권민혁\Desktop\공부\개인프로젝트\group-purchase'
# 1) 저장된 결과만 확인(스택 불필요)
'B1','B5','B9' | ForEach-Object { $c = Get-Content ".tmp/020/r5-20261204/b/$_/case.json" -Raw | ConvertFrom-Json; '{0} {1}' -f $_, $c.state }
Get-Content '.tmp/020/r5-20261204/b/manual-20261203T184941/reconciliation-final.json' -Raw | ConvertFrom-Json | Select-Object errors, stableSeconds
# 2) 같은 run 재개와 읽기 전용 대사
python scripts/check-system.py resume --run r5-20261204
python scripts/check-system.py faults --run r5-20261204 --scenario B5
python scripts/check-system.py reconcile --run r5-20261204
python scripts/check-system.py stop --run r5-20261204
```

- **기대 결과**
  - 1)은 `B1 PASS`, `B5 PASS`, `B9 PASS`를 출력한다. `errors`는 비어 있고 `stableSeconds`는 30이다.
  - 2)의 `faults`는 `REUSE completed B5`를 출력한다(다시 주입하지 않음). `reconcile`은 `PASS two stable ... reconciliations`를 출력한다.
- **새로 주입하려면** 새 run 이름으로 `prepare --build` → `activate` → `functional` → `faults --scenario B1`/`B5`/`B9` → `reconcile` → `stop`을 실행한다. 약 30분이 걸리고, B5·B9는 Kafka를 최소 120초 멈춘다.
- **주요 실패**
  - 다른 020 run이 올라와 있으면 prepare가 포트 충돌로 실패한다. 그 run을 `stop`한 뒤 다시 실행한다.
  - 주입 중 Ctrl+C나 실패가 나면 같은 명령에 `--retry-failed`를 붙인다. 원복·대사 후 실패 case를 `b/failed/`에 보존하고 새 업무 ID로 다시 한다. 원복·대사만 하려면 `recover-faults --run <run>`을 쓴다(PASS를 만들지 않음).
- **종료와 복구**: `stop`은 named volume을 보존한다. `down -v`, prune, offset reset을 쓰지 않는다.

<a id="session-5-handoff"></a>

<a id="final-evaluation"></a>

### 020 완료 기준 평가와 최종 인계

[계획의 완료 기준](plan/020-full-system-verification.md#completion-criteria)으로 평가했다. **020은 로컬 구현·검증 완료**로 판정한다.

| 기준 | 판정 | 근거 |
|---|---|---|
| A 기대 결과·정합성 위반 0 | 충족 | 세션 1, r5 functional 재실행 |
| B 시나리오별 도달·복구·대사 | 충족 | B1~B12(세션 2~3), Outbox 변경 뒤 B1/B5/B9 새 run 재검증 |
| C 유효한 6셀·최종 대사·기준 목표 | 충족 | 기준 6셀 모두 유효, 2RPS MET. 개선 6셀 모두 유효, 완료 p95 120초 안 |
| 관측 문제 처리와 관련 재검증 | 충족 | Outbox 고정 주기 병목 → drain continuation → 6셀·B1/B5/B9 재검증 |
| 회차 개시 504 | 한계로 문서화(합의) | [발견](#finding-round-open-504) |
| 복구·보존·재현 문서, 학습 문서 | 충족 | 각 세션 직접 테스트, [적용 설명](../explanations/full-system-verification.md) |

- **남은 한계**
  - 대규모 회차(참여 5,760건)의 개시 요청이 Gateway 5초를 넘어 504가 날 수 있다. 같은 키로 다시 요청하면 원본을 받는다.
  - 2RPS 완료 시간은 poll 지연(최대 10초)이 지배한다. drain continuation은 적체가 있을 때만 효과가 있다.
  - drain continuation 이후 B2~B4·B6~B8·B10~B12는 다시 주입하지 않았다(위 재사용 판단).
  - 단일 호스트 Docker Desktop 측정이다. 다중 브로커·다중 호스트·실제 외부 업체는 범위 밖이다.
- **원격 상태**: 2026-12-04 사용자 요청으로 브랜치 `feat/full-system-verification-a`를 push하고 main 대상 [PR #21](https://github.com/y0y00700/group-purchase/pull/21)을 생성했다. 제품 코드 변경 없이 기존 유효한 검증 근거를 재사용하고 문서 링크/공백·보존 Java XML을 확인했다. 최신 head의 원격 검증은 [Checks](https://github.com/y0y00700/group-purchase/pull/21/checks)를 따르며, 게시 후 CI 완료 대기/반복 조회는 하지 않는다.
- **보존**: `a-20261203`·`r5-20261204` 모두 stop 상태이고, 각 named volume 8개와 원본·실패 기록·offset·원장을 보존했다.
- **다음**: 021(CI 확장·재현 문서·도식) 상세 계획.

<a id="ci-fix"></a>

## PR #21 CI 실패 수정 · 2026-12-04

사용자의 CI 종료 대기 요청에 따라 head `6e9c1ea`의 [실행 47180370880](https://github.com/y0y00700/group-purchase/actions/runs/47180370880)이 모두 끝날 때까지 확인했다. 최종은 **4개 성공·2개 실패**다. 알림과 Saga의 실패 로그·artifact는 `.tmp/020/ci-47180370880/`에 보존했다. 이번 수정은 사용자 요청에 따라 기존 PR #21에 추가한다.

### 원인과 수정

| 실패 | 확인한 원인 | 실제 수정 |
|---|---|---|
| [알림 제품/복구](https://github.com/y0y00700/group-purchase/actions/runs/47180370880/job/144517623010) | `KafkaTool`이 토픽 헤더·파티션 begin/end·그룹 committed를 별도 행으로 출력하는데 기존 Python이 모든 행의 committed를 읽어 KeyError 발생 | [uncommitted_source](../../scripts/check-notification.py)가 행 종류를 구분한다. 원본 파티션·보존 범위·원본을 넘지 않는 commit을 검증하고 `inbox-offset-before-commit.json`에 저장. 커밋 기록 부재는 null로 보존하며 임의의 0을 만들지 않음 |
| [Saga 재시작](https://github.com/y0y00700/group-purchase/actions/runs/47180370880/job/144517623924) | 마지막 공동구매 제품 재시작 뒤 Gateway의 보호 GET이 100초 내 복구되지 않음. 별도 실제 재현에서 Docker DNS/직접 readiness/Eureka는 새 IP의 UP을 반환하지만 Gateway TCP는 이전 IP로 SYN_SENT를 반복함을 확인 | [Gateway HTTP 클라이언트](../../infrastructure/api-gateway/src/main/java/com/example/apigateway/ApiGatewayApplication.java)의 DNS 캐시 최대 TTL을 30초로 제한. [재시작 검증](../../scripts/check-saga.py)은 readiness·현재 인스턴스 Eureka UP·보호 GET 200/REFUNDED를 공통 180초 상한에서 확인하고 단계별 증거 저장 |

DNS 수정 전 재현은 서비스의 현재 주소 **172.18.0.17**, Gateway의 실제 연결 시도는 **172.18.0.18:8080**이었다. 이는 이 로컬 전용 프로젝트에서 관측한 주소이며 원격 runner의 IP라고 주장하지 않는다. `restart-network-observations.jsonl`에서 SYN_SENT와 현재 Docker IP를 대조할 수 있고, `products/failure-paths.json`은 직접 readiness/ping 200·Eureka UP·Gateway ping 502를 함께 보존한다. 원래 100초 판정의 실패도 `products.log`에 남겼다.

수정은 DNS 응답의 더 짧은 TTL을 존중한다. 자동 재시도·리다이렉트·연결/응답 제한시간·업무/멱등성·Outbox 제품 설정은 바꾸지 않았다. DNS API 의미는 [Reactor Netty 공식 설명](https://projectreactor.io/docs/netty/release/api/reactor/netty/transport/NameResolverProvider.NameResolverSpec.html)을 확인하고 현재 의존성으로 컴파일/제품 실행했다. 180초 검증 상한은 기존 `check-discovery.py`와 005의 발견/캐시 검증 기준에 맞춘 것으로, DNS 결함 수정과 구분한다. Gateway를 재시작해 캐시를 지워 통과시키지 않는다.

### 이번에 새로 실행한 검증

전용 프로젝트 `group-purchase-017-ci-020-fix-20261204`, 증거 `.tmp/020/ci-fix-20261204/`를 사용했다. 기존 017~020 프로젝트·원본·offset·볼륨은 초기화하지 않았다. 실제 제품 재현은 기존 016/017 CI 검증기의 1초 Outbox 설정을 그대로 사용했으며, 020 부하 기준의 10000ms/50 측정 결과와 섞지 않는다.

| 검사 | 새 실행 결과 |
|---|---|
| Gateway 전체 Java 테스트·bootJar | **20개 성공**, 실패/오류/skip 0. 수정 Gateway 이미지 재빌드/배포 |
| `test_ci_*.py` | **24개 중 23개 성공·환경별 skip 1개**. 혼합 metadata/안전한 commit·현재 인스턴스/단계별 복구·미복구/권한/잘못된 업무 상태 실패를 포함 |
| 020 도구 회귀 | **62개 성공**, 실패/skip 0 |
| 제품/probe 빌드 | member·공동구매·결제·알림 제품 및 두 probe 빌드 성공. 20개 task 중 실행 1개/UP-TO-DATE 19개를 새 Java 테스트로 세지 않음 |
| 실제 알림 Inbox 종료 경계 | DB 커밋 후 Kafka 커밋 전 종료, source partition 1/offset 0·begin 0/end 1·committed 0 확인. 재전달 후 알림 원장 1회 반영·생산/DB/SQLite 대사 성공 |
| DNS 수정 전 실제 재현 | 정상 알림/결제·두 구매 JVM·승인/환불 EOF·Kafka/PG/DB 복구 뒤 기존 마지막 재시작 100초 timeout 재현. 이전 IP로 연결하는 TCP 증거 보존 |
| DNS 수정 후 강제 주소 변경 | 실제 IP를 **.17 → .18**로 바꿔 **66.217초**에 보호 GET 200/REFUNDED와 원래 PG 원장 복구 |
| 이어진 일반 제품 재시작 | **84.398초**에 같은 보호 응답·기존 환불/수량 대사 성공. 두 검증 동안 Gateway container ID/StartedAt 동일을 확인 |
| 최종 알림 대사 | 생산 의뢰·알림 DB·SQLite receipt **105건** 일치 |

강제 IP 변경은 이 전용 프로젝트에서 중단한 서비스의 이전 IP를 임시 Python 컨테이너가 점유하도록 해 새 IP 배정을 보장했다. 해당 컨테이너는 제거했고 제품/원장/볼륨은 보존했다. 별도 복구 검증에 필요한 계정은 이 프로젝트에서 생성한 구매자 한 명만 로컬 관리 도구로 암호를 재설정해 실제 세션/CSRF로 로그인했다. 자격 증명은 명령 인자·검증 원장에 남기지 않았다.

`verification-manifest.json`에 소스/제품 JAR 해시·이미지/컨테이너·Java XML 집계·두 복구 관찰·최종 알림 대사를 저장했다. 재시작 관찰은 `restart-fixed/restart-1.json`, `restart-2.json`이 원본이고, 공유 `results.json`은 뒤의 알림 대사가 갱신하므로 두 종류를 구분해 집계했다. 앞선 집계 파일도 `verification-manifest-before-summary-fix.json`에 남겼다. 수정 전 Saga 소스와 로드 시점은 `baseline-check-saga.py`·`baseline-source.json`에 보존해 편집 중인 현재 소스의 traceback 표시와 구분한다.

실제 명령/로그:

```powershell
.\gradlew.bat :member-service:bootJar :group-purchase-service:bootJar :payment-service:bootJar :payment-service:paymentProbeJar :notification-service:bootJar :notification-service:notificationProbeJar --no-daemon
.\gradlew.bat :api-gateway:test :api-gateway:bootJar --no-daemon
python -m unittest discover -s scripts -p 'test_ci_*.py' -v
python -m unittest discover -s scripts -p test_system_verification.py -v
# 전용 프로젝트 전체 기동과 수정 Gateway build/up, 실제 경계/재시작 검증은
# .tmp/020/ci-fix-20261204/{prepare,products,gateway-image,gateway-deploy,restart-fixed}.log
# source/이미지/결과는 verification-manifest.json, 종료/보존은 stopped.json
```

이번 변경에서 020 전체 Java 355개·장기 관측·B1~B12 전체·k6 12셀을 다시 실행했다고 표시하지 않는다. 기존 Outbox 성능 수치는 해당 측정 소스/이미지의 근거를 재사용한다. 두 Linux CI job의 전체 lifecycle을 수정 후 새 원격 head에서 모두 성공했다고도 미리 표시하지 않는다. 최종 원격 상태는 [PR #21 Checks](https://github.com/y0y00700/group-purchase/pull/21/checks)를 따른다.

### 재시작 뒤 보호 조회 흐름

```mermaid
sequenceDiagram
    participant U as 구매자
    participant G as Gateway
    participant M as 회원 서비스
    participant MD as 회원 DB
    participant E as Eureka
    participant D as Docker DNS
    participant S as 공동구매 서비스
    participant DB as 공동구매 DB
    U->>G: GET /api/participations/mine/{id}, 세션 Cookie
    G->>M: 내부 인증 확인
    M->>MD: 세션·회원 조회
    MD-->>M: 유효 회원
    M-->>G: 검증된 신원
    G->>E: 발견 캐시 갱신 시 인스턴스 조회
    E-->>G: 현재 호스트·포트·UP
    G->>D: DNS 캐시 만료 시 현재 IP 조회
    D-->>G: 서비스 IP
    alt 새 주소로 연결 가능
        G->>S: GET 전달, 내부 credential·검증된 신원
        S->>DB: 소유 참여·환불 상태 조회
        DB-->>S: REFUNDED
        S-->>G: 200
        G-->>U: 200, 기존 환불 상태
    else 이전 주소가 캐시에 남은 구간
        G-xS: 이전 IP 연결 실패 또는 timeout
        G-->>U: 502 또는 504
        Note over U,G: DNS 캐시 최대 30초, 검증기는 다음 GET에서 실제 복구 확인
    end
```

권한 실패는 기존 401/403 계약을 유지하며 재시작 대기로 숨기지 않는다. 검증기는 readiness·현재 등록이 준비되지 않은 구간과 보호 GET의 502/503/504를 기록하고, 상한 초과나 200의 업무 상태 변경도 실패한다. 재시작 중 인스턴스가 없으면 기존 Gateway 계약의 503일 수 있다.

### 사용자 직접 테스트와 종료

준비 사항은 020 기본 직접 테스트와 같다. 저장소 루트·JDK 21·Python 3.12+·Docker Desktop Linux 엔진, 기존 방식으로 주입한 `secrets/`와 기본 포트가 필요하다. 기존 020 run은 stop 상태로 유지하고 아래 새 프로젝트를 한 번에 하나씩 실행한다.

빠른 회귀 명령은 위의 Gateway Java/두 Python 검사다. 실제 전체 CI 재현 전에는 위 제품/probe Gradle 빌드 명령도 한 번 실행한 뒤 아래 절차를 사용한다. **이번 AI 새 실행은 위 표의 실패 경계/주소 변경 검증이며, 아래 두 전체 CLI 조합의 새 실행으로 합산하지 않는다.**

```powershell
Set-Location 'C:\Users\권민혁\Desktop\공부\개인프로젝트\group-purchase'
$ciFixCases = @(
    @{ project = 'group-purchase-017-user-ci-' + (Get-Date -Format 'yyyyMMdd-HHmmss'); script = 'scripts/check-notification.py' },
    @{ project = 'group-purchase-016-user-ci-' + (Get-Date -Format 'yyyyMMdd-HHmmss'); script = 'scripts/check-saga.py' }
)
foreach ($case in $ciFixCases) {
    $ciFixCompose = @('-p', $case.project, '-f', 'compose.yml', '-f', 'infrastructure/pg-mock/compose-verification.yml', '-f', 'infrastructure/notification-mock/compose-verification.yml')
    try {
        docker compose @ciFixCompose up --build --wait --wait-timeout 300
        if ($LASTEXITCODE -ne 0) { throw 'CI 재현 준비 실패: 해당 실행 증거와 볼륨을 보존한다' }
        python $case.script --project $case.project --lifecycle --output ".tmp/020/user-ci/$($case.project)"
        if ($LASTEXITCODE -ne 0) { throw 'CI 재현 실패: 원본과 복구/재시작 진단을 확인한다' }
    } finally {
        docker compose @ciFixCompose down
    }
}
```

정상은 알림 커밋 경계 JSON의 committed ≤ sourceOffset 또는 null, 원본 begin ≤ sourceOffset < end와 알림 1회 반영이다. Saga 마지막에는 `restart-route-recovery.json`에 현재 인스턴스 UP·보호 응답 200/REFUNDED가 남고 원래 PG/수량 대사를 통과해야 한다. commit이 원본을 넘거나 원본이 사라지면 즉시 실패하며, 계속되는 Gateway 장애는 180초 상한 뒤 실패한다. lifecycle은 장시간 실제 장애를 주입하므로 중단하면 해당 프로젝트의 의존성과 제품을 복구하고 저장한 활성화/진행을 감사한다. 종료는 해당 프로젝트의 `down`으로 볼륨을 보존하며 `down -v`·prune·offset reset을 하지 않는다.

[DNS/서비스 발견 적용 설명](../explanations/api-gateway.md) · [메타데이터/원장 대사 설명](../explanations/full-system-verification.md)

전용 검증 스택은 `down`으로 종료했다. `stopped.json`에서 named volume 8개와 종료 전에 존재한 모든 볼륨의 보존·해당 프로젝트 컨테이너 0개를 확인한다. 임시 IP 점유 컨테이너·proxy·검증 자식 JVM을 정리했고 Gradle daemon도 종료했다.
