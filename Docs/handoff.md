# 공동구매 프로젝트 인계

갱신일 2026-11-30 KST

- **001~016 로컬 구현·관련 검증 완료**. 016 A 정상/성사·B 취소/환불/늦은 승인·C 기한/재모집/최종 무산 전체와 핵심 6개 사용자 작성·묶음 리뷰·재검증·임시 표식 정리를 마쳤다. 작성 대기는 없다.
- [016 최종 결과/사용자 코드 검증](implementation/016-group-purchase-saga.md#final-results) · [직접 작성 이력](implementation/016-group-purchase-saga.md#guided-coding) · [PowerShell 직접 테스트](implementation/016-group-purchase-saga.md#manual-tests) · [HTTP 흐름](implementation/016-group-purchase-saga.md#http-request-flow) · [적용 설명](explanations/group-purchase-saga.md).
- 브랜치 `feat/group-purchase-saga`, 기준 main `2e0dd45d215dda32c9a4e6631c3779ce6137d92e`. 2026-11-30 [PR #17](https://github.com/y0y00700/group-purchase/pull/17)을 생성했다. 구현 커밋은 `5650ad13757b61bb80ddbc41d4cea473d9fca473`이며 이 인계의 후속 커밋을 포함한 최신 head는 PR을 따른다.
- PR 착수 때 [PR #16](https://github.com/y0y00700/group-purchase/pull/16) merged·최신 main [CI 성공](https://github.com/y0y00700/group-purchase/actions/runs/46379588538)·기존 PR head `5593e45` [CI 성공](https://github.com/y0y00700/group-purchase/actions/runs/46376280400)을 재확인했다. [PR #17 Checks](https://github.com/y0y00700/group-purchase/pull/17/checks)는 사용자가 확인한다. 게시 후 CI 완료를 기다리거나 반복 조회하지 않는다.
- 사용자 원본을 보존해 여섯 구간을 함께 리뷰했다. 핵심 로직 오류는 없었고 텍스트 블록의 들여쓰기만 달랐다. 사용자 실행 코드를 유지하며 학습 주석/임시 표식/주석 처리한 대기 예외와 들여쓰기를 정리했다. 정리 전후 실행 바이트코드는 기준과 같다.
- 사용자 코드로 Saga 24·기존 HTTP 12·이전 2, **38개 새 실행 통과**, 실패/오류/skip 0. 영향 없는 180개와 합친 유효 전체는 218개다. 관련 검증 후 패키징/격리 build도 통과했다. 실제 새 실행과 재사용 명령/근거는 결과 문서를 따른다.
- 최종 두 제품 JAR가 기준과 SHA-256까지 같아 실제 PG 원장 대사·승인/환불 EOF·두 공동구매 JVM·커밋 전후 8지점 종료·Kafka/PG/DB 장애·전체 Compose down/up 근거를 재사용했다. 새 제품 장애 검증을 또 실행한 것으로 세지 않았다.
- 공동구매 V6/결제 V5, refundId·015 PENDING/null 계약, 기한 후 신규 외부 시작 차단·이미 시작한 작업 복구, 기존 집계/키/만석·지난 기한 이전을 포함한다. 소비 기본 비활성과 토픽 ID·3파티션·from-origin 명시 활성화를 유지한다.
- 사용자 원본·리뷰·새 로그/XML·정리/제품 동일성은 `.tmp/016-user-review/`, 기준 근거는 `.tmp/016-baseline/`, 착수 전 미커밋 문서 5개/패치는 `.tmp/016-preexisting/`에 보존했다. 설명/학습·secret·진단의 Git 제외 정책은 유지한다.
- 이번 새 통합 검증은 Testcontainers에서 실행하고 종료했다. 016 Compose는 기존 down 상태와 named volume 3개를 보존했고, 014/015 볼륨·진단도 보존했다.
- 다음은 017 알림 도메인의 설계/계획이다. 실제 알림 전달은 017, 운영 재개/재처리 API는 018, 전체 관측/부하·최종 검증은 019/020 경계를 유지한다. [MVP 잔여 범위](implementation/plan/roadmap.md#mvp-status)는 완료 16/21·5개 남음이다.
