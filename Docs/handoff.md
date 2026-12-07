# 공동구매 프로젝트 인계

갱신일 2026-12-07 KST

- **현재:** 001~022 로컬 구현·검증 완료. [022 C 판매자 결과·Playwright·직접 테스트](implementation/022-frontend.md#session-c) · [022 B 구매자 결과](implementation/022-frontend.md#session-b) · [021 최종 평가](implementation/021-ci-and-reproducibility.md#final-evaluation) · [021 설계 산출물](artifacts/README.md).
- **다음 세션:** [022 PR](https://github.com/y0y00700/group-purchase/pulls?q=is%3Apr+head%3Afeat%2F022-frontend-a)의 최종 head와 Checks를 확인한다. CI 경량화 검토안은 로컬 `docs/023-ci-lightweight-review` 브랜치의 `Docs/implementation/plan/023-ci-lightweight-review.md`에 있다.
- **Git:** `feat/022-frontend-a`에 A·B(`d547a6c`) 및 C 판매자 화면·로컬 Playwright·실행 문서를 정리했다. 원격 프런트 검사는 해당 022 PR의 Checks가 기준이다. [022 실행 요약](implementation/plan/022-frontend.md#execution-summary) · [CI 안내](ci.md#jobs)
- **원격 기준 확인(2026-12-07 KST, 022 PR 준비):** [PR #27](https://github.com/y0y00700/group-purchase/pull/27) head의 자동 job 6개가 성공했고 `3005b80`에 병합됐다. 같은 SHA의 main [CI 47819452770](https://github.com/y0y00700/group-purchase/actions/runs/47819452770)도 성공했다. 이전 간헐 실패와 후속 결과는 [021 이력](implementation/021-ci-and-reproducibility.md)에 있다.
- **022 로컬 검증:** 최종 C 코드로 Vitest 19개와 Playwright 1개가 통과했다. 검증 범위에 관련된 변경·실패가 없으면 이 근거를 재사용한다. 테스트 컨테이너는 중지했고 볼륨은 보존했다. 실행 방법과 근거는 [C 결과](implementation/022-frontend.md#session-c)에 있다.
- **로컬 020 run(모두 stop, 각 named volume 8개 보존):** 기존 `a-20261203`·`r5-20261204`, 021 A의 `ci-local-r-20261204`(recovery PASS)·`ci-local-f-20261204`(functional PASS). 같은 전용 포트를 공유하므로 한 번에 하나만 기동한다. 증거는 `.tmp/020/<run>/`, 021 수집 사본은 `.tmp/021/evidence/`에 있다.
- 기존 run 재개는 `python scripts/check-system.py resume --run <run>`(bootstrap disabled)이다. 새 수동 suite는 항상 새 run 이름으로 `python scripts/ci-system-suite.py --suite functional|recovery --run <new>`를 실행한다.
- 기존 DB/PG/SQLite 원장·Kafka 원본/topic ID/offset·실패 기록을 보존한다. offset reset·원장 삭제·`down -v`·prune을 하지 않는다.
- 제품 유효 설정은 공동구매·결제 Outbox **10000ms/50**, DB pool 5다. 회차 개시 Gateway 5초/504는 [사용자 합의 한계](implementation/020-full-system-verification.md#finding-round-open-504)로 유지한다.
- PR/push 후에는 PR·최종 head·Checks와 당시 상태만 안내하고 CI 완료 대기·반복 조회하지 않는다. 사용자가 별도로 요청하면 해당 범위만 확인한다.
