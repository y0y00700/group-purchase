# 공동구매 프로젝트 인계

갱신일 2026-12-02 KST

- **001~019 로컬 구현 완료, 완료 19/21·잔여 020~021 2개**다. 다음은 020 전체 검증 계획이며 미착수다.
- [019 최종 결과·PowerShell 직접 테스트·HTTP 흐름](implementation/019-observability-environment.md) · [확정 계획](implementation/plan/019-observability-environment.md#execution-summary) · [로컬 적용 설명](explanations/observability-environment.md).
- 브랜치 `feat/observability-environment`, 기준 main `6631a06f2120d932e6f0287e521444f9aecd6334`. 기존 미커밋 연결 문서·신규 계획을 보존했다. [019 PR #20](https://github.com/y0y00700/group-purchase/pull/20), 구현 커밋 `3d542ea`다. 후속 문서/CI 보완을 포함한 최종 head는 PR에서 확인한다. [Checks](https://github.com/y0y00700/group-purchase/pull/20/checks)의 push 직후 상태는 완료 응답에 안내하며 새 원격 성공을 미리 단정하지 않는다.
- 착수/재개 조회: [018 PR #19](https://github.com/y0y00700/group-purchase/pull/19) merged, 최종 head `390d3ba` Checks 5개 성공. 병합 main은 4개 성공/알림 1개 의존성 해석 실패이며 main은 재개 fetch에서도 같았다.
- 사용자 Java 다섯 본문은 실행 코드를 보존해 묶음 리뷰했다. 수신기는 사용자 위임에 따라 활성 구현을 확인·완성했다. 중복 참고·호출·입력 표식·임시 예외는 전부 정리했다.
- 사용자 작성 후 새 실행: Java 39개·수신기 HTTP/SQLite 8개·규칙 16개·Compose/Prometheus/Alertmanager config·제품/probe 패키징 및 격리 성공. 다섯 Java 실행 바이트코드와 Python AST가 검증된 기준과 같아 전체 355개 및 실제 장기 장애/복구 근거를 재사용한다. 현재 소스로 전체 build/장기 lifecycle을 새로 처음부터 실행했다고 주장하지 않는다.
- 실제 019의 8 target/인가·제품·DB/offset·동일 결제 ID 복구·Kafka/DB/수신기 장애·기본 10m repeat(659.97초)·억제/resolved·HALTED/DLT/018 종결·lag 12→0·Windows JAR 실제 Prometheus 수집·독립 기동/전체 재시작·저장 보존은 결과가 근거와 한계를 관리한다.
- 최종 이미지 재빌드·별도 019 전체 기동 뒤 8 target/인가 경계·대시보드 3개·DB snapshot 4개·실제 알림 oldest 별칭을 새 확인했다. 019 스택은 `down`으로 종료했고 기존 017/018 및 019 볼륨 16개는 유지한다.
- CI 관측 job은 무효 원본을 생성할 notification probe JAR도 명시적으로 빌드한다. 원격 CI 성공·Linux host-gateway 검증은 아직 완료로 표시하지 않는다. GitHub 연결 도구의 PR 쓰기 권한 403으로 인증된 gh CLI를 사용해 PR을 생성했다.
- 2026-12-02 사용자 CI 확인/조치 요청: head `1aa78df`의 [실행 46891134068](https://github.com/y0y00700/group-purchase/actions/runs/46891134068)에서 Saga plugin 다운로드 HTTP 429와 알림 대조의 늦은 Inbox 행 경합을 수정했다. [CI 원인/변경·새 검증·직접 확인](implementation/019-observability-environment.md#ci-fix). 테스트/제품 실패는 재시도하지 않으며 사용자 제품 코드는 유지한다.
- CI 보완 새 근거: Linux 회귀 12개 성공·원본 audit의 KeyError 재현·실행기를 통한 Saga 제품/probe 빌드 성공(14개 UP-TO-DATE). 별도 `group-purchase-017-ci-fix-20261202`에서 정상 결제/네 안내·추가 취소 3회 대조, 최종 생산/내부/SQLite 31건 일치. `.tmp/019-ci-fix-20261202/`에 보존한다. 전체 Java/장기 lifecycle의 새 실행이나 수정 후 원격 성공으로 해석하지 않는다.
- 보완 검증의 전용 스택은 `down`으로 종료했다. 기존 named volume 32개(017~019의 16개 포함)·새 전용 4개와 이전 익명 볼륨을 모두 보존했다. 최신 수정의 원격 상태는 PR/최종 응답을 따른다.
- `.tmp/019-baseline/`에 기준 원문/해시·전체 실행·DB/PG/SQLite/offset·저장 근거, `.tmp/019-user-review/`에 사용자 원문·동등성·새 테스트/패키징 근거가 있다. 기존 017/018 named volume 8개와 별도 019 볼륨을 보존한다. 이전 `.tmp/`·Git 제외 정책도 유지한다.
- PR/push 후에는 최종 head/Checks와 당시 상태만 안내하고 CI 완료 대기·반복 조회하지 않는다.
