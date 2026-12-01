# 공동구매 프로젝트 인계

갱신일 2026-12-01 KST

- **001~018 로컬 구현·관련 검증·사용자 작성/리뷰 완료**, 완료 18/21·잔여 019~021 3개. 019~021 미착수.
- 018 추천 구성·A/B/C와 핵심 6개 사용자 작성·묶음 리뷰·관련 재검증·임시 표식 정리를 마쳤다. 작성 대기 없음. 사용자가 작성한 실행 로직은 기준과 같아 유지했고 Step 5의 남은 임시 예외/학습 표식·들여쓰기만 정리했다.
- [018 실제 결과/새 사용자 코드 검증](implementation/018-operational-recovery-api.md#final-results) · [여섯 최종 메서드](implementation/018-operational-recovery-api.md#guided-coding) · [PowerShell 직접 테스트](implementation/018-operational-recovery-api.md#manual-tests) · [HTTP 흐름](implementation/018-operational-recovery-api.md#http-request-flow) · [적용 설명](explanations/operational-recovery-api.md).
- 사용자 코드 공동구매 HTTP 5·운영 26·실제 Kafka 프로세스 2·Outbox 1·Saga 1·Inbox 20, **55개 새 실행 실패/오류/skip 0**. 전체 패키징/제품-probe 격리도 성공. 제외/UP-TO-DATE와 기준 93+추가 공백 1개를 새 성공 수에 합치지 않는다.
- 공동구매 제품 클래스 165개 `javap -c -p` 출력 동일, 제품 JAR 4개 SHA-256도 기준/Windows/Docker가 동일. 유효한 제품·결제/알림/Gateway 회귀를 재사용했다. 실제 실행·모사·미실행 복합 조합은 결과에 구분했다.
- 새 전용 `group-purchase-018`에서 실제 Gateway/세 서비스·DB/Kafka 장애 뒤 같은 요청·원본 재처리·알림 LOOKUP/EOF 원장 1회·Windows 제품 JVM 4개·Compose 전체 down/up 성공. 종료 후 018 named volume 4개 유지, 017 스택/기존 4개 볼륨/44 receipt·PG 10건은 건드리지 않았다.
- 사용자 원본/patch/status·새 XML/로그/최종 소스·제품 해시·실행 bytecode·전용 제품 대사는 `.tmp/018-user-review/9fae3a7723084ae8b1b66f3a2414384d/`. 기준은 `.tmp/018-baseline/`, 착수 전 자료/volume 백업은 `.tmp/018-preexisting/`에 보존. Git 제외 정책 유지.
- 브랜치 `feat/operational-recovery-api`, 기준 main `b5f35876cbbbb912f1e3c616807966c69ffd0daf`. PR 작업 전 [PR #18](https://github.com/y0y00700/group-purchase/pull/18) merged·[main CI 성공](https://github.com/y0y00700/group-purchase/actions/runs/46608718045)·[이전 PR head CI 성공](https://github.com/y0y00700/group-purchase/actions/runs/46604175181)을 다시 확인했다. 새 구현의 원격 성공을 뜻하지 않는다.
- 2026-12-01 [PR #19](https://github.com/y0y00700/group-purchase/pull/19)을 생성했다. 구현 커밋은 017b859e8f2373e0ef91255239882bf089edbe13이며 후속 인계 커밋을 포함한 최종 head는 PR을 따른다. [Checks](https://github.com/y0y00700/group-purchase/pull/19/checks)의 원격 성공은 아직 확정하지 않았고, 최종 push 뒤 당시 상태만 한 번 확인해 안내하며 완료 대기/반복 조회하지 않는다.
- 다음은 별도 요청에 따른 019 계획이다. [잔여 범위](implementation/plan/roadmap.md#mvp-status)를 따르며 CI 결과는 사용자가 확인한다.
