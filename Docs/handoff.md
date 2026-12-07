# 공동구매 프로젝트 인계

갱신일 2026-12-07 KST

- **현재:** 001~021과 022 A·B 로컬 구현·검증 완료. [022 A 기반·인증·공개 조회](implementation/022-frontend.md#session-a) · [022 B 구매자 결과·직접 테스트](implementation/022-frontend.md#session-b) · [021 최종 평가](implementation/021-ci-and-reproducibility.md#final-evaluation) · [021 설계 산출물](artifacts/README.md).
- **다음:** 같은 저장소를 연 새 구현 세션에서 022 C(판매자 등록·수정·게시·내 목록/상세, 로컬 Playwright E2E, README·최종 정리)를 진행한다. [022 계획 실행 요약](implementation/plan/022-frontend.md#execution-summary)과 [B 결과](implementation/022-frontend.md#session-b)를 읽고 최신 main CI를 확인한다. 022는 사용자 직접 작성 제외다.
- **Git:** `feat/022-frontend-a`의 기준은 [PR #27](https://github.com/y0y00700/group-purchase/pull/27) 병합 커밋 `3005b80`이다. 이 브랜치의 A·B 로컬 커밋에서 C를 이어간다. 022 push·PR과 원격 프런트 CI는 진행 전이다.
- **원격 마지막 확인(2026-12-07 KST, B 착수):** main `3005b80`의 [CI 47819452770](https://github.com/y0y00700/group-purchase/actions/runs/47819452770) 성공. 이전 간헐 실패와 후속 결과는 [021 이력](implementation/021-ci-and-reproducibility.md)에 있다.
- **022 로컬 검증:** `group-purchase-022-a`, `group-purchase-022-b`는 중지했고 볼륨은 보존했다. 화면은 Compose `--profile web`으로 실행한다. B의 결제 환경 구분과 로컬 실행 근거는 [B 결과](implementation/022-frontend.md#session-b)에 있다. 022가 완성되면 CI 경량화 검토 예정이다.
- **로컬 020 run(모두 stop, 각 named volume 8개 보존):** 기존 `a-20261203`·`r5-20261204`, 021 A의 `ci-local-r-20261204`(recovery PASS)·`ci-local-f-20261204`(functional PASS). 같은 전용 포트를 공유하므로 한 번에 하나만 기동한다. 증거는 `.tmp/020/<run>/`, 021 수집 사본은 `.tmp/021/evidence/`에 있다.
- 기존 run 재개는 `python scripts/check-system.py resume --run <run>`(bootstrap disabled)이다. 새 수동 suite는 항상 새 run 이름으로 `python scripts/ci-system-suite.py --suite functional|recovery --run <new>`를 실행한다.
- 기존 DB/PG/SQLite 원장·Kafka 원본/topic ID/offset·실패 기록을 보존한다. offset reset·원장 삭제·`down -v`·prune을 하지 않는다.
- 제품 유효 설정은 공동구매·결제 Outbox **10000ms/50**, DB pool 5다. 회차 개시 Gateway 5초/504는 [사용자 합의 한계](implementation/020-full-system-verification.md#finding-round-open-504)로 유지한다.
- PR/push 후에는 PR·최종 head·Checks와 당시 상태만 안내하고 CI 완료 대기·반복 조회하지 않는다. 사용자가 별도로 요청하면 해당 범위만 확인한다.
