# 공동구매 프로젝트 인계

갱신일 2026-12-01 KST

- **001~017 로컬 구현·관련 검증·핵심 사용자 작성/리뷰 완료**. 017 A/B/C 전체와 핵심 6개 사용자 작성·묶음 리뷰·재검증·임시 표식 정리를 마쳤다. 현재 작성 대기는 없다. 완료 17/21·잔여 4개다.
- [017 결과/사용자 코드 검증](implementation/017-notification-domain.md#final-results) · [직접 작성 이력/최종 소스](implementation/017-notification-domain.md#guided-coding) · [PowerShell 직접 테스트](implementation/017-notification-domain.md#manual-tests) · [HTTP 흐름](implementation/017-notification-domain.md#http-request-flow) · [적용 설명](explanations/notification-domain.md).
- 사용자 원본을 보존해 여섯 본문을 묶음 리뷰했다. 로직 오류는 없었고 문자열/SQL도 기준과 같다. 실행 코드는 유지하며 임시 학습 주석/대기 예외·불필요한 application→config import·들여쓰기만 정리했다. 기준/사용자 원본/정리 후 실행 바이트코드는 같다.
- 사용자 코드로 알림 통합 20+receipt 계약 3, Python/SQLite 6, **29개 새 실행 통과**, 실패/오류/skip 0. 그 뒤 패키징/나머지 check/제품-probe 격리도 통과했다. build에서 제외한 테스트와 UP-TO-DATE 결과는 새 성공으로 세지 않는다.
- 알림·공동구매·결제·회원 제품 JAR가 기준과 SHA-256까지 같아 기존 제품 16묶음/37 receipt·관련 회귀 22개와 016의 유효 검증을 재사용했다. 실제 EOF·기한 경합·두 JVM·종료·DB/Kafka/수신기 장애·두 DLT/원본 보류·전체 down/up 근거와 최초 도구 실패/보완 실행을 결과에서 구분한다.
- 기준은 `.tmp/017-baseline/`, 사용자 원본·새 XML/로그·세 버전 javap/제품 동일성은 `.tmp/017-user-review/8371b898533c498e9c50d5be069e7e71/`에 있다. 최종 알림 JAR SHA-256은 `b7181fb88c17f0305ba018f49a32ba00ba126bc21ddfebe8074d16f291a68ab2`다.
- 브랜치 `feat/notification-domain`, 기준 main `0fe6fb7ebfed25b8976651eff938f4a65ea1bdce`. PR 착수 때 [PR #17](https://github.com/y0y00700/group-purchase/pull/17) merged·[main CI 성공](https://github.com/y0y00700/group-purchase/actions/runs/46431048469)·기존 PR head `4f9f54f` [CI 성공](https://github.com/y0y00700/group-purchase/actions/runs/46423590728)을 다시 확인했다. 2026-12-01 [PR #18](https://github.com/y0y00700/group-purchase/pull/18)을 생성했다. 구현 커밋은 `c09418897a2e1b4a62520a6e62a13290c6fcfa1e`이며 이 인계의 후속 커밋을 포함한 최신 head는 PR을 따른다.
- [PR #18 Checks](https://github.com/y0y00700/group-purchase/pull/18/checks)의 원격 성공은 아직 확정하지 않았다. 최종 push 후 당시 상태만 확인·안내하며 CI 완료 대기/반복 조회를 하지 않는다. 원격 성공과 이번 로컬 완료를 구분한다.
- 착수 전 문서 5개/patch/status는 `.tmp/017-preexisting/aa30269f33f6418c95652a9c52621f4a/`에 보존했다. 기존 014~017 named volume·진단·secret·설명/학습 Git 제외 정책을 유지했다.
- 이번 새 검증은 Testcontainers/독립 Python 프로세스에서 실행하고 종료했다. 017 Compose는 down 상태와 named volume 4개를 유지한다. 알림/결제 명령 partition 2의 의도적 HALTED·원본/DLT는 그대로 보존하며 018의 근거 있는 복구 대상으로 남긴다. reset/볼륨 삭제로 우회하지 않는다.
- 소비 기본 false·토픽 ID/3파티션/from-origin의 명시 활성화와 고정 키/최초 요청·receipt 판정을 유지한다. 기존 이력 유실은 017에서 완료 처리하지 않는다.
- 다음은 **018 운영 복구 API 계획**이다. 전체 관측 019·전체 부하/최종 정리 020~021 경계는 유지하며 별도 구현 요청 전에는 착수하지 않는다.
