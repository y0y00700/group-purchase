# CI 검사 안내

기준 2026-12-08 KST · [CI 정의](../.github/workflows/ci.yml) · 023 검증 상태는 [023 결과](implementation/023-ci-lightweight-review.md)에 있다.

이 문서는 GitHub Actions의 각 job이 무엇을 검사하는지, 실패했을 때 어디를 보는지, 로컬에서 어떤 명령으로 같은 검사를 재현하는지 안내한다. 최초 기동·업무 재현 절차는 [실행·재현 안내](runbook.md)를 따른다. 각 job이 띄우는 Compose 구성과 검사 대상 흐름의 그림은 [로컬 Compose 인프라](artifacts/infrastructure/local-compose.md), [시스템 구조](artifacts/sa/system-architecture.md), [대표 요청·복구 시퀀스](artifacts/sa/request-and-recovery-flows.md)에 있다.

<a id="triggers"></a>

## 실행 조건

| 이벤트 | 실행되는 job |
|---|---|
| `main` 대상 pull request | `change-scope`와 `PR checks`. 변경 경로에 따라 프런트·백엔드·Compose 설정 검사 추가 |
| 수동 실행(`workflow_dispatch`) | 두 입력이 모두 `none`이면 프런트·백엔드 기본 검사. 선택한 통합 검사가 있으면 해당 job만 실행 |

병합 전 CI를 실행하려면 `main`을 대상으로 PR을 연다. `main` 직접 push와 병합 직후 push는 이 workflow를 시작하지 않는다.

| PR 변경 범위 | 추가 job |
|---|---|
| 루트 `README.md` 또는 `Docs/` 아래 `.md`·`.mmd`·`.svg`만 | 추가 job 없음. `change-scope`에서 `git diff --check` 실행 |
| `frontend/`의 소스·E2E·npm·프로젝트 도구 설정 | `Frontend checks` |
| 서비스·인프라의 소스·테스트·리소스 또는 Gradle 설정·wrapper | `Build and test` |
| 두 제품 영역, 공통 파일 또는 분류되지 않은 경로 | `Frontend checks`와 `Build and test` |
| Compose 정의, 빈 diff 또는 비교 불가 | `Frontend checks`, `Build and test`, `Compose configuration` |

`change-scope`는 PR base와 head의 공통 조상부터 head까지 비교한다. 이동은 양쪽 경로를 판정한다. `PR checks`에서 경로 판정과 선택된 검사의 결과를 확인할 수 있다. 선택된 검사가 실패·취소·건너뜀 상태이면 집계가 실패한다. [경로 판정 스크립트](../scripts/ci-change-scope.py)

권한은 `contents: read`뿐이다. 각 job은 독립 runner에서 실행한다. Compose를 기동하는 job은 전용 secret과 프로젝트를 사용하고, 종료 시 볼륨을 보존한다. 컨테이너와 DB는 해당 job에서만 사용한다.

<a id="jobs"></a>

## job별 검사

| job ID · 표시 이름 | 검사 내용 | Compose 프로젝트 · 추가 overlay | 제한 시간 | 참고 소요\* |
|---|---|---|---|---|
| `change-scope` · Changed paths and documentation whitespace | PR 경로 판정과 문서 전용 diff의 공백 검사 | 없음 | 5분 | 023 원격 미실행 |
| `frontend` · Frontend checks | `.nvmrc`의 Node.js로 `npm ci`, ESLint, TypeScript, Vitest, Vite 빌드 | 없음 | 10분 | 원격은 022 PR Checks 참조 |
| `build-test` · Build and test | CI Python 회귀(`test_ci_*.py`), 020 대사 회귀(`test_system_verification.py`), Gradle `build`(전체 단위·통합 테스트, 알림 수신기 포함) | 없음 | 25분 | 9분 20초 |
| `compose-config` · Compose configuration | 기본·`web`·PG Mock·알림·관측·020 조합에서 `docker compose config --quiet` | `group-purchase-023-config` · 설정 해석만 수행 | 5분 | 023 원격 미실행 |
| `pr-checks` · PR checks | PR 경로 판정과 기본 검사 결과 집계 | 없음 | 5분 | 023 원격 미실행 |
| `compose-smoke` · Images and Compose smoke test | 기본·020 Compose 정의 유효성, 10개 서비스 기동, Kafka 계약·Outbox·Inbox/DLT·PG Mock·결제 처리기·DB 경계·적용 설정·Eureka·Gateway 라우팅·회원 인증·Gateway 호출자 신뢰·API 관측 | `group-purchase-015` · pg-mock | 20분 | 9분 48초 |
| `saga-smoke` · Isolated Saga product flows | 016 Saga 정상·취소·기한·복구와 실제 EOF | `group-purchase-016` · pg-mock | 30분 | 17분 5초 |
| `notification-smoke` · Isolated notification product and recovery | 017 알림 수신기 SQLite 계약, 실제 생산자 payload·수신 기록·재시도 | `group-purchase-017` · pg-mock, notification-mock | 35분 | 21분 36초 |
| `operations-smoke` · Isolated operational recovery API | 018 운영자 HTTP 원본 복구·영속 재시도·원장 | `group-purchase-018` · pg-mock, notification-mock | 35분 | 10분 45초 |
| `observability-smoke` · Isolated observability and independent operations alerts | 019 Prometheus·Alertmanager 정의 검사, Kafka/DB 장애 중 운영 알림·웹훅 재전달·볼륨 보존 | `group-purchase-019` · pg-mock, notification-mock, observability | 50분 | 34분 57초 |
| `system-verification` · Manual full system verification | 수동 선택 시만. 새 020 전용 run에서 [functional 또는 recovery suite](#manual-suite) | `group-purchase-020-ci-<run_id>-<attempt>` · compose-020 | functional 60분 · recovery 90분 | 원격 미실행 |

\* 참고 소요는 PR #22 head `21d33c8`의 [CI 47223044526](https://github.com/y0y00700/group-purchase/actions/runs/47223044526) 1회 실측이다. runner 상태와 이미지 캐시에 따라 달라지며 성능 기준이 아니다. 수동 job의 제한 시간은 계획의 임시 상한이다.

모든 Gradle 호출은 [`ci-gradle.py`](../scripts/ci-gradle.py)를 거친다. 이 래퍼는 **Gradle task가 시작되기 전** 플러그인·의존성 해석 중 Maven Central HTTP 429만 재시도한다. 컴파일·테스트·제품 실패는 재시도하지 않고 원래 종료 코드를 유지한다.

<a id="manual-suite"></a>

## 수동 통합 검증

Actions → CI → Run workflow에서 `integration_suite` 또는 `system_suite`를 고른다. 두 입력을 선택하면 해당 통합 job 두 개가 각각 실행된다. 병합 전에는 023 workflow가 올라간 브랜치를 CLI의 `--ref`에 지정한다. [GitHub 수동 실행 안내](https://docs.github.com/en/actions/how-tos/manage-workflow-runs/manually-run-a-workflow)

| `integration_suite` | 실행 job |
|---|---|
| `none` | 선택하지 않음 |
| `compose` | `compose-smoke` |
| `saga` | `saga-smoke` |
| `notification` | `notification-smoke` |
| `operations` | `operations-smoke` |
| `observability` | `observability-smoke` |

| `system_suite` | 실행 범위 | 판정 |
|---|---|---|
| `none` | 선택하지 않음 | — |
| `functional` | `prepare --build → activate → functional`. 020 A 기능 시나리오 5개·보안·결과 재전달, 30초 이상 간격의 안정 대사 2회, 손상 사본 8종 거부 | A 성공만 표시. B1~B12·C는 `notRun` |
| `recovery` | functional 뒤 `faults --scenario B1`, `B5`, `B9`, 최종 `reconcile` | A와 B1/B5/B9만 성공 표시. 나머지 B·C는 `notRun` |

```powershell
gh workflow run ci.yml -f integration_suite=saga
gh workflow run ci.yml -f system_suite=functional
gh workflow run ci.yml -f integration_suite=observability -f system_suite=recovery
```

B1~B12 전체와 k6 부하(C)는 [020 장기 재현 절차](implementation/020-full-system-verification.md#final-evaluation)로 실행한다. 로컬 대응 명령은 [실행·재현 안내의 업무 전체 재현](runbook.md#system-run)과 같다.

<a id="evidence"></a>

## 증거 artifact

아래 표의 job은 종료 시 증거를 수집하며, 앞 단계가 실패해도 수집 단계가 실행된다(`always()`). `frontend`의 결과는 해당 job 로그에서 확인한다.

1. 진단 저장(실패 시): `docker compose ps -a`, 최근 로그.
2. 정리: 볼륨을 보존하는 `down` 또는 020 `stop`.
3. 증거 선별: [`ci-evidence.py collect`](../scripts/ci-evidence.py)가 허용한 파일만 숨김 경로가 없는 staging에 복사하고 `evidence-index.json`을 쓴다.
4. 업로드: `<job>-evidence-<run_id>-<attempt>`(수동 job은 `system-verification-<suite>-evidence-...`), 14일 보관, 파일이 없으면 업로드 단계 오류.

| job | 필수 증거 | 선택 증거 |
|---|---|---|
| `build-test` | 세 검사의 콘솔 로그, 서비스·인프라 JUnit XML | 테스트 HTML 보고서 |
| `compose-smoke` | 없음(`evidence-index.json`만 실행 식별용으로 보관) | 진단 로그·Eureka 응답 |
| `saga-smoke` / `notification-smoke` / `operations-smoke` | `.tmp/016-baseline/product` / `017` / `018` | 진단 로그 |
| `observability-smoke` | `.tmp/019-baseline` | 진단 로그 |
| `system-verification` | 해당 020 run 디렉터리의 허용 파일, runner 자원·도구 버전 | 진단 로그 |

`evidence-index.json`에서 볼 항목:

- `result`: `complete`(필수 증거 모두 있음) 또는 `incomplete`.
- `missing[].reason`
  - `required-empty`: 성공한 job인데 필수 증거가 없음. 수집기가 종료 코드 2로 job을 실패시킨다.
  - `not-generated-after-failure`: 앞 단계 실패로 생성되지 않음. 원래 실패가 원인이며 수집기는 실패를 덧붙이지 않는다.
- `files[]`: staging 경로·원래 경로(`source`)·크기·SHA-256. 점으로 시작하는 경로 구간은 `dot-` 접두로 바뀌어 있다(`upload-artifact`의 숨김 파일 제외 회피).
- `excluded[]`, `redacted[]`: 계정·자격 증명 파일 등 제외한 경로와 로그에서 가린 줄 수. 비밀값 자체는 기록하지 않는다.
- checkout SHA와 PR head SHA를 구분해 기록한다. PR 이벤트의 checkout은 GitHub 병합 커밋이다.

artifact를 내려받아 해시를 대조하는 PowerShell 예시:

```powershell
$runId = '<Actions run ID>'
gh run download $runId -n "saga-smoke-evidence-$runId-1" -D ".tmp/ci-download/saga"
$index = Get-Content .tmp/ci-download/saga/evidence-index.json -Raw | ConvertFrom-Json
$index.result
$index.files | ForEach-Object {
  $hash = (Get-FileHash -Algorithm SHA256 (Join-Path .tmp/ci-download/saga $_.path)).Hash.ToLower()
  if ($hash -ne $_.sha256) { "MISMATCH $($_.path)" }
}
```

정상은 `complete`와 출력 없음이다. `build-test`의 HTML 보고서는 경로가 길어 Windows에서 일부 압축 해제가 실패할 수 있다(MAX_PATH). 이 경우 zip 항목을 직접 읽거나 WSL·Linux에서 확인한다.

<a id="failures"></a>

## 실패 해석

| 증상 | 먼저 볼 곳 | 해석 |
|---|---|---|
| `PR checks` 실패 | 집계 로그의 `reason`, `selected`, `result` | 경로 판정 job의 실패나 선택한 job의 실패·취소·건너뜀을 확인한다. `docs-only`에서 공백 오류가 나면 `change-scope` 로그에 파일과 줄 번호가 나온다 |
| `Compose configuration` 실패 | 실패한 `docker compose config --quiet` 단계 | 프로필·overlay 조합, YAML, 변수와 서비스 의존성을 확인한다 |
| Gradle 단계의 `Received status code 429` | job 로그 | task 시작 전이면 래퍼가 재시도한다. task 시작 후의 429는 재시도하지 않는다. 코드 결함이 아니면 재실행으로 확인한다 |
| `No servers available for service: <name>` 직후 검증기 실패 | 진단 `compose-logs.log`, Eureka 응답 | 재시작한 Gateway의 서비스 목록 캐시가 갱신되기 전 호출한 **검증기 대기 경쟁**이었던 사례가 있다. 검증기는 `gateway_routes_ready`로 공동구매·회원 경로 200을 기다린다. 새 검증기가 같은 대기를 빠뜨렸는지 먼저 확인한다 |
| 수집 단계 종료 코드 2 | `evidence-index.json`의 `missing` | 성공한 검사가 필수 증거를 남기지 않았다. 검증기 출력 경로나 workflow 경로 패턴을 확인한다 |
| `system-verification`의 `FAIL` 판정 | artifact의 `ci-suite.json`(단계별 시간·첫 실패 단계), `ci-verdict.json`, `failure-*.json`, `results.json` | suite는 첫 실패 단계에서 멈추고 재시도하지 않는다. 같은 run 이름은 재사용할 수 없다 |
| 업무 409·422를 실패로 보고한 검증기 | 해당 검증기의 기대 코드와 실제 응답 본문 | 마감 직후 참여 상태에 따라 같은 요청이 `PAYMENT_WINDOW_CLOSED` 또는 `PARTICIPATION_NOT_PAYABLE`로 거절되는 것처럼, 업무 상태 순서에 따른 정상 거절인지 먼저 구분한다([사례](implementation/021-ci-and-reproducibility.md#saga-deadline-check)) |

<a id="local"></a>

## 로컬에서 같은 검사 실행

저장소 루트의 PowerShell 기준이다. 전제는 Docker Desktop(Linux 엔진), JDK 21의 `JAVA_HOME`, Python 3.12 이상, `.\scripts\prepare-local-secrets.ps1`로 만든 `secrets/`다. 로컬 Gradle은 `ci-gradle.py`(Linux용 `bash gradlew` 호출) 대신 `.\gradlew.bat`을 직접 쓴다.

경로 판정과 Compose 설정 검사만 확인하려면 [023 직접 테스트](implementation/023-ci-lightweight-review.md#manual-tests)의 별도 명령을 사용한다.

**frontend**는 [`.nvmrc`](../frontend/.nvmrc)의 Node.js를 사용한다.

```powershell
Push-Location frontend
try {
    npm.cmd ci
    npm.cmd run lint
    npm.cmd run typecheck
    npm.cmd run test
    npm.cmd run build
} finally {
    Pop-Location
}
```

Playwright는 로컬에서 실행한다. Docker와 데모 계정 준비는 [022 화면 직접 테스트](implementation/022-frontend.md#seller-manual-test)를 따른다.

**build-test** — Docker 불필요(Gradle 통합 테스트의 Testcontainers는 Docker 필요)

```powershell
python -m unittest discover -s scripts -p 'test_ci_*.py' -v
python -m unittest discover -s scripts -p 'test_system_verification.py' -v
.\gradlew.bat build --no-daemon
```

**Compose 기반 job** — workflow의 `COMPOSE_PROJECT_NAME`·`COMPOSE_FILE`을 그대로 쓰되, Windows에서는 `COMPOSE_FILE` 구분자가 `:` 대신 `;`이다. 기존 로컬 볼륨과 섞이지 않도록 프로젝트 이름은 새 이름을 권장한다. 예: Saga job

```powershell
$project = 'group-purchase-016-local'
$env:COMPOSE_PROJECT_NAME = $project
$env:COMPOSE_FILE = 'compose.yml;infrastructure/pg-mock/compose-verification.yml'
.\gradlew.bat :member-service:bootJar :group-purchase-service:bootJar :payment-service:bootJar :payment-service:paymentProbeJar --no-daemon
docker compose up --build --wait --wait-timeout 240
python scripts/check-saga.py --project $project --lifecycle
docker compose down
Remove-Item Env:COMPOSE_PROJECT_NAME, Env:COMPOSE_FILE
```

다른 job은 [workflow](../.github/workflows/ci.yml)의 같은 job에서 빌드 대상·overlay·검증기 명령만 바꾼다. 각 단계에서 실제로 실행한 PowerShell 절차와 기대 결과는 단계별 직접 테스트에 있다.

| job | 단계별 직접 테스트 |
|---|---|
| `compose-smoke` | [015 결제 도메인](implementation/015-payment-domain.md#manual-tests), 앞 단계 검사기는 [구현 목록](implementation/README.md)의 각 결과 |
| `saga-smoke` | [016 Saga](implementation/016-group-purchase-saga.md#manual-tests) |
| `notification-smoke` | [017 알림](implementation/017-notification-domain.md#manual-tests) |
| `operations-smoke` | [018 운영 복구](implementation/018-operational-recovery-api.md#manual-tests) |
| `observability-smoke` | [019 관측](implementation/019-observability-environment.md#manual-tests) |
| `system-verification` | [실행·재현 안내](runbook.md#system-run), [021 A 직접 테스트](implementation/021-ci-and-reproducibility.md#session-a-user-test) |

위 Saga 예시는 workflow 명령을 PowerShell로 옮긴 것이며 이번 문서 작성에서 다시 실행하지 않았다. 단계별 링크의 절차는 해당 단계에서 실행·기록한 것이다. 기본 일반 기동과 같은 호스트 포트를 쓰는 job overlay가 있으므로 다른 스택을 먼저 내린다.

<a id="remote-status"></a>

## 원격 확인 상태

| 항목 | 상태(확인 시점) |
|---|---|
| 021 당시 자동 6개 job | PR #22 head `21d33c8` [47223044526](https://github.com/y0y00700/group-purchase/actions/runs/47223044526) 전부 성공, artifact 6개 해시 대조 일치(2026-12-04). main 병합 커밋 `c290bb3` [47260424937](https://github.com/y0y00700/group-purchase/actions/runs/47260424937) 성공(2026-12-06 조회) |
| 022 `frontend` | 로컬에서 동일한 npm 명령이 모두 통과했다. 착수 시점 원격 근거는 [022 결과](implementation/022-frontend.md#session-c), 최신 PR 상태는 [인계](handoff.md) 참조 |
| 수동 `system-verification` 원격 실행 | **미검증.** 로컬 대응 실행(functional·recovery 새 run 각 1회 PASS)만 확인 |
| Ruleset·required check | 023 착수 시 `main`에 적용되는 ruleset과 classic required check가 없음을 확인 |
| 023 workflow의 job 선택 | `actionlint`와 로컬 조건·집계 검사 통과. 원격 job 선택과 시간은 [023 결과](implementation/023-ci-lightweight-review.md)에서 추적 |

이후 실행 결과는 각 PR의 Checks 탭이 최신이다. 이 표는 위 시점의 확인 기록이며 현재 상태를 보장하지 않는다.

[실행·재현 안내](runbook.md) · [루트 README](../README.md) · [문서 안내](README.md)
