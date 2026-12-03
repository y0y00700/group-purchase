# 공동구매 프로젝트 인계

갱신일 2026-12-04 KST

- **현재: 001~020 로컬 구현·검증 완료(완료 20/21). 잔여는 021 1개다.**
  - 020은 5개 세션을 모두 마쳤고, 사용자 직접 작성은 제외했다. 완료 판정·남은 한계는 [020 완료 기준 평가](implementation/020-full-system-verification.md#final-evaluation)를 따른다.
  - 세션 5: Outbox drain continuation으로 10RPS 완료 p95가 약 490초에서 15~18초로 줄었다. 같은 조건의 6셀과 B1/B5/B9를 새 run `r5-20261204`에서 재검증했고 모두 PASS, 대사 오류 0이다([재검증](implementation/020-full-system-verification.md#session-5-fault-reverification)).
  - 회차 개시 504는 사용자 합의(2026-12-04)로 **한계로 문서화**했다. 제품·Gateway 설정은 바꾸지 않았다([발견과 결정](implementation/020-full-system-verification.md#finding-round-open-504)).
- **다음: 021 CI 확장·재현 문서·도식 상세 계획**(설계 채팅). 020 브랜치의 push/PR은 사용자 요청 때 진행한다.
- **Git·원격**
  - 브랜치 `feat/full-system-verification-a`. 커밋은 main `1d34020` 위 4개(`254250e`, `ff22ff1`, `f874091`, `a8fcc13`)이고, 세션 5 최종 문서 변경은 미커밋이다. push/PR은 하지 않았다.
  - 마지막 원격 확인 2026-12-04 KST: PR #20 merged, main `1d34020` [CI 성공](https://github.com/y0y00700/group-purchase/actions/runs/46904292434). 이 브랜치의 변경은 원격 CI를 거치지 않았다.
- **실행·보존**
  - `a-20261203`(프로젝트 `group-purchase-020-a-20261203`, 증거 `.tmp/020/a-20261203/`): A·B1~B12·C 기준/개선 12셀. `c/state.json` nextSession `5/final-review`.
  - `r5-20261204`(증거 `.tmp/020/r5-20261204/`): A·B1/B5/B9 재검증, 최종 대사 `b/manual-20261203T184941/reconciliation-final.json`. 로그는 `.tmp/020/session5-logs/`.
  - 두 run 모두 stop, named volume 각 8개 보존. 자식 java·k6·Gradle daemon 없음. 두 run은 포트를 공유하므로 한 번에 하나만 올린다.
  - 재개는 `python scripts/check-system.py resume --run <run>`(bootstrap disabled). `activation.json`의 from-origin을 raw Compose에 다시 적용하지 않는다. offset reset·원장 삭제·`down -v`·prune을 하지 않는다.
- 제품 유효 설정은 공동구매·결제 Outbox **10000ms/50**, DB pool 5다. drain continuation은 이 값을 바꾸지 않는다.
- PR/push를 수행하면 최종 head/Checks와 당시 상태만 안내하며 CI 완료 대기·반복 조회하지 않는다.
