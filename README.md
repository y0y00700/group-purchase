# 목표 달성형 공동구매

판매자가 정한 수량만큼 결제가 완료되면 구매를 확정하고, 최종 마감까지 수량이 부족하면 결제금을 전액 환불하는 공동구매 백엔드입니다. 예를 들어 기준 수량이 **100개**라면 처음에는 **120개**까지 참여 신청을 받습니다. 결제 회차에서 100개가 결제되면 즉시 성사되고, 90개만 결제된 채 회차가 끝나면 최종 마감 전까지 부족한 10개를 다시 모집합니다. [공동구매 업무 규칙](Docs/design/business-rules.md#workflow)

구매자와 판매자는 Gateway를 통해 API를 호출합니다. 결제 요청을 접수한 뒤 공동구매·결제·알림 서비스가 Kafka로 작업을 이어가며, 로컬에서도 PG 승인·환불 내역과 알림 수신 기록을 대조할 수 있습니다.

**기술 구성** · Java 21 · Spring Boot 4.0.9 · Spring Cloud 2025.1.4 · Gradle 9.8.2 · PostgreSQL · Kafka · Docker Compose

## 인프라 구성도

기본 실행 환경은 단일 호스트의 Docker Compose입니다. 상시 서비스 16개가 같은 Compose 네트워크에서 통신하고, `kafka-init`은 업무 토픽과 실패 메시지 보관용 토픽을 준비한 뒤 종료합니다. 아래 그림의 포트는 기본 설정값입니다. [Compose 정의](compose.yml)

아래는 요약 그림입니다. 실제 migration·라우트·Compose와 대조한 상세 도식(서비스별 ERD, 시스템 구조, 결제·환불·운영 재처리 시퀀스, 포트·볼륨·기동 의존성)은 [설계 산출물](Docs/artifacts/README.md)에 SVG와 Mermaid 원본으로 있습니다.

### API와 결제·알림 경로

```mermaid
flowchart TB
    client["구매자 · 판매자 · 운영자"] -->|HTTP · localhost:8000| gw["API Gateway"]
    gw -->|로그인 · 세션 확인| member["회원 서비스"]
    gw -->|모집 · 참여 · 결제 접수| purchase["공동구매 서비스"]
    gw -.->|운영 복구 API| payment["결제 서비스"]
    gw -.->|운영 복구 API| notice["알림 서비스"]

    purchase -->|결제 명령 · 알림 의뢰| kafka["Kafka · 단일 브로커"]
    kafka -->|결제 명령| payment
    payment -->|승인 · 환불 결과| kafka
    kafka -->|결제 결과| purchase
    kafka -->|알림 의뢰| notice

    payment -->|HTTP| pg["PG Mock"]
    pg --> pgdb[("PG 전용 PostgreSQL")]
    notice -->|HTTP| receiver["업무 알림 수신기"]
    receiver --> receipts[("수신 기록 · SQLite")]
```

공동구매 서비스는 결제 접수와 발행할 명령을 같은 DB 트랜잭션에 저장합니다(Outbox). 소비 서비스는 메시지 처리 기록(Inbox)과 업무 변경을 함께 커밋한 뒤 Kafka 오프셋을 반영합니다. PG 응답이 유실되면 같은 거래 키로 결과를 확인해 중복 승인을 방지합니다. [결제·메시지 설계](Docs/design/payment-and-messaging.md)

### 서비스 발견과 데이터 저장

```mermaid
flowchart LR
    gw["API Gateway"] -->|서비스 주소 조회| discovery["Eureka"]
    apps["회원 · 공동구매<br/>결제 · 알림"] -->|서비스 주소 등록| discovery
    gw -->|설정 조회| config["Config Server"]
    apps -->|설정 조회| config
    discovery -->|설정 조회| config
    config -->|읽기 전용| repo["config-repo/"]
    apps -->|서비스별 계정| db[("업무 PostgreSQL<br/>서비스별 DB 4개")]
```

Gateway는 보호 API 요청을 받으면 회원 서비스에서 세션과 권한을 확인하고, 상태를 바꾸는 요청에는 CSRF 검사를 적용합니다. 네 업무 서비스는 각자 소유한 DB에 기록합니다. PG Mock은 별도 PostgreSQL 인스턴스에 거래를 기록하므로 결제 서비스의 기록과 PG의 승인·환불 내역을 서로 대조할 수 있습니다. [Gateway 라우트](config-repo/api-gateway.yml) · [업무 DB 구성](infrastructure/postgres) · [PG Mock](infrastructure/pg-mock)

### 모니터링과 운영 알림 경로

```mermaid
flowchart LR
    graf["Grafana"] -->|지표 조회| prom["Prometheus"]
    prom -->|직접 수집| apps["Spring 앱 8개<br/>Actuator"]
    prom -->|경보 발행| am["Alertmanager"]
    am -->|HTTP 웹훅| ops["운영 알림 수신기<br/>전용 SQLite"]
```

Prometheus는 각 앱의 `/actuator/prometheus`를 직접 수집합니다. Gateway 지표는 컨테이너 내부 관리 포트 `9000`을 사용합니다. 운영 알림은 업무용 Kafka와 독립된 HTTP 경로로 전달되므로 Kafka가 중단돼도 장애와 복구를 기록할 수 있습니다. [수집 대상](infrastructure/observability/prometheus/prometheus.yml) · [운영 알림 경로](infrastructure/observability/alertmanager/alertmanager.yml)

## 로컬에서 실행하기

Docker Desktop의 Linux 컨테이너 엔진을 시작하고 Python 3.12 이상이 있는 환경에서 진행합니다. 아래 명령은 저장소 루트의 PowerShell 기준입니다. 첫 빌드에는 이미지와 의존성을 내려받을 인터넷 연결이 필요합니다.

```powershell
.\scripts\prepare-local-secrets.ps1
docker compose config --quiet
docker compose up --build -d --wait --wait-timeout 300
docker compose ps -a
python scripts/check-gateway.py
Invoke-RestMethod 'http://localhost:8000/api/group-purchases'
```

정상 기동 시 상시 서비스는 `healthy`입니다. `kafka-init`은 업무 토픽과 DLT 6개를 만든 뒤 `Exited (0)`로 끝나며, `--wait`는 이 종료를 기다리지 않으므로 직후에는 `Up`으로 보일 수 있습니다. Gateway 검사는 서비스 등록이 전파될 때까지 기다렸다가 공개 ping의 `pong`과 비공개 경로의 차단을 확인합니다. 마지막 명령은 인증 없이 공개 공동구매 목록을 조회합니다.

| 확인할 곳 | 기본 주소 | 확인할 내용 |
|---|---|---|
| Gateway | [공개 ping](http://localhost:8000/api/group-purchases/ping) | 공동구매 서비스에서 반환한 `pong` |
| Eureka | [대시보드](http://localhost:8761/) | 업무 서비스 등록 상태 |
| Grafana | [대시보드](http://localhost:3000/) | 서비스 상태·업무 적체·알림. 최초 로그인은 `admin`과 로컬 `secrets/grafana_admin_password` 사용 |
| Prometheus | [수집 대상](http://localhost:9090/targets) | 앱별 지표 수집 상태 |
| Alertmanager | [알림 화면](http://localhost:9093/) | 현재 발생한 운영 경보 |

일반 기동에서는 공동구매·결제·알림의 Kafka 소비가 기본적으로 꺼져 있습니다. 결제와 알림까지 확인하려면 아래 통합 검증을 사용합니다. 포트 표, 자주 나는 실패와 조치는 [실행·재현 안내](Docs/runbook.md#general)에 있습니다. 일반 환경은 다음 명령으로 로그를 확인하고 종료합니다. `down`은 DB·Kafka·수신 기록을 포함한 이름 있는 볼륨 8개를 보존합니다.

```powershell
docker compose logs --tail=100 api-gateway group-purchase-service
docker compose down
```

## 브라우저에서 공동구매 사용하기

로컬 secret을 준비한 뒤 저장소 루트에서 화면 프로필을 실행하고 [공동구매 화면](http://127.0.0.1:8070/)을 엽니다.

```powershell
docker compose --profile web up --build -d --wait --wait-timeout 240 web member-service group-purchase-service
```

판매자는 **내 공동구매**에서 초안을 등록·수정·게시하고, 구매자는 공개 상품에서 참여한 뒤 **내 참여**에서 상태를 확인할 수 있습니다. 기본 Compose에서는 결제 회차가 열리지 않습니다. 데모 계정 준비, 수동 확인, Kafka와 PG Mock을 쓰는 로컬 Playwright 실행은 [022 화면 직접 테스트](Docs/implementation/022-frontend.md#seller-manual-test)를 따릅니다.

## 결제 흐름 재현하기

JDK 21을 `JAVA_HOME`에 지정하고 Docker와 로컬 secret을 준비합니다. 검증기는 전용 Compose 프로젝트와 새 원장을 만들고, Kafka 토픽을 확인한 뒤 소비를 활성화합니다. 검증용 Gateway는 `localhost:20000`입니다. 검증 실행끼리는 포트를 공유하므로 한 번에 하나씩 실행합니다. [검증용 포트 구성](infrastructure/verification/compose-020.yml)

```powershell
.\gradlew.bat bootJar :group-purchase-service:systemProbeJar :payment-service:systemProbeJar :payment-service:paymentProbeJar :notification-service:notificationProbeJar --no-daemon
if ($LASTEXITCODE -ne 0) { throw '검증용 JAR 빌드 실패' }

$run = 'demo-' + (Get-Date -Format 'yyyyMMdd-HHmmss')
python scripts/ci-system-suite.py --suite functional --run $run
```

성공하면 마지막 줄에 `PASS functional`이 표시됩니다. 결제·환불·알림 결과와 서비스별 원장을 대조한 판정은 `.tmp/020/<run>/ci-verdict.json`에 남습니다. 실패하면 같은 디렉터리의 `ci-suite.json`에서 중단된 단계를 확인합니다. 확인 후 같은 PowerShell 창에서 검증 환경을 종료합니다.

```powershell
python scripts/check-system.py stop --run $run
```

새 실행 이름과 `--suite recovery`를 사용하면 Outbox 발행 중단, Kafka 중단, Kafka 중단 중 결제 서비스 재시작까지 재현합니다. 결과 파일 해석, 재개, 장애 전체·부하 재현, HTTP 오류 구분과 회차 개시 504 대처는 [실행·재현 안내](Docs/runbook.md#system-run)를 참고하세요.

## 검증 결과

- **장애 복구** — 전체 통합 검증에서 장애 시나리오 12개를 실행하고, 복구 후 서비스 DB·PG 거래·알림 수신 기록을 대조했습니다. [통합 검증 결과](Docs/implementation/020-full-system-verification.md#final-evaluation)
- **부하** — 로컬 단일 호스트에서 k6로 분산·집중 부하를 비교했습니다. 초당 10건의 결제를 접수할 때 Outbox가 밀린 메시지를 연속으로 발행하도록 개선해, 접수부터 최종 반영까지 걸린 시간의 p95를 약 490초에서 15~18초로 줄였습니다. 참여 5,760건인 회차에서는 개시 요청이 Gateway 제한 시간 5초를 넘어 504를 반환할 수 있습니다. [개선 전후 측정](Docs/implementation/020-full-system-verification.md#session-5) · [회차 개시 한계와 재요청 방법](Docs/implementation/020-full-system-verification.md#finding-round-open-504)
- **CI** — GitHub Actions는 PR과 `main` push에서 빌드·테스트, Compose, 공동구매 Saga, 업무 알림, 운영 복구, 관측 환경을 6개 job으로 검사합니다. 수동 실행에서 `functional` 또는 `recovery`를 선택하면 통합 검증 job이 추가됩니다. 로컬 전체 빌드와 테스트는 `.\gradlew.bat build`로 실행합니다. [CI 안내](Docs/ci.md) · [CI 정의](.github/workflows/ci.yml) · [검증 기록](Docs/implementation/021-ci-and-reproducibility.md#session-a-remote)

서비스별 소스는 [업무 서비스](services)와 [인프라](infrastructure)에 있습니다. 설계 결정은 [설계 문서](Docs/README.md), 단계별 구현 근거와 직접 실행 예시는 [구현 목록](Docs/implementation/README.md)에서 확인할 수 있습니다.
