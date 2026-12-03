# 공동구매 프로젝트 인계

갱신일 2026-12-04 KST

- **현재: 020 세션 4 완료, 세션 5 진행 중(사용자 요청으로 RAM 확보를 위해 중단).**
  - 세션 4: k6 6셀 기준 측정을 마쳤다. 병목은 Outbox 고정 주기였다.
  - 세션 5 완료분: Outbox drain continuation을 구현했고 같은 조건 6셀을 재측정했다. 10RPS 완료 p95가 약 490초에서 15~18초로 줄었다.
  - 스택은 down이고 volume은 보존했다. 이번 변경은 `f874091`로 커밋했고 push/PR은 하지 않았다.
  - 다음: B1/B5/B9를 새 run에서 재검증하고, 회차 개시 504에 대해 사용자 합의를 받고, 최종 문서를 정리한다.
  - 참고: [세션 4](implementation/020-full-system-verification.md#session-4) · [세션 5 중간 인계](implementation/020-full-system-verification.md#session-5-handoff)
- 아래는 세션 3 종료 시점 기록이다. 다음 세션은 위 인계를 우선한다.
- **001~019 완료, 완료 19/21·잔여 020~021 2개**. **020은 구현 중이며 세션 1/A·세션 2/B1~B7·세션 3/B8~B12를 완료**했다. 다음은 **세션 4/k6·대량 fixture·6셀 측정**이다. 참고: [020 실제 결과·명령·직접 테스트](implementation/020-full-system-verification.md#session-3) · [세션 3 인계](implementation/020-full-system-verification.md#session-3-handoff) · [계획](implementation/plan/020-full-system-verification.md#execution-summary) · [설명](explanations/full-system-verification.md). 020은 AI가 활성 구현·검증을 맡으며 사용자 직접 작성·LEARN/작성 대기를 만들지 않는다.
- 브랜치는 `feat/full-system-verification-a`, HEAD/main은 `1d340205b1783cae413b63615e6b945311d3cd8f`다. A/B의 제품·probe·검증 스크립트·계획·문서 변경은 이 브랜치에 커밋했다(`254250e` 및 이 인계 문서 커밋). push/PR은 수행하지 않았다.
- 원격 상태의 마지막 확인은 세션 3 착수 시점(2026-12-03)이다. [PR #20](https://github.com/y0y00700/group-purchase/pull/20)은 merged였고, PR head `e64db33`의 [CI](https://github.com/y0y00700/group-purchase/actions/runs/46897678448)와 main의 [CI](https://github.com/y0y00700/group-purchase/actions/runs/46904292434)는 성공이었다. 현재 dirty 소스는 원격 CI를 거치지 않았다.
- [5개 세션](implementation/plan/020-full-system-verification.md#session-split): A·B1~B12 완료 → **4/C 측정** → 5/개선·관련 재검증/최종 정리.
- 실행 정보와 보존 파일:
  - 실행 `a-20261203`, 프로젝트 `group-purchase-020-a-20261203`, 증거 `.tmp/020/a-20261203/`
  - 최신 상태: `b/final-manifest.json`(completed A·B1~B12, stack=down), `b/state.json`(nextSession `4/C-measurement`), `b/evidence-review.json`(errors=[])
  - 최신 대사: `b/B12/reconciliation-final.json`
  - 실패 보존: `b/failed/`의 B5·B7·B8×3·B9·B12
  - 종료 감사: `stopped.json`, `b/termination-audit-session3.json`
- 세션 3 결과:
  - B8: HALTED/DLT, 실제 018 운영 API의 재처리·근거 있는 종결·담당자 변경·실행권·이력
  - B9: Kafka 중단 중 결제 제품 종료 후 제품 우선 기동
  - B10: 업무 DB 중단 중 PG 성공/응답 유실
  - B11: 운영 수신기 중단과 Alertmanager 재전달, SQLite 커밋 후 ACK
  - B12: 통제된 전체 down/up(165.3초)
  - 다섯 시나리오 모두 PASS다. 제품 결함 2건을 발견해 수정했다. 하나는 Kafka 주소 해석 불가 때 `InboxConsumerLoop` 소비 스레드가 끝나는 문제, 다른 하나는 `DeliveryFailure`가 bootstrap 실패를 영구 오류로 분류하는 문제다.
- 실행 전체: 공동구매 31·attempt 62·PG 69(승인 62/환불 7)·업무 receipt 348. 초과 확보·중복 승인/환불·수량 이중 반영 0, 미완료/HELD/Outbox 적체 0, committed=end, Inbox 파티션 9개 모두 ACTIVE.
- 의도한 보류와 잔여: B8 통제 무효 원본의 failure UNRESOLVED와 disposition 1건, 미신청 참여와 PAYMENT_OPEN·RECRUITING 회차. 접수 작업의 미완료와 구분한다.
- B5의 140.72초는 최소 120초 중단 뒤 receipt까지 관찰한 값이다. 정확히 120초 안에 전달에 성공했다는 근거가 아니다. 제품 주기와 임계값은 줄이지 않았다.
- 현재 상태: 스택 **down**, named volume **8개**와 시작 전 volume **249개** 보존. 활성 fault/proxy/barrier control/자식 JVM/Gradle daemon 없음. A 원본 대사·negative-contracts와 017~019 원본·offset·볼륨도 보존했다.
- 원본 보존 한계: 세션 2 최초 resume 때의 고정 이름 감사/실패 JSON은 A 당시 바이트를 보장하지 않는다. 이후 현재 상태 파일은 `evidence-history/`에 이전 바이트를 보존한다.
- 명령:
  - 재개: `python scripts/check-system.py resume --run a-20261203`
  - 대사: `python scripts/check-system.py reconcile --run a-20261203`
  - 경계 감사: `python scripts/check-system.py audit-faults --run a-20261203`
  - 종료: `python scripts/check-system.py stop --run a-20261203`
  - 장애 뒤 원복·대사만: `recover-faults --run a-20261203`(PASS를 만들지 않음)
- 저장 볼륨/topic ID/committed/소유권을 감사한 뒤 **bootstrap disabled**로 재개한다. `activation.json`의 최초 from-origin을 raw Compose에 반복 적용하지 않는다. offset reset/원장 삭제/`down -v`/prune을 하지 않으며, 완료된 A/B를 재주입하지 않는다.
- 제품 유효 설정은 공동구매와 결제 Outbox 모두 **10000ms/50**, DB pool maximum 5다. 세션 4의 성능 기준은 이 실제 값으로 고정하고, 기준 측정 중에는 튜닝을 섞지 않는다.
- **세션 4 착수점**
  1. 최신 PR/main/head CI와 로컬 변경을 확인한다.
  2. 위 resume으로 감사·재개한다.
  3. 계획의 세션 4 범위를 따라 k6·120명 대량 fixture·분산/집중 × 2/5/10 RPS 6셀을 새 ID로 측정하고 drain·최종 대사·병목 분석을 한다.
  4. 성능 개선·동일 조건 재검증·최종 정리는 세션 5로 남긴다.
- [019 결과](implementation/019-observability-environment.md#final-results)·[018 운영 흐름](implementation/018-operational-recovery-api.md)·[016 업무 흐름](implementation/016-group-purchase-saga.md)의 기존 근거는 새 실행으로 합산하지 않는다. `.tmp/019-baseline/`, `019-user-review/`, `019-ci-fix-20261202/`도 보존했다. 021 최종 CI/재현 문서/도식은 별도 계획이다.
- PR/push를 수행하면 최종 head/Checks와 당시 상태만 안내하며 CI 완료 대기·반복 조회하지 않는다.
