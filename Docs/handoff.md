# 공동구매 프로젝트 인계

갱신일 2026-12-04 KST

- **현재: 001~020 로컬 구현·검증 완료(20/21), 020 PR #21 병합 확인. 잔여는 021 1개다.**
- **021: [최종 상세 계획](implementation/plan/021-ci-and-reproducibility.md#execution-summary) 설계 작성 완료·검토 대기·구현 미착수.** 추천은 A(CI·수동 통합 검증·증거 수집) → B(재현 문서) → C(ERD·구조·인프라·최종 대조) 3개 세션이다.
- **다음:** 사용자가 계획을 검토하고 구현을 요청하면 새 구현 채팅에서 021 A부터 진행한다. [인계 문구](implementation/plan/021-ci-and-reproducibility.md#next-session)를 사용한다. 현재는 설계 문서만 변경했다.
- **Git:** 로컬 `feat/full-system-verification-a`, HEAD `5a0bd7aadd3fe5a4c90a72b98db6e3ff8cd5c17f`. 021 계획·목록·인계는 미커밋이다. fetch/checkout하지 않았고 로컬 `origin/main`은 이전 `1d34020`이다. 구현 착수 때 설계 변경을 보존하고 최신 main·PR/head CI·브랜치 기준을 확인한다.
- **원격 마지막 확인(2026-12-04 KST):** [PR #21](https://github.com/y0y00700/group-purchase/pull/21)은 병합 완료, 병합 커밋 `588971d20c34dc0b94f64d28ab255f9ac63e3c36`. 최종 PR head `5a0bd7a`의 [CI 47196429595](https://github.com/y0y00700/group-purchase/actions/runs/47196429595)는 성공, 병합 커밋의 [CI 47202604817](https://github.com/y0y00700/group-purchase/actions/runs/47202604817)는 조회 당시 진행 중이었다. 대기·반복 조회하지 않았다.
- **020 근거:** [완료 평가·한계](implementation/020-full-system-verification.md#final-evaluation), [알림 metadata·Gateway DNS 수정과 새 검증/직접 테스트](implementation/020-full-system-verification.md#ci-fix)를 따른다. 재사용·미검증을 새 실행과 구분한다.
- **기존 실행 보존(020 마지막 기록):** `a-20261203`(A·B1~B12·C 기준/개선 12셀), `r5-20261204`(A·B1/B5/B9 재검증)는 stop, 각 named volume 8개 보존. 증거는 `.tmp/020/<run>/`, 세부 인계는 020 결과를 따른다. 이번 설계에서 런타임 상태를 재조회하지 않았다.
- 두 run은 같은 전용 포트를 공유하므로 한 번에 하나만 기동한다. 재개는 `python scripts/check-system.py resume --run <run>`(bootstrap disabled), `activation.json`의 from-origin을 raw Compose에 다시 적용하지 않는다.
- 기존 DB/PG/SQLite 원장·Kafka 원본/topic ID/offset·실패 기록을 보존한다. offset reset·원장 삭제·`down -v`·prune을 하지 않는다.
- 제품 유효 설정은 공동구매·결제 Outbox **10000ms/50**, DB pool 5다. 회차 개시 Gateway 5초/504는 [사용자 합의한 한계](implementation/020-full-system-verification.md#finding-round-open-504)로 유지한다.
- PR/push 후에는 PR·최종 head·Checks와 당시 상태만 안내하고 CI 완료 대기·반복 조회하지 않는다. 사용자 별도 요청 시 해당 범위만 확인한다.
