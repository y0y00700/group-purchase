# 설계 산출물

실제 migration·Gateway 라우트·Compose와 대조한 **현재 구현** 도식이다(021 C, 2026-12-06 KST, 기준 소스 `eae36ca`). 편집 원본은 Mermaid `.mmd`, 열람용 출력은 같은 이름의 `.svg`이며 각 설명 문서가 출력·원본·근거 파일을 연결한다. 향후 구성은 그리지 않았다.

| 영역 | 설명 문서 | 도식(SVG · 원본) |
|---|---|---|
| <a id="erd"></a>ERD | [데이터 모델](erd/data-model.md) | [소유권 개요](erd/ownership-overview.svg) · [member](erd/member.svg) · [group_purchase](erd/group-purchase.svg) · [payment](erd/payment.svg) · [notification](erd/notification.svg) · [공통 Inbox·운영](erd/inbox-and-operations.svg) · [pg_mock](erd/pg-mock.svg) · [SQLite 수신기](erd/receivers-sqlite.svg) |
| <a id="architecture"></a>시스템 구조 | [시스템 구조](sa/system-architecture.md) | [업무 실행 경로](sa/system-architecture.svg) · [설정·발견](sa/platform-config-discovery.svg) · [관측·운영 알림](sa/observability-alerting.svg) |
| 대표 시퀀스 | [요청·복구 시퀀스](sa/request-and-recovery-flows.md) | [결제→PG→결과→알림](sa/flow-payment-success.svg) · [취소·늦은 승인·환불](sa/flow-cancel-late-approval-refund.svg) · [운영 재처리](sa/flow-operational-reprocess.svg) |
| <a id="infrastructure"></a>인프라 | [로컬 Compose](infrastructure/local-compose.md) | [구성·포트·볼륨](infrastructure/local-compose.svg) · [기동 의존성](infrastructure/compose-startup.svg) |

각 `.svg` 옆에 같은 이름의 `.mmd`가 있다. 설계 의도는 [아키텍처](../design/architecture.md), [결제·메시지](../design/payment-and-messaging.md), [실행·관측](../design/operations.md)이 소유하고, 이 디렉터리는 구현된 결과만 그린다.

<a id="regenerate"></a>

## 다시 그리기

`.mmd`를 고친 뒤 SVG를 다시 만든다. 021 C에서 실제 사용한 도구와 설정:

- `@mermaid-js/mermaid-cli` 12.2.0(`mmdc`), Node.js 26.12.1, 브라우저는 로컬 Microsoft Edge(퍼피티어 Chrome 다운로드 없이 `executablePath` 지정)
- Mermaid 설정: 기본 테마, 글꼴 `'Malgun Gothic','Apple SD Gothic Neo','Noto Sans KR',sans-serif`, 전역·flowchart `htmlLabels: false`, flowchart `wrappingWidth: 600`. 라벨이 HTML `foreignObject`가 아닌 SVG `<text>`로 출력된다(16개 모두 `foreignObject` 0개 확인, 열람은 Edge로만 확인)

```powershell
# 저장소 밖의 임시 폴더에서 한 번 설치
npm i @mermaid-js/mermaid-cli
'{"executablePath":"C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe","args":["--no-sandbox"]}' | Set-Content pp.json
'{"theme":"default","htmlLabels":false,"themeVariables":{"fontFamily":"''Malgun Gothic'',''Apple SD Gothic Neo'',''Noto Sans KR'',sans-serif"},"flowchart":{"htmlLabels":false,"wrappingWidth":600}}' | Set-Content config.json
# 도식 하나 다시 생성 (경로는 저장소 위치에 맞게)
npx mmdc -p pp.json -c config.json -b white -i <저장소>\Docs\artifacts\erd\member.mmd -o <저장소>\Docs\artifacts\erd\member.svg
```

글자 폭은 생성한 PC의 글꼴로 계산된다. 다른 글꼴로 열면 긴 라벨이 상자 밖으로 조금 나갈 수 있으니, 다시 생성한 SVG는 브라우저로 열어 잘림을 확인한다.
