# 공동구매 프로젝트 인계

갱신일 2026-11-30 KST

- **001~015 로컬 구현·관련 검증 완료**. 015 핵심 6개 사용자 작성·묶음 리뷰·재검증·임시 표식 정리를 마쳤다. 실행 코드는 보존하며 작성 대기는 없다.
- [015 계획](implementation/plan/015-payment-domain.md#execution-summary) · [결과/새 실행·재사용 근거](implementation/015-payment-domain.md#final-results) · [직접 작성 이력](implementation/015-payment-domain.md#guided-coding) · [PowerShell 직접 테스트](implementation/015-payment-domain.md#manual-tests) · [적용 설명](explanations/payment-domain.md).
- 현재 브랜치 `feat/payment-domain`, 기준 main `db4981b64e2f091cac3a091dd92b4422a333213d`. 2026-11-30 [PR #16](https://github.com/y0y00700/group-purchase/pull/16)을 생성했다. 구현 커밋은 `f25b52e784045562386d4adb5e43a40a8fc7d8da`이며 인계 기록 후속 커밋을 포함한 최신 head는 PR을 따른다.
- PR 착수 원격 확인: 014 [PR #15](https://github.com/y0y00700/group-purchase/pull/15) merged, 최신 main `db4981b` [CI 성공](https://github.com/y0y00700/group-purchase/actions/runs/46147984434). [PR #16 Checks](https://github.com/y0y00700/group-purchase/pull/16/checks)는 사용자가 확인한다. 게시 후 최종 head·조회 당시 상태만 안내하고 CI 완료 대기/반복 조회는 하지 않는다.
- 독립 payment 모듈/DB·3종 명령 영속 접수·PG 승인/중단/전액 환불·고정 키/결과 불명 복구·실행권/이력·결과 Outbox/Kafka를 구현했다.
- 사용자 코드로 결제 계약 10+실제 DB/Kafka/PG HTTP 19개를 캐시 없이 새 실행해 통과. 전체 build도 통과했으며 공동구매 93개를 포함해 이번 새 실행 122개·재사용 68개로 유효 190개, 실패/오류/skip 0이다.
- 결제 소스/설정/검증 도구 53개와 제품·두 probe JAR가 기준과 같다. build.gradle은 EOF 빈 줄만 정리했다. 기존 17개 수명/제품 PASS·전체 down/up·HTTP 경계 2개·이미지/메시지/DB/Gateway 근거는 동일성을 확인해 재사용했다. 새 plain JAR는 현재 제품 클래스/리소스와 일치하며 기준 plain 중간 산출물 해시는 재사용 근거에서 제외했다.
- 사용자 작성 원본/새 로그·XML·해시는 `.tmp/015-user-review/`, 기준 근거는 `.tmp/015-baseline/`, 착수 문서 5개는 `.tmp/015-preexisting/`에 보존했다. 학습/설명·진단·secret의 Git 제외 정책을 유지한다.
- 015 검증 전용 Compose는 이전 down 종료 상태와 named volume 3개를 보존했다. 이번 새 통합 검증은 별도 Testcontainers에서 실행했고 컨테이너/프록시는 종료됐다. 014의 volume/진단도 보존했다.
- 수량 확보·성사·회차/최종 기한·환불 조정·구매자 API는 016, 운영 재개 API는 018이다. 공동구매 결과 Inbox 기본 비활성/실제 핸들러 없는 활성화 거절을 유지한다. 결제 소비는 토픽 ID를 고정해 명시 활성화한다.
- 다음은 016 공동구매 Saga 계획 검토다. 아직 별도 상세 계획/구현에 착수하지 않았다. [MVP 잔여 범위](implementation/plan/roadmap.md#mvp-status)는 완료 15/21·6개 남음이며 공수 진행률과 구분한다.
- 문서 소스 링크는 IntelliJ 호환 상대 파일 경로만 사용한다. 행 번호 조각/접미사는 대상에서 빼고 메서드·행 번호는 표시문에 쓴다. `AGENTS.md`와 구현 안내에 규칙을 명시했다.
