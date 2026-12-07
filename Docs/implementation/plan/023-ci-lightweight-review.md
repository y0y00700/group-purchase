# 023 프런트·백엔드 CI 경량화 계획

2026-12-08 KST · **완료(로컬 구현·검증)** · [023 결과·원격 확인 상태](../023-ci-lightweight-review.md) · [현재 CI 안내](../../ci.md#triggers)

<a id="execution-summary"></a>

## 실행 요약

- 목표는 혼자 운영하는 저장소에서 일상 PR의 검사 시간을 줄이면서, 필요한 통합 검증과 실패 근거를 쉽게 다시 확인할 수 있게 하는 것이다.
- 사용자와 합의한 방향은 PR마다 관련 프런트·백엔드 기본 검사만 실행하고, 장시간의 Compose 통합 검증은 필요할 때 개별 실행하는 것이다. PR로 `main`을 갱신하는 운영을 전제로 병합 직후 같은 검사를 반복하는 `push` 트리거를 제거할 계획이다.
- 문서 전용은 경로 판정과 `git diff --check`, 프런트 전용은 `Frontend checks`, 백엔드 전용은 `Build and test`를 실행한다. 혼합·공통·미분류 변경은 두 기본 검사를 모두 실행한다. Compose 정의 변경은 기동 없이 설정을 검사한다.
- `Build and test`의 Gradle 빌드·Testcontainers와 Python 회귀 검사, `Frontend checks`의 npm 설치·lint·타입 검사·Vitest·Vite 빌드를 사용한다. PR에는 선택된 검사 결과를 요약하는 `PR checks`를 표시한다.
- 기존 `ci.yml`에 통합 검사 5종의 수동 선택 입력을 추가하고, 020의 `system_suite` 입력과 검증기·진단·증거 수집을 사용한다. 대표 브라우저 흐름은 기존 022 로컬 Playwright로 확인한다.
- 검토 기준은 022 head `661517e`의 CI 정의다. 2026-12-07 KST 이전 조회에서 022 PR은 열려 있었고 프런트·백엔드 기본 검사 성공을 확인했다. 구현 착수 때 `main`과 PR #28의 최신 상태를 확인하고 022를 포함한 기준을 결정한다.
- 2026-12-07 KST에 이 계획으로 진행하기로 합의했다. 구현 범위는 workflow·경로 판정·회귀 검사·운영 문서다.
- 1차 성공 기준은 문서 전용 PR에서 제품 검사를 건너뛰고, 프런트 전용 PR에서 백엔드를 기다리지 않으며, 백엔드 전용 PR의 대기 시간을 기존 `Build and test` 수준인 약 11분으로 줄이는 것이다. 11분은 022의 1회 실측에 따른 초기 목표다.

## 최근 실행에서 확인한 시간

각 job의 `completedAt - startedAt`으로 계산했다. 합계는 모든 자동 job의 실행 시간을 더한 값이며, 최장 job은 병렬 실행의 대기 시간을 가늠하는 지표다. 대기열과 수동으로 건너뛴 job은 제외했다.

| 실행 | 변경 범위 | 자동 job 실행 시간 합계 | 최장 job | 관측 검증 본체 |
|---|---|---:|---:|---:|
| [PR #27 CI](https://github.com/y0y00700/group-purchase/actions/runs/47669852509) | 문서 2개 | 98분 01초 | 30분 44초 | 26분 23초 |
| [#27 병합 후 main CI](https://github.com/y0y00700/group-purchase/actions/runs/47819452770) | 문서 2개 | 104분 09초 | 35분 04초 | 29분 06초 |
| [#26 병합 후 main CI](https://github.com/y0y00700/group-purchase/actions/runs/47669275059) | 문서·도식 | 100분 09초 | 32분 58초 | 27분 35초 |

PR #27은 PR과 병합 후 실행을 합쳐 202분 10초의 runner 시간을 사용했다. main `3005b80`의 관측 job에서 Compose 기동은 4분 45초, Gradle 빌드는 37초, 실제 Kafka·DB·웹훅 검증은 29분 06초였다. 이 저장소는 공개 저장소의 표준 GitHub-hosted runner를 사용하므로 PR 대기 시간과 반복 실행을 줄이는 데 초점을 둔다. [워크플로](../../../.github/workflows/ci.yml) · [관측 검증기](../../../scripts/check-observability.py) · [GitHub Actions 과금](https://docs.github.com/en/billing/concepts/product-billing/github-actions)

2026-12-07 KST의 마지막 확인에서 PR #28 head `661517e`의 `Frontend checks`는 22초, `Build and test`는 10분 50초에 성공했다. 당시 관측 job이 실행 중이었고 main의 마지막 완료 확인은 `3005b80` 성공이었다. 계획 작성 때는 이 조회 결과를 재사용했다. [022 CI](https://github.com/y0y00700/group-purchase/actions/runs/47836829946) · [main CI](https://github.com/y0y00700/group-purchase/actions/runs/47819452770)

## PR 실행 기준

| 변경 | 경로 판정 예 | 기본 검사 |
|---|---|---|
| 문서 전용 | 루트 `README.md`, `Docs/` 아래 `.md`·`.mmd`·`.svg` | `git diff --check` |
| 프런트 전용 | `frontend/src/`, `frontend/e2e/`, `frontend/package*.json`, `.nvmrc`와 프런트 도구 설정 | `Frontend checks` |
| 백엔드 전용 | 서비스·인프라의 Java 소스와 테스트·리소스, 각 모듈과 루트의 Gradle 설정·wrapper | `Build and test` |
| 혼합·공통·미분류 | 두 쪽이 함께 변경, `.github/`, `config-repo/`, 공용 `scripts/`, Dockerfile·nginx·`.dockerignore`, Compose 정의, 허용 목록 밖 경로 | 프런트·백엔드 기본 검사 모두. Compose 정의가 바뀌었거나 비교에 실패했으면 Compose 설정 검사 추가 |

문서가 코드 변경에 함께 들어가면 코드 쪽 규칙을 적용한다. 공통 경로는 전용 경로보다 먼저 판정한다. 예를 들어 `services/` 안 Dockerfile은 공통이다. 프런트 npm 의존성은 프런트 전용 기본 검사의 대상이다. nginx나 프런트 Dockerfile을 변경했을 때는 [022 Compose·브라우저 재현](../022-frontend.md#seller-manual-test)으로 실제 웹 경계를 확인할 수 있다.

- 경로 판정은 PR 이벤트의 base SHA와 head SHA에서 구한 merge-base부터 head까지 비교한다. 제품 검사는 GitHub가 준비한 PR 병합 커밋을 대상으로 실행한다. 이동은 이전·새 경로를 모두 판정한다. 경로는 Git의 NUL 구분 출력을 읽고, workflow로는 검사 선택과 판정 이유만 전달한다. 비교 SHA·Git 기록이 없거나 diff가 비어 있으면 프런트·백엔드와 Compose 설정을 모두 검사한다.
- `PR checks`는 경로 판정과 실행 대상의 결과를 집계한다. 판정 실패, 선택된 검사의 실패·취소·건너뜀은 실패로 표시한다. 선택 대상에서 빠진 job의 건너뜀은 정상으로 처리한다. workflow 전체는 `main` 대상 PR마다 시작한다. 예전 조회에서는 main ruleset과 classic required status check가 확인되지 않았으며, 구현 준비 때 최신 상태를 확인한다. 이 단계 범위는 workflow 검사이며 저장소 병합 정책 설정은 별도다. [GitHub 경로 필터](https://docs.github.com/en/actions/reference/workflows-and-actions/workflow-syntax#onpushpull_requestpull_request_targetpathspaths-ignore)
- Compose 정의가 바뀌면 기본·`web` 프로필·PG Mock·알림·관측·020 overlay에 현재 쓰는 조합을 `docker compose config --quiet`로 확인한다. 이 검사의 성공 범위는 Compose 설정 해석이다.
- `main`에 직접 push하면 이 workflow의 PR 검사를 거치지 않는다. 직접 push가 일상 흐름이 되면 `main`에 기본 검사만 추가하는 대안을 검토한다.

기존 변경 경로 자료로 판정 예시를 확인하면 #25·#26·#27은 문서 전용이고 022는 Compose·workflow를 포함한 혼합 변경이다. 실제 GitHub job 선택 검증은 구현 단계에서 수행한다.

## 수동 통합 검증

당장 필요한 검사만 Actions의 **Run workflow**에서 선택한다. 기존 `system_suite`의 값과 `gh workflow run ci.yml -f system_suite=functional` 호출은 그대로 사용한다. [현재 수동 실행 명령](../../ci.md#manual-suite) · [GitHub 수동 실행 안내](https://docs.github.com/en/actions/how-tos/manage-workflow-runs/manually-run-a-workflow)

| 입력 | 기존 job | 실행 판단 예 |
|---|---|---|
| `integration_suite=compose` | `compose-smoke` | Compose·Gateway·Kafka 계약·DB 경계 변경 |
| `integration_suite=saga` | `saga-smoke` | 참여·결제·취소·환불·마감 상태 전이 변경 |
| `integration_suite=notification` | `notification-smoke` | 알림이 만들어지는 조건·수신·재시도 변경 |
| `integration_suite=operations` | `operations-smoke` | 운영 복구 API·재시도·원장 변경 |
| `integration_suite=observability` | `observability-smoke` | 지표·알림 규칙 및 Kafka·DB 장애 시 운영 알림 변경 |
| `system_suite=functional` 또는 `recovery` | `system-verification` | 020의 업무 전체 흐름 또는 선정 장애 복구 검증 |

`integration_suite`와 `system_suite`의 기본값은 각각 `none`이다. 둘 다 `none`이면 프런트·백엔드 기본 검사만 실행한다. 하나를 선택하면 해당 통합 검사만, 둘 다 선택하면 두 통합 검사를 실행한다. 검증기의 실행 명령, job별 Compose 격리, cleanup, artifact 이름과 보관 기준은 기존 정의를 사용한다. 전체 브라우저 상호작용은 [022 로컬 Playwright](../022-frontend.md#seller-manual-test)에서 검증할 수 있다.

## 비교한 대안

| 대안 | 기대 효과 | 추가 확인 |
|---|---|---|
| 기본 검사 선택 + 통합 검사 개별 수동 실행(추천) | 일반 PR의 대기 시간을 줄이고 기존 통합 시나리오를 필요할 때 실행 | 서비스 간 문제를 찾으려면 영향 범위에 맞는 통합 검사를 실행해야 함 |
| 항상 프런트·백엔드 기본 검사 | 경로 분류가 단순함 | 문서와 프런트 전용 변경도 백엔드 완료를 기다림 |
| 통합 검증의 주간 예약 실행 | 수동 확인을 놓친 회귀를 나중에 발견할 수 있음 | 변경이 없는 주에도 runner를 사용하고, 실패가 쌓이면 최초 원인 추적이 늦어짐 |
| Gradle 산출물 공유 또는 Docker 캐시 추가 | 초기 빌드와 이미지 준비 시간 단축 가능 | 관측처럼 검증 자체가 오래 걸리는 구간을 줄이는 효과는 작음 |

## 구현 파일

| 위치 | 예정 변경 |
|---|---|
| `.github/workflows/ci.yml` | PR·수동 트리거, 경로 판정 결과 연결, Compose 설정 검사, PR 결과 집계, 통합 job 조건 변경 |
| `scripts/ci-change-scope.py`, `scripts/test_ci_change_scope.py` | 변경 경로와 비교 실패를 검사 선택으로 변환하고 회귀 검사. 표준 라이브러리와 기존 `test_ci_*.py` 실행 경로 사용 |
| `Docs/ci.md`, `Docs/implementation/023-ci-lightweight-review.md`, `Docs/handoff.md`와 기존 안내 링크 | 실행 방법, 검증 근거, 다음 작업 기록. 학습 문서는 `Docs/explanations/` 정책에 따라 작성 |

업무 코드·Compose 정의·DB·Kafka 원장은 현행 구성을 사용한다. 2026-12-08 KST 사용자 요청에 따라 이 단계의 경로 판정 함수는 직접 작성 범위에서 제외한다.

## 검증과 완료 기준

1. 비교 경로 표본으로 문서 전용, 프런트 전용, 백엔드 전용, 혼합·공통, Compose, 경로 이동, 빈 diff, 비교 실패를 확인한다. 문서 공백 오류 또는 선택된 job의 실패·취소가 있으면 `PR checks`가 실패해야 한다.
2. workflow 정적 검사와 Compose 설정 검사를 실행하고, `integration_suite` 5종, `system_suite` 2종, 둘 다 기본값, 두 항목 동시 선택의 기대 job을 확인한다. 새로 분기한 경로를 검사하며 기존 통합 검증기의 동작 증거는 그대로 재사용할 수 있다.
3. 구현 PR은 workflow 변경이므로 양쪽 기본 검사가 실행된다. 이후 문서 전용·프런트 전용·백엔드 전용 PR의 실제 job 선택과 실행 시간을 확인한다. 원격 미검증 조합은 구분해 기록하고, PR 생성·push 후에는 당시 상태를 안내한다.
4. 결과 문서에서 직접 재현할 명령, 정상·실패의 기대 결과, 기존 수동 입력 및 artifact 확인 방법을 제공한다. 활성 코드로 재검증한 범위를 완료로 기록한다.

[021 CI 근거 및 실패 이력](../021-ci-and-reproducibility.md#session-a) · [현재 인계](../../handoff.md)
