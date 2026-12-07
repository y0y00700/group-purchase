# 공동구매 프로젝트 인계

갱신일 2026-12-08 KST

- **현재:** 001~023 로컬 구현·검증 완료. 023은 경로 판정 함수의 직접 작성을 생략하고 활성 코드로 재검증했다. [023 실행 요약](implementation/plan/023-ci-lightweight-review.md#execution-summary) · [결과·직접 테스트](implementation/023-ci-lightweight-review.md#manual-tests)
- **다음 작업:** 023 PR의 `PR checks`와 기본 검사 선택을 확인한다. 이후 문서·프런트·백엔드 전용 PR이 생기면 실제 job 선택과 소요 시간을 확인한다. [023 검증 기준](implementation/plan/023-ci-lightweight-review.md#검증과-완료-기준)
- **Git:** 023 PR 브랜치는 [feat/023-ci-lightweight-review](https://github.com/y0y00700/group-purchase/tree/feat/023-ci-lightweight-review)다. PR #28이 병합된 `main`의 `3ff5b02`를 기준으로 제출한다.
- **원격 마지막 확인(2026-12-08 KST, 023 제출 전):** [PR #28](https://github.com/y0y00700/group-purchase/pull/28/checks)은 병합됐다. head `661517e`의 [PR CI](https://github.com/y0y00700/group-purchase/actions/runs/47836829946)는 자동 job 7개가 성공했고 수동 job을 건너뛰었다. 병합 커밋 `3ff5b02`의 [main CI](https://github.com/y0y00700/group-purchase/actions/runs/47853159618)는 실행 중이었다. `main`에 적용되는 ruleset과 classic required check는 없었다.
- **022 로컬 검증:** 최종 C 코드로 Vitest 19개와 Playwright 1개가 통과했다. 검증 범위에 관련된 변경·실패가 없으면 이 근거를 재사용한다. 테스트 컨테이너는 중지했고 볼륨은 보존했다. 실행 방법과 근거는 [C 결과](implementation/022-frontend.md#session-c)에 있다.
- **로컬 020 run(모두 stop, 각 named volume 8개 보존):** 기존 `a-20261203`·`r5-20261204`, 021 A의 `ci-local-r-20261204`(recovery PASS)·`ci-local-f-20261204`(functional PASS). 같은 전용 포트를 공유하므로 한 번에 하나만 기동한다. 증거는 `.tmp/020/<run>/`, 021 수집 사본은 `.tmp/021/evidence/`에 있다.
- 기존 run 재개는 `python scripts/check-system.py resume --run <run>`(bootstrap disabled)이다. 새 수동 suite는 항상 새 run 이름으로 `python scripts/ci-system-suite.py --suite functional|recovery --run <new>`를 실행한다.
- 기존 DB/PG/SQLite 원장·Kafka 원본/topic ID/offset·실패 기록을 보존한다. offset reset·원장 삭제·`down -v`·prune을 하지 않는다.
- 제품 유효 설정은 공동구매·결제 Outbox **10000ms/50**, DB pool 5다. 회차 개시 Gateway 5초/504는 [사용자 합의 한계](implementation/020-full-system-verification.md#finding-round-open-504)로 유지한다.
- PR/push 후에는 PR·최종 head·Checks와 당시 상태만 안내하고 CI 완료 대기·반복 조회하지 않는다. 사용자가 별도로 요청하면 해당 범위만 확인한다.
