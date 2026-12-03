# 공동구매 프로젝트 인계

갱신일 2026-12-04 KST

- **현재: 001~020 로컬 구현·검증 완료(완료 20/21). 잔여는 021 1개다.**
  - 020은 5개 세션을 모두 마쳤고, 사용자 직접 작성은 제외했다. 완료 판정·남은 한계는 [020 완료 기준 평가](implementation/020-full-system-verification.md#final-evaluation)를 따른다.
  - 세션 5: Outbox drain continuation으로 10RPS 완료 p95가 약 490초에서 15~18초로 줄었다. 같은 조건의 6셀과 B1/B5/B9를 새 run `r5-20261204`에서 재검증했고 모두 PASS, 대사 오류 0이다([재검증](implementation/020-full-system-verification.md#session-5-fault-reverification)).
  - 회차 개시 504는 사용자 합의(2026-12-04)로 **한계로 문서화**했다. 회차 개시 처리와 Gateway 응답 timeout 5초는 유지한다([발견과 결정](implementation/020-full-system-verification.md#finding-round-open-504)).
  - 후속 [PR #21 CI 수정](implementation/020-full-system-verification.md#ci-fix): 알림 metadata 행 파싱·원본/commit 경계, Gateway의 이전 Docker IP 캐시를 수정했다. DNS 최대 TTL 30초와 단계별 실제 재시작 검증을 추가했으며, 회차 개시 5초 timeout 합의는 유지한다.
  - 새 검증: Gateway Java 20개·Python 85개 통과/환경별 skip 1개, 실제 알림 종료 경계·강제 IP 변경/연속 재시작 66.217초·84.398초와 105 receipt 대사 성공. [상세/직접 테스트](implementation/020-full-system-verification.md#ci-fix). 전용 스택은 down, named volume 8개와 종료 전 모든 볼륨을 보존했다.
- **다음: 021 CI 확장·재현 문서·도식 상세 계획**(설계 채팅). 2026-12-04 사용자 요청으로 020 브랜치를 push하고 [PR #21](https://github.com/y0y00700/group-purchase/pull/21)을 생성했다.
- **Git·원격**
  - 브랜치 `feat/full-system-verification-a`, 기준 main `1d34020`. 기존 구현/문서 4커밋과 최종 결과 문서 `97c8526`을 push했다. [020 PR #21](https://github.com/y0y00700/group-purchase/pull/21)은 main 대상이며 PR 연결 문서도 같은 브랜치에 반영한다. 최종 head는 PR을 따른다.
  - 2026-12-04 사용자 요청으로 수정 전 head `6e9c1ea`의 [CI 47180370880](https://github.com/y0y00700/group-purchase/actions/runs/47180370880) 전체 종료를 기다려 4성공/알림·Saga 2실패를 확인하고 원인을 재현·수정했다. 새 최종 head의 [Checks](https://github.com/y0y00700/group-purchase/pull/21/checks)는 push 후 당시 상태만 안내하며 완료 대기/반복 조회하지 않는다.
- **실행·보존**
  - `a-20261203`(프로젝트 `group-purchase-020-a-20261203`, 증거 `.tmp/020/a-20261203/`): A·B1~B12·C 기준/개선 12셀. `c/state.json` nextSession `5/final-review`.
  - `r5-20261204`(증거 `.tmp/020/r5-20261204/`): A·B1/B5/B9 재검증, 최종 대사 `b/manual-20261203T184941/reconciliation-final.json`. 로그는 `.tmp/020/session5-logs/`.
  - 두 run 모두 stop, named volume 각 8개 보존. 자식 java·k6·Gradle daemon 없음. 두 run은 포트를 공유하므로 한 번에 하나만 올린다.
  - 재개는 `python scripts/check-system.py resume --run <run>`(bootstrap disabled). `activation.json`의 from-origin을 raw Compose에 다시 적용하지 않는다. offset reset·원장 삭제·`down -v`·prune을 하지 않는다.
- 제품 유효 설정은 공동구매·결제 Outbox **10000ms/50**, DB pool 5다. drain continuation은 이 값을 바꾸지 않는다.
- PR/push를 수행하면 최종 head/Checks와 당시 상태만 안내하며 CI 완료 대기·반복 조회하지 않는다.
