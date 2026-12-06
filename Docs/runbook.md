# 실행·재현 안내

기준 2026-12-06 KST · 짧은 진입점은 [루트 README](../README.md), 자동 검사는 [CI 안내](ci.md)를 따른다.

이 문서는 처음 받은 저장소에서 서비스를 띄우고, 결제·환불·알림까지 포함한 업무 흐름을 재현하고, 결과를 판정·종료·재개하는 방법을 한곳에 모은다. 명령은 **저장소 루트의 PowerShell** 기준이다. Linux CI의 bash 명령은 [CI 정의](../.github/workflows/ci.yml)에 있다.

| 경로 | 목적 | 소요(참고) |
|---|---|---|
| [1. 일반 기동](#general) | 모든 서비스를 띄우고 Gateway·관측 화면을 확인 | 첫 빌드 수 분 + 기동 2~4분 |
| [2. 업무 전체 재현](#system-run) | 새 전용 환경에서 결제·환불·알림·장애 복구를 실제로 실행하고 원장 대사 | functional 약 10분, recovery 약 30분 |

구성 그림은 [설계 산출물](artifacts/README.md)에 있다: [로컬 Compose 구성·포트·볼륨·기동 의존성](artifacts/infrastructure/local-compose.md), [시스템 구조](artifacts/sa/system-architecture.md), [대표 요청·복구 시퀀스](artifacts/sa/request-and-recovery-flows.md), [데이터 모델](artifacts/erd/data-model.md).

<a id="prerequisites"></a>

## 준비

| 도구 | 필요한 경로 | 확인 명령 |
|---|---|---|
| Docker Desktop(Linux 컨테이너 엔진), Compose v2.24.4 이상 | 1·2 | `docker version`, `docker compose version` |
| Python 3.12 이상 | 1·2 | `python --version` |
| JDK 21, `JAVA_HOME` 지정 | 2(호스트 검사 도구 JAR 빌드·실행). 1은 이미지 안에서 빌드하므로 불필요 | `& "$env:JAVA_HOME\bin\java.exe" --version` |
| 인터넷 연결 | 첫 이미지·의존성 다운로드 | — |

Docker Desktop에 메모리를 넉넉히 준다. 이 문서의 실측 환경은 8 CPU·메모리 약 7.7 GiB였다.

**비밀값 준비(최초 1회)**

```powershell
.\scripts\prepare-local-secrets.ps1
```

`secrets/`에 DB 계정·서비스 간 자격 증명·관측 도구 비밀번호 파일을 만든다. 이미 있는 파일은 덮어쓰지 않는다. `secrets/`는 Git에서 제외되며, 값은 명령 인자·문서·로그에 쓰지 않는다. 실패하면 기존 파일을 보존한 채 오류로 끝난다.

<a id="ports"></a>

**호스트 포트**: 모든 포트는 `127.0.0.1`에만 공개된다. 일반 기동과 업무 전체 재현은 서로 다른 포트를 써서 동시에 띄울 수 있지만, 자원이 크게 들므로 한 번에 하나를 권장한다. 업무 전체 재현의 run끼리는 같은 포트를 공유하므로 **반드시 한 번에 하나**만 기동한다.

| 서비스 | 일반 기동 | 업무 전체 재현(020 run) |
|---|---|---|
| API Gateway | 8000 (관리 9000은 미공개) | 20000 (관리 20900) |
| 회원 · 공동구매 · 결제 · 알림 | 8081 · 8080 · 8083 · 8084 | 20081 · 20080 · 20083 · 20084 |
| Config · Eureka | 8888 · 8761 | 20888 · 20761 |
| 업무 PostgreSQL · PG 전용 PostgreSQL | 5432 · 55433 | 20432 · 20433 |
| Kafka(호스트 리스너) | 9092 | 20092 |
| PG Mock · 업무 알림 수신기 | 8082 · 8085 | 20082 · 20085 |
| Prometheus · Alertmanager · Grafana · 운영 알림 수신기 | 9090 · 9093 · 3000 · 8090 | 20990 · 20993 · 20300 · 20090 |

일반 기동의 일부 포트는 환경변수로 바꿀 수 있다(예: `$env:POSTGRES_PORT`, `$env:GRAFANA_PORT`). 변수 이름은 [Compose 정의](../compose.yml)의 `${...:-기본값}`을 본다. 020 포트는 [전용 overlay](../infrastructure/verification/compose-020.yml)에 고정돼 있다. 컨테이너 포트와의 대응·볼륨·secret 마운트는 [인프라 도식](artifacts/infrastructure/local-compose.md#ports)에 정리했다.

<a id="general"></a>

## 1. 일반 기동

```powershell
docker compose config --quiet
docker compose up --build -d --wait --wait-timeout 300
docker compose ps -a
python scripts/check-gateway.py
Invoke-RestMethod 'http://localhost:8000/api/group-purchases/ping'
Invoke-RestMethod 'http://localhost:8000/api/group-purchases'
```

**정상 결과**

- `config --quiet`는 아무것도 출력하지 않고 종료 코드 0.
- `up --wait`가 종료 코드 0으로 끝난다. `ps -a`에서 상시 서비스 16개가 `Up ... (healthy)`다.
- `kafka-init`은 업무 토픽 3개와 DLT 3개를 만들고 `Exited (0)`로 끝나는 일회성 컨테이너다. `--wait`는 이 컨테이너의 종료를 기다리지 않으므로 직후에는 `Up`일 수 있다. 1~2분 뒤 다시 보거나 `docker compose logs kafka-init`에서 `TOPIC_OK` 6줄을 확인한다.
- `check-gateway.py`는 Eureka 등록이 Gateway에 전파될 때까지 기다린 뒤 공개 ping `pong`과 비공개·미등록 경로 차단을 확인하고 종료 코드 0.
- ping은 `pong`, 목록은 `items`와 `nextCursor`를 가진 JSON(새 환경이면 `items`가 빈 배열).

**확인할 화면**

| 대상 | 주소 | 정상 |
|---|---|---|
| Eureka | http://localhost:8761/ | MEMBER·GROUP-PURCHASE·PAYMENT·NOTIFICATION이 UP. 기동 직후 수십 초는 일부가 DOWN으로 보일 수 있다(등록 상태 갱신 전). Gateway는 조회만 하고 등록하지 않는다 |
| Prometheus | http://localhost:9090/targets | 수집 대상 11개 UP(Spring 앱 8개, Prometheus·Alertmanager·운영 알림 수신기) |
| Grafana | http://localhost:3000/ | 사용자 `admin`, 비밀번호는 `secrets/grafana_admin_password`. 프로비저닝된 대시보드 표시 |
| Alertmanager | http://localhost:9093/ | 화면 표시(`/-/ready` 200). 정상 기동 직후 경보는 없거나 일시적 |

**보호 경로 확인**

```powershell
try { Invoke-WebRequest 'http://localhost:8000/api/group-purchases/mine' } catch { [int]$_.Exception.Response.StatusCode }
try { Invoke-WebRequest 'http://localhost:8000/api/operations/payment/partitions' } catch { [int]$_.Exception.Response.StatusCode }
try { Invoke-WebRequest 'http://localhost:8000/actuator/health' } catch { [int]$_.Exception.Response.StatusCode }
```

정상은 순서대로 `401`(로그인 필요), `401`, `404`(관리 경로는 Gateway 밖에 공개하지 않음)다.

**일반 기동의 한계 — 결제·알림은 멈춰 있다**

일반 기동에서는 공동구매·결제·알림의 Kafka 소비가 기본적으로 꺼져 있다. 서비스가 모두 healthy여도 결제 요청은 접수(202)까지만 진행되고 승인·환불·알림은 일어나지 않는다. 소비를 켜는 것은 저장된 offset과 원본을 기준으로 하는 명시적 절차이며, 이 절차를 갖춘 것이 [업무 전체 재현](#system-run)이다. 일반 환경에서 소비를 임의로 켜거나 offset을 바꾸지 않는다.

**자주 나는 실패**

| 증상 | 원인·조치 |
|---|---|
| `failed to connect to the docker API` | Docker Desktop이 꺼져 있다. 실행 후 `docker info`가 응답하면 다시 시도 |
| `secrets/... no such file` 또는 Config/DB 계정 오류 | 비밀값 미준비. `.\scripts\prepare-local-secrets.ps1` |
| `Bind for 127.0.0.1:<port> failed: port is already allocated` | 다른 프로그램이나 다른 Compose 프로젝트가 포트를 사용. `docker ps`로 확인해 해당 프로젝트를 내리거나 포트 변수로 바꾼다 |
| `up --wait`가 300초 안에 끝나지 않음 / `unhealthy` | `docker compose ps -a`에서 멈춘 서비스를 찾고 `docker compose logs --tail=100 <서비스>`. 의존 서비스(DB·Config·Eureka)부터 확인한다. 자원이 부족하면 Docker 메모리를 늘린다 |
| `check-gateway.py`가 503 | 방금 기동해 Gateway가 아직 서비스 목록을 받지 못했다. 스크립트가 기다리는 상한을 넘었으면 Eureka 화면에서 등록 상태를 본다 |

**종료와 재기동**

```powershell
docker compose logs --tail=100 api-gateway group-purchase-service
docker compose down
```

`down`은 컨테이너만 지우고 이름 있는 볼륨 8개(DB·PG DB·Kafka·두 수신기 SQLite·Prometheus·Grafana·Alertmanager)를 보존한다. 같은 `up` 명령으로 이전 데이터를 유지한 채 다시 띄운다. 데이터를 지우는 `down -v`나 `volume prune`은 이 문서에서 안내하지 않는다. 정말 초기화가 필요하면 `docker volume ls`로 `group-purchase_` 접두 볼륨만 확인한 뒤 직접 판단한다.

<a id="system-run"></a>

## 2. 업무 전체 재현

전용 Compose 프로젝트 `group-purchase-020-<run>`을 새로 만들어 서비스를 띄우고, Kafka 토픽을 확인한 뒤 소비를 활성화하고, 실제 HTTP로 업무 시나리오를 실행한 다음 서비스 DB·PG 거래·알림 수신 기록을 대사한다. 일반 기동과 다른 포트(Gateway `20000`)를 쓴다.

**검사 도구 빌드**

```powershell
.\gradlew.bat bootJar :group-purchase-service:systemProbeJar :payment-service:systemProbeJar :payment-service:paymentProbeJar :notification-service:notificationProbeJar --no-daemon
if ($LASTEXITCODE -ne 0) { throw '검증용 JAR 빌드 실패' }
```

**실행 — 매번 새 run 이름**

```powershell
$run = 'demo-' + (Get-Date -Format 'yyyyMMdd-HHmmss')
python scripts/ci-system-suite.py --suite functional --run $run
```

run 이름은 소문자·숫자·`-`만 쓴다. 이미 있는 이름은 실행 전에 거부된다. 기존 원장 위에 시나리오를 덧씌우지 않기 위해서다.

| suite | 단계 | 내용 |
|---|---|---|
| `functional` | `prepare --build` → `activate` → `functional` | 정상 성사·결제 후 취소·기한·무산·98건 경합 시나리오 5개, 권한·CSRF·멱등 키 거절, 결과 재전달, 30초 이상 간격의 안정 대사 2회, 손상 사본 8종 거부 |
| `recovery` | functional 뒤 `faults --scenario B1` · `B5` · `B9` → `reconcile` | Outbox 발행 중단, Kafka 중단, Kafka 중단 중 결제 서비스 재시작을 주입·복구하고 각각·최종 대사 |

**정상 결과**

- 마지막 줄 `PASS functional: A + faults none; not run [...]` 또는 `PASS recovery: A + faults ['B1', 'B5', 'B9']`, 종료 코드 0.
- `.tmp/020/<run>/`에 결과가 남는다.

| 파일 | 내용 |
|---|---|
| `ci-suite.json` | 단계별 명령·종료 코드·소요 시간, 첫 실패 단계 |
| `ci-verdict.json` | 실행 범위 판정. functional이면 B·C가 `notRun`, recovery면 B1/B5/B9만 성공 |
| `reconciliation-final.json` | 최종 대사. 정상은 `errors=[]`와 안정 시간 30초 이상 |
| `negative-contracts.json` | 손상 사본 8종이 각각 오류로 검출됐는지 |
| `results.json`, `failure-*.json` | 단계별 결과와 실패 원인 |

```powershell
Get-Content ".tmp/020/$run/ci-verdict.json" -Raw | ConvertFrom-Json | Select-Object ok, scope
Get-Content ".tmp/020/$run/reconciliation-final.json" -Raw | ConvertFrom-Json | Select-Object errors, stableSeconds
```

**실행 중 직접 호출해 보기**(run이 떠 있을 때)

```powershell
Invoke-RestMethod 'http://127.0.0.1:20000/api/group-purchases'
try { Invoke-WebRequest 'http://127.0.0.1:20000/api/operations/payment/partitions' } catch { [int]$_.Exception.Response.StatusCode }
```

목록에 시나리오가 만든 공동구매가 보이고, 운영 API는 비로그인 `401`이다.

**실패했을 때**

suite는 첫 실패 단계의 종료 코드로 멈추고 재시도하지 않는다(`FAIL phase <단계> exit <코드>`). 이때 판정은 하지 않으므로 `ci-verdict.json`이 없다. `ci-suite.json`의 `verdict.reason`에서 단계를, 같은 디렉터리의 `failure-*.json`·`results.json`에서 업무 원인을 본다. 스택은 진단할 수 있게 떠 있다. 원인을 고친 뒤에는 **새 run 이름**으로 다시 실행한다.

**종료·재개**

```powershell
python scripts/check-system.py stop --run $run      # 볼륨 보존 down
python scripts/check-system.py resume --run <run>   # 기존 run 다시 기동(소비는 저장된 offset부터)
python scripts/check-system.py reconcile --run <run> # 완성된 run의 읽기 전용 최종 대사
```

- `resume`은 처음 활성화 때처럼 처음부터 읽기(bootstrap)를 허용하지 않고 저장된 offset에서 이어간다. offset 초기화·원장 삭제·`down -v`는 제공하지 않는다.
- 다른 020 run이 떠 있으면 새 run이 포트 충돌로 실패한다. 먼저 `stop`한다.
- 중단된 기능 시나리오를 이어가는 방법(`finish-functional`)과 강제 종료 뒤 판단은 [020 종료·중단·재개](implementation/020-full-system-verification.md#stop-resume)를 따른다.

**더 긴 재현**

| 범위 | 명령·절차 | 근거 |
|---|---|---|
| 장애 B1~B12 전체 | `python scripts/check-system.py faults --run <run>`(생략 시 미완료 시나리오 순서대로), 개별은 `--scenario B<n>` | [B1~B7](implementation/020-full-system-verification.md#session-2), [B8~B12](implementation/020-full-system-verification.md#session-3) |
| k6 부하 C | `python scripts/check-system.py load --run <run> --cell <cell>`, 개선 후 비교는 `--improved` | [기준 측정](implementation/020-full-system-verification.md#session-4), [개선 후 측정](implementation/020-full-system-verification.md#session-5) |

<a id="interpreting"></a>

## 결과 해석

**HTTP 응답 구분**: 실패 응답은 공통 오류 형식의 `code`와 `X-Request-Id`를 가진다. 같은 요청 ID로 서비스 로그를 찾는다.

| 상태 | 의미 | 대표 `code` |
|---|---|---|
| 401 | 로그인 필요·세션 만료 | `UNAUTHENTICATED` |
| 403 | CSRF 토큰 누락·불일치, 또는 역할 부족 | `CSRF_INVALID`, `SELLER_ROLE_REQUIRED` 등 |
| 409 | 정상적인 업무 거절(상태·수량·기한·같은 멱등 키 다른 내용) | `PAYMENT_WINDOW_CLOSED`, `PARTICIPATION_NOT_PAYABLE` 등 |
| 400 | 입력 형식·값 오류, 멱등 키 누락·형식 오류 | `INVALID_JSON`, `INVALID_IDEMPOTENCY_KEY` 등 |
| 503·504 | 시스템 문제. 결과가 **확정되지 않음** | — |

409는 시스템 장애가 아니다. 같은 요청도 업무 상태가 바뀐 시점에 따라 다른 거절 코드가 나올 수 있다(예: 마감 직후 `APPLIED` 참여는 `PAYMENT_WINDOW_CLOSED`, 마감 작업이 참여를 취소한 뒤에는 `PARTICIPATION_NOT_PAYABLE`).

**회차 개시 504 — 알려진 한계**

모집 목표를 채우는 마지막 참여 요청이 같은 트랜잭션에서 결제 회차를 열고 안내·Outbox 행을 모두 쓴다. 참여가 매우 많은 회차(실측 5,760건)에서는 이 요청이 Gateway 응답 제한 5초를 넘어 504가 날 수 있다. 서버는 이미 커밋했을 수 있으므로 **같은 `Idempotency-Key`로 같은 요청을 다시 보내** 커밋된 원본 결과를 받는다. 다른 키로 보내면 새 요청이 된다. 5초 제한은 완화하지 않았다. [발견과 합의](implementation/020-full-system-verification.md#finding-round-open-504)

**부하 수치 읽기**

- 단일 호스트 Docker Desktop의 로컬 측정이다. 다중 브로커·다중 호스트·실제 외부 업체 환경의 성능을 보장하지 않는다.
- 결제 10RPS 접수 시 접수→최종 반영 p95는 Outbox drain continuation 적용 전 약 490초, 적용 후 15~18초였다. 조건·셀별 수치는 [기준 측정](implementation/020-full-system-verification.md#session-4)과 [개선 후 측정](implementation/020-full-system-verification.md#session-5)이 원본이다.
- 그 뒤 Gateway DNS 캐시 TTL 수정([020 후속 CI 수정](implementation/020-full-system-verification.md#ci-fix))이 들어갔고, 이후 k6 6셀과 B 전체를 다시 실행하지 않았다. 수치는 측정 당시 소스 기준이다.
- 설계의 초기 목표는 목표값이며 실측 결과가 아니다.

<a id="data-policy"></a>

## 데이터와 원장 보존

- 일반 기동과 020 run 모두 종료 시 이름 있는 볼륨을 보존한다.
- 업무 결과·집계·원장을 SQL로 직접 맞추는 절차는 제공하지 않는다. 대사 불일치는 원인을 조사하는 대상이다.
- Kafka offset reset, 원장 삭제, `down -v`, `volume prune`을 안내하지 않는다. 디스크를 정리하려면 `docker volume ls`로 대상 프로젝트 볼륨만 확인하고 직접 판단한다.

[루트 README](../README.md) · [CI 안내](ci.md) · [문서 안내](README.md)
