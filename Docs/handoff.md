# 공동구매 프로젝트 인계

갱신일 2026-12-06 KST

- **현재: 001~021 로컬 구현·검증 완료(21/21).** 021 C에서 실제 migration·Gateway 라우트·Compose와 대조한 ERD·시스템 구조·대표 시퀀스·인프라 도식 16개(SVG·Mermaid 원본)를 [설계 산출물](artifacts/README.md)에 만들었다. [C 결과·직접 테스트](implementation/021-ci-and-reproducibility.md#session-c), [021 최종 평가](implementation/021-ci-and-reproducibility.md#final-evaluation).
- **다음:** 새 구현 채팅에서 022 화면 A 세션에 착수한다. [022 계획 실행 요약](implementation/plan/022-frontend.md#execution-summary)과 [기술 선택](decisions/frontend-stack.md)을 읽고, 착수 전에 main 최신 CI와 아래 main 실패 2건의 재발 여부를 확인한다.
- **PR #22 원격 확인:** 첫 CI의 실패 2건과 artifact 경로 결함을 수정했다. 수정 head `21d33c8`의 [CI 47223044526](https://github.com/y0y00700/group-purchase/actions/runs/47223044526)은 6개 job 성공, artifact 6개 해시 대조 일치([원격 확인](implementation/021-ci-and-reproducibility.md#session-a-remote)). 수동 system-verification의 원격 실행은 미검증이다.
- **022 설계(2026-12-06):** [화면 계획](implementation/plan/022-frontend.md#execution-summary)과 [기술 선택](decisions/frontend-stack.md)을 확정했다([확정 사항](implementation/plan/022-frontend.md#open-questions)). 직접 작성 제외, 구현 미착수.
- **Git:** 021 A·B·C는 모두 main에 병합됐다: [PR #25](https://github.com/y0y00700/group-purchase/pull/25) → `56d61ba`, [PR #26](https://github.com/y0y00700/group-purchase/pull/26) → `0052afa`(2026-12-07 KST). 022는 main에서 새 브랜치로 시작한다.
- **원격 마지막 확인(2026-12-07 KST):** PR #26 커밋 `40b186d`의 [CI 47665854415](https://github.com/y0y00700/group-purchase/actions/runs/47665854415)는 6개 job 성공. main `56d61ba`(#25 병합)의 [CI 47665798257](https://github.com/y0y00700/group-purchase/actions/runs/47665798257)는 2개 job 실패였다: `Build and test`의 `OperationsKafkaProcessTests.realControlRecordOffsetGapDoesNotSkipAnActualBusinessRecord`(173개 중 1개), `Isolated operational recovery API`의 notification 요청 조회 503. 직전 main `12de561` 이후 문서만 바뀌었고 같은 코드가 `40b186d` PR CI에서 통과해 간헐 실패로 보이지만 재실행으로 확인하지 않았다. main `0052afa`(#26 병합)의 [CI 47669275059](https://github.com/y0y00700/group-purchase/actions/runs/47669275059)는 조회 당시 진행 중이었다.
- **로컬 020 run(모두 stop, 각 named volume 8개 보존):** 기존 `a-20261203`·`r5-20261204`, 021 A에서 새로 만든 `ci-local-r-20261204`(recovery PASS)·`ci-local-f-20261204`(functional PASS). 같은 전용 포트를 공유하므로 한 번에 하나만 기동한다. 증거는 `.tmp/020/<run>/`, 021 수집 사본은 `.tmp/021/evidence/`에 있다.
- 기존 run 재개는 `python scripts/check-system.py resume --run <run>`(bootstrap disabled)이다. 새 수동 suite는 항상 새 run 이름으로 `python scripts/ci-system-suite.py --suite functional|recovery --run <new>`를 실행한다.
- 기존 DB/PG/SQLite 원장·Kafka 원본/topic ID/offset·실패 기록을 보존한다. offset reset·원장 삭제·`down -v`·prune을 하지 않는다.
- 제품 유효 설정은 공동구매·결제 Outbox **10000ms/50**, DB pool 5다. 회차 개시 Gateway 5초/504는 [사용자 합의 한계](implementation/020-full-system-verification.md#finding-round-open-504)로 유지한다.
- PR/push 후에는 PR·최종 head·Checks와 당시 상태만 안내하고 CI 완료 대기·반복 조회하지 않는다. 사용자가 별도로 요청하면 해당 범위만 확인한다.
