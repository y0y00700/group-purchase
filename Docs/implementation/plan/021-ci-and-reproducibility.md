# 021. CI 확장·재현 문서·최종 도식 계획

작성일 2026-12-04 KST · 상태 **로컬 구현·검증 완료(2026-12-06, 21/21): 세션 A(CI)·B(재현 문서)·C(도식) 완료([A](../021-ci-and-reproducibility.md#session-a), [B](../021-ci-and-reproducibility.md#session-b), [C](../021-ci-and-reproducibility.md#session-c), [최종 평가](../021-ci-and-reproducibility.md#final-evaluation))**.

<a id="execution-summary"></a>

## 실행 요약

- 목표: 지금까지 구현한 MVP를 다른 사람이 실행·검증하고, 실패 근거와 실제 서비스·데이터 경계를 찾을 수 있게 마무리한다.
- 출발점: 001~020 로컬 구현·관련 검증 완료(20/21). 020의 결과·재사용·미검증은 [완료 평가](../020-full-system-verification.md#final-evaluation)와 [후속 CI 수정](../020-full-system-verification.md#ci-fix)이 소유한다.
- 2026-12-04 KST [020 PR #21](https://github.com/y0y00700/group-purchase/pull/21) 병합을 새로 확인했다. 병합 커밋은 `588971d20c34dc0b94f64d28ab255f9ac63e3c36`이다.
- 최종 PR head `5a0bd7aadd3fe5a4c90a72b98db6e3ff8cd5c17f`의 [CI 47196429595](https://github.com/y0y00700/group-purchase/actions/runs/47196429595)는 성공, 병합 커밋의 [CI 47202604817](https://github.com/y0y00700/group-purchase/actions/runs/47202604817)는 조회 당시 진행 중이었다. 완료 대기·반복 조회는 하지 않았다.
- 정적 확인은 로컬 `feat/full-system-verification-a` / `5a0bd7a` 기준이다. 로컬 `origin/main`은 이전 병합 `1d34020`을 가리켰다. 이번 설계에서 fetch·checkout·기동·빌드·테스트는 하지 않았다.
- 구현 착수 때 최신 main/PR/head CI를 확인하고, 이 미커밋 설계 문서를 보존해 새 구현 브랜치로 옮긴다. 위 병합 커밋을 앞으로도 최신 main이라고 가정하지 않는다.
- 포함 A: 기존 CI 6개 job의 책임·실패 처리·산출물 정리, 수동 전체 통합 검증 진입점.
- 포함 B: README 최신화, 최초 실행·검증·재개·종료 안내, CI 검사표와 근거·한계의 탐색 경로.
- 포함 C: 실제 migration·Compose·라우트 기준 ERD·시스템 구조·요청/복구 시퀀스·인프라 도식.
- 추천: 기존 `ci.yml`의 PR/main push/수동 실행과 6개 job 이름을 유지한다. `workflow_dispatch`에 `system_suite=none/functional/recovery`를 추가하고, 선택한 경우에만 일곱 번째 job을 실행한다.
- 추천: `functional`은 새 020 전용 run의 A·안정 대사, `recovery`는 A 뒤 B1/B5/B9·안정 대사다. 두 모드는 각각 실제 실행 범위만 성공으로 표시한다.
- B1~B12 전체와 k6 6셀/개선 비교는 기존 020의 별도 장기 재현 절차로 유지한다. 이들을 매 PR의 새 필수 job으로 추가하지 않는다.
- 추천: CI 증거를 허용한 파일·필드만 담은 비숨김 staging 경로로 수집하고, 내용 목록·해시·실행 SHA와 함께 업로드한다.
- 기존 계약: DB/서비스 소유권, 기본 소비 비활성·명시적 활성화, 저장 offset·topic ID·원본·원장 보존을 유지한다.
- 기존 한계: 대규모 회차 개시의 Gateway 5초/504, 단일 호스트·단일 Kafka·PG/알림 대역을 그대로 설명한다.
- 제품 Outbox `10000ms/50`, DB pool 5와 drain continuation을 CI를 빨리 끝내기 위해 바꾸지 않는다.
- 제외: 신규 업무 기능·사용자/운영 UI, 실제 PG/알림 연동, 외부 이미지 게시·서버 자동 배포, 제품 버전 일괄 변경·HA 구성.
- 직접 작성 기본 정책은 유지한다. 예정 변경은 workflow·문서·도식·산출물 수집이며 신규 도메인 핵심 코드가 없다. 핵심 판단 로직을 새로 도입해야 하면 같은 계획에 대상·검증·직접 작성 구간을 먼저 구체화한다. 020의 직접 작성 제외를 다른 단계로 확대 해석하지 않는다.
- 추천 세션은 A(CI) → B(재현 문서) → C(도식·최종 대조) 3개다. 세션별 결과는 하나의 021 결과 문서에 누적하고 인계에는 다음 작업만 남긴다.
- 완료 기준: 실제 동작하는 CI/로컬 대응 명령, 깨끗한 별도 run의 통합 재현·대사, 열람 가능한 도식·소스 연결, 직접 테스트·학습 문서·현재 상태의 일치다.
- 이 문서는 설계다. 아래 예정 파일·명령·시간 상한을 실제 생성·실행·측정 결과로 표시하지 않는다.

<a id="starting-point"></a>

## 현재 근거와 남은 문제

| 확인한 근거 | 021에서 마무리할 내용 |
|---|---|
| [현재 CI](../../../.github/workflows/ci.yml)는 build/Compose/Saga/알림/운영 복구/관측의 6개 job, 020 짧은 회귀와 Compose 정의 검사를 포함 | 검증을 새로 도입했다고 쓰지 않고 검사 책임·직접 명령·실패 산출물을 한 표로 연결 |
| [020 실행기](../../../scripts/verification020/runtime.py)는 A·B1~B12·C·재개·안정 대사를 제공 | 별도 가짜 업무 구현 없이 같은 실행기를 수동 CI와 최종 안내에 연결 |
| 기존 017~019 job은 `.tmp/` 아래를 artifact 경로로 지정 | 숨김 경로의 수집 누락 가능성을 해소하고 실제 업로드 목록·다운로드 결과로 확인 |
| [루트 README](../../../README.md)는 최근 구현 016/017, CI 4개·상시 12개 설명이 남음 | 001~020과 관측 포함 실제 구성·6개 CI·비동기 활성화 조건에 맞춰 현재 진입 안내를 교체 |
| [산출물 안내](../../artifacts/README.md)의 ERD·SA·인프라는 작성 대기 | 구현 소유 DB와 통신·실행 구성을 대조한 편집 원본·열람용 출력 작성 |
| [020 결과](../020-full-system-verification.md#final-evaluation)는 부하 개선·장애 검증·한계를 상세 보유 | 새 요약은 해당 근거로 연결하고 SHA가 다른 검증을 동일 제품의 새 실행으로 합산하지 않음 |
| [Git 제외 정책](../../../.gitignore)은 `.tmp/`, secret, 학습/설명/프로세스 문서를 제외 | 공개 재현에 필요한 자료는 Git 추적 문서로 제공하고 로컬 학습 링크에 필수 설명을 맡기지 않음 |

`upload-artifact`는 점으로 시작하는 디렉터리 안의 파일도 기본 숨김 대상으로 취급한다. 따라서 현재 YAML의 `.tmp/` 경로만 보고 증거가 원격에 보관됐다고 단정할 수 없다. 이는 정적 확인한 위험이며, 과거 artifact가 실제로 비었다고 판정한 것은 아니다([공식 동작](https://github.com/actions/upload-artifact#uploading-hidden-files)).

<a id="ci-design"></a>

## A. 누적 CI와 전체 통합 검증

### 실행 구성과 선택

기존 workflow 파일에 수동 선택 입력을 추가하는 구성을 추천한다. 이미 기본 브랜치에 `workflow_dispatch`가 있으므로 별도 새 workflow를 먼저 main에 게시해야 하는 단계를 줄이고, CI 설명도 한 파일에 모을 수 있다. 선택한 구현 브랜치의 수동 실행은 해당 ref와 입력값을 명시한다. GitHub의 기본 브랜치 존재 조건·브랜치 선택 절차는 [공식 수동 실행 안내](https://docs.github.com/en/actions/how-tos/manage-workflow-runs/manually-run-a-workflow)를 따른다.

```mermaid
flowchart TD
    P[main 대상 PR / main push] --> E[기존 6개 job]
    D[workflow_dispatch] --> E
    D --> I{system_suite}
    I -->|none: 기본값| N[추가 통합 job 생략]
    I -->|functional| A[새 전용 run: A + 안정 대사]
    I -->|recovery| R[새 전용 run: A + B1/B5/B9 + 안정 대사]
    E --> V[실행 범위별 결과·진단·artifact]
    A --> V
    R --> V
```

| 대상 | 유지·추가 계약 |
|---|---|
| `build-test` | 전체 Gradle build, 기존 CI Python 회귀와 020 대사 회귀. 테스트 XML/HTML·실패 로그 보관 |
| `compose-smoke` | 제품/격리 probe·이미지·기본 실행, Kafka/DB/PG/인증 경계·기본 복구. 020 Compose 정의 검사 유지 |
| `saga-smoke` | 016 실제 Saga·PG 거래·기한·의존 장애·재시작 |
| `notification-smoke` | 017 실제 생산 알림·HTTP/SQLite·원본/commit·종료·재전달 |
| `operations-smoke` | 018 실제 운영 권한·요청 원장·원본 복구·영속 재시도 |
| `observability-smoke` | 019 scrape·규칙·독립 운영 알림·장애/볼륨 보존 |
| 신규 `system-verification` | 수동 이벤트이며 `system_suite`가 `functional` 또는 `recovery`일 때만 실행. PR/push에서는 생략 |

각 job의 검증 항목·실제 명령·증거 경로·실패 판정은 최종 `Docs/ci.md`에 연결한다. 기존 job ID·표시 이름을 유지해 외부 required check 이름에 미칠 영향을 줄인다. Ruleset 적용 여부는 확인한 사실만 별도로 기록하며 저장소 설정을 자동 변경하지 않는다.

| 선택 | 이유·비용 |
|---|---|
| 추천: 기존 6개 + 수동 통합 job | 기존 회귀를 유지하며 전체 원장 대사를 다시 실행할 통로를 제공. 수동 선택 때 기존 6개도 실행돼 실행 비용이 추가됨 |
| 매 PR에서 020 A/B/C 전체 | 새 커밋마다 폭넓게 재현하지만 긴 실행·runner 자원·부하 편차가 피드백 시간을 늘림. 현재 채택하지 않음 |
| CI를 단일 전체 테스트로 합침 | job 수는 줄지만 실패 위치·독립 복구 검증·기존 check 이름이 달라짐. 현재 채택하지 않음 |
| 별도 수동 workflow | 실행 책임을 더 분리할 수 있지만 신규 workflow의 기본 브랜치 게시와 안내가 추가됨. 필요성이 생기면 재검토 |

### 수동 job의 계약

1. 현재와 같은 JDK 21·Python·Docker Linux/Compose 환경을 준비한다. 정확한 action ref/runner·Compose 버전은 구현 때 공식 배포와 실제 runner로 확인하고 기록한다. 기존 action 버전을 예제 문서의 버전으로 임의 교체하지 않는다.
2. run은 `ci-<run_id>-<run_attempt>`처럼 40자 이내 소문자 slug로 만든다. 실행기에서 프로젝트 `group-purchase-020-<run>`을 생성하며 임의 프로젝트명·외부 원장을 입력받지 않는다.
3. 기존 CI secret 생성기와 `ci-gradle.py`를 재사용한다. 제품 JAR·실제 호출하는 probe JAR를 명시적으로 빌드한다. Compose 이미지가 빌드됐다고 호스트에서 호출하는 probe JAR도 생성됐다고 가정하지 않는다.
4. runner/Docker CPU·메모리·디스크·버전과 소스 SHA·실제 설정·이미지/볼륨 식별자를 기록한다. 자원이 부족하면 인프라 실패로 남기며 Outbox/DB pool·업무 기한을 낮춰 통과시키지 않는다.
5. `prepare --build → activate → functional → reconcile`을 수행한다. 최초 활성화는 새 빈 원장·실제 topic ID/3파티션을 감사하는 기존 계약을 그대로 사용한다.
6. `recovery`에서는 이어서 `faults --scenario B1`, `B5`, `B9`를 개별 실행하고 최종 `reconcile`을 수행한다. 각 case PASS와 해당 대사를 확인한다. 전체 B1~B12를 전제하는 `audit-faults`를 부분 실행의 완료 판정에 호출하지 않는다.
7. 두 모드 모두 최소 30초 간격의 안정 대사·불일치 0·fixture 완결성을 요구한다. `recovery`는 장애가 실제 주입되고 복구됐다는 case 증거도 요구한다. A만 실행한 경우 장애 검증 성공으로 표시하지 않는다.
8. 임시 권장 job 상한은 functional 60분, recovery 90분이다. 실제 CI 측정값이 아니며 첫 실행에서 준비/빌드/업무/대사 시간을 나눠 기록해 조정한다. timeout·누락·예상 밖 오류는 실패다.
9. 자동 전체 재시도나 `--retry-failed`로 앞선 실패를 덮지 않는다. `ci-gradle.py`의 기존 task 실행 전 저장소 HTTP 429 제한 재시도만 유지한다.
10. 정상/실패/취소 시 진단 수집·control 해제·해당 run `stop`·산출물 업로드를 각각 후속 처리로 배치한다. 한 정리 단계 실패로 다음 보관 단계를 생략하지 않는다. 원래 검증 실패를 정리 성공으로 바꾸지 않는다.

CI runner의 강제 종료·삭제 후에는 로컬처럼 볼륨을 재개할 수 있다고 약속하지 않는다. runner가 살아 있는 동안에는 `down`으로 named volume을 보존하고, 종료 전 manifest·대사·case·정리 결과를 artifact로 내보낸다. 로컬 기존 020 run에는 offset reset·원장 삭제·`down -v`·prune을 수행하지 않는다.

### 증거 수집·실패 진단

- 기존 `.tmp/` 원본은 그대로 두고 `${RUNNER_TEMP}/ci-evidence/<job>/`에 공개할 파일만 선별 복사한다. staging 경로를 비숨김으로 두어 숨김 파일 전체 허용에 의존하지 않는다.
- 허용 대상은 실행 요약·환경/소스 식별자·test XML/HTML·대사 결과·case 상태·원장 수치·검토한 진단 로그다. secret·cookie·CSRF·세션/Authorization 원문·전체 Compose 환경·DB/SQLite 파일을 업로드하지 않는다. 기존 evidence 파일도 실제 필드 확인 후 포함한다.
- `evidence-index.json`에 job·모드·run ID/attempt·실제 checkout SHA·workflow run URL·파일 상대 경로/크기/SHA-256·수집 실패/미생성 항목을 적는다. PR 이벤트의 checkout SHA와 PR head를 구분한다.
- 기대한 산출물이 비어 있거나 업로드할 파일이 없으면 실패한다. 검증 시작 전 빌드 실패는 최소 실행/실패 metadata와 해당 로그를 남기고, 생성될 수 없었던 업무 증거를 미생성으로 표시한다.
- artifact 이름에는 job/run ID/attempt를 넣고 보관 기간은 14일을 추천한다. 저장소 보관 상한과 구분해 기록한다([공식 artifact 보관 안내](https://docs.github.com/en/actions/tutorials/store-and-share-data)).
- 정상 실행과 통제한 실패 fixture에서 수집 결과를 확인하고, 원격 실행이 생기면 실제 artifact 목록·다운로드한 파일/해시를 대조한다. 업로드 step의 존재만으로 보관 성공이라 하지 않는다.
- 최소 권한 `contents: read`와 job별 격리를 유지한다. 캐시·artifact로 secret이나 이전 run의 DB/offset을 다음 job에 넘기지 않는다.

<a id="reproduction-docs"></a>

## B. 최초 실행부터 결과 해석까지의 문서

| 문서 | 최종 책임 |
|---|---|
| 루트 `README.md` | 서비스 목적·현재 구현·실제 구성, 최초 준비/기동/health 확인/종료, 아래 세부 문서로 가는 짧은 진입점 |
| 신규 `Docs/runbook.md` | 전제 도구·작업 디렉터리·포트·secret 준비, 일반 Compose와 검증 run의 차이, 비동기 명시 활성화, 정상 시나리오·실패·재개·정리 |
| 신규 `Docs/ci.md` | 6개 자동 job과 수동 선택, 로컬 대응 명령·소요 범위·증거/artifact·실패 해석·Ruleset/원격 확인 상태 |
| 기존 020 결과 | A/B/C·변경 전후 성능·실패 원본·대사·504 합의의 상세 근거. 수치와 실측은 이 문서로 연결 |
| 신규 021 결과 | 실제 workflow/문서/도식 변경, 새 검증·재사용·미검증, 사용자 직접 테스트·최종 완료 평가 |
| 인계·로드맵·목록 | 현재 단계·다음 행동과 링크. 전체 실행 설명이나 과거 실행 로그를 복사하지 않음 |

재현 안내는 다음 두 경로로 작성한다.

1. **일반 기동 확인:** secret 준비 → base Compose 유효성/기동 → 16개 상시 서비스 healthy·일회성 kafka-init exit 0 → Gateway·각 관리/관측 경로 확인 → 볼륨 보존 종료. 기본 소비 비활성 상태에서는 health 성공만으로 결제·알림까지 동작한다고 쓰지 않는다.
2. **업무 전체 재현:** 별도 새 020 run → A·안정 대사 → 선택한 B1/B5/B9 → 대사 → stop. 포트는 일반 기동과 구분하고 모든 020 run이 같은 전용 포트를 공유하므로 동시 기동하지 않는다. B 전체·C 명령은 기존 020의 정확한 절로 연결한다.

문서의 PowerShell 명령은 저장소 루트에서 복사 실행할 수 있게 쓰고, Linux CI의 bash 명령과 분리한다. 신규 run 이름·기존 run 재개·최초 활성화와 `bootstrap-mode=disabled` 재개를 구분한다. 사용자가 직접 SQL로 업무 결과·집계·원장을 맞추는 절차를 제공하지 않는다.

각 절차에는 예상 HTTP 상태·정상 업무 상태·정합성/거래/receipt 판정·기다림 상한·실패 증거·종료/복구를 포함한다. 예를 들어 대규모 회차 개시의 504 뒤에는 같은 멱등키로 원본을 조회하는 기존 계약을 설명하고 5초 timeout을 완화한 것으로 쓰지 않는다. 인증/CSRF 실패와 정상 업무 409·시스템 오류를 분리한다.

부하 수치는 [020 기준 측정](../020-full-system-verification.md#session-4)과 [개선 후 측정](../020-full-system-verification.md#session-5)을 연결하고, 개선 전후 수치·조건·소스 버전 차이를 보존한다. 특히 DNS 수정 이후 전체 k6/B 조합을 재실행하지 않았다는 [후속 수정 기록](../020-full-system-verification.md#ci-fix)을 누락하지 않는다. 초기 목표를 실측 결과나 모든 환경의 성능 보장으로 표현하지 않는다.

<a id="diagrams"></a>

## C. 실제 구현 기준 도식

도식은 현재 구현을 설명한다. 서비스별 DB·독립 PG DB·각 SQLite를 분리하고, 향후 구성은 별도 후속 과제에만 적는다. 편집 원본은 Mermaid `.mmd`, 열람 출력은 SVG를 추천하며 설명 Markdown에 출력·원본·근거 파일을 연결한다. 실제 파일을 만들 때 필요한 디렉터리를 생성한다.

| 예정 설명 문서 | 반드시 표현할 내용·대조 근거 |
|---|---|
| `Docs/artifacts/erd/data-model.md` | 회원·공동구매·결제·알림·독립 PG의 소유 DB별 물리 모델, 두 수신기의 SQLite 모델. 논리 ID 참조와 실제 FK·unique/check 제약을 구분하고 migration/수신기 schema 코드로 연결 |
| `Docs/artifacts/sa/system-architecture.md` | 8개 Spring 앱, 독립 업무/운영 수신기, Config/Eureka·Gateway·Kafka·DB·관측. 호출 방향·프로토콜·인증/CSRF·내부 credential·데이터 소유권 |
| `Docs/artifacts/sa/request-and-recovery-flows.md` | 세션/CSRF를 포함한 정상 결제→PG→결과→알림, 취소/늦은 승인→전액 환불, 보류 원본의 운영 재처리→DB commit→offset의 대표 3개 시퀀스 |
| `Docs/artifacts/infrastructure/local-compose.md` | 실제 로컬 단일 호스트 Compose, 일반/020 호스트 포트와 컨테이너 포트 구분, 네트워크·8개 named volume·secret 마운트·기동 의존성·직접 scrape/독립 운영 알림 경로 |

ERD는 서비스별 여러 장으로 나눌 수 있다. 핵심 업무 관계만 그린 개요를 전체 물리 ERD라고 부르지 않는다. 소유 DB별 테이블 목록을 제공하고 세부 도식에서 업무/멱등성·Outbox/Inbox·운영 요청/실행/이력을 빠뜨리지 않는다. Flyway 이력 같은 프레임워크 관리 테이블은 제외 여부를 명시한다. 같은 이름의 Inbox/운영 테이블도 서비스별 독립 테이블로 표시한다.

다음 오류가 없는지 소스와 대조한다.

- 다른 서비스 DB로 향하는 실제 FK나 서비스 간 공용 엔티티를 만들어 그리지 않는다. 독립 PG와 SQLite를 업무 PostgreSQL 안에 넣지 않는다.
- 알림은 Kafka Inbox 뒤 HTTP 전달 작업을 소유한다. 알림 서비스에 Kafka 발행 Outbox가 있다고 가정하지 않는다.
- 202는 결제 접수이며 최종 승인·공동구매 성사를 의미하지 않는다. PG 호출과 내부 DB commit을 하나의 분산 트랜잭션처럼 그리지 않는다.
- DB commit 뒤 offset, 물리 재전달과 업무 멱등 반영을 구분한다. 실패 원본을 임의로 넘기는 복구 화살표를 넣지 않는다.
- 운영 알림은 Prometheus→Alertmanager→독립 운영 수신기다. Kafka·017 업무 알림 전달 경로와 섞지 않는다.
- Config/Eureka 의존성은 실제 Compose 시작 조건·실행 후 복구와 구분한다. Gateway 관리 9000/호스트 포트와 공개 업무 8000을 구분한다.
- SVG마다 한글·화살표·라벨 잘림과 축소 가독성을 열어 확인한다. `.mmd`와 SVG가 같은 내용인지 대조하고 생성 도구의 실제 버전·명령을 결과에 기록한다.

<a id="planned-files"></a>

## 변경 예정 파일과 작업 순서

| 묶음 | 예정 변경 |
|---|---|
| A | `.github/workflows/ci.yml`, 필요시 `scripts/`의 작은 증거 수집 도구. 기존 `ci-gradle.py`·secret 생성기·020 CLI 재사용. 실행기 변경이 필요하면 호스트/CI 연결에 필요한 범위와 회귀 근거를 기록 |
| B | `README.md`, `Docs/runbook.md`, `Docs/ci.md`, 문서/구현 목록·로드맵. 기존 020 결과에는 잘못된 링크 등 필요한 정정만 반영 |
| C | `Docs/artifacts/`의 Markdown·`.mmd`·SVG와 산출물 안내, `Docs/implementation/021-ci-and-reproducibility.md`, `Docs/handoff.md` |
| 완료 시 | 로컬 `Docs/explanations/ci-and-reproducibility.md`에 CI/재현/도식의 개요·역할·실제 적용 예시·결과 연결. 기존 Git 제외 정책 유지 |

권장 세션별 종료점은 다음과 같다.

1. **A / CI:** 6개 job/산출물과 수동 선택을 연결하고 로컬 대응 실행·실패 수집을 검증한다. 결과에 실제 명령·SHA·새 실행/재사용·원격 미확인을 기록한다.
2. **B / 재현 문서:** 일반 기동 경로와 전용 업무 경로를 문서대로 대조한다. A에서 같은 소스·명령으로 검증한 실행을 재사용할 수 있으면 반복하지 않고 증거로 연결한다.
3. **C / 도식·최종 정리:** migration·라우트·Compose와 도식을 대조하고 SVG를 열어 확인한다. 목록/계획/결과/인계를 현재 상태로 맞추고 완료 조건을 평가한다.

각 세션은 같은 확정 계획의 범위 안에서 수정·관련 검증·결과 기록까지 진행한다. 제품 업무 규칙·소유권·성능 목표를 바꿔야 하는 발견은 021 정리 작업에 숨기지 않고 근거·영향·대안을 별도로 알린다.

<a id="verification"></a>

## 검증과 근거의 재사용

| 검증 | 판정·기록 기준 |
|---|---|
| Workflow 정적 확인 | YAML/표현식·수동 입력 조건·기존 6개 이름·권한·timeout·정리/업로드 순서 대조. 구현 시 선택한 검증 도구의 실제 명령/버전 기록 |
| 기존 회귀 | CI 파서/실행기/대사·증거 수집 로직을 바꾸면 해당 Python 회귀를 실행. 업무 코드가 같고 영향이 없으면 020 Java/장애/부하 근거를 재사용하고 새 실행으로 세지 않음 |
| 수동 job의 로컬 대응 | 새 전용 run에서 A·B1/B5/B9·최종 대사와 stop을 한 번 검증. functional 분기는 A에서 끝남을 별도로 확인하고 recovery가 전체 B 성공으로 표시되지 않는지 확인 |
| 실패 경로 | 임시 evidence fixture의 누락/빈 디렉터리·민감 필드 제외·원래 nonzero 유지·정리 실패 후 보관을 확인. 실제 제품 장애를 단순 업로드 확인 때문에 반복 주입하지 않음 |
| 직접 재현 안내 | 전제/포트/명령/정상 및 주요 실패/종료·재개를 대조. 실제 실행한 OS/조건과 다른 OS의 제공 절차를 구분 |
| 도식·링크 | 실제 migration/라우트/Compose 대조, `.mmd` 렌더·SVG 전수 열람, Git 추적 문서의 상대 경로·앵커·필수 안내 누락 검사 |
| 원격 | 구현 착수의 최신 상태와 PR 게시 후 당시 상태를 구분. 게시 후 CI 완료 대기·반복 조회 없이 PR/최종 head/Checks를 안내. 사용자 요청으로 원격 확인 시 실제 run·SHA·결과/artifact를 추가 기록 |

신규 증거 수집기에 조건 판단 등 별도 로직이 생기면 누락/민감 필드/종료 코드처럼 실패를 구분하는 의미 있는 검사만 추가한다. 문서·workflow의 단순 문자열을 그대로 반복하는 테스트를 만들지 않는다. 변경이 없는 020 전체 B·12셀을 최종 단계라는 이유만으로 다시 수행하지 않는다.

<a id="completion-criteria"></a>

## 완료 기준

- [x] 기존 6개 CI의 검사 책임·명령·실패 진단·산출물과 실제 workflow가 일치한다. (A: [job별 계약](../021-ci-and-reproducibility.md#job별-검사증거-계약). 사용자용 `Docs/ci.md` 정리는 B)
- [x] 수동 none/functional/recovery 입력·분기, A·선택한 B1/B5/B9·대사·정리의 로컬 대응 검증이 완료됐다. (A: 새 run 2개. 원격 수동 실행은 미검증)
- [x] 증거 staging·목록/해시·누락 실패·민감정보 제외를 확인했다. 원격 artifact는 실제 확인했을 때만 보관 성공으로 표시했다. (A: 로컬 확인, 원격 artifact 미확인)
- [x] README·runbook·CI 안내가 최신 구성과 기본 소비 비활성/명시 활성화·재개·볼륨 보존을 정확히 설명한다. (B: [실행·재현 안내](../../runbook.md), [CI 안내](../../ci.md). 일반 기동은 문서 명령으로 새로 실행해 대조)
- [x] 필수 재현 자료가 Git 추적 파일로 제공되며 로컬 학습 문서가 없어도 최초 실행과 판정을 이해할 수 있다. (B: README·runbook·CI 안내는 Git 추적 문서만 연결에 필수로 쓴다)
- [x] ERD·구조·대표 시퀀스·인프라의 원본/출력이 있고 소유권·FK·offset/DB·독립 운영 알림이 실제 구현과 일치한다. (C: [설계 산출물](../../artifacts/README.md), [소스 대조](../021-ci-and-reproducibility.md#session-c-cross-check))
- [x] 모든 SVG를 열어 확인하고 문서 링크/앵커·원본/출력 연결을 점검했다. (C: SVG 16개 Edge 열람, 링크 오류 0. GitHub 웹 표시는 미확인)
- [x] 결과 문서에 실제 변경·새 검증/재사용/미검증·사용자 직접 테스트·남은 한계·최종 평가를 기록하고 학습 문서와 인계를 갱신했다. (C: [직접 테스트](../021-ci-and-reproducibility.md#session-c-user-test), [최종 평가](../021-ci-and-reproducibility.md#final-evaluation))

위 항목을 충족하면 **021 로컬 구현·검증 완료(21/21)**로 표시할 수 있다. 원격 CI 성공·수동 Actions 실행·Ruleset 적용 여부는 확인 시점과 SHA를 붙여 별도 표시한다. 미조회/진행 중을 성공으로 바꾸지 않으며 외부 배포·실서비스 운영 완료를 뜻하지 않는다.

<a id="next-session"></a>

## 구현 채팅 인계 문구

> `group-purchase`의 `AGENTS.md`, `Docs/handoff.md`, `Docs/implementation/plan/021-ci-and-reproducibility.md` 실행 요약을 읽고, 검토·확정된 021 A(CI) 범위를 구현·필수 검증·결과 기록까지 진행해줘. 최신 main/PR/head CI와 브랜치 기준을 먼저 확인하고 현재 미커밋 설계 문서를 보존해줘. 기존 6개 job·020 원장/볼륨/offset·제품 설정을 유지하며, 수동 전체 통합 검증과 실제 수집되는 증거를 연결해줘. B/C는 이 세션에서 구현하지 말고 다음 작업을 인계해줘. push/PR 작업 후 CI 완료 대기·반복 조회는 하지 말고 당시 상태와 Checks를 알려줘.

2026-12-04 사용자가 추천 구성으로 A 구현을 요청해 진행했고, 2026-12-06 B·C를 마쳐 021을 완료했다. 다음 작업은 [C 결과의 다음 작업](../021-ci-and-reproducibility.md#session-c-handoff)대로 [022 화면](022-frontend.md#execution-summary)이다.

[구현 목록](../README.md) · [전체 로드맵](roadmap.md) · [짧은 인계](../../handoff.md)
