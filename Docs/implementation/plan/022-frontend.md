# 022. 구매자·판매자 화면(Frontend) 계획

작성일 2026-12-06 KST · 상태 **구현 중. [A](../022-frontend.md#session-a)·[B](../022-frontend.md#session-b) 로컬 구현·검증 완료, C 대기**.

<a id="execution-summary"></a>

## 실행 요약

- 목표: 지금까지 API로만 확인하던 공동구매 핵심 흐름을 브라우저에서 구매자·판매자가 직접 수행하고 결과를 확인할 수 있게 한다.
- 출발점: 001~021 로컬 구현·검증 완료([인계](../../handoff.md)). 화면은 [R-06](../../decisions/design-review.md)에서 후속 대안으로 남겨 둔 "사용자 화면"을 구현하는 단계다.
- 2026-12-06 사용자 합의: **범위는 구매자·판매자 핵심 흐름**, **스택은 React + Vite + TypeScript SPA**. 선택 근거·대안 비교는 [프론트엔드 기술 선택](../../decisions/frontend-stack.md)이 소유한다.
- 포함: 공개 목록·상세, 로그인·로그아웃·현재 회원, 판매자 등록·수정·게시·내 목록/상세, 구매자 참여·내 참여·결제 전 취소·결제 요청·결제 결과 확인.
- 제외: 운영 복구 화면(OPERATOR), 회원가입·회원 관리 API, 백엔드 업무 규칙·API 계약 변경, 실제 PG 결제창, 외부 배포·도메인·HTTPS, 디자인 시스템 구축.
- 추천: 저장소 루트 `frontend/`에 Gradle과 분리된 npm 프로젝트를 둔다. Node는 착수 시 Active LTS를 확인해 `.nvmrc`/`engines`에 고정한다.
- 추천: **같은 출처(same-origin)**로 제공한다. 개발은 Vite dev server proxy `/api → localhost:8000`, Compose는 nginx `web` 컨테이너가 정적 파일과 `/api → api-gateway:8000` 역방향 프록시를 맡는다. Gateway에 CORS를 추가하지 않는다.
- 기존 계약 유지: 세션 쿠키 `GP_SESSION`(HttpOnly·SameSite=Lax), `GET /api/auth/csrf`의 토큰을 변경 요청의 `X-CSRF-TOKEN`으로 전달, 변경 API의 `Idempotency-Key`, Gateway의 역할 검사. 화면의 역할 분기는 사용성용이며 권한 판단을 대신하지 않는다.
- 데모 계정: 회원가입 API가 없으므로 기존 [member-tool](../../../scripts/member-tool.py)로 로컬 구매자·판매자 계정을 만든다. 업무 DB에 고정 비밀번호 seed migration을 넣지 않는다.
- 결제는 비동기다. 결제 요청 접수 후 `GET /api/payment-attempts/mine/{id}`를 최종 상태까지 주기 조회한다. 기본 Compose에서는 결제 회차가 열리지 않는다. 결제 처리 대기는 공동구매 결과 소비자만 켠 환경에서 확인한다.
- 직접 작성: **제외**(2026-12-06 사용자 결정). AI가 활성 구현·검증을 완료하고, 핵심 모듈 6개(API 클라이언트·멱등성 키·인증 상태·역할 가드·결제 상태 조회·오류 해석)는 Vitest로 검증한다.
- 착수 시점: 021 B/C 마무리 후.
- 추천 세션: A(기반·인증·공개 조회·nginx·CI) → B(구매자 흐름) → C(판매자 흐름·E2E·최종 정리). 결과는 하나의 022 결과 문서에 누적한다.
- 완료 기준: Compose `web`에서 데모 계정으로 판매자 등록→게시, 구매자 참여→결제 요청→결과 확인이 브라우저로 재현되고, 권한·CSRF·멱등성 실패가 화면에서 구분되며, CI의 프론트 job과 직접 테스트·학습 문서가 일치한다.
- 이 문서는 설계다. 아래 예정 파일·명령·포트를 실제 생성·실행 결과로 표시하지 않는다. 이번 설계에서 기동·빌드·테스트·원격 조회는 하지 않았다(정적 확인 기준 로컬 `docs/readme-infrastructure` / `ef3097b`).

<a id="starting-point"></a>

## 현재 코드에서 확인한 출발점

| 확인한 근거 | 화면 설계에 주는 영향 |
|---|---|
| [Gateway 라우트](../../../config-repo/api-gateway.yml)는 `ExactPath`/`UuidPath`·메서드·`required-role`로 외부 경로를 명시 허용 | 화면은 이 목록의 경로만 호출한다. 새 경로가 필요하면 022에서 숨기지 않고 범위 변경으로 알린다 |
| [회원 보안 설정](../../../services/member-service/src/main/java/com/example/member/config/SecurityConfiguration.java)은 세션 저장 CSRF(`HttpSessionCsrfTokenRepository`, 헤더 `X-CSRF-TOKEN`)와 `SameSite=Lax` 쿠키 사용 | 토큰은 쿠키가 아닌 `/api/auth/csrf` 응답 본문에서 받는다. 같은 출처 구성이면 쿠키 설정 변경이 필요 없다 |
| [Gateway 인증 검증](../../../scripts/check-gateway-auth.py)은 로그인 시 세션 ID가 교체됨을 확인 | 로그인·로그아웃 뒤 CSRF 토큰을 다시 발급받는다. 이전 토큰 재사용을 정상 흐름으로 두지 않는다 |
| 회원 서비스 외부 API는 csrf·login·logout·me뿐 | 회원가입 화면 없음. 데모 계정은 [member-tool](../../../scripts/member-tool.py)로 준비 |
| 공동구매 변경 API는 `Idempotency-Key` 1개를 요구([설계](../../design/architecture.md)) | 사용자 동작 1회에 키 1개를 만들고, 같은 동작의 재전송에는 같은 키를 재사용 |
| 결제는 Outbox·Kafka·결제 서비스·PG Mock을 거쳐 결과가 반영된다. 결제 회차 개시에도 [공동구매 소비 활성 설정](../../../services/group-purchase-service/src/main/java/com/example/grouppurchase/saga/infrastructure/JdbcSaga.java)이 필요하다 | 접수와 대기 검증은 공동구매 결과 소비자를 켜고, 실제 승인·거절은 결제 명령 소비자까지 켠다 |
| 대규모 회차 개시의 Gateway 5초/504는 [합의된 한계](../020-full-system-verification.md#finding-round-open-504) | 504를 "실패 확정"으로 표시하지 않고 상태 재조회를 안내 |
| [Compose](../../../compose.yml)는 호스트 3000·5432·8000·8080~8085·8090(운영 알림 수신기)·8761·8888·9090·9092·9093·55433을 사용 | `web`은 비어 있는 `127.0.0.1:${WEB_PORT:-8070}:80`, Vite dev는 5173. 020 전용 overlay는 모든 공개 포트를 2xxxx로 바꾸므로 `web`도 `20070`으로 재지정해야 한다 |

<a id="scope"></a>

## 화면 범위

| 화면 | 경로(예정) | 호출 API | 역할 |
|---|---|---|---|
| 공개 목록 | `/` | `GET /api/group-purchases` (cursor) | 누구나 |
| 공개 상세 | `/group-purchases/:id` | `GET /api/group-purchases/{id}` | 누구나. 구매자면 참여 폼 표시 |
| 로그인 | `/login` | `GET /api/auth/csrf`, `POST /api/auth/login`, `GET /api/members/me` | 누구나 |
| 로그아웃 | 헤더 메뉴 | `POST /api/auth/logout` | 로그인 사용자 |
| 판매자 내 목록·상세 | `/seller/group-purchases`, `/seller/group-purchases/:id` | `GET /api/group-purchases/mine[/{id}]` | SELLER |
| 판매자 등록·수정 | `/seller/group-purchases/new`, `.../:id/edit` | `POST /api/group-purchases`, `PUT /api/group-purchases/{id}` | SELLER |
| 판매자 게시 | 상세의 버튼 | `POST /api/group-purchases/{id}/publish` | SELLER |
| 구매자 참여 | 공개 상세의 폼 | `POST /api/group-purchases/{id}/participations` | BUYER |
| 구매자 내 참여 목록·상세 | `/me/participations`, `/me/participations/:id` | `GET /api/participations/mine[/{id}]` | BUYER |
| 결제 전 취소 | 참여 상세의 버튼 | `POST /api/participations/{id}/cancel` | BUYER |
| 결제 요청·결과 | 참여 상세 → `/me/payment-attempts/:id` | `POST /api/participations/{id}/payment-attempts`, `GET /api/payment-attempts/mine/{id}` | BUYER |

응답 필드·상태 이름은 착수 시 각 컨트롤러 DTO와 기존 검증 스크립트에서 확인해 TypeScript 타입으로 옮긴다. 화면이 서버 상태 전이를 계산하지 않는다. 버튼 활성화는 서버가 준 상태로 결정하고, 최종 판단은 서버 응답(409·422 등)을 따른다.

<a id="architecture"></a>

## 구성과 요청 경계

```mermaid
flowchart LR
    browser["브라우저<br/>React SPA"] -->|"개발: localhost:5173"| vite["Vite dev server"]
    browser -->|"Compose: localhost:8070"| web["web · nginx<br/>정적 파일"]
    vite -->|"/api proxy"| gw["API Gateway :8000"]
    web -->|"/api proxy"| gw
    gw --> member["회원"]
    gw --> purchase["공동구매"]
```

- 브라우저 입장에서 화면과 `/api`가 같은 출처이므로 CORS·`credentials: 'include'`·쿠키 `SameSite=None; Secure` 변경이 필요 없다. Gateway·회원 서비스의 인증 경계 코드는 바꾸지 않는다.
- nginx는 `/api/`만 Gateway로 넘기고 그 외 경로는 `index.html`로 되돌려(SPA fallback) 새로고침해도 화면 경로가 유지되게 한다. `Host`·`X-Forwarded-*` 외 신원 헤더를 추가하지 않는다. Gateway가 외부 신원 헤더를 제거하는 기존 동작을 그대로 받는다.
- nginx에서 `/actuator`와 `/internal`은 404로 응답한다. `/api/operations/**`를 호출할 경우 Gateway가 기존 권한 정책을 적용한다.
- `web` 이미지는 Node로 빌드 후 nginx 정적 이미지로 복사하는 multi-stage Dockerfile이다. `web` 프로필로 활성화해 백엔드만 검증하는 기본 Compose에 프런트 빌드를 추가하지 않는다. 기존 서비스 healthy 이후 기동하도록 `depends_on: api-gateway (service_healthy)`를 둔다.
- 대안인 "Gateway가 정적 파일까지 제공"은 Spring Cloud Gateway에 정적 자원 책임을 섞고, "다른 출처 + CORS"는 008 인증 경계를 다시 검토해야 하므로 택하지 않는다. 비교는 [기술 선택 문서](../../decisions/frontend-stack.md#serving)에 둔다.

<a id="client-design"></a>

## 클라이언트 설계

| 관심사 | 선택 |
|---|---|
| 언어·빌드 | TypeScript strict, Vite(React 플러그인). 착수 시 최신 안정 버전을 확인해 결과 문서에 기록 |
| 라우팅 | React Router. 역할이 필요한 경로는 가드로 감싸고, 미로그인은 `/login?next=`로, 역할 불일치는 403 안내 화면 |
| 서버 상태 | TanStack Query. 목록·상세 캐시, 변경 후 관련 쿼리 무효화, 결제 상태의 `refetchInterval` |
| 폼 | 기본 controlled form + 간단한 클라이언트 검증(필수·숫자 범위). 업무 규칙 검증은 서버 응답을 표시 |
| 스타일 | 별도 UI 라이브러리 없이 CSS Modules 또는 단일 전역 CSS. 시연용 최소 디자인 |
| 테스트 | Vitest + Testing Library(핵심 6개 모듈 단위), Playwright(C 세션의 E2E, Compose 대상) |
| 품질 | ESLint, `tsc --noEmit`, `vite build`를 CI job에서 실행 |

### API 호출 규칙

1. 모든 호출은 하나의 `apiClient`를 거친다. 상대 경로 `/api/...`만 사용하고 Gateway 주소를 코드에 넣지 않는다.
2. 상태 변경(POST/PUT) 전에 메모리의 CSRF 토큰을 확인하고 없으면 `GET /api/auth/csrf`로 받는다. 토큰은 `localStorage`에 저장하지 않는다.
3. CSRF 관련 403이면 토큰을 다시 받아 **한 번만** 재시도한다. 재시도에도 같은 `Idempotency-Key`를 사용해 중복 접수를 막는다. 권한 부족 403(`*_ROLE_REQUIRED`)은 재시도하지 않는다.
4. 401이면 인증 상태를 비우고 로그인 화면으로 보낸다. 로그인·로그아웃 직후 CSRF 토큰과 사용자 쿼리 캐시를 초기화한다.
5. 오류 응답의 기존 공통 형식(problem·`code`·`X-Request-Id`)을 해석해 사용자 문구와 요청 ID를 함께 보여 준다. 503/504는 "결과 미확정, 상태 다시 조회"로 구분한다.

### 결제 결과 조회

- 결제 요청 응답의 시도 ID로 상세 화면에 이동해 2초 간격으로 조회하고, 최종 상태가 되면 중지한다. 탭이 숨겨지면 조회를 멈추고 다시 보이면 즉시 1회 조회한다.
- 60초 안에 최종 상태가 아니면 처리 중 안내와 수동 새로고침을 표시한다. 결제 명령 소비가 꺼진 환경도 접수한 시도는 처리 대기로 표시한다.
- 간격·상한은 화면 사용성 값이며 백엔드 기한·Outbox 설정(`10000ms/50`)을 바꾸지 않는다.

<a id="guided-coding"></a>

## 직접 작성 제외

2026-12-06 사용자 결정: 022는 [020](020-full-system-verification.md#execution-summary)과 같이 **사용자 직접 작성을 제외**한다. AI가 활성 구현·검증·관련 재검증을 완료하며 참고 정답 주석·`LEARN-XX` 입력 위치·작성 대기 placeholder를 만들지 않는다. 사용자 직접 테스트 방법·HTTP 요청 흐름·학습 문서는 유지한다.

핵심 동작은 아래 모듈에 모으고 Vitest로 정상·주요 실패를 검증한다. 파일명은 구현 시 확정해 결과 문서에 링크한다.

| 예정 위치 | 책임 | 확인할 동작 |
|---|---|---|
| `frontend/src/api/client.ts` | CSRF 헤더 주입·403 1회 재시도·오류 분기 | CSRF 만료 후 재시도 성공, 역할 403은 재시도 없음 |
| `frontend/src/api/idempotency.ts` | 사용자 동작 단위의 키 생성·재사용 | 같은 제출의 재전송은 같은 키, 새 제출은 새 키 |
| `frontend/src/auth/session.ts` | 로그인·로그아웃 후 CSRF·캐시 초기화 | 로그인 후 이전 토큰 미사용, 로그아웃 후 보호 화면 차단 |
| `frontend/src/auth/RequireRole.tsx` | 화면 가드(사용성 용도) | 미로그인 → 로그인, 역할 불일치 → 403 안내 |
| `frontend/src/payment/usePaymentAttempt.ts` | 최종 상태까지 주기 조회·중지·상한 | 최종 상태에서 중지, 상한 도달 시 대기 표시 |
| `frontend/src/api/problem.ts` | 공통 오류 형식 해석과 503/504 미확정 처리 | 코드별 문구·요청 ID 표시, 504를 실패로 단정하지 않음 |

<a id="planned-files"></a>

## 변경 예정 파일과 세션

| 세션 | 예정 변경 |
|---|---|
| A / 기반 | `frontend/`(package.json·lockfile·vite/ts/eslint 설정·`src/` 앱 골격·API 클라이언트·인증·공개 목록/상세), `frontend/Dockerfile`, `frontend/nginx.conf`, `compose.yml`의 `web` 서비스와 `infrastructure/verification/compose-020.yml`의 `web` 포트 재지정, `.github/workflows/ci.yml`에 `frontend` job, 필요 시 `scripts/`의 데모 계정 준비 안내. `.gitignore`는 기존 `**/node_modules/` 유지, `frontend/dist/` 추가 |
| B / 구매자 | 참여·내 참여·취소·결제 요청·결제 결과 화면, 결제 상태 조회·오류 해석 모듈 |
| C / 판매자·정리 | 등록·수정·게시·내 목록/상세, Playwright E2E(로컬·선택 실행), README 실행 안내, 022 결과 문서·학습 문서·로드맵·인계 |
| 완료 시 | 로컬 `Docs/explanations/frontend-spa.md`에 화면 구성·같은 출처 프록시·CSRF/멱등성 처리·결제 조회의 실제 적용 예시 |

백엔드 Java 코드·Gateway 라우트·DB migration은 변경 예정이 없다. 구현 중 필요해지면(예: 목록 응답에 화면 필수 필드 부재) 근거와 대안을 먼저 알리고 해당 부분을 보류한다.

<a id="verification"></a>

## 검증과 완료 기준

| 검증 | 기준 |
|---|---|
| 정적·단위 | `npm ci`, `npm run lint`, `npm run typecheck`, `npm run test`, `npm run build` 성공. 핵심 6개는 정상·주요 실패를 구분하는 테스트만 둔다 |
| 개발 서버 | Vite dev + 기존 Compose Gateway로 로그인·공개 조회·CSRF 재발급 확인 |
| Compose | `docker compose --profile web up --build -d --wait`에서 `web` healthy, `localhost:8070` 새로고침 시 SPA fallback, `/api/group-purchases/ping` 프록시 확인 |
| 권한·보안 | 미로그인 보호 화면, 구매자로 판매자 화면, CSRF 누락·만료, 같은 키 재전송(동일 결과)과 다른 내용(409) 표시. 브라우저 저장소에 토큰·비밀번호 미저장 |
| 결제 | 기본 Compose에서 결제 회차 미개시와 요청 버튼 제한 확인. 공동구매 결과 소비자만 활성화한 경우 접수 후 처리 대기 확인. 두 소비자 활성화 후 승인·거절 도달과 조회 중지 확인 |
| E2E | Playwright로 판매자 등록→게시, 구매자 참여→결제 요청 1회 시나리오. CI에 넣지 않고 로컬 실행으로 기록 |
| CI | 기존 6개 job 이름·동작 유지, `frontend` job 추가. push 후 완료 대기·반복 조회 없이 당시 상태만 안내 |

- [ ] 화면 범위 표의 기능이 Compose `web`에서 데모 계정으로 동작한다.
- [ ] 같은 출처 프록시로 동작하며 Gateway·회원 서비스 인증 설정을 바꾸지 않았다.
- [ ] CSRF 재발급·1회 재시도, 멱등성 키 재사용, 401/403/409/504 표시를 확인했다.
- [ ] 핵심 모듈 6개의 단위 테스트가 정상·주요 실패를 구분해 통과한다.
- [ ] 결과 문서에 실제 변경·검증(새 실행/미검증 구분)·사용자 직접 테스트·로그인/결제 요청의 HTTP 요청 흐름 Mermaid를 기록하고 학습 문서·인계를 갱신했다.

<a id="open-questions"></a>

## 확정 사항

2026-12-06 사용자가 미정 사항을 추천안대로 확정했다.

1. **순서:** 021 B/C를 먼저 마무리한 뒤 022를 착수한다. README 실행 안내가 겹치므로 022 C에서는 화면 실행 절만 추가한다.
2. **포트:** `web`은 `127.0.0.1:${WEB_PORT:-8070}:80`, Vite dev는 5173을 사용한다. 처음 확정한 8090은 운영 알림 수신기와 충돌해 2026-12-06 8070으로 정정했다. [020 overlay](../../../infrastructure/verification/compose-020.yml)에 `web: 127.0.0.1:20070:80` 재지정을 함께 추가한다.
3. **E2E:** Playwright는 로컬 실행만 제공하고 CI(`workflow_dispatch` 포함)에 넣지 않는다. 필요하면 후속 범위로 검토한다.
4. **직접 작성:** 제외한다([직접 작성 제외](#guided-coding)).

<a id="next-session"></a>

## 구현 채팅 인계 문구

> `group-purchase`의 `AGENTS.md`, `Docs/handoff.md`, 022 실행 요약과 B 결과를 읽고 022 C를 진행해줘. 최신 main/PR/head CI를 확인하고 로컬 A·B 변경을 보존해줘. 판매자 내 목록·상세와 등록·수정·게시, 로컬 Playwright E2E, 직접 테스트와 최종 문서까지 마쳐줘. 022는 사용자 직접 작성 제외야.

[구현 목록](../README.md) · [전체 로드맵](roadmap.md) · [프론트엔드 기술 선택](../../decisions/frontend-stack.md) · [짧은 인계](../../handoff.md)
