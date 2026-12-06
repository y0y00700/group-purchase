# 공동구매 프로젝트 인계

갱신일 2026-12-06 KST

- **현재: 001~020 로컬 구현·검증 완료, 021 구현 중.** A(CI)·B(재현 문서)를 로컬 구현·검증했다. [B 결과·직접 테스트](implementation/021-ci-and-reproducibility.md#session-b), 새 문서는 [실행·재현 안내](runbook.md)·[CI 안내](ci.md). C(도식·최종 대조)는 미착수다.
- **다음:** 새 구현 채팅에서 021 C를 진행한다. [B 결과의 인계](implementation/021-ci-and-reproducibility.md#session-b-handoff)와 [계획 C 절](implementation/plan/021-ci-and-reproducibility.md#diagrams)을 읽는다. 021 완료 후 022(화면) 구현에 착수한다.
- **PR #22 원격 확인:** 첫 CI의 실패 2건과 artifact 경로 결함을 수정했다. 수정 head `21d33c8`의 [CI 47223044526](https://github.com/y0y00700/group-purchase/actions/runs/47223044526)은 6개 job 성공, artifact 6개 해시 대조 일치([원격 확인](implementation/021-ci-and-reproducibility.md#session-a-remote)). 수동 system-verification의 원격 실행은 미검증이다.
- **022 설계(2026-12-06):** [화면 계획](implementation/plan/022-frontend.md#execution-summary)과 [기술 선택](decisions/frontend-stack.md)을 확정했다([확정 사항](implementation/plan/022-frontend.md#open-questions)). 021 B/C 이후 착수, 직접 작성 제외, 구현 미착수.
- **Git:** 021 B 브랜치 `docs/ci-reproducibility-b`는 022 계획 PR #24의 마지막 커밋 `9202382` 위에 만들었고, #24는 main `12de561`로 병합됐다. 최신 PR·Checks 상태는 아래 원격 기록을 따른다.
- **원격 마지막 확인(2026-12-06 KST, B PR 생성 때):** main `12de561`(PR #24 병합)의 [CI 47661064104](https://github.com/y0y00700/group-purchase/actions/runs/47661064104)는 확인 당시 진행 중이었다. 직전 main `c290bb3`의 [CI 47260424937](https://github.com/y0y00700/group-purchase/actions/runs/47260424937)은 성공.
- **로컬 020 run(모두 stop, 각 named volume 8개 보존):** 기존 `a-20261203`·`r5-20261204`, 021 A에서 새로 만든 `ci-local-r-20261204`(recovery PASS)·`ci-local-f-20261204`(functional PASS). 같은 전용 포트를 공유하므로 한 번에 하나만 기동한다. 증거는 `.tmp/020/<run>/`, 021 수집 사본은 `.tmp/021/evidence/`에 있다.
- 기존 run 재개는 `python scripts/check-system.py resume --run <run>`(bootstrap disabled)이다. 새 수동 suite는 항상 새 run 이름으로 `python scripts/ci-system-suite.py --suite functional|recovery --run <new>`를 실행한다.
- 기존 DB/PG/SQLite 원장·Kafka 원본/topic ID/offset·실패 기록을 보존한다. offset reset·원장 삭제·`down -v`·prune을 하지 않는다.
- 제품 유효 설정은 공동구매·결제 Outbox **10000ms/50**, DB pool 5다. 회차 개시 Gateway 5초/504는 [사용자 합의 한계](implementation/020-full-system-verification.md#finding-round-open-504)로 유지한다.
- PR/push 후에는 PR·최종 head·Checks와 당시 상태만 안내하고 CI 완료 대기·반복 조회하지 않는다. 사용자가 별도로 요청하면 해당 범위만 확인한다.
