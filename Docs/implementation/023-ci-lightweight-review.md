# 023 프런트·백엔드 CI 경량화 결과

2026-12-08 KST · **로컬 구현·검증 완료** · [계획](plan/023-ci-lightweight-review.md#execution-summary) · [CI 운영 안내](../ci.md)

관련 학습 문서는 로컬 [CI 증거 수집과 수동 전체 통합 검증](../explanations/ci-and-reproducibility.md)에 있다.

## 구현 범위

PR #28의 head `661517e`에서 `feat/023-ci-lightweight-review`를 만들었다. 023 제출 전 #28의 병합을 확인하고 파일 내용이 같은 최신 `main` `3ff5b02`로 브랜치 기준을 갱신했다. [원격 확인](../handoff.md)

- `main` 대상 PR에서 변경 경로 판정과 `PR checks`를 실행한다. 문서만 바뀌면 `git diff --check`를 실행한다. 제품 변경은 프런트·백엔드 기본 검사와 필요 시 Compose 설정 검사를 선택한다. 경로 판정에는 PR base와 head의 merge-base를 쓰고, 기본 검사는 GitHub가 만든 PR 병합 커밋을 검사한다. [CI 정의](../../.github/workflows/ci.yml) · [경로 판정](../../scripts/ci-change-scope.py)
- 변경된 이름은 Git의 NUL 구분 출력을 읽는다. 이동을 삭제와 추가로 보고 이전·새 경로를 모두 판정한다. `GITHUB_OUTPUT`에는 세 검사 선택값과 고정된 판정 이유를 기록한다.
- 수동 실행에서 `integration_suite` 5개와 `system_suite` 2개를 선택할 수 있다. 두 입력이 기본값일 때 기본 검사 두 개가 실행되고, 통합 검사를 고르면 선택한 job이 실행된다. 기존 검사 본문과 증거 수집을 사용한다. [수동 실행](../ci.md#manual-suite) · [증거 artifact](../ci.md#evidence)

## 검증

| 검증 | 실행 결과 |
|---|---|
| `python -m unittest discover -s scripts -p 'test_ci_*.py'` | 12월 8일 활성 코드로 재실행. 41개 중 40개 통과. 기존 Linux 전용 Bash 테스트 1개는 Windows에서 건너뜀. 새 경로 판정 테스트 7개는 모두 통과 |
| `python -m unittest discover -s scripts -p 'test_system_verification.py' -v` | 020 대사·원장 회귀 62개 통과 |
| 과거 PR의 실제 base/head 비교 | 12월 8일 활성 코드로 재실행. #25~#27은 `docs-only`로 판단하고 공백 검사 통과. #28은 `compose-changed`로 판단하고 프런트·백엔드·Compose 설정을 선택 |
| `actionlint -color=false .github/workflows/ci.yml` | actionlint 1.7.12 통과 |
| workflow 조건 평가 | workflow의 조건식을 `@actions/expressions`로 평가해 수동 조합 18개와 PR 상태 6개 확인. 기존 기본·통합 검사 본문이 022 기준과 동일함을 대조 |
| `PR checks` 스크립트 | Git Bash에서 정상 건너뜀, 선택한 검사 성공·실패·취소·건너뜀, 판정 실패·취소와 선택값 누락 등 10개 통과 |
| Compose v5.5.1 설정 검사 | Git 추적 파일만 있는 임시 디렉터리에서 job의 6개 조합 통과. 임시 `compose.yml`에 잘못된 YAML을 넣으면 0이 아닌 코드로 실패 |

사용자 요청에 따라 023 경로 판정의 직접 작성을 생략하고, 검증했던 `classify_path` 본문을 활성 코드로 복원했다. 표에서 12월 8일에 재실행한 항목 외에는 12월 7일의 검증을 사용했다. 제품 빌드·장시간 통합 검증은 [022](022-frontend.md#session-c)·[021](021-ci-and-reproducibility.md#final-evaluation)의 기존 근거를 사용했다. 023 GitHub Actions 실행, 실제 job 선택 및 소요 시간은 확인 전이다.

<a id="manual-tests"></a>

## 사용자 직접 테스트 방법

### 경로 판정과 문서 공백 검사

저장소 루트에서 Git과 Python 3.12 이상으로 실행한다.

```powershell
python -m unittest discover -s scripts -p 'test_ci_change_scope.py' -v
$baseSha = git rev-parse 3005b80
$headSha = git rev-parse 661517e
python scripts/ci-change-scope.py --base $baseSha --head $headSha
python scripts/ci-change-scope.py --base missing --head $headSha
```

022의 실제 SHA 비교는 `reason=compose-changed`, 비교값이 `missing`이면 `reason=comparison-unavailable`을 출력한다. 두 경우 모두 `frontend=true`, `backend=true`, `compose=true`다. 테스트의 `test_docs_whitespace_error_fails_the_scope_job`은 끝 공백을 넣은 문서 커밋이 0이 아닌 종료 코드를 반환하는지 검사한다. 테스트의 Git 저장소는 임시 디렉터리에서 생성·정리된다.

### Compose 설정만 확인

저장소 루트에서 Docker Compose를 사용한다. 아래 명령은 workflow와 같은 조합을 검사한다. 깨끗한 체크아웃에서 각 명령의 종료 코드는 `0`이다. YAML이나 서비스 구성이 잘못되면 일치하는 명령이 오류와 0이 아닌 종료 코드를 반환한다. 설정 검사에는 종료할 컨테이너가 없다.

```powershell
$composeArgs = @('-p', 'group-purchase-023-config', '-f', 'compose.yml')
$pgMockArgs = $composeArgs + @('-f', 'infrastructure/pg-mock/compose-verification.yml')
$notificationArgs = $pgMockArgs + @('-f', 'infrastructure/notification-mock/compose-verification.yml')
docker compose @composeArgs config --quiet
docker compose @composeArgs --profile web config --quiet
docker compose @pgMockArgs config --quiet
docker compose @notificationArgs config --quiet
docker compose @notificationArgs -f infrastructure/observability/compose-verification.yml config --quiet
docker compose @composeArgs -f infrastructure/verification/compose-020.yml config --quiet
```

### GitHub 실행과 증거 확인

023 workflow가 `main`에 병합된 뒤 GitHub CLI에 로그인한 상태로 실행한다. 병합 전 브랜치를 대상으로 실행할 때는 `--ref`에 원격에 올라간 해당 브랜치를 사용한다. 아래에서 확인할 조합 하나를 실행한다.

```powershell
gh workflow run ci.yml --ref main -f integration_suite=none -f system_suite=none
gh workflow run ci.yml --ref main -f integration_suite=saga
gh workflow run ci.yml --ref main -f system_suite=functional
gh workflow run ci.yml --ref main -f integration_suite=observability -f system_suite=recovery
```

차례로 기본 검사 두 개, `saga-smoke`, `system-verification`, `observability-smoke`와 `system-verification`을 선택한다. PR 실행에서는 Checks 탭의 `Changed paths and documentation whitespace`와 `PR checks`에서 판정 근거를 확인한다. 선택된 job의 실패·취소·건너뜀은 집계 실패다.

```powershell
gh run list --workflow ci.yml --event workflow_dispatch --limit 5
$runId = Read-Host '확인할 run ID'
gh run view $runId --json jobs --jq '.jobs[] | {name, status, conclusion}'
gh run download $runId --dir ".tmp/023-ci/download-$runId"
```

증거를 올리는 job에서는 `evidence-index.json`과 [job별 파일](../ci.md#evidence)을 본다. 기본 검사 중 프런트는 job 로그에서 확인한다. 실행 중 취소가 필요하면 `gh run cancel $runId`를 사용한다. 이 절의 실제 GitHub 실행과 다운로드는 아직 검증 전이다.
