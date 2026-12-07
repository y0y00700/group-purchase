# 022 구매자·판매자 화면 구현

2026-12-07 KST · **[A](#session-a)·[B](#session-b)·[C](#session-c) 로컬 구현·검증 완료** · [계획](plan/022-frontend.md#execution-summary)

<a id="session-a"></a>

## A. 화면 기반·인증·공개 조회

- React SPA에서 공개 목록과 상세를 제공한다. 목록의 더 보기는 서버의 `nextCursor`를 사용하고 현재 모집 여부는 `recruitmentOpen`을 표시한다. [공개 화면](../../frontend/src/purchase/PublicPages.tsx) · [응답 매핑](../../frontend/src/purchase/publicApi.ts)
- 로그인·로그아웃과 현재 회원의 역할을 헤더에 표시한다. 인증 상태는 TanStack Query에서 관리하고 세션이 바뀌면 CSRF와 회원별 쿼리 캐시를 정리한다. 역할 가드는 B/C에서 보호 경로를 추가할 때 사용한다. [세션](../../frontend/src/auth/session.ts) · [역할 가드](../../frontend/src/auth/RequireRole.tsx)
- 쓰기 요청에 메모리의 CSRF 토큰을 사용한다. `403 CSRF_INVALID`에서만 토큰을 새로 받아 한 번 재전송하며 요청 본문과 제공받은 멱등성 키를 유지한다. 역할 오류와 요청 ID를 표시하고 503/504는 처리 결과 미확정으로 안내한다. [API 클라이언트](../../frontend/src/api/client.ts) · [오류 처리](../../frontend/src/api/problem.ts)
- 개발은 Vite `127.0.0.1:5173`, Compose는 nginx `127.0.0.1:8070`에서 같은 출처로 `/api`를 제공한다. nginx는 화면 URL에 `index.html`을 제공하고 없는 정적 파일과 `/internal`·`/actuator`는 404로 응답한다. `web` 프로필은 화면 확인 때만 켜며 020 overlay의 웹 포트는 20070이다. 기존 백엔드 CI에서 프런트 이미지 빌드를 반복하지 않도록 계획의 기동 명령에 프로필을 추가했다. [Vite](../../frontend/vite.config.ts) · [nginx](../../frontend/nginx.conf) · [Compose](../../compose.yml) · [020 overlay](../../infrastructure/verification/compose-020.yml) · [Compose 프로필](https://docs.docker.com/compose/how-tos/profiles/)
- Node.js 26.12.1 Active LTS를 로컬·CI·Docker 빌드 기준으로 삼았다. React 19.3.1, Vite 8.4.1, React Router 8.5.3, TanStack Query 5.108.6, Vitest 5.1.2를 사용한다. TypeScript는 ESLint 플러그인의 호환 범위에 맞춰 6.0.3을 선택했다. `Frontend checks` job은 별도 npm 캐시와 lockfile을 사용한다. [의존성](../../frontend/package.json) · [CI](../../.github/workflows/ci.yml) · [Node.js 릴리스](https://nodejs.org/en/about/previous-releases/)

<a id="http-request-flow"></a>

## HTTP 요청 흐름

### 로그인과 세션 확인

```mermaid
sequenceDiagram
    participant Browser as 브라우저 SPA
    participant Proxy as nginx 또는 Vite
    participant Gateway as API Gateway
    participant Member as 회원 서비스
    participant DB as 회원 DB

    Browser->>Proxy: GET /api/auth/csrf
    Proxy->>Gateway: 같은 경로 프록시
    Gateway->>Member: GET /api/auth/csrf
    Member-->>Browser: 200, CSRF 토큰과 세션 쿠키
    Browser->>Proxy: POST /api/auth/login + X-CSRF-TOKEN + 로그인 입력
    Proxy->>Gateway: 같은 경로 프록시
    Gateway->>Member: POST /api/auth/login
    alt CSRF 불일치
        Member-->>Browser: 403 CSRF_INVALID
        Note over Browser,Member: 회원 DB 인증 전 중단, 토큰을 새로 받아 한 번 재전송
    else CSRF 일치
        Member->>DB: 회원·역할 조회
        DB-->>Member: 인증에 필요한 회원 정보
        alt 로그인 정보 불일치
            Member-->>Browser: 401 AUTHENTICATION_FAILED
        else 로그인 성공
            Member-->>Browser: 200, 회원 정보와 교체된 GP_SESSION
            Note over Browser: 이전 CSRF 토큰과 회원별 캐시 정리
            Browser->>Proxy: GET /api/members/me
            Proxy->>Gateway: 같은 경로 프록시
            Gateway->>Member: GET /api/members/me
            Member->>DB: 현재 회원·역할 조회
            Member-->>Browser: 200 회원 정보 또는 401
        end
    end
```

### 공개 목록과 상세

```mermaid
sequenceDiagram
    participant Browser as 브라우저 SPA
    participant Proxy as nginx 또는 Vite
    participant Gateway as API Gateway
    participant Purchase as 공동구매 서비스
    participant DB as 공동구매 DB

    Browser->>Proxy: GET /api/group-purchases?limit=12 또는 GET /api/group-purchases/{id}
    Proxy->>Gateway: 경로와 쿼리 유지
    Gateway->>Purchase: 공개 GET 라우트
    Purchase->>DB: 모집 목록 또는 게시된 상세 조회
    alt 공개 대상 조회 성공
        Purchase-->>Browser: 200 목록·nextCursor 또는 상세
    else 공개 상세 없음
        Purchase-->>Browser: 404, 오류 정보와 요청 ID
        Note over Browser: 오류와 목록 복귀 링크 표시
    end
```

## 실제 검증

| 환경 | 확인 결과 |
|---|---|
| Windows, Node.js 26.12.1 | `npm ci`, lint, typecheck, Vitest 12개, Vite production build 통과 |
| Linux 컨테이너 빌드 | Node Alpine에서 `npm ci` 및 Vite 빌드 성공. nginx `web` healthy. 기본 서비스 목록에서 `web` 제외, 020 overlay에서 `127.0.0.1:20070` 적용 |
| Edge + nginx 8070 | 공개 목록·상세·새로고침, 잘못된 비밀번호 안내, 판매자 로그인·역할 표시, 저장소에 인증값 미저장, 실제 로그아웃의 CSRF 403→204 재전송, 로그아웃 뒤 `me` 401 확인 |
| Edge + Vite 5173 | 390px 화면에서 공개 목록·상세와 수평 넘침 여부 확인, 로그인·로그아웃 통과 |
| Gateway API | 별도 022 프로젝트에서 CSRF 누락 403, 등록 요청의 같은 키·같은 본문 재전송 시 201과 동일 ID, 같은 키·다른 수정 본문 409 확인 |
| 원격 CI | 새 프런트 job은 로컬에서 같은 npm 명령으로 검증. GitHub에서 이 브랜치의 job 실행은 미검증 |

이 세션에서는 화면 검증용 판매 상품을 기존 API에서 등록·수정·게시했다. 이어서 [B](#session-b)에서 구매자 화면을, [C](#session-c)에서 판매자 화면과 Playwright E2E를 검증했다. 로컬 학습 문서는 `Docs/explanations/frontend-spa.md`에 있다.

<a id="manual-test"></a>

## 사용자 직접 테스트 방법

Windows PowerShell 기준이다. 저장소 루트에서 Docker Desktop Linux 엔진을 켠다. 데모 회원 생성에는 JDK 21의 `JAVA_HOME`과 Python 3.12 이상이 필요하다. 기존 로컬 백엔드가 5432·8000·8070·8080·8081·8761·8888을 사용 중이면 먼저 해당 프로젝트를 중지한다.

```powershell
.\scripts\prepare-local-secrets.ps1
docker compose -p group-purchase-022-a-user --profile web up --build -d --wait --wait-timeout 240 web member-service group-purchase-service
docker compose -p group-purchase-022-a-user --profile web ps
Invoke-RestMethod 'http://127.0.0.1:8070/api/group-purchases/ping'
Invoke-RestMethod 'http://127.0.0.1:8070/api/group-purchases?limit=1'
.\gradlew.bat :member-service:bootJar
python scripts/member-tool.py front-a-seller --roles SELLER
```

`web`은 `healthy`, ping은 `pong`이다. 목록의 `items`가 비어 있어도 정상이다. 회원 도구에 비밀번호를 입력한 뒤 [화면](http://127.0.0.1:8070/)에서 잘못된 비밀번호와 실제 비밀번호로 각각 로그인한다. 잘못된 비밀번호는 안내와 요청 ID가 표시되고, 성공하면 헤더에 판매자와 로그아웃 버튼이 표시된다. 로그아웃 후에는 다시 로그인 링크가 표시된다.

공개 상세를 확인할 상품이 필요하면 아래 요청을 같은 PowerShell에서 실행한다. 프런트 등록·게시 화면은 C에서 연결한다.

```powershell
$api = 'http://127.0.0.1:8070/api'
$csrf = Invoke-RestMethod "$api/auth/csrf" -SessionVariable browser
$credential = Get-Credential -UserName 'front-a-seller' -Message '데모 회원 비밀번호 입력'
$login = @{
  loginId = $credential.UserName
  password = $credential.GetNetworkCredential().Password
} | ConvertTo-Json
Invoke-RestMethod "$api/auth/login" -Method Post -WebSession $browser -ContentType 'application/json' -Headers @{ 'X-CSRF-TOKEN' = $csrf.token } -Body $login
Remove-Variable login, credential
try {
  Invoke-RestMethod "$api/group-purchases" -Method Post -WebSession $browser -ContentType 'application/json' -Headers @{ 'Idempotency-Key' = [guid]::NewGuid().ToString() } -Body '{}'
} catch {
  [int]$_.Exception.Response.StatusCode
}

$csrf = Invoke-RestMethod "$api/auth/csrf" -WebSession $browser
$headers = @{ 'X-CSRF-TOKEN' = $csrf.token; 'Idempotency-Key' = [guid]::NewGuid().ToString() }
$purchase = Invoke-RestMethod "$api/group-purchases" -Method Post -WebSession $browser -ContentType 'application/json' -Headers $headers -Body '{}'
$headers['Idempotency-Key'] = [guid]::NewGuid().ToString()
$draft = @{
  productName = '022 A sample'
  productDescription = '공개 상세 확인용'
  unitPrice = 1200
  baseQuantity = 11
  finalDeadline = [DateTimeOffset]::UtcNow.AddDays(1).ToString('yyyy-MM-ddTHH:mm:ssZ')
  draftVersion = 1
} | ConvertTo-Json
Invoke-RestMethod "$api/group-purchases/$($purchase.id)" -Method Put -WebSession $browser -ContentType 'application/json' -Headers $headers -Body ([Text.Encoding]::UTF8.GetBytes($draft))
$headers['Idempotency-Key'] = [guid]::NewGuid().ToString()
Invoke-RestMethod "$api/group-purchases/$($purchase.id)/publish" -Method Post -WebSession $browser -ContentType 'application/json' -Headers $headers -Body '{"draftVersion":2}'
"http://127.0.0.1:8070/group-purchases/$($purchase.id)"
Remove-Variable browser, csrf, headers
```

CSRF 헤더 없이 보낸 요청은 403이다. 게시 뒤 출력된 상세 URL에서 상품명·가격·마감을 확인하고 새로고침한다. 로그인 없이도 상세가 보인다. [없는 상세](http://127.0.0.1:8070/group-purchases/00000000-0000-0000-0000-000000000000)는 오류 안내와 목록 링크를 표시한다. 위 PowerShell 요청은 브라우저 검증과 동일한 API 계약을 따라 작성한 수동 재현 절차다.

Vite 화면은 별도 터미널의 저장소 루트에서 아래처럼 실행하고 [개발 화면](http://127.0.0.1:5173/)을 연다. Node.js 버전은 [`.nvmrc`](../../frontend/.nvmrc)를 사용한다.

```powershell
Set-Location frontend
npm.cmd ci
npm.cmd run dev
```

Vite는 Ctrl+C로 종료한다. Compose는 저장소 루트에서 아래 명령으로 중지하며 다음에 같은 기동 명령으로 재개할 수 있다. 데모 계정과 상품은 해당 프로젝트 볼륨에 남는다.

```powershell
docker compose -p group-purchase-022-a-user --profile web stop
```

<a id="session-b"></a>

## B. 구매자 참여와 결제

- 모집 중인 공개 상세에서 구매자가 수량을 입력해 참여한다. 내 참여 목록은 커서로 다음 페이지를 읽고, 상세에서 상품명·금액·승인 마감·취소 상태를 확인할 수 있다. 목록은 참여 API가 제공하는 참여 ID·수량·금액·신청 시각을 표시한다. [참여 폼](../../frontend/src/participation/ApplyForm.tsx) · [내 참여 화면](../../frontend/src/participation/ParticipationPages.tsx)
- 구매자 보호 화면은 미로그인 시 원래 경로를 포함해 로그인으로 이동하고, 판매자에게는 접근 권한을 안내한다. 결제 시도 전에는 참여 취소 버튼을 표시한다. 결제 요청 버튼은 서버의 `paymentAllowed`와 `retryAllowed`를 사용한다. [라우트](../../frontend/src/App.tsx) · [역할 가드](../../frontend/src/auth/RequireRole.tsx)
- 변경 요청은 화면에 머무르는 동안 같은 제출에 같은 `Idempotency-Key`를 재사용한다. 응답을 받지 못한 경우 내 참여에서 상태를 다시 확인할 수 있다. 범위 초과·결제 불가 사유와 요청 ID는 오류 응답에 맞춰 표시한다. [멱등성 키](../../frontend/src/api/idempotency.ts) · [오류 메시지](../../frontend/src/api/problem.ts)
- 결제 접수 응답의 시도 ID로 결과 화면에 이동한다. 결과를 2초마다 읽고, 탭을 숨기면 멈추며 조회 시간 내에 화면을 다시 보면 즉시 확인한다. 승인·거절·중단 등 결과 반영이 끝나거나 화면을 연 뒤 60초가 지나면 자동 조회를 멈춘다. 진행 중인 환불은 같은 화면에서 확인할 수 있고, 자동 조회 종료 후에도 수동 새로고침이 가능하다. [결제 화면](../../frontend/src/payment/PaymentAttemptPage.tsx) · [조회 훅](../../frontend/src/payment/usePaymentAttempt.ts) · [로컬 학습 문서](../explanations/frontend-spa.md#buyer-flow)

실제 백엔드는 공동구매 결과 소비자가 켜진 상태에서 결제 회차를 연다. 기본 Compose는 두 소비자를 모두 끄므로 결제 버튼을 제공하지 않는다. 접수와 대기를 확인하는 절차에서는 공동구매 결과 소비자만 켜고, 실제 승인·거절을 확인할 때 결제 명령 소비자도 켠다. [회차 개시와 결제 가능 조건](../../services/group-purchase-service/src/main/java/com/example/grouppurchase/saga/infrastructure/JdbcSaga.java)

### B HTTP 요청 흐름

참여 신청과 취소도 Gateway의 구매자 역할·CSRF 검증을 거친다. 신청은 `POST /api/group-purchases/{id}/participations`에 수량을 보내 201을, 취소는 `POST /api/participations/{id}/cancel`로 200을 받는다. 목록은 `GET /api/participations/mine`, 상세는 `GET /api/participations/mine/{id}`를 사용한다. [Gateway 라우트](../../config-repo/api-gateway.yml) · [참여 컨트롤러](../../services/group-purchase-service/src/main/java/com/example/grouppurchase/participation/interfaces/ParticipationController.java)

```mermaid
sequenceDiagram
    participant Browser as 브라우저 SPA
    participant Proxy as nginx 또는 Vite
    participant Gateway as API Gateway
    participant Member as 회원 서비스
    participant Purchase as 공동구매 서비스
    participant DB as 공동구매 DB
    participant Payment as Kafka와 결제 서비스·PG Mock

    Browser->>Proxy: POST /api/participations/{id}/payment-attempts<br/>GP_SESSION, X-CSRF-TOKEN, Idempotency-Key
    Proxy->>Gateway: 결제 요청 전달
    Gateway->>Member: /internal/auth/check 세션·CSRF 검증
    Member-->>Gateway: 인증·역할 정보 또는 401/403
    Note over Gateway: 구매자 역할 검사
    alt 세션 없음, CSRF 불일치 또는 BUYER 역할 없음
        Gateway-->>Browser: 401 또는 403, 공동구매 서비스 호출 없이 종료
        Note over Browser: CSRF_INVALID만 토큰을 다시 받아 같은 키로 한 번 재시도
    else 구매자 요청
        Gateway->>Purchase: 검증된 구매자 신원과 요청 전달
        Purchase->>DB: 참여 소유권·멱등성·결제 상태 확인
        alt 소유권 불일치 또는 상태·멱등성 충돌
            Purchase-->>Browser: 404 또는 409, 새 결제 접수 없음
        else 새 접수 또는 기존 접수 재요청
            Purchase->>DB: 새 접수의 시도·수량 확보·Outbox·영수증 커밋
            Purchase-->>Browser: 202, paymentAttemptId와 상세 Location
            par 서버의 비동기 결제 처리
                opt 결제 명령·결과 소비 활성
                    Purchase->>Payment: Outbox 메시지 전달
                    Payment->>Purchase: 승인·거절 등 결과 메시지
                    Purchase->>DB: 결과 반영
                end
            and 브라우저의 상태 확인
                loop 화면이 보이고 결과 대기 중, 최대 60초
                    Browser->>Proxy: GET /api/payment-attempts/mine/{id} + GP_SESSION
                    Proxy->>Gateway: 결과 조회 전달
                    Gateway->>Member: /internal/auth/check 세션 검증
                    Member-->>Gateway: 인증·역할 정보
                    Gateway->>Purchase: 구매자 신원과 시도 ID
                    Purchase->>DB: 소유권과 결과 조회
                    Purchase-->>Browser: 200 결제 상태 또는 404 소유 내역 없음
                end
            end
        end
    end
```

### B 실제 검증

| 환경 | 확인 결과 |
|---|---|
| Windows, Node.js 26.12.1 | `npm ci`, lint, typecheck, Vitest 19개, Vite production build 통과. 새 테스트는 멱등성 키의 재사용·교체, 구매자 오류 문구, 결제 조회의 2초 간격·숨김/복귀·60초 상한·최종 상태를 다룬다 |
| Compose 빌드 | Node Alpine에서 프로덕션 번들 생성과 nginx 이미지 빌드 통과 |
| Edge + nginx, 기본 소비 비활성 | 로그인 후 내 참여 복귀, 구매자 수량 한도 안내, 참여·취소·목록, 390px 화면 배치 확인. 초기 모집 목표 도달 뒤 결제 버튼이 없음을 확인 |
| Edge + 실제 API, 실패 재현 | 서버의 참여 접수는 성공시키고 첫 화면 응답만 504로 바꿨다. 같은 키로 재요청해 같은 참여 ID를 받았고, 같은 키에 다른 수량을 보낸 실제 API 요청은 409였다 |
| Edge + nginx, 공동구매 결과 소비자만 활성 | 결제 접수 202, 처리 대기 표시, 60초 뒤 자동 조회 종료와 수동 조회를 확인했다. 구매자 보호 화면, 판매자·CSRF 누락 403과 타 구매자의 상세 조회 404도 확인했다 |
| Edge + nginx, 두 소비자 활성 | 실제 Kafka·결제 서비스·PG Mock을 거친 승인·거절을 화면과 API에서 확인했다. 거절 뒤 자동 조회가 멈췄고 참여 상세에서 결제 재요청이 가능했다 |
| 원격 CI | B 착수 시 main `3005b80`의 [CI 47819452770](https://github.com/y0y00700/group-purchase/actions/runs/47819452770) 성공을 확인했다. A·B의 프런트 job은 로컬 npm 명령으로 검증했으며 브랜치의 원격 실행은 미검증이다 |

브라우저 검증은 격리한 `group-purchase-022-b`에서 임시 실행으로 수행했다. 증거는 로컬 `.tmp/022-b/results.json`에 있으며 테스트 컨테이너는 중지했고 볼륨은 보존했다. 판매자부터 구매자까지 이어지는 Playwright E2E는 [C 결과](#session-c)에 기록했다. 아래 사용자 직접 테스트 절차는 같은 API와 구성으로 작성했고 PowerShell·Python 구문을 확인했다.

<a id="buyer-manual-test"></a>

### B 사용자 직접 테스트 방법

Windows PowerShell의 저장소 루트에서 실행한다. Docker Desktop Linux 엔진, Python 3.12 이상, JDK 21의 `JAVA_HOME`가 필요하다. 다른 Compose 프로젝트가 같은 포트를 쓰고 있다면 먼저 중지한다. 데모 DB와 Kafka 이력은 `group-purchase-022-b-user` 프로젝트에 둔다.

```powershell
.\scripts\prepare-local-secrets.ps1
docker compose -p group-purchase-022-b-user --profile web up --build -d --wait --wait-timeout 240 web member-service group-purchase-service kafka-init
.\gradlew.bat :member-service:bootJar
```

결제 접수와 대기를 테스트하기 전에 이 데모 프로젝트의 공동구매 결과 소비자만 켠다. 아래 함수는 처음 만든 프로젝트의 토픽 ID를 사용하며, 앞서 소비자를 가동한 프로젝트를 재개할 때는 [016의 원장·토픽 검증 절차](016-group-purchase-saga.md)를 따른다.

```powershell
function Start-BDemoConsumer {
  param([ValidateSet('purchase', 'payment')] [string]$Service)
  $options = if ($Service -eq 'purchase') {
    @{ service = 'group-purchase-service'; topic = 'gp.payment.results.v1'; prefix = 'PURCHASE'; topicVariable = 'PURCHASE_RESULT_TOPIC_ID' }
  } else {
    @{ service = 'payment-service'; topic = 'gp.payment.commands.v1'; prefix = 'PAYMENT'; topicVariable = 'PAYMENT_COMMAND_TOPIC_ID' }
  }
  $description = docker compose -p group-purchase-022-b-user exec -T kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server kafka:19092 --describe --topic $options.topic
  if ($LASTEXITCODE -ne 0 -or ($description -join ' ') -notmatch 'TopicId:\s+(\S+)') { throw "Topic ID unavailable: $($options.topic)" }
  $configured = @{
    "$($options.prefix)_INBOX_ENABLED" = 'true'
    "$($options.prefix)_INBOX_BOOTSTRAP_MODE" = 'from-origin'
  }
  $configured[$options.topicVariable] = $Matches[1]
  $previous = @{}
  try {
    foreach ($name in $configured.Keys) {
      $previous[$name] = [Environment]::GetEnvironmentVariable($name, 'Process')
      Set-Item -Path "Env:$name" -Value $configured[$name]
    }
    docker compose -p group-purchase-022-b-user up -d --no-deps --wait --wait-timeout 150 $options.service
    if ($LASTEXITCODE -ne 0) { throw "Consumer failed to start: $Service" }
  } finally {
    foreach ($name in $previous.Keys) {
      [Environment]::SetEnvironmentVariable($name, $previous[$name], 'Process')
    }
  }
}

Start-BDemoConsumer purchase
docker compose -p group-purchase-022-b-user restart api-gateway
```

아래 단계 전 [공개 목록 API](http://127.0.0.1:8070/api/group-purchases?limit=1)와 [화면](http://127.0.0.1:8070/)이 열리는지 확인한다. Gateway가 재기동 중이면 잠시 뒤 다시 연다.

아래 테스트 데이터 준비 코드는 새 판매자 1명과 구매자 12명을 만든다. 기준 수량 10개인 상품의 초기 모집 목표는 12개이고 구매자당 1개까지 신청할 수 있다. 결제용 상품에는 구매자 11명의 신청을 먼저 넣어, 화면에서 마지막 1개를 신청하면 결제 회차가 열린다.

```powershell
@'
from datetime import datetime, timedelta, timezone
import runpy
from uuid import uuid4

scope = runpy.run_path('scripts/check-saga.py')
member_tool, Session = scope['member'], scope['Session']
run = uuid4().hex[:8]
password = uuid4().hex + uuid4().hex[:8]

def account(label, role):
    login = f'frontb_{run}_{label}'
    member_tool.prepare(login, password, role)
    return login, Session(8070).login(login, password)

_, seller = account('seller', 'SELLER')
buyer_login, _ = account('ui', 'BUYER')

def publish(label):
    status, _, data = seller.call('/api/group-purchases', 'POST', {
        'productName': f'022 B {label} {run}',
        'productDescription': 'Buyer flow demo',
        'unitPrice': 1200,
        'baseQuantity': 10,
        'finalDeadline': (datetime.now(timezone.utc) + timedelta(days=1)).strftime('%Y-%m-%dT%H:%M:%SZ'),
    }, uuid4().hex)
    assert status == 201, (status, data)
    path = '/group-purchases/' + data['id']
    assert seller.call('/api' + path + '/publish', 'POST', {'draftVersion': 1}, uuid4().hex)[0] == 200
    return path

cancel, pay = publish('cancel'), publish('pay')
for index in range(11):
    _, buyer = account(str(index), 'BUYER')
    status, _, data = buyer.call('/api' + pay + '/participations', 'POST', {'quantity': 1}, uuid4().hex)
    assert status == 201, (status, data)

print('Buyer login:', buyer_login)
print('Temporary password:', password)
print('Cancel:', 'http://127.0.0.1:8070' + cancel)
print('Payment:', 'http://127.0.0.1:8070' + pay)
'@ | python -
```

생성되는 비밀번호는 이 로컬 테스트 계정에만 사용한다.

1. 로그아웃 상태에서 [내 참여](http://127.0.0.1:8070/me/participations)를 열고 출력된 구매자 계정으로 로그인한다. 원래 목록으로 돌아오고 참여 내역이 비어 있다.
2. 출력된 **Cancel** 상품에서 2개를 신청한다. 구매자별 한도 안내와 요청 ID가 보인다. 1개로 신청하면 참여 상세에서 1,200원을 확인할 수 있다. **참여 취소**를 누르면 취소 상태가 표시되며 내 참여 목록에도 남는다.
3. 출력된 **Payment** 상품에서 1개를 신청한다. **결제 요청**을 누르면 결제 결과로 이동한다. 공동구매 소비자만 켠 상태에서는 **결제 처리 대기**가 표시된다. 60초 뒤 자동 조회가 멈추면 **결제 상태 새로고침**으로 다시 확인한다. 참여 상세의 **최근 결제 결과**로도 돌아올 수 있다.
4. [없는 참여 상세](http://127.0.0.1:8070/me/participations/00000000-0000-0000-0000-000000000000)는 404 안내와 요청 ID를 표시한다. 판매자 계정으로 내 참여 주소를 열면 접근 권한 안내를 표시한다. 판매자 로그인 계정이 필요하면 `python scripts/member-tool.py front-b-seller --roles SELLER`로 로컬 계정을 준비한다.

실제 승인을 확인하려면 결제 접수 후 아래를 같은 PowerShell에서 실행해 결제 명령 소비자도 켠다.

```powershell
docker compose -p group-purchase-022-b-user up -d --wait --wait-timeout 240 pg-mock
Start-BDemoConsumer payment
```

결제 처리와 결과 전송 후 화면의 **결제 상태 새로고침**을 누르면 **결제 승인**이 표시된다. 종료 시 저장소 루트에서 아래 명령을 실행하면 테스트 데이터가 보존된다. 새 시나리오는 프로젝트 이름을 바꾸고 준비 단계부터 실행한다.

```powershell
docker compose -p group-purchase-022-b-user --profile web stop
```

같은 데모를 이어 보려면 `docker compose -p group-purchase-022-b-user --profile web start --wait --wait-timeout 240`로 중지한 컨테이너를 기존 구성 그대로 시작한다.

<a id="session-c"></a>

## C. 판매자 등록·수정·게시

- 판매자는 **내 공동구매**에서 커서 기반 목록과 자기 상품 상세를 조회한다. 초안에는 상품명·가격·수량·마감이 비어 있을 수 있고, 서버의 예상 모집 목표를 확인할 수 있다. 게시된 상품은 상세에서 공개 주소로 이동한다. [판매자 화면](../../frontend/src/seller/SellerPurchasePages.tsx)
- 초안 수정은 폼을 열 때 받은 `draftVersion`을 사용한다. 다른 곳에서 수정해 버전이 달라지면 409와 요청 ID를 표시하고 폼에 입력한 값은 유지한다. 마감은 화면에서 KST로 입력하고 API에는 시차를 포함해 전송한다. [판매자 폼](../../frontend/src/seller/SellerPurchaseForm.tsx) · [판매자 API](../../frontend/src/seller/sellerApi.ts)
- 등록·수정·게시에는 기존 API 클라이언트의 CSRF 확인과 멱등성 키를 사용한다. 수정 뒤 판매자 조회를 갱신하고 게시 뒤 공개 조회도 갱신한다. 로컬 학습 문서는 `Docs/explanations/frontend-spa.md`의 판매자 예시에 있다. [오류 처리](../../frontend/src/api/problem.ts)

### C HTTP 요청 흐름

판매자 조회는 `GET /api/group-purchases/mine`과 `GET /api/group-purchases/mine/{id}`를 사용한다. 등록은 `POST /api/group-purchases`로 201을, 수정은 `PUT /api/group-purchases/{id}`로 200을 받는다. 게시 요청의 본문에는 `draftVersion`이 들어간다. [판매자 컨트롤러](../../services/group-purchase-service/src/main/java/com/example/grouppurchase/purchase/interfaces/GroupPurchaseController.java)

```mermaid
sequenceDiagram
    participant Browser as 판매자 SPA
    participant Proxy as nginx 또는 Vite
    participant Gateway as API Gateway
    participant Member as 회원 서비스
    participant Purchase as 공동구매 서비스
    participant DB as 공동구매 DB

    Browser->>Proxy: POST /api/group-purchases/{id}/publish<br/>GP_SESSION, X-CSRF-TOKEN, Idempotency-Key, draftVersion
    Proxy->>Gateway: 게시 요청 전달
    Gateway->>Member: /internal/auth/check 세션·CSRF 검증
    Member-->>Gateway: 인증·역할 확인 결과
    alt 미로그인, CSRF 불일치 또는 판매자 권한 없음
        Gateway-->>Browser: 401 또는 403, 공동구매 서비스 호출 없이 종료
    else 판매자 인증 성공
        Gateway->>Purchase: 검증한 판매자 신원과 게시 요청
        Purchase->>DB: 판매자 소유 초안 잠금 및 키 확인
        alt 소유 상품 없음, 버전·멱등성 충돌 또는 게시 조건 미충족
            Purchase-->>Browser: 404 또는 409, 게시 변경 없이 종료
        else 처음 접수한 게시
            Purchase->>DB: RECRUITING 상태·모집 목표·영수증 커밋
            Purchase-->>Browser: 200 게시 영수증
        else 같은 키와 내용의 재요청
            Purchase-->>Browser: 200 저장한 영수증
        end
        Note over Browser: 200 수신 뒤 판매자·공개 조회 캐시 갱신
    end
```

### C 실제 검증

| 환경 | 확인 결과 |
|---|---|
| Windows, Node.js 26.12.1 | `npm ci`, lint, typecheck, Vitest 19개, Vite production build 통과 |
| Compose `web` | Linux Node 빌드 성공, nginx `healthy`. 판매자 등록 URL 직접 요청은 SPA 200, 로그인 없는 판매자 목록 API는 401 |
| Chromium, Playwright 1.65.2 | `python scripts/check-frontend-e2e.py` 통과(1개, 19.4초). 390px 화면에서 판매자 빈 초안 등록·수정·게시·내 목록, 공개 상세의 KST 마감, 구매자 참여와 결제 202·승인을 확인했다 |
| Playwright 실패 경로 | 초기 CSRF 요청에 실제 403을 받은 뒤 같은 멱등성 키로 재요청했다. 조건이 부족한 초안의 게시 거부, 버전 충돌과 입력 유지, 구매자의 판매자 화면 차단과 API 403을 확인했다 |
| 원격 CI | C 착수와 PR 준비 때 main `3005b80`의 [CI 47819452770](https://github.com/y0y00700/group-purchase/actions/runs/47819452770) 성공 확인. 프런트 job의 npm 명령은 로컬에서 모두 통과했다. 최신 022 PR 상태는 [인계](../handoff.md) 참조 |

E2E 첫 구동에서 Kafka 초기화가 끝나기 전에 토픽 ID를 조회했다. 검증기에 초기화 컨테이너 종료 대기를 추가한 뒤 새 프로젝트 `group-purchase-022-e2e-90a2466e58`에서 통과했다. 실행 로그는 로컬 `.tmp/022-c-e2e-retry.log`에 있다. 테스트 컨테이너를 중지했고 DB·Kafka 볼륨을 보존했다. 아래 수동 절차는 E2E와 같은 계약으로 작성했고 PowerShell 구문을 확인했다.

<a id="seller-manual-test"></a>

### C 사용자 직접 테스트 방법

Windows PowerShell 기준이다. 저장소 루트에서 Docker Desktop Linux 엔진을 켜고 JDK 21의 `JAVA_HOME`, Python 3.12 이상을 준비한다. 이미 같은 호스트 포트를 쓰는 Compose 프로젝트가 있다면 중지한다.

```powershell
.\scripts\prepare-local-secrets.ps1
docker compose -p group-purchase-022-c-user --profile web up --build -d --wait --wait-timeout 240 web member-service group-purchase-service
.\gradlew.bat :member-service:bootJar
python scripts/member-tool.py front-c-seller --roles SELLER
python scripts/member-tool.py front-c-buyer --roles BUYER
```

1. 로그아웃 상태에서 [내 공동구매](http://127.0.0.1:8070/seller/group-purchases)를 열고 판매자로 로그인한다. **공동구매 등록**에서 입력을 비워 두고 **초안 저장**을 누르면 제목 없는 초안이 열린다.
2. 그대로 **공동구매 게시**를 누르면 상품 정보와 판매 조건을 입력하라는 안내와 요청 ID가 표시된다.
3. **초안 수정**에서 상품명과 설명, 개당 가격 1,200원, 기준 수량 10개, 내일의 KST 마감을 입력해 저장한다. 상세에 예상 모집 목표 12개가 표시된다. 게시하면 **공개 상품 보기**가 나타나고, 공개 상세에서 같은 상품명·가격·마감을 확인할 수 있다.
4. 버전 충돌은 새 초안의 수정 화면을 두 탭에서 열어 확인한다. 한 탭에서 먼저 저장하고 다른 탭에서 저장하면 후자의 화면에 버전 충돌과 요청 ID가 나오며 기존 입력이 남는다. 상세를 거쳐 수정 화면을 다시 열면 최신 초안을 읽는다.
5. 구매자로 로그인해 [내 공동구매](http://127.0.0.1:8070/seller/group-purchases)를 열면 접근 권한 안내가 나온다.

수동 확인을 마치면 데모 데이터가 남도록 다음 명령으로 컨테이너를 중지한다. 같은 데이터를 다시 볼 때는 마지막 기동 명령의 `up`을 다시 실행한다.

```powershell
docker compose -p group-purchase-022-c-user --profile web stop
```

로컬 Playwright로 판매자 등록부터 실제 구매자 결제 승인까지 재현하려면 같은 작업 디렉터리에서 아래 명령을 실행한다. [`.nvmrc`](../../frontend/.nvmrc)의 Node.js, 앞서 준비한 secret과 회원 서비스 JAR가 필요하다.

```powershell
Push-Location frontend
npm.cmd ci
npx.cmd playwright install chromium
Pop-Location
python scripts/check-frontend-e2e.py
```

검증기는 새 Compose 프로젝트에서 Kafka 토픽 ID를 고정하고 소비자 두 개를 켠다. 판매자 1명과 구매자 12명을 준비한 뒤, 판매자는 UI로 상품을 게시하고 구매자 11명의 신청은 API로 미리 채운다. 마지막 구매자가 UI에서 신청하고 결제 요청 202와 **결제 승인**을 확인하면 Playwright가 `1 passed`를 표시한다. 검증 종료 시 프로젝트를 중지하고 볼륨을 보존하므로 다음 실행은 새 프로젝트에서 시작한다.
