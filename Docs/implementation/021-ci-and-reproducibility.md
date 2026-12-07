# 021. CI 확장·재현 문서·최종 도식 결과

2026-12-06 KST · **021 로컬 구현·검증 완료(A·B·C, 21/21).** A는 수정 head `21d33c8`의 PR CI 6개 job 성공과 원격 artifact 6개 해시 대조까지 확인([원격 확인](#session-a-remote)), B는 문서 명령으로 일반 기동을 새로 대조했다([B 결과](#session-b)), C는 실제 migration·라우트·Compose와 대조한 도식 16개를 만들었다([C 결과](#session-c), [최종 평가](#final-evaluation)). 범위·선택·완료 기준은 [021 계획](plan/021-ci-and-reproducibility.md#execution-summary)이 소유한다. 이 문서는 세션별 실제 변경·검증 근거를 누적한다.

<a id="session-a"></a>

## 세션 A — CI 증거 수집·수동 전체 통합 검증

### 착수 기준

| 항목 | 착수 때 새로 확인한 값 (2026-12-04 KST) |
|---|---|
| 최신 main | `588971d20c34dc0b94f64d28ab255f9ac63e3c36`([PR #21](https://github.com/y0y00700/group-purchase/pull/21) 병합). `git fetch`로 로컬 `origin/main`을 `1d34020`에서 갱신했다 |
| 열린 PR | 없음(#19~#21 모두 MERGED) |
| PR #21 최종 head `5a0bd7a` CI | [47196429595](https://github.com/y0y00700/group-purchase/actions/runs/47196429595) 성공(이전 인계 기록 재사용) |
| main 병합 커밋 CI | [47202604817](https://github.com/y0y00700/group-purchase/actions/runs/47202604817) 조회 당시 진행 중. 5개 job 완료 중 **Saga 1개 실패**, 4개 성공, 관측 job 진행 중이었다 |
| 구현 브랜치 | `feat/ci-reproducibility-a`를 `origin/main`에서 생성했다. 미커밋 021 설계 문서 6개를 그대로 옮겨 첫 커밋 `40177dd`로 보존했다 |

main CI의 [Saga job 실패](https://github.com/y0y00700/group-purchase/actions/runs/47202604817/job/144598056347)는 Actions 콘솔 로그로 원인을 확인했다. 검증기는 활성화 뒤 Gateway를 재시작하고 `/api/group-purchases/ping` 200만 기다렸다. 이어진 회원 로그인에서 `/api/auth/csrf`가 503을 받았고 `KeyError: 'token'`으로 끝났다. Gateway 로그에는 `No servers available for service: member`가 남아 있었다. 회원 서비스는 이미 Eureka에 UP으로 등록돼 있었으므로 **재시작한 Gateway의 회원 경로 캐시가 아직 갱신되지 않은 상태에서 호출한 검증기 대기 조건 경쟁**이다. PR head CI에서는 같은 job이 성공했다. 제품 코드·설정 결함으로 판단하지 않았다.

### 실제 변경

| 파일 | 변경 |
|---|---|
| [CI workflow](../../.github/workflows/ci.yml) | 6개 job ID·표시 이름·트리거·권한·기존 검사 단계를 유지했다. 각 job 끝에 진단 저장(실패 시) → 정리(always) → 증거 선별(always) → 업로드(always)를 배치했다. artifact는 `<job>-evidence-<run_id>-<attempt>`, 14일 보관, 파일이 없으면 오류다. `workflow_dispatch`에 `system_suite`(기본 `none`) 입력과 수동 job `system-verification`을 추가했다 |
| [증거 수집·판정기](../../scripts/ci-evidence.py) | `collect`: 허용 파일만 비숨김 staging에 복사, `evidence-index.json`(SHA·PR head·run URL·크기/SHA-256·제외·가림·누락) 작성, 필수 증거 누락 시 종료 코드 2. `verdict`: 020 run 디렉터리를 읽어 functional/recovery가 정확히 그 범위만 완료됐는지 판정 |
| [수동 suite 드라이버](../../scripts/ci-system-suite.py) | CI와 로컬 공통 진입점. 새 전용 run에서 단계별 `check-system.py`를 순서대로 실행하고 첫 실패에서 멈춘다. 단계 시간은 `ci-suite.json`, 판정은 `ci-verdict.json`에 남긴다 |
| [회귀 검사](../../scripts/test_ci_evidence.py) | 민감 경로/키/값 제외, 로그 가림, 원본 불변, 해시, 필수 누락과 job 실패 구분, staging 혼합 거부, 판정 범위, 첫 실패 단계 중단·재시도 없음. 기존 build-test의 `test_ci_*.py` 탐색에 자동 포함된다 |
| [Saga 검증기](../../scripts/check-saga.py) · [020 실행기](../../scripts/verification020/runtime.py) · [020 장애 실행기](../../scripts/verification020/faults.py) | Gateway 재시작 뒤 공동구매와 **회원** 경로를 모두 기다리는 `gateway_routes_ready`를 추가해 위 main CI 실패의 대기 조건을 고쳤다. 016~018 job은 같은 함수를 공유한다. 020 C 부하 실행기(`load.py`)의 같은 대기는 이번 범위에서 바꾸지 않았다 |

제품 코드·Compose·Config·Outbox `10000ms/50`·DB pool 5·업무 기한은 바꾸지 않았다. 기존 020 run(`a-20261203`, `r5-20261204`)의 볼륨·원장·Kafka 원본/topic ID/offset에는 쓰지 않았다(아래 [보존 확인](#session-a-preservation)).

### job별 검사·증거 계약

| job | 기존 검사(유지) | 필수 증거 | 선택 증거 |
|---|---|---|---|
| `build-test` | CI Python 회귀·020 대사 회귀·Gradle build | `logs`(세 단계 콘솔 사본), `service-tests`·`infrastructure-tests`(JUnit XML) | 테스트 HTML 보고서 |
| `compose-smoke` | 015 이미지·Compose·Kafka/DB/PG/인증·020 Compose 정의 | 없음(별도 증거 파일을 쓰지 않는 검사) | 진단 로그·Eureka 응답 |
| `saga-smoke` | 016 Saga | `.tmp/016-baseline/product` | 진단 로그 |
| `notification-smoke` | 017 알림 | `.tmp/017-baseline/product` | 진단 로그 |
| `operations-smoke` | 018 운영 복구 | `.tmp/018-baseline/product` | 진단 로그 |
| `observability-smoke` | 019 관측 | `.tmp/019-baseline` | 진단 로그 |
| `system-verification` | 수동 선택 때만 실행 | `.tmp/020/ci-<run_id>-<attempt>` 전체(허용 파일), runner 자원/도구 버전 | 진단 로그 |

`compose-smoke` artifact는 성공 시 `evidence-index.json`만 담는다. 실행 SHA·run 식별을 남기는 용도다.

### 수동 job 계약

- 실행 조건: `github.event_name == 'workflow_dispatch'`이고 `system_suite`가 `functional` 또는 `recovery`. PR·push·`none`에서는 생략된다.
- run: `ci-<run_id>-<run_attempt>`. 020 실행기가 프로젝트 `group-purchase-020-<run>`을 만든다.
- 빌드: 전체 `bootJar`와 호스트에서 호출하는 `systemProbeJar`(공동구매·결제)·`paymentProbeJar`·`notificationProbeJar`를 명시적으로 빌드한다.
- `functional`: `prepare --build → activate → functional`. `functional`은 내부에서 최소 30초 간격의 안정 대사 두 번과 손상 사본 8종 거부까지 수행한다. 같은 대사를 곧바로 한 번 더 반복하지 않는다.
- `recovery`: 위 단계 뒤 `faults --scenario B1`, `B5`, `B9`를 각각 실행하고 최종 `reconcile`을 수행한다. 전체 B1~B12를 전제하는 `audit-faults`는 호출하지 않는다.
- 판정은 A만이면 장애 성공을 표시하지 않고, recovery는 나머지 B와 C를 `notRun`으로 남긴다.
- 상한: functional 60분, recovery 90분. 계획의 임시값이며 원격 측정값이 아니다.
- 후속: 진단(실패 시) → `check-system.py stop`(manifest가 없으면 `compose down`) → 증거 선별 → 업로드 → secret 삭제. 각 단계가 `always()`라서 앞 정리가 실패해도 보관 단계가 실행된다.

### 검증 — 새로 실행한 것

환경: Windows 11, Docker Desktop 29.8.1(8 CPU, 메모리 약 7.7 GiB), Python 3.13, 프로젝트 JDK 21. GitHub Linux runner와 다른 OS다.

| 검증 | 명령·대상 | 결과 |
|---|---|---|
| CI Python 회귀 | `python -m unittest discover -s scripts -p 'test_ci_*.py'` | 신규 `test_ci_evidence.py` 10개를 포함해 **34개 중 33개 성공, 기존 환경별 skip 1개** |
| 020 대사 회귀 | `python -m unittest discover -s scripts -p 'test_system_verification.py'` | **62개 성공**(공유 대기 함수 변경 후) |
| workflow 구조 | 로컬 Gradle 캐시의 SnakeYAML 2.4로 파싱한 구조 검사 | 7개 job ID·표시 이름, 트리거·`contents: read`, `system_suite` 선택지/기본값, 수동 job에만 `if`, 각 job의 진단(실패) → 정리 → 선별 → 업로드 순서와 `always()`, 업로드 경로·이름·14일·`if-no-files-found: error`, `${{ }}` 표현식 40개의 문맥 **통과** |
| `run:` 셸 구문 | 59개 `run:` 블록 추출 후 `bash -n` | 구문 오류 0 |
| job별 수집 명령 | workflow의 실제 `collect` 7개를 로컬 기존 `.tmp` 증거에 실행(`job.status=success` 대입) | 016~019 job은 complete. 019의 Actions 로그 사본에서 `git config ... AUTHORIZATION` 한 줄 가림. `compose-smoke`는 index만. `build-test`는 로컬에 CI 로그가 없어 **필수 `logs` 누락 → 종료 2**, Windows MAX_PATH로 HTML 보고서 일부 `write-failed` 기록(Linux에는 없는 제약) |
| **recovery suite 새 run** | `python scripts/ci-system-suite.py --suite recovery --run ci-local-r-20261204`(커밋 `48c8088`, 모든 단계 dirty diff 없음) | 7단계 모두 종료 0: prepare --build 176s · activate 110s · functional 310s · B1 496s · B5 196s · B9 286s · reconcile 58s, 합계 **27분 11초**. A 5개 시나리오·보안·결과 재전달·안정 대사·손상 사본 8종 거부, B1/B5/B9 PASS·각 안정 대사, 최종 대사 불일치 0 / 30초 안정 |
| 첫 판정과 수정 | 위 run의 `ci-verdict.json` | **처음에는 FAIL.** 원인은 판정기 버그였다. 최종 대사 디렉터리 이름(`manual-20261203T220912`)은 초 단위인데 B9가 `22:09:12.233`에 끝나고 같은 초에 reconcile이 시작됐다. 초 단위 비교로 고치고 같은 초/1초 뒤 회귀를 추가(`97b20e6`)했다. 업무 단계는 다시 실행하지 않고 같은 run을 읽기 전용으로 다시 판정해 **PASS**(`ci-verdict-reevaluated.json`). 원래 실패 판정 파일도 보존했다 |
| **functional suite 새 run** | `python scripts/ci-system-suite.py --suite functional --run ci-local-f-20261204`(커밋 `97b20e6`, 모든 단계 dirty diff 없음) | prepare --build 123s · activate 118s · functional 292s, 합계 **8분 52초**. `b/` 없음, 판정 **PASS**, notRun에 B1~B12·C |
| 범위 초과/부족 판정 | 같은 두 run을 반대 모드로 판정 | recovery run을 functional로 → **FAIL**(장애 case 존재). functional run을 recovery로 → **FAIL**(B case·최종 대사 없음). A만으로 장애 성공을 표시하지 않음 |
| 정리 | 두 run 각각 `check-system.py stop` | 컨테이너 0, 각 run 볼륨 8개 보존. recovery run의 `stop`은 판정기 수정 커밋 전 작업 트리에서 실행돼 dirty diff가 기록됐다(수정 파일은 판정기뿐) |
| 실제 수집 | 수동 job의 `collect` 명령을 두 run에 실행 | recovery: **259개·33 MiB**, 제외 18(`.local.` 계정 파일과 그 이력 사본 13, JAR 등 확장자 5), 가림 0, 해시 불일치 0, index 밖 파일 0, 남은 파일의 자격 증명 패턴 0. `ci-suite.json`·판정·`stopped.json`·manifest·B case 포함. functional: **72개·3 MiB**. 사본은 `.tmp/021/evidence/` |
| 실패 경로 | 잘못된 run 이름 `Bad_Slug`로 suite 실행 후 `--job-status failure`로 수집 | 첫 단계 종료 1, 판정 미평가·`ci-suite.json` 기록, 수집은 runner 누락을 `not-generated-after-failure`로 남기고 종료 0. 이후 slug를 디렉터리 생성 전에 거부하도록 바꾸고, 이 경우에도 index를 `incomplete`로 표시하게 고쳤다 |
| 빈 변수로 넓어진 범위 | 로컬 재현 중 `RUN` 미설정으로 `.tmp/020//**/*`가 전체 020 run(554 MiB)을 수집 | 내 로컬 실행 실수다. 넓은 범위에서도 자격 증명 패턴은 index의 제외 경로 이름 외 0이었다. `//`·절대 경로·`..` 패턴을 거부하는 회귀를 추가했다(`3677036`). workflow는 job env로 `RUN`을 항상 설정한다 |
| 기존 run 거부 | `--run r5-20261204` | 실행 전 거부 |

<a id="session-a-preservation"></a>

**보존 확인:** 착수 전과 종료 뒤 `a-20261203`·`r5-20261204`의 볼륨 16개 이름·생성 시각이 같다(`.tmp/021/preserved-volumes-*.txt`). 두 run을 기동하거나 쓰지 않았고 판정기는 `r5-20261204`를 읽기만 했다. 새 run `ci-local-r-20261204`·`ci-local-f-20261204`도 stop 상태로 볼륨 8개씩 남겼다. 모든 020 run은 같은 전용 포트를 쓰므로 한 번에 하나만 기동한다.

### 검증 — 기존 근거 재사용·미검증

| 항목 | 상태 |
|---|---|
| 업무 Java 테스트·전체 Gradle build | 이번에 Java·제품 코드 변경 없음. 이번 브랜치에서 전체 `build`를 다시 실행하지 않았다. CI의 build-test가 PR에서 실행한다 |
| 016~019 제품 lifecycle job | 공유 대기 함수만 바뀌었다. 로컬에서 016~019 job 전체를 다시 실행하지 않았다. PR CI에서 확인 대상이다 |
| 020 B2~B4·B6~B8·B10~B12, C 부하 | 수동 suite 범위 밖. [020 결과](020-full-system-verification.md#final-evaluation)의 기존 근거 유지 |
| 원격 수동 실행 | **미검증.** 수동 입력은 workflow가 기본 브랜치에 있어야 Actions 화면에 나타난다. 병합 전에는 `gh workflow run ci.yml --ref <branch> -f system_suite=...`로 실행할 수 있으나 이번 세션에서 실행하지 않았다 |
| actionlint 등 공식 workflow 정적 분석기 | 미실행. 바이너리 다운로드가 이번 환경에서 허용되지 않아 SnakeYAML 구조 검사·`bash -n`으로 대신했다 |
| Ruleset·required check | 확인·변경하지 않았다 |

<a id="session-a-remote"></a>

### PR #22 원격 CI 확인과 수정 · 2026-12-04

사용자 요청으로 head `4c4da1a`의 [CI 47216776734](https://github.com/y0y00700/group-purchase/actions/runs/47216776734)를 완료 후 확인했다. 결과는 **4개 성공, 2개 실패, 수동 job skipped(PR 이벤트, 의도대로)**다.

| 확인 대상 | 원인 | 조치 |
|---|---|---|
| [build-test](https://github.com/y0y00700/group-purchase/actions/runs/47216776734/job/144648254868) 실패 | `:api-gateway:compileJava`의 의존성 해석 중 Maven Central **HTTP 429**. `ci-gradle.py`는 task 시작 전 429만 재시도하는 기존 계약이라 재시도하지 않았다 | 코드 결함 아님. 새 push의 재실행으로 확인한다. 수집기는 job 실패 상태에서 테스트 XML을 `not-generated-after-failure`로 기록했다 |
| [operations-smoke](https://github.com/y0y00700/group-purchase/actions/runs/47216776734/job/144648254465) 실패 | Kafka 장애 검사 뒤 notification 인스턴스가 Eureka에 DOWN으로 보고된 동안 운영 요청 조회가 Gateway 503 `No servers available for service: notification`을 받았다. 검증기는 Kafka를 복구한 직후 바로 엄격 조회했다. Saga와 같은 종류의 **검증기 대기 경쟁**이다 | [운영 검증기](../../scripts/check-operations.py)에서 Kafka 복구 뒤 Gateway 경로 200을 기다린 다음 완료를 조회하게 했다. 제품 코드는 변경하지 않았다 |
| **artifact 내용** | artifact 6개는 생성됐고(만료 2026-12-17) 이름·14일 보관은 맞았다. 그러나 3개를 내려받아 대조하니 **`evidence-index.json`만 들어 있고 목록의 파일 11/3/6개가 모두 없었다.** 수집기가 staging 안에 `product/.tmp/016-baseline/...`처럼 원본 경로를 재현해 점으로 시작하는 구간이 다시 생겼고, `upload-artifact`가 깊이와 관계없이 숨김 경로로 제외했다. 로컬 회귀는 staging 최상위만 검사해 놓쳤다 | staging 경로에서 점으로 시작하는 구간을 `dot-` 접두로 바꾸고, 원래 경로는 index의 `source`에 남긴다. 회귀는 staging 전체에 숨김 이름이 없음을 확인한다. 로컬 수집 사본도 다시 만들었다(숨김 이름 0) |

이 확인 전 결과의 "로컬 수집"은 staging 디렉터리 기준이었다. PR 이벤트의 index에는 checkout SHA(GitHub 병합 커밋 `0b4d94e`)와 PR head `4c4da1a`가 구분되어 기록됐다.

#### 수정 head 재확인

사용자 요청으로 head `21d33c8`의 [CI 47223044526](https://github.com/y0y00700/group-purchase/actions/runs/47223044526)이 끝날 때까지 기다려 확인했다. **6개 job 모두 성공, 수동 job은 PR 이벤트라 skipped**였다. 소요 시간은 build-test 9분 20초, compose 9분 48초, operations 10분 45초, Saga 17분 5초, 알림 21분 36초, 관측 34분 57초다.

artifact 6개를 모두 내려받아 `evidence-index.json`과 대조했다. 기준은 파일 존재, 크기·SHA-256 일치, index 밖 파일 0, 숨김 경로 0이다.

| artifact | index 파일 | 결과 |
|---|---|---|
| build-test | 394개(logs 3, 서비스 XML 45, 인프라 XML 9, HTML 보고서 337) | zip 항목을 직접 읽어 **누락·불일치·추가 0**. Windows에서 압축을 풀면 최장 305자 경로가 MAX_PATH에 걸려 238개가 풀리지 않았다. 이는 로컬 추출의 제약이며 artifact 자체는 완전하다 |
| saga / notification / operations / observability | 11 / 18 / 14 / 23 | 모두 누락·불일치·추가·숨김 0. notification·observability는 민감 키 파일 각 1개를 제외 목록에 기록 |
| compose-smoke | 0(index만) | 설계대로 실행 식별용 index만 보관 |

모든 index의 checkout은 GitHub 병합 커밋 `7e7c1c8`, PR head는 `21d33c8`로 구분되어 있고, 만료는 14일 뒤다. 수동 `system-verification` job의 원격 실행과 그 artifact는 여전히 **미검증**이다.

<a id="session-a-user-test"></a>

### 사용자 직접 테스트

작업 디렉터리는 저장소 루트다. 전제는 Docker Desktop 실행, `secrets/` 준비(`.\scripts\prepare-local-secrets.ps1`), 다른 020 run 정지다. 명령은 PowerShell 기준이다.

**1. 회귀와 수집기(1분 이내, Docker 불필요)**

```powershell
python -m unittest discover -s scripts -p 'test_ci_*.py' -v
python scripts/ci-evidence.py verdict --run-dir .tmp/020/r5-20261204 --suite recovery --output .tmp/021/my-verdict.json
python scripts/ci-evidence.py verdict --run-dir .tmp/020/r5-20261204 --suite functional --output .tmp/021/my-verdict-f.json
```

기대: 회귀 전부 OK(skip 1). 첫 판정은 `PASS recovery suite`와 종료 0이다. 두 번째는 `FAIL functional suite injected no fault ... B1,B5,B9`와 종료 1이다(장애가 섞인 run을 A 성공으로 보지 않음).

**2. 수집과 누락 실패**

```powershell
python scripts/ci-evidence.py collect --job my-test --output .tmp/021/my-stage --include 'run=.tmp/020/r5-20261204/**/*' --require run
python -c "import json;i=json.load(open('.tmp/021/my-stage/evidence-index.json',encoding='utf-8'));print(i['result'],len(i['files']),[e['path'] for e in i['excluded']][:3])"
python scripts/ci-evidence.py collect --job my-test --output .tmp/021/my-empty --include 'tests=no-such-dir/*.xml' --require tests; $LASTEXITCODE
```

기대: 첫 수집은 `complete`이고 제외 목록에 `b/accounts.local.json`이 있다. 마지막은 `required-empty`와 종료 코드 `2`다. 같은 출력 디렉터리로 다시 실행하면 섞지 않고 거부한다. 정리: `Remove-Item -Recurse -Force .tmp/021/my-stage, .tmp/021/my-empty`.

**3. 수동 suite 로컬 실행(functional 약 10분, recovery 약 30분)**

```powershell
.\gradlew.bat bootJar :group-purchase-service:systemProbeJar :payment-service:systemProbeJar :payment-service:paymentProbeJar :notification-service:notificationProbeJar --no-daemon
python scripts/ci-system-suite.py --suite functional --run my-f-20261204
python scripts/check-system.py stop --run my-f-20261204
```

기대: 마지막 줄 `PASS functional: A + faults none; not run [...]`이고, `.tmp/020/my-f-20261204/ci-suite.json`에 단계별 시간이 있다. recovery는 `--suite recovery`이고 `PASS recovery: A + faults ['B1', 'B5', 'B9']`가 기대 결과다. 실패하면 첫 실패 단계의 종료 코드로 멈추고 `ci-suite.json`의 `verdict.reason`에 단계가 남는다. 업무 실패 원인은 같은 run의 `failure-*.json`과 `results.json`을 본다. 같은 run 이름은 재사용할 수 없으며, 재시도는 새 run 이름으로 한다. 볼륨은 stop 뒤에도 남는다. 필요 없으면 해당 프로젝트의 볼륨만 사용자가 직접 확인하고 지운다(`down -v`·prune 사용 금지 원칙은 기존 run에 적용).

**4. GitHub 수동 실행(미검증 절차)**

병합 전 브랜치: `gh workflow run ci.yml --ref feat/ci-reproducibility-a -f system_suite=functional`. 병합 후에는 Actions → CI → Run workflow에서 `system_suite`를 고른다. 기대: 기존 6개 job과 `Manual full system verification`이 실행되고, 각 job에 `<job>-evidence-<run_id>-<attempt>` artifact가 생긴다. `none`이면 일곱 번째 job은 skipped다. 내려받은 artifact의 각 파일 SHA-256을 `evidence-index.json`과 비교한다.

### HTTP 흐름과 학습 문서

이번 단계는 외부 HTTP 처리·인증/권한 경계를 바꾸지 않았다. 검증기의 대기 조건과 CI 구성만 바꿨으므로 요청 시퀀스 다이어그램을 추가하지 않는다. 학습 문서는 로컬 [CI 증거 수집과 수동 전체 통합 검증](../explanations/ci-and-reproducibility.md)(Git 제외)에 정리했다.

<a id="session-a-handoff"></a>

### 다음 세션 인계

- **B / 재현 문서:** 루트 `README.md` 최신화, 신규 `Docs/runbook.md`, `Docs/ci.md`. `Docs/ci.md`는 위 [job별 계약](#job별-검사증거-계약)과 [수동 job 계약](#수동-job-계약)을 사용자용 표로 옮기고 로컬 대응 명령을 연결한다. 이번 세션의 새 run 증거를 같은 소스·명령의 근거로 재사용할 수 있다.
- **C / 도식:** 계획의 [C 절](plan/021-ci-and-reproducibility.md#diagrams) 그대로.
- 원격 수동 실행과 artifact 목록·다운로드 해시 대조는 사용자가 요청하면 별도로 수행한다.

[021 계획](plan/021-ci-and-reproducibility.md) · [구현 목록](README.md) · [짧은 인계](../handoff.md)

<a id="saga-deadline-check"></a>

### PR #23에서 확인한 Saga 마감 검사

README만 바뀐 커밋 `f0fd45e`의 [Saga job](https://github.com/y0y00700/group-purchase/actions/runs/47248291608/job/144757098114)에서 마감 뒤 결제 요청이 HTTP 409로 거절됐다. 기존 검증기는 오류 코드가 `PAYMENT_WINDOW_CLOSED`와 다르다는 사실만 남겼고 응답 본문은 기록하지 않았다.

마감 직후에도 참여가 `APPLIED`이면 위 코드로 거절된다. 마감 작업이 먼저 미결제 참여를 `CANCELLED`로 바꾸면 같은 요청은 `PARTICIPATION_NOT_PAYABLE`로 거절된다. [PostgreSQL 통합 테스트 C02](../../services/group-purchase-service/src/test/java/com/example/grouppurchase/SagaIntegrationTests.java)는 같은 참여에 대해 마감 작업 전후의 두 코드와 신규 결제 시도 0건을 검사한다. [Saga 검증기](../../scripts/check-saga.py)는 실제 마감 작업이 취소 상태를 반영할 때까지 기다린 뒤 Gateway의 409와 취소 사유, DB의 신규 시도 0건을 검사한다.

Docker와 JDK 21을 준비한 뒤 저장소 루트에서 아래 명령으로 두 시점을 직접 확인할 수 있다. 정상 결과는 C02 테스트 1개 성공이다. 테스트가 만든 PostgreSQL 컨테이너는 테스트 종료 시 정리된다. Gateway를 포함한 전체 실행과 종료 절차는 [016 직접 테스트](016-group-purchase-saga.md#manual-tests)를 따른다.

```powershell
.\gradlew.bat :group-purchase-service:test --tests '*SagaIntegrationTests.C02*'
```

<a id="session-b"></a>

## 세션 B — 최초 실행·재현 문서

2026-12-06 KST · **로컬 구현·검증 완료.** 범위는 [계획 B 절](plan/021-ci-and-reproducibility.md#reproduction-docs)이다.

### 착수 기준

| 항목 | 착수 때 확인한 값 (2026-12-06 KST) |
|---|---|
| 최신 main | `c290bb3`([PR #23](https://github.com/y0y00700/group-purchase/pull/23) 병합, README 인프라 구성도·실행 방법). [CI 47260424937](https://github.com/y0y00700/group-purchase/actions/runs/47260424937) 성공 |
| 열린 PR | [#24](https://github.com/y0y00700/group-purchase/pull/24)(022 화면 계획, 문서만) |
| 구현 브랜치 | `docs/ci-reproducibility-b`. 같은 인계·목록 문서를 고치는 #24와의 충돌을 피하려고 `docs/frontend-plan` 위에서 만들었다. #24가 먼저 병합되면 main 기준 차이는 이 세션 커밋뿐이다 |

PR #23이 이미 README의 구성도·일반 기동·결제 흐름 재현을 최신 구성으로 바꿨으므로, 계획이 지적한 "최근 구현 016/017, CI 4개·상시 12개" 문제는 착수 시점에 해소돼 있었다. 이번 세션은 README를 짧은 진입점으로 두고 세부를 새 문서 두 개로 옮겼다.

### 실제 변경

| 파일 | 변경 |
|---|---|
| 신규 [실행·재현 안내](../runbook.md) | 도구·secret·호스트 포트 표(일반/020), 일반 기동의 명령·정상 결과·확인 화면·보호 경로·자주 나는 실패·종료, 소비 비활성의 의미, 업무 전체 재현(functional/recovery)의 단계·결과 파일·실패·종료/재개, B 전체·C 연결, HTTP 오류 구분·회차 개시 504 대처·부하 수치 읽는 법, 데이터 보존 원칙 |
| 신규 [CI 안내](../ci.md) | 실행 조건, 7개 job의 검사·Compose 프로젝트·제한 시간·참고 소요, 수동 suite 선택, 증거 artifact 구조·`evidence-index.json` 읽는 법·해시 대조 예시, 실패 해석, 로컬 대응 명령과 단계별 직접 테스트 연결, 원격 확인 상태 |
| [루트 README](../../README.md) | `kafka-init` 상태 문장 정정(아래 발견 1), 두 문서로 가는 링크 |
| [020 결과](020-full-system-verification.md#stop-resume) · 이 문서 | 새 문서가 연결할 명시 앵커 `stop-resume`, `saga-deadline-check` 추가. 내용은 바꾸지 않았다 |

제품 코드·Compose·설정·workflow는 바꾸지 않았다.

### 검증 — 새로 실행한 것

환경: Windows 11, Docker Desktop 29.8.1(Compose 5.5.1), Python 3.13.15, 소스 `9202382`(제품 코드는 main `c290bb3`과 같음). 증거는 `.tmp/021/b/`.

| 검증 | 결과 |
|---|---|
| 일반 기동을 문서 명령 그대로 실행 | `prepare-local-secrets.ps1` 0 → `config --quiet` 0 → `up --build -d --wait --wait-timeout 300` 0(**195초**, 이미지 캐시 있음). 상시 16개 `healthy` |
| `check-gateway.py` · 공개 API | `PASS: Gateway ping 200; private paths and methods 404`. ping `{message: pong, service: group-purchase}`, 목록 `{"items":[],"nextCursor":null}` |
| 보호 경로 | `/api/group-purchases/mine` 401, `/api/operations/payment/partitions` 401, `/actuator/health` 404, `/api/auth/csrf` 200 |
| 관측 화면 | Prometheus 수집 대상 11개 모두 up, Grafana `/api/health` 200, Alertmanager `/-/ready` 200 |
| 종료·보존 | `logs` 0, `down` 0, 컨테이너 0, `group-purchase_` 볼륨 8개 유지 |
| 업무 전체 재현의 현재 판정 | A의 `ci-local-f-20261204`·`ci-local-r-20261204`를 현재 판정기로 읽기 전용 재판정: **PASS functional**, **PASS recovery(B1/B5/B9)**, 두 run 모두 최종 대사 `errors=[]`·안정 30초 |
| 문서 링크 | README·runbook·CI 안내·022 계획·기술 선택·인계의 상대 경로와 앵커(명시 앵커 + GitHub 제목 규칙) 검사 0건 오류 |

### 발견

1. **`kafka-init`은 `up --wait` 직후 아직 실행 중일 수 있다.** 기존 README는 "정상 기동 시 `kafka-init`은 `Exited (0)`"이라고 썼다. 실측에서 `up --wait` 종료 직후 `ps`는 `Up About a minute`이었고, 토픽 6개(`TOPIC_OK`)를 만든 뒤 수십 초 안에 `Exited (0)`가 됐다. healthcheck 없는 일회성 컨테이너라 `--wait`가 종료를 기다리지 않는다. 문서만 정정했고 Compose는 바꾸지 않았다.
2. **Eureka 화면의 일시적 DOWN.** 기동 직후 MEMBER·PAYMENT·NOTIFICATION이 DOWN으로 보였고, 같은 시점 각 서비스의 직접 health는 UP, Gateway의 `/api/auth/csrf`는 200이었다. 다시 조회하니 네 서비스 모두 UP이었다. 등록 상태 갱신 전의 표시로 판단하고 runbook에 "수십 초는 DOWN으로 보일 수 있음"을 적었다.
3. **022 계획의 포트 충돌(이 세션 범위 밖, 별도 수정).** runbook 포트 표를 만들며 022에서 확정한 `web` 8090이 운영 알림 수신기와 겹침을 발견했다. #24 브랜치에서 8070으로 정정했다(`9202382`).

### 검증 — 재사용·미검증

| 항목 | 상태 |
|---|---|
| 업무 전체 재현의 새 run | **새로 실행하지 않았다.** A run 이후 제품 코드·Compose·설정·020 실행기·`ci-system-suite.py`에 변경이 없고(차이는 Saga 검증기·Saga 테스트·증거 수집기), runbook의 명령은 A에서 실행한 명령과 같다. 판정만 현재 코드로 다시 했다 |
| 장애 B 전체·k6 C | 020 근거 연결만. 재실행 없음 |
| CI 안내의 Compose job PowerShell 예시(Saga) | workflow 명령을 옮긴 것으로 이번에 실행하지 않았다. 문서에 미실행으로 표시했다 |
| 다른 OS(macOS·Linux 호스트)의 일반 기동 | 미검증. CI의 Linux runner가 같은 Compose를 기동하는 근거만 있다 |
| 원격 수동 `system-verification` | 여전히 미검증 |

<a id="session-b-user-test"></a>

### 사용자 직접 테스트

이번 세션의 산출물은 문서이므로, 직접 테스트는 **문서대로 따라 해서 같은 결과가 나오는지** 확인하는 것이다.

1. 저장소 루트 PowerShell에서 [실행·재현 안내 1. 일반 기동](../runbook.md#general)의 명령을 순서대로 실행한다. 기대: `up` 종료 코드 0, 16개 healthy, `check-gateway.py`의 `PASS`, ping `pong`, 보호 경로 401/401/404. `kafka-init`이 `Up`이면 1~2분 뒤 `Exited (0)`인지 다시 본다.
2. 같은 절의 Eureka·Prometheus·Grafana·Alertmanager 주소를 연다. 기대: 표의 정상 상태.
3. 종료: `docker compose down` 후 `docker volume ls --filter label=com.docker.compose.project=group-purchase`에서 볼륨 8개가 남아 있는지 확인한다.
4. (선택, 약 10분) [2. 업무 전체 재현](../runbook.md#system-run)의 functional을 새 run 이름으로 실행한다. 기대: `PASS functional`, `ci-verdict.json`의 `ok: true`, 최종 대사 `errors: []`. 끝나면 `python scripts/check-system.py stop --run $run`.
5. [CI 안내](../ci.md#evidence)의 해시 대조 예시를 최근 PR run의 artifact 하나에 실행한다. 기대: `complete`, 불일치 출력 없음.

일반 기동과 020 run은 포트가 다르지만 동시에 띄우면 자원이 부족할 수 있으니 하나씩 실행한다.

### HTTP 흐름과 학습 문서

외부 HTTP 처리와 인증 경계를 바꾸지 않았으므로 시퀀스 다이어그램을 추가하지 않는다. 학습 문서는 로컬 [CI 증거 수집과 재현 문서](../explanations/ci-and-reproducibility.md)(Git 제외)에 재현 문서의 역할을 추가했다.

<a id="session-b-handoff"></a>

### 다음 세션 인계

- **C / 도식·최종 대조:** 계획의 [C 절](plan/021-ci-and-reproducibility.md#diagrams). 실제 migration·라우트·Compose와 대조해 ERD·구조·대표 시퀀스·인프라 도식을 만들고, 완료 기준 전체를 평가한다. runbook·CI 안내·README에서 도식으로 가는 링크를 C에서 추가한다.
- runbook의 업무 재현 절차는 A run을 근거로 한다. C에서 제품 코드가 바뀌지 않으면 다시 실행할 필요가 없다.

<a id="session-c"></a>

## 세션 C — 실제 구현 기준 도식·최종 대조

2026-12-06 KST · **로컬 구현·검증 완료.** 범위는 [계획 C 절](plan/021-ci-and-reproducibility.md#diagrams)이다.

### 착수 기준

| 항목 | 착수 때 확인한 값 (2026-12-06 KST) |
|---|---|
| 최신 main | `12de561`([PR #24](https://github.com/y0y00700/group-purchase/pull/24) 병합). [CI 47661064104](https://github.com/y0y00700/group-purchase/actions/runs/47661064104)는 조회 당시 진행 중 |
| 021 B PR | [#25](https://github.com/y0y00700/group-purchase/pull/25) 열림(병합 전), head `eae36ca`. [CI 47661293293](https://github.com/y0y00700/group-purchase/actions/runs/47661293293)은 조회 당시 6개 job 진행 중, 수동 통합 job은 skipped |
| 구현 브랜치 | #25가 병합 전이므로 그 head `eae36ca` 위에 `docs/ci-reproducibility-c`를 만들었다. #25 병합 후 main 기준 차이는 이 세션 변경뿐이다 |

### 실제 변경

| 파일 | 변경 |
|---|---|
| 신규 [데이터 모델](../artifacts/erd/data-model.md) + `erd/*.mmd`·`*.svg` 8쌍 | 소유권 개요(저장소 경계·논리 ID 참조), member·group_purchase·payment·notification·공통 Inbox/운영·pg_mock·SQLite 수신기 물리 ERD. 소유 DB별 테이블 목록, FK와 논리 참조 구분, Flyway 이력 제외 명시 |
| 신규 [시스템 구조](../artifacts/sa/system-architecture.md) + `sa/` 3쌍 | 업무 실행 경로(호출 방향·프로토콜·인증), 설정·서비스 발견(시작 시 의존), 관측·운영 알림(직접 scrape·독립 수신기) |
| 신규 [요청·복구 시퀀스](../artifacts/sa/request-and-recovery-flows.md) + `sa/` 3쌍 | 세션/CSRF 포함 결제→PG→결과→알림, 취소→늦은 승인→전액 환불, 보류 원본 운영 재처리→DB commit→offset |
| 신규 [로컬 Compose](../artifacts/infrastructure/local-compose.md) + `infrastructure/` 2쌍 | 호스트(일반/020)↔컨테이너 포트, 기본 네트워크, 볼륨 8개, secret·설정 마운트, 기동 의존성 |
| [산출물 안내](../artifacts/README.md) | "작성 대기"를 도식 목록·재생성 방법(도구 버전·설정·명령)으로 교체 |
| [루트 README](../../README.md) · [runbook](../runbook.md) · [CI 안내](../ci.md) | 도식으로 가는 링크 추가 |
| 계획 · 이 문서 · [구현 목록](README.md) · [로드맵](plan/roadmap.md) · [문서 안내](../README.md) · [인계](../handoff.md) | 021 완료 상태로 갱신, 다음 작업 022 |

제품 코드·Compose·설정·workflow는 바꾸지 않았다.

<a id="session-c-cross-check"></a>

### 소스 대조

| 도식 | 대조한 소스 | 확인한 사실(도식에 반영) |
|---|---|---|
| ERD | 서비스별 `db/migration/V*.sql` 23개, PG `V1__pg_ledger.sql`, 두 `receiver.py`의 `CREATE TABLE`, DB 초기화 스크립트 | 공동구매·결제·알림의 Inbox migration은 줄바꿈 외 동일, 운영 migration은 `recovery_version` 트리거 대상 테이블만 다름(diff 확인). 알림 DB에는 Outbox 없음. DB 간 FK 없음. `outbox_messages`는 업무 테이블을 FK로 참조하지 않고 `saga_notifications`가 Outbox를 FK로 참조 |
| 시스템 구조 | [Gateway 라우트](../../config-repo/api-gateway.yml), `AuthRouteFilter`·`MemberAuthClient`, 각 앱 `application.yml`의 `configserver:` import, `register-with-eureka`, `InboxConfiguration`(DLT 토픽)·`InboxSettings`(소비 그룹) | 결제 접수 라우트의 대상은 공동구매 서비스, 결제·알림은 운영 API만 공개. Gateway는 Eureka에 등록하지 않고 조회만. pg-mock은 Config·Eureka 미사용 |
| 시퀀스 | `JdbcSaga`(취소·환불 상태 전이), Inbox 상태 CHECK, 운영 API 매핑 | 취소 시 신청 참여는 `CANCELLED`, 늦은 승인 뒤 `REFUND_PENDING`→실제 결과로 `REFUNDED`. 파티션 `RECOVERING`, 운영 `phase` 5단계 |
| 인프라 | [compose.yml](../../compose.yml), [compose-020.yml](../../infrastructure/verification/compose-020.yml), prometheus·alertmanager 설정 | 서비스 17개(일회성 1), 네트워크 정의 없음(기본 1개), 볼륨 8개, `depends_on`은 모두 `service_healthy`, Gateway 관리 9000은 020에서만 20900으로 공개, scrape 대상 11개 |

기존 문서와 구현이 어긋난 곳은 이번 대조 범위(README 요약 그림·runbook 포트 표)에서 찾지 못했다.

### 검증 — 새로 실행한 것

환경: Windows 11, Node.js 26.12.1, `@mermaid-js/mermaid-cli` 12.2.0(로컬 Microsoft Edge로 렌더), Python 3.13.15.

| 검증 | 결과 |
|---|---|
| `.mmd` 16개 → SVG 생성 | 16개 모두 오류 없이 생성. 최종 생성은 모든 `.mmd` 수정 뒤 한 번에 실행했고 SVG 16개가 모두 대응 `.mmd`보다 새 파일임을 확인 |
| SVG 전수 열람 | 생성한 SVG를 Edge headless에서 원래 크기 `<img>`로 열어 캡처하고 16장을 모두 확인. 한글·화살표·관계 표기·라벨 잘림 없음 |
| 라벨 출력 방식 | 처음 생성본은 ER·flowchart 라벨이 HTML `foreignObject`였다. 전역 `htmlLabels:false`로 다시 생성해 16개 모두 `foreignObject` 0개(SVG `<text>`)로 바꾸고 다시 열람 |
| 링크·앵커 | README·runbook·CI 안내·산출물 문서 5개의 상대 링크 200개, 오류 0. 검사기는 일부러 넣은 없는 파일·없는 앵커 2건을 오류로 잡는 것을 먼저 확인했다. 최종 상태 문서(계획·결과·목록·로드맵·문서 안내·인계·학습 문서 포함 15개) 갱신 뒤 다시 실행: 링크 505개, 오류 0 |

### 검증 — 재사용·미검증

| 항목 | 상태 |
|---|---|
| 020 업무 재현·Java 테스트·CI | **새로 실행하지 않았다.** 제품 코드·Compose·workflow 변경이 없다. 업무 재현은 A run과 B 재판정을 근거로 유지 |
| GitHub 웹에서 SVG 표시 | 미확인(push 전). 로컬 Edge 열람만 확인 |
| 다른 OS·글꼴에서 SVG 표시 | 미확인. 글자 폭은 생성 PC 글꼴 기준이라 다른 글꼴에서는 긴 라벨이 상자 밖으로 조금 나갈 수 있다([재생성 안내](../artifacts/README.md#regenerate)) |
| 원격 수동 `system-verification` | 여전히 미검증 |

### 발견

1. **한 장짜리 전체 구조도는 읽을 수 없었다.** 20여 개 노드·40여 개 화살표를 한 그림에 넣은 첫 생성본은 4,500px 폭에서도 선이 엉켰다. 업무 실행·설정/발견·관측의 세 장으로 나눴다.
2. **mermaid-cli 기본 출력은 HTML 라벨이다.** `flowchart.htmlLabels:false`만으로는 ER 라벨이 여전히 `foreignObject`였고 전역 `htmlLabels:false`가 필요했다. 재생성 안내의 설정에 반영했다.

<a id="session-c-remote"></a>

### 원격 확인

[PR #26](https://github.com/y0y00700/group-purchase/pull/26) 커밋 `40b186d`의 [CI 47665854415](https://github.com/y0y00700/group-purchase/actions/runs/47665854415)는 사용자 요청으로 완료까지 확인했다(2026-12-07 KST). 기존 6개 job 모두 성공, 수동 `Manual full system verification`은 skipped(정상), 소요 약 32분. 이후 #25는 `56d61ba`, #26은 `0052afa`로 main에 병합됐다. main `56d61ba`의 [CI 47665798257](https://github.com/y0y00700/group-purchase/actions/runs/47665798257)는 2개 job이 실패했고(상세는 [인계](../handoff.md)), 문서만 바뀐 같은 코드가 `40b186d`에서 통과해 간헐 실패로 보지만 재실행 확인은 하지 않았다. GitHub 웹의 SVG 표시는 아직 확인하지 않았다.

<a id="session-c-user-test"></a>

### 사용자 직접 테스트

준비: 브라우저(Edge·Chrome 등). 작업 디렉터리는 저장소 루트. 서비스 기동은 필요 없다.

1. 목록 열기 — PowerShell에서 `Start-Process .\Docs\artifacts\README.md`로 열거나, IntelliJ·GitHub에서 [산출물 안내](../artifacts/README.md)를 연다. 기대: ERD·시스템 구조·대표 시퀀스·인프라 4개 행과 SVG 16개 링크.
2. SVG를 브라우저로 열기 — `Get-ChildItem .\Docs\artifacts -Recurse -Filter *.svg | ForEach-Object { Start-Process msedge $_.FullName }`(Chrome이면 `chrome`). 기대: 탭 16개, 한글 라벨·화살표가 잘리지 않음. 큰 ERD는 확대(Ctrl + 휠)해 컬럼을 읽는다.
3. 소스와 대조(예시 3건)
   - `Select-String -Path .\services\notification-service\src\main\resources\db\migration\*.sql -Pattern outbox` → 결과 없음. 기대: [notification ERD](../artifacts/erd/notification.svg)에 Outbox 없음과 일치.
   - `Select-String -Path .\config-repo\api-gateway.yml -Pattern 'id: payment-request' -Context 0,1` → 기대: 다음 줄이 `uri: lb://group-purchase`(결제 접수도 공동구매 서비스가 받음, [시스템 구조](../artifacts/sa/system-architecture.md#runtime)와 일치).
   - `docker compose config --volumes` → 8줄. 기대: [인프라 문서](../artifacts/infrastructure/local-compose.md#volumes)의 볼륨 8개와 같은 이름.
4. 다시 그리기(선택) — [재생성 안내](../artifacts/README.md#regenerate)대로 임시 폴더에 mermaid-cli를 설치하고 `.mmd` 하나를 `-o` 임시 경로로 생성해 저장소의 SVG와 같은 그림인지 연다. 실패 예: Edge 경로가 다르면 `Failed to launch the browser process` → `pp.json`의 `executablePath`를 설치 경로로 바꾼다.

종료·복구: 브라우저 탭만 닫으면 된다. 저장소 파일·컨테이너·볼륨을 바꾸지 않는다. 4번에서 실수로 저장소 SVG를 덮어썼다면 `git checkout -- Docs/artifacts`로 되돌린다.

실제 실행 여부: 3번의 세 명령은 이번 세션에서 실행해 기대와 같았다(Outbox 일치 0건, `uri: lb://group-purchase`, 볼륨 8개). 2번의 SVG 열람은 같은 Edge로 headless 캡처해 16장을 확인했고, `Start-Process`로 탭을 여는 명령 자체는 실행하지 않았다. 1번과 4번(다른 PC에서의 설치)은 실행하지 않았다. 4번 명령은 이번에 쓴 생성 설정과 같다.

### HTTP 흐름과 학습 문서

외부 HTTP 처리·인증 경계를 바꾸지 않았다. 대신 이번 산출물 자체가 대표 요청 시퀀스 3개를 포함한다([요청·복구 시퀀스](../artifacts/sa/request-and-recovery-flows.md)). 학습 문서는 로컬 [CI 증거 수집과 재현 문서](../explanations/ci-and-reproducibility.md)(Git 제외)에 도식의 역할·대조 방법을 추가했다.

<a id="final-evaluation"></a>

## 021 최종 평가

| 완료 기준 | 판정 · 근거 |
|---|---|
| 기존 6개 CI의 책임·명령·실패 진단·산출물과 실제 workflow 일치 | 충족 — [A job별 계약](#job별-검사증거-계약), [CI 안내](../ci.md) |
| 수동 none/functional/recovery 분기의 로컬 대응 검증 | 충족 — [A](#session-a) 새 run 2개 PASS. 원격 수동 실행은 미검증 |
| 증거 staging·목록/해시·누락 실패·민감정보 제외 | 충족 — A 로컬 확인, PR #22 원격 artifact 6개 해시 일치([원격 확인](#session-a-remote)) |
| README·runbook·CI 안내의 최신 구성 설명 | 충족 — [B](#session-b) 일반 기동 새 실행 대조 |
| 필수 재현 자료가 Git 추적 파일 | 충족 — B. C 도식도 Git 추적 `Docs/artifacts/` |
| ERD·구조·시퀀스·인프라 원본/출력과 구현 일치 | 충족 — 위 [소스 대조](#session-c-cross-check) |
| 모든 SVG 열람·링크/앵커·원본/출력 연결 점검 | 충족 — 16개 열람, 링크 오류 0 |
| 결과·직접 테스트·한계·학습 문서·인계 갱신 | 충족 — 이 문서 각 세션 절, 로컬 학습 문서, [인계](../handoff.md) |

**021 로컬 구현·검증 완료(21/21).** 원격 상태는 확인 시점·SHA를 붙여 따로 적는다: PR #22 head `21d33c8` CI 성공, PR #26 커밋 `40b186d` CI 6개 job 성공, #25·#26 main 병합 완료([원격 확인](#session-c-remote)). main `56d61ba` CI의 간헐 실패 2건은 재실행으로 확인하지 않았다. 수동 Actions `system-verification`과 Ruleset 적용은 미확인이다. 외부 배포·실서비스 운영 완료를 뜻하지 않는다.

남은 한계(제품 범위): 대규모 회차 개시의 Gateway 5초/504([합의 한계](020-full-system-verification.md#finding-round-open-504)), 단일 호스트·단일 Kafka·PG/알림 대역.

<a id="session-c-handoff"></a>

### 다음 작업

- **022 구매자·판매자 화면:** [022 계획 실행 요약](plan/022-frontend.md#execution-summary)과 [기술 선택](../decisions/frontend-stack.md)을 읽고 새 구현 채팅에서 착수한다. #25·#26은 병합됐으므로 착수 때 main 최신 CI와 [원격 확인](#session-c-remote)의 main 실패 2건 재발 여부를 먼저 확인한다.

[021 계획](plan/021-ci-and-reproducibility.md) · [구현 목록](README.md) · [짧은 인계](../handoff.md)
