# 017. 알림 도메인 계획

작성·검토일 2026-11-30 KST · 착수 2026-12-01 KST · 상태 **완료: 로컬 구현·핵심 6개 사용자 작성·묶음 리뷰·관련 재검증 완료**. 사용자의 이번 요청으로 추천 구성과 검토 보완 전체를 채택했다. 아래 11월 30일 검토 기록은 당시 상태다.

<a id="execution-summary"></a>

## 실행 요약

- 목표: 016이 저장한 안내 의뢰를 독립 알림 서비스가 받아 테스트 수신기에 전달하고, 중복·응답 유실·재시작을 복구한다.
- 출발점: 001~016 로컬 구현·관련 검증·사용자 직접 작성 완료. 안내의 실제 전달은 아직 연결하지 않았다.
- A/B/C 기준 구현·필수 검증·결과 기록과 핵심 6개 사용자 작성·묶음 리뷰·관련 재검증을 마쳤다. 임시 표식/대기 예외 정리까지 완료했으며 현재 작성 대기는 없다.
- 2026-12-01 착수 확인: PR #17 merged, main `0fe6fb7`와 PR head `4f9f54f` CI success. 이 main에서 `feat/notification-domain`을 만들고 미커밋 문서 5개를 보존했다. 상세 실행 근거는 결과 문서가 관리한다.
- 기준은 016 전체를 포함하는 main `0fe6fb7ebfed25b8976651eff938f4a65ea1bdce`다. 원래 016 사용자 코드·문서·기존 볼륨·진단 자료를 보존한다.
- 포함: 알림 서비스·소유 DB/Flyway·실제 Inbox 핸들러·영속 전달 작업/시도·HTTP 대역·수신 원장·제품/장애 검증.
- 포함: `NotificationRequested`의 016 실제 payload·네 안내 종류와 nullable 시각의 계약 확정.
- 제외: 실제 문자/메일 업체·연락처 수집·사용자 화면/읽음 확인, 운영 복구 API 018, 관측 환경 019, 전체 부하/최종 검증 020~021.
- 채택 ① 독립 `notification-service`와 별도 HTTP 테스트 수신기. 수신기는 Python 표준 라이브러리와 SQLite 영속 원장으로 구성한다.
- 채택 ② `PAYMENT_OPENED`는 저장된 절대 기한 이후 새 안내 수신을 억제한다. 이미 수신한 결과는 기한 뒤에도 같은 키로 조회·복구한다.
- 채택 ③ 013/015의 소비·보류·DLT 원칙을 알림 소유 DB에 적용한다. 공유 업무/메시징 모듈로 전체를 재구성하지 않는다.
- 검토 보완: 기존 결제용 decoder의 필수 ID/sequence 가정을 제거하고, 만료 receipt·동시 접수·잠금 순서·HTTP 오류/총 예산·다음 대조 동작의 영속화·SQLite 트랜잭션을 아래 추천으로 구체화했다. 이번 구현 요청으로 해당 보완을 모두 채택했다.
- 책임: 공동구매가 대상·종류·회차·금액·T0/D를 결정하고, 알림은 표현·전달과 수신 확인만 담당한다.
- 토픽/키: 기존 `gp.notification.requests.v1` / `groupPurchaseId`, 3파티션·v1 봉투·64 KiB 한도·알림 sequence 없음 유지.
- 소비 그룹/역할: 011의 `notification-service.requests.v1` / `notification-request-handler`를 사용한다.
- 소비 기본 비활성. 실제 핸들러·토픽 ID·보존 시작 위치를 확인한 뒤 `from-origin`으로 명시 활성화한다.
- 멱등성: 메시지 ID 중복과 안내 업무 중복을 각각 검사한다. 같은 업무의 대상·금액·기한 변경은 충돌이다.
- 트랜잭션: Inbox 완료·안내/전달 작업을 함께 커밋한 뒤 Kafka 위치를 반영한다. HTTP는 별도 작업자가 DB 잠금 없이 호출한다.
- 외부 효과: 고정 안내 키·불변 요청과 수신기 원장으로 중복 수신을 막는다. 실행권 ID를 외부 멱등성 키로 사용하지 않는다.
- 전달 완료의 의미는 대역 원장의 `ACCEPTED`다. 실제 사용자의 수신·읽음이나 실제 업체의 중복 방지까지 검증한 것으로 표시하지 않는다.
- 기한: 알림 지연·재전달·재시작으로 T0/D, 결제/환불 상태·수량을 변경하지 않는다.
- 문구: 과거 발생 사실과 현재 본인 상태 조회를 안내한다. 성사 안내를 본인 구매 확정, 취소/무산 안내를 환불 완료로 표현하지 않는다.
- 설정: 기존 `notification` DB/`notification_app`/secret을 사용하고 Config·Eureka·Compose에 서비스를 연결한다. Gateway 공개 경로는 추가하지 않는다.
- 보완: 알림 DLT를 명시 생성한다. 기존 결제 명령 DLT의 코드/초기화 목록 차이도 아래 범위로 확인·보완한다.
- 직접 작성: 핵심 6개 동시 준비 → 사용자 작성 → 묶음 리뷰·새 검증 → 임시 표식 정리를 마쳤다. [최종 소스/검증](../017-notification-domain.md#guided-coding)을 따른다.
- 정상/중복/충돌·실제 응답 유실·기한 경합·두 앱/강제 종료·의존 장애·제품 검증, 핵심 6개 사용자 작성·리뷰·재검증과 결과 기록까지 로컬 완료다. 새 실행과 기존 제품 근거 재사용은 결과에서 구분한다.

<a id="plan-review"></a>

## 계획 검토 결과

2026-11-30 KST 문서·로컬 소스 검토의 원문 기록이다. 당시에는 설계만 수행했고, 2026-12-01 사용자 요청으로 아래 추천 보완 전체를 채택해 구현에 착수했다. 당시 검토를 실행 검증 근거로 사용하지 않는다.

| 항목 | 확인한 누락·충돌 가능성과 보완 추천 |
|---|---|
| 필수: 알림용 Inbox 변환 | 기존 [결제 decoder](../../../services/payment-service/src/main/java/com/example/payment/infrastructure/messaging/InboxDecoder.java)와 [공동구매 decoder](../../../services/group-purchase-service/src/main/java/com/example/grouppurchase/infrastructure/messaging/InboxDecoder.java)는 `paymentAttemptId/sequence`를 직접 읽는다. 그대로 복사하면 정상 알림도 실패한다. 아래 알림용 변환·nullable 저장·실제 016 표본 검사를 명시한다. |
| 필수: 만료 확정 근거 | 로컬 `now >= D`만으로 최종 `EXPIRED`를 저장하면 이미 수신한 불명 결과를 덮을 수 있다. 최종 전달 상태는 검증한 원장 receipt로만 확정하고, 기한 뒤 동일 POST의 의미를 만료 판정/기존 결과 복구로 한정한다. |
| 필수: 동시 접수와 잠금 | 유일 제약만으로 동일 입력 경합과 실제 충돌을 구분할 수 없다. 충돌 행 재조회·입력 대조를 넣고, 전달 행을 먼저 선점한 뒤 안내 행을 잠그는 순서 역전을 피한다. |
| 보완: HTTP 판정·시간 | 3초가 요청마다인지 조회+POST 전체인지 불명확하고 일부 4xx/3xx·잘못된 2xx의 처리 기준이 빠져 있다. 실행 전체의 예산과 상태/응답 판정표를 추가한다. |
| 재검토 보완: 조회 반복에 따른 전달 지연 | GET 404 뒤 POST 예산이 없을 때 매 실행을 GET부터 시작하면 같은 조회만 반복할 수 있다. 다음 동작을 영속화해 다음 실행은 동일 요청 POST부터 시작하고, 해당 경계의 종료/재시작도 검증한다. |
| 보완: 대역 영속성 | Python의 기본 트랜잭션 동작에 기대지 않고 쓰기 잠금·COMMIT·저널 모드·busy 제한을 명시한다. 잠금 실패를 409 업무 충돌이나 만료 receipt로 오판하지 않는다. |

독립 알림 서비스는 기존 서비스 경계와 일치하고, Python/SQLite 수신기는 독립 원장·응답 유실·재시작 검증에 적합해 추천을 유지한다. Java/전용 PostgreSQL 대역으로 바꿀 근거는 현재 요구에서 찾지 못했다. `PAYMENT_OPENED`의 D 이후 신규 수신 억제도 추천을 유지하되, 대역 판정이 유일한 만료 확정 근거라는 조건을 붙인다. 실제 사용자 도착·읽음 보장으로 확대하지 않는다.

네 안내 종류·개시 전 null·과거 사실 문구·직접 작성 6개·018~021 경계에는 기존 합의와의 충돌을 찾지 못했다. 결제 명령 DLT는 **정적 설정 차이**로 확인했고 기존 계획의 제한된 보완을 유지한다. 장애 재현 근거로 격상하지 않는다. 당시 검토 상태는 검토 대기였으며, 현재는 상단 착수 상태를 따른다.

## 현재 코드에서 확인한 출발점

실행 검증이 아닌 2026-11-30 로컬 소스 검토 결과다. 기존 [016 결과](../016-group-purchase-saga.md#final-results)와 [설계 7절](../../design/payment-and-messaging.md#section-7), [서비스 경계](../../design/architecture.md#service-boundaries)를 따른다.

| 확인한 사실 | 017에서 반영할 내용 |
|---|---|
| [JdbcSaga.notification](../../../services/group-purchase-service/src/main/java/com/example/grouppurchase/saga/infrastructure/JdbcSaga.java)은 참여별 payload와 Outbox를 저장 | 기존 메시지 ID·안내 ID·업무 값과 과거 의뢰를 보존해 소비한다. 전체 수신자를 한 JSON으로 묶지 않음 |
| [V6 saga_notifications](../../../services/group-purchase-service/src/main/resources/db/migration/V6__purchase_saga.sql)는 `(round_id, participation_id, notification_type)` 유일 | 새 메시지 ID라도 같은 안내 업무를 중복 생성하지 않으며 내용 충돌을 검사 |
| 실제 종류는 `PAYMENT_OPENED/BUYER_CANCELLED/PURCHASE_CONFIRMED/PURCHASE_EXPIRED` | 미구현 종류를 추가로 가정하지 않고 네 종류를 모두 처리 |
| 결제 개시 전 취소·개시 없이 무산될 수 있어 `openedAt/approvalDeadline`이 null | 개시 안내는 두 시각 필수, 나머지 종류는 두 값 모두 null인 기존 의뢰를 허용 |
| 성사/무산 정리 작업은 취소한 참여 등에도 공동구매 결정 안내를 생성 | 본인의 구매·환불 완료를 단정하는 개인 결과 템플릿 금지 |
| [DB 초기화](../../../infrastructure/postgres/init/010-service-databases.sh)에 `notification` DB와 제한 계정이 이미 있음 | 새 업무 DB 서버를 만들거나 기존 볼륨 초기화 스크립트를 재실행하지 않고 새 서비스의 migration으로 시작 |
| [토픽 목록](../../../infrastructure/kafka/topics.txt)은 결제 결과 DLT만 명시하지만 [결제 설정](../../../services/payment-service/src/main/java/com/example/payment/config/InboxConfiguration.java)은 명령 DLT도 사용 | 기본 Compose에서 결제 명령 DLT 누락 가능성이 있는 정적 차이다. 실제 장애 재현 완료로 기록하지 않으며 아래 토픽 보완·검증에 포함 |

## 범위와 대안

추천은 독립 업무 서비스와 독립 테스트 수신기다. 알림 서비스는 Java 21·기존 Boot/Cloud BOM·JDBC/Flyway·Kafka 클라이언트를 사용한다. 새 라이브러리나 버전 업그레이드가 목적이 아니며 실제 의존 버전·이미지는 구현 시 확인·고정한다.

| 선택 | 장점·비용 | 판단 |
|---|---|---|
| 서비스 내부 메모리/로그 대역 | 단순하지만 외부 수신 후 내부 기록 전 종료·대역 재시작에서 중복 효과를 확인하기 어려움 | 단위 테스트 보조로만 사용 |
| 별도 HTTP 수신기 + SQLite 원장 | 업무 DB와 독립된 수신 결과·실제 EOF·재시작 대사를 확인. 작은 테스트용 실행 환경과 원장 볼륨이 추가됨 | 추천 |
| 별도 Java 수신기 + 전용 PostgreSQL | 기존 Java 구현 패턴과 유사하지만 대역 전용 DB·계정·모듈 관리가 늘어남 | 현재 대역 요구에는 보류 |

대역은 `infrastructure/notification-mock/`에 둔다. Python 표준 `sqlite3`의 파일 DB와 명시적 트랜잭션을 사용하고, 원장과 저널이 같은 named volume에 남도록 한다. 요청별 연결과 쓰기 직렬화, `synchronous=FULL` 등 원장 설정을 명시해 프로세스 종료/재시작을 검증한다. 디스크·볼륨 유실까지 복구하는 구성은 아니다. [Python sqlite3](https://docs.python.org/3.12/library/sqlite3.html) · [SQLite 원자적 커밋](https://www.sqlite.org/atomiccommit.html).

구체 추천은 `journal_mode=WAL`·각 연결의 `synchronous=FULL`·외래키 사용 시 `foreign_keys=ON`을 설정하고 조회로 적용값을 검사하는 방식이다. DB·WAL·SHM 파일은 같은 볼륨에 둔다. Python 3.12 이상에서 `autocommit=True`를 명시하고 POST는 SQL `BEGIN IMMEDIATE` → 기존 키/업무 입력 대조 → 잠금 획득 후 읽은 현재 시각으로 신규 판정 → INSERT → SQL `COMMIT`으로 닫는다. 이 모드의 `Connection.commit()/rollback()`에 의존하지 않고 실패 시 SQL `ROLLBACK`과 연결 정리를 보장한다. `busy_timeout`은 1초를 초기값으로 두며 잠금/일시 I/O 실패는 503으로 반환하고 최종 receipt를 만들어내지 않는다. 수신 판정 시각과 커밋 시각은 구분한다. 판정 뒤 커밋/응답이 D를 넘었다는 이유로 저장한 결과를 바꾸지 않는다. [SQLite 쓰기 트랜잭션](https://www.sqlite.org/lang_transaction.html) · [저널·동기화 설정](https://www.sqlite.org/pragma.html#pragma_synchronous) · [Python autocommit](https://docs.python.org/3.12/library/sqlite3.html#sqlite3.Connection.autocommit).

<a id="message-contract"></a>

## 안내 의뢰 계약

기존 [011 봉투](011-kafka-message-contract.md#envelope)와 [016 생산 코드](../../../services/group-purchase-service/src/main/java/com/example/grouppurchase/saga/infrastructure/JdbcSaga.java)를 그대로 수용한다. `context.groupPurchaseId/participationId`를 필수로 검사하고 payload의 참여 ID와 대조한다. 결제 시도·환불 ID는 알림 필수값으로 추가하지 않는다.

| payload | 검사·의미 |
|---|---|
| `notificationId` | 소문자 하이픈 UUID. 생산자가 고정한 안내 업무 ID |
| `notificationType` | 위 네 종류만 허용. 미지원 종류는 성공 처리하지 않음 |
| `buyerId/participationId/roundId` | 유효 UUID, 참여 ID는 context와 일치. 이메일·전화번호·세션을 추가하지 않음 |
| `openedAt/approvalDeadline` | 키 존재·UTC 마이크로초 형식. 개시 안내는 null 금지 및 `T0 < D`; 다른 종류는 두 값 모두 null 또는 둘 다 유효 |
| `amount/currency` | 양수 signed 64-bit JSON 정수·`KRW`. 실수/문자열/오버플로 거절. 결제 완료·환불 완료 금액이라는 의미는 부여하지 않음 |
| `detailPath` | 정확한 `/api/participations/mine/{participationId}`. 외부 URL·다른 참여 경로 거절. 알림 서비스가 이 경로를 서버에서 호출하지 않음 |

중복 JSON 키·필수값 누락·명시 null의 허용 범위·잘못된 UTF-8·과대 본문은 기존 엄격한 코덱 기준으로 검사한다. 알 수 없는 선택 필드는 호환을 위해 허용하되 업무 입력 지문에는 인식한 불변 필드만 사용한다.

메시지 중복은 `(consumerRole, messageId)`와 원본 key/value 바이트 지문을 비교한다. 안내 업무 중복은 `notificationId` 및 `(groupPurchaseId, roundId, participationId, notificationType, channel)`의 유일성으로 별도 검사한다. 같은 안내의 다른 메시지 ID는 같은 내용이면 기존 작업을 재사용한다. 같은 ID/업무에 다른 대상·금액·시각·경로 또는 다른 안내 ID를 연결하면 충돌로 보류한다. 메시지 ID·추적 값·수신 위치는 안내 내용의 동등성에 넣지 않는다.

채널은 초기 `TEST_HTTP` 하나다. 템플릿 버전·표시 언어 `ko-KR`·렌더링 내용·외부 요청 바이트는 최초 접수에 고정한다. 이후 배포로 템플릿이 바뀌어도 기존 작업을 다시 렌더링하거나 외부 지문을 바꾸지 않는다.

동시 접수는 `notificationId`와 업무 튜플 양쪽의 유일 제약을 기준으로 INSERT 충돌 후 저장 행을 다시 읽어 인식한 불변 필드를 대조한다. 같은 ID·업무·입력이면 기존 작업을 사용하고, 어느 키든 다른 안내를 가리키거나 입력이 다르면 업무 충돌이다. UNIQUE 오류 전체를 중복 성공으로 삼키지 않는다. 실패한 SQL 트랜잭션 안에서 계속 진행하지 않도록 `ON CONFLICT DO NOTHING`과 재조회 또는 롤백 후 재시도를 사용한다. 동일 안내 경합·서로 다른 ID의 같은 업무·같은 ID의 다른 업무·입력 변경을 각각 검사한다. 업무 입력 지문 버전도 저장하며, 같은 입력으로 재접수한 기존 안내에는 새 템플릿을 적용하지 않는다.

`roundId`는 생산자가 안내에 연결한 회차다. 016 최종 성사/무산 정리는 이전 회차 참여에도 현재 결정 회차의 안내를 만들 수 있으므로 참여 신청 회차와 같다는 추가 가정을 두지 않는다. 다른 서비스 조회로 이를 재검증하지 않고 전달받은 업무 연결을 보존한다.

## 문구와 기한 정책 추천

| 종류 | 전달할 사실·한계 |
|---|---|
| `PAYMENT_OPENED` | 해당 회차가 T0에 개시됐고 기한은 절대 D임을 안내. 본인 상세에서 현재 결제 가능 여부 확인. 도착 시점부터 7일 보장·현재 무조건 결제 가능 표현 금지 |
| `BUYER_CANCELLED` | 취소 접수 사실과 본인 상세 조회. 환불 필요 여부·실제 완료는 현재 업무 조회로 확인 |
| `PURCHASE_CONFIRMED` | 공동구매 성사 사실과 본인 참여 조회. 수신자 본인의 구매 확정이라는 문구 금지 |
| `PURCHASE_EXPIRED` | 공동구매 무산 사실과 본인 참여/환불 진행 조회. 전원 환불 완료라는 문구 금지 |

`PAYMENT_OPENED`만 외부 수신의 만료 시각 `notAfter=D`를 갖는다. `now >= D`면 새 안내 효과를 만들지 않고 `EXPIRED`로 남기는 정책을 추천한다. 기한 경과 안내로 자동 변경하거나 새 안내 ID로 재발송하지 않는다. 나머지 세 종류는 이미 발생한 사실의 안내로 자동 만료시키지 않으며 오래 지연돼도 과거 사실임을 표시한다.

여기서 `now`는 대역이 신규 수신을 판정하는 시각이다. 알림 앱 시계나 HTTP 시작 시각만으로 최종 `EXPIRED`를 기록하지 않는다. 최초 처리 때 이미 D가 지났더라도 같은 키의 원장 receipt를 확정한다. 대역 장애 중에는 기한 경과 사유와 미확인 상태를 보존한다. 이 기준으로 `ACCEPTED/EXPIRED` 모두 원장과 대사할 수 있고, 외부 시작 기록만 남은 건도 안전하게 복구한다.

알림에는 현재 업무 상태의 권한·결정이 없다. 결제/취소가 먼저 끝나거나 메시지가 늦게 도착해도 안내만으로 결제 접수를 열지 않는다. 새 동기 상태조회 API·회원 서비스 의존성을 추가하지 않고 조건부 문구와 기존 본인 조회를 사용한다. 실제 결제 가능 여부는 기존 구매자 API가 재검사한다. 알림별 완전한 도착 순서는 보장하지 않으며 메시지 종류로 참여 상태를 역산하지 않는다.

T0/D는 전달받은 값을 보존한다. 저장/비교는 UTC, 사람에게 표시하는 절대 기한은 KST와 시간대를 명시한다. 서비스 DB와 대역 시계가 같은 로컬 시간 기준을 사용한다는 검증 전제를 기록하고 기한 바로 전/동일/이후 및 HTTP 지연으로 경계를 넘는 경우를 검사한다.

<a id="delivery"></a>

## 수신기 계약과 응답 유실 복구

추천 대역 API는 `POST /deliveries`와 `GET /deliveries/{notificationId}?channel=TEST_HTTP`다. 고정 `(notificationId, channel)`이 멱등성 키이며, 본문에 업무 연결·buyerId·고정 템플릿/문구·원래 기한을 담는다. 원장은 키와 업무 튜플을 모두 유일하게 유지한다.

- 최초 POST: 명시적 쓰기 트랜잭션에서 기존 키/입력을 대조하고, 새 건은 기한을 검사해 `ACCEPTED` 또는 `EXPIRED`와 receipt ID·판정 시각·요청 지문을 원자적으로 저장한다. 커밋 후 201을 반환한다. `EXPIRED`에는 안내 수신 효과를 만들지 않는다.
- 같은 키·같은 요청 재전송: 저장된 원래 receipt를 200으로 반환한다. 기한 뒤 재요청도 이미 `ACCEPTED`면 최초 수신 결과를 유지한다.
- 같은 키/업무의 다른 입력: 409. 입력을 덮어쓰거나 별도 수신 기록을 만들지 않는다.
- 조회: 200과 원래 receipt, 미발견은 404. 404만으로 이전 요청의 미수신·기한 만료를 확정하지 않는다.
- 타임아웃/EOF/reset·5xx·조회 404: 같은 저장 요청으로 재대조한다. 새 안내 ID·새 외부 키를 만들지 않는다. HTTP 2xx라도 키·지문·상태·시각·본문을 검증하지 못하면 성공으로 저장하지 않는다.

HTTP 판정과 한계도 고정한다. POST/receipt 본문은 각각 최대 64 KiB, 엄격한 UTF-8 JSON·중복 키/후행 토큰 거절을 적용한다. 서비스가 보관한 요청 바이트의 SHA-256을 수신기가 직접 계산해 원장에 저장하고 receipt에 반환한다. 본문 속 주장만 신뢰하지 않는다. receipt는 키·업무 연결·지문·receipt ID·판정 시각·상태를 대조하고, `PAYMENT_OPENED`는 `ACCEPTED`의 판정 시각이 D 미만, `EXPIRED`는 D 이상이어야 한다. 다른 세 종류의 `EXPIRED`는 계약 모순이다.

| HTTP/통신 결과 | 전달 작업 처리 |
|---|---|
| POST 201/200, GET 200 + 유효 receipt | 원장의 `ACCEPTED/EXPIRED`로 확정 |
| GET 404 | 최종 미수신으로 확정하지 않고 같은 요청 POST로 대조 |
| 연결 실패·timeout/EOF/reset·408/429·5xx | 미확인 보존·영속 재시도. 같은 키/요청 유지 |
| 401/403·409·그 밖의 4xx(POST 404 포함)·3xx | 인증/설정/업무 계약 오류로 `SUSPENDED`. 자동 redirect 금지 |
| 예상 밖의 2xx·과대/잘못된 JSON·receipt 모순 | `SUSPENDED`, 외부 효과는 미확인으로 보존. 성공/만료로 추정하지 않음 |

3초는 한 실행의 조회+필요한 POST+응답 본문 읽기를 합친 총 HTTP 예산이다. 단조 시계로 남은 시간을 계산하고 다음 요청의 연결/응답 제한에 전달하며, 예산이 없으면 다음 영속 실행으로 넘긴다. 연결/읽기 timeout을 각각 3초로만 설정하거나 읽기마다 제한을 새로 시작해 총 한도를 늘리지 않는다. 자동 전송 재시도는 끄고 모든 재대조를 시도 이력에 남긴다. 대역도 요청 크기·읽기 시간을 제한하고, 트랜잭션 안에서 인위적 응답 지연/연결 종료를 수행하지 않는다. 응답 유실 제어는 커밋 뒤 실행하며 기한 경합 제어는 판정 전/후를 구분한다.

전달 작업에는 다음 외부 동작 `POST/LOOKUP`을 영속화한다. 최초 접수는 `POST`, POST 응답 유실 등 수신 결과 불명은 `LOOKUP`으로 두되, GET 404를 확인하면 같은 실행권 아래 다음 동작을 `POST`로 커밋한다. 이후 POST를 시작하지 못한 채 예산이 소진되면 다음 선점은 `POST`부터 진행한다. 실제 POST를 시작한 뒤 timeout/종료로 결과가 불명이면 다시 `LOOKUP`으로 대조할 수 있지만, 이전 시도의 외부 시작 기록만으로 미실행 `POST`를 매번 `LOOKUP`으로 되돌리지 않는다. 이 단계 전환은 성공/만료 판정이 아니며 D 이후에도 같은 키·저장 요청을 사용한다. 특히 404 저장 뒤 종료/재시작·실행권 재선점에서 GET부터 무조건 초기화하지 않는다. 동일 POST는 기존 receipt 반환과 신규 만료 판정을 모두 지원하므로 안전하게 이어갈 수 있다.

기한이 지났고 외부 결과가 불명확하면 조회와 동일 POST로 최종 대조한다. 대역은 **기존 receipt 조회 → 신규 건만 기한 검사** 순서를 하나의 직렬화된 쓰기 트랜잭션에서 수행한다. 이 POST는 기한 뒤 새 발송을 허용하는 우회가 아니라 기존 수신 결과 확인 또는 만료 receipt 확정이다. 먼저 진행 중이던 같은 키의 요청과도 원장 잠금/유일성으로 하나의 결과만 확정한다. 대역이 장애 중이면 미확인을 보존하고 복구 후 대조한다.

따라서 D 전 실제 수신·응답 유실 뒤 D 후 복구는 `ACCEPTED`, D 전 요청을 시작했지만 대역의 신규 수신 판정이 D 이후면 `EXPIRED`다. 원장에 수신된 사실을 기한 경과만으로 만료로 덮어쓰지 않는다. 이 보장은 이 대역의 수신 계약에 한정하며 실제 문자/메일 채널 도입 시 해당 업체의 멱등성·만료·결과조회 계약을 다시 확인해야 한다.

대역의 수신 결과 조회·전달 API에는 전용 내부 credential을 쓰고 서비스에는 해당 credential만 주입한다. 장애 제어는 격리 검증 override에서만 활성화하고 별도 제어 credential을 사용한다. 정상 모드는 제어 비활성이며 제어 secret·강제 종료 장벽·검증 클래스를 제품 알림 JAR/이미지에 포함하지 않는다.

## 저장·트랜잭션·실행권

알림은 기존 `notification` DB의 `app` 스키마만 사용한다. 공동구매/결제/회원 DB를 조회·변경하지 않고 공유 테이블·엔티티·업무 로직도 만들지 않는다. 소유 서비스의 초기 migration부터 적용하며 다른 서비스의 기존 migration은 수정하지 않는다.

| 저장 | 역할 |
|---|---|
| V1 기본 스키마 | 제한 계정·스키마 설명/권한과 Flyway 기준 |
| V2 Inbox 네 테이블 | 013의 처리 완료·파티션 상태/실행권·실패 원본·시도 이력. 알림 역할/토픽에 맞게 적용 |
| V3 안내와 전달 작업 | `notifications`의 안내 ID·업무 유일성·정규화 입력, `notification_deliveries`의 고정 채널/요청·상태·receipt·다음 외부 동작(POST/LOOKUP)·다음 시각·실행권·오류 |
| V3 전달 시도 | `notification_delivery_attempts`의 실행 ID·외부 시작 여부·조회/송신 구분·시각·결과/오류. 재시작 전 이력 보존 |
| 대역 SQLite 원장 | 서비스 DB와 독립된 수신 키/입력·receipt·상태·수신 시각. 재시작과 일반 Compose down/up에 보존 |

전달 상태는 `READY/IN_FLIGHT/RETRY_WAIT/ACCEPTED/EXPIRED/SUSPENDED`를 추천한다. 불명 응답은 미완료 상태와 재대조 필요 사유로 남긴다. 횟수·타임아웃만으로 수신 성공이나 미수신을 단정하지 않는다. 상태별 필수/금지 컬럼·외래키·미완료 선점 인덱스·업무 유일 제약을 migration에 둔다. 원장/업무/소비 기록은 초기 자동 삭제 없이 보존한다.

1. 소비: 봉투/업무 입력 검사 → Inbox 중복 검사 → 기존 안내 대조 또는 신규 안내/전달 작업 생성 → Inbox 완료/파티션 진행 저장을 같은 로컬 트랜잭션으로 커밋한다. HTTP를 호출하지 않는다.
2. 위치: DB 커밋 뒤 Kafka에 완료한 다음 위치만 반영한다. 커밋 결과 불명·재전달·재할당은 013의 완료 prefix/원본 지문·실행권으로 대조한다. [KafkaConsumer 공식 문서](https://kafka.apache.org/41/javadoc/org/apache/kafka/clients/consumer/KafkaConsumer.html).
3. 선점: due 작업이 있는 안내 행을 먼저 `FOR UPDATE SKIP LOCKED`로 하나 고른 뒤 해당 전달 행을 잠그고 due/상태/실행권을 재검사해 60초 실행권·시도 이력을 커밋한다. 잠금 순서는 안내 → 전달 작업 → 시도 기록으로 통일한다. 전달 행을 먼저 잠근 뒤 안내 행을 추가로 잠그는 역순을 만들지 않는다.
4. 외부 실행: DB 트랜잭션 밖에서 최대 3초의 총 HTTP 예산을 적용해 조회/전달한다. 한 번의 HTTP 종료·재대조 경계마다 영속 진행을 남긴다.
5. 반영: 전달 작업 잠금 후 같은 실행권 ID·유효 기한·예상 상태를 확인하고 결과/다음 시각을 커밋한다. 이전 실행자의 늦은 응답은 현재 상태를 덮어쓰지 못한다. 다음 담당자가 고정 키로 수신 원장을 대조한다.
6. 복구: 작업자가 1초마다 최대 50개·10초 예산 안에서 하나씩 처리한다. 미처리 작업 전체를 미리 선점하지 않는다. 재시작·실행권 만료는 기존 작업·요청·이력을 이어받는다.

선점·만료·결과 반영은 PostgreSQL `clock_timestamp()`를 기준으로 검사한다. 앞선 트랜잭션의 고정 시각이나 JVM별 시계를 실행권 유효성에 사용하지 않는다. 외부 시작도 유효 실행권 아래 별도 짧은 트랜잭션으로 남기고 그 커밋을 확인한 뒤 호출한다. DB 커밋 불명 중 새 외부 호출을 시작하지 않는다. 10초는 한 작업 라운드의 예산이며 다음 선점/HTTP 시작 전에 잔여 예산을 확인한다. 종료 때 새 선점/외부 시작을 멈추고 진행 중 호출만 유한 대기하며, 강제 종료는 실행권 만료·같은 키 대조로 복구한다.

연결 실패·429·일시 5xx·결과 불명은 최초 실패 시각/횟수·다음 시각을 저장하고 1~60초 지수 대기와 0~20% 차이로 재시도한다. 기한 뒤에는 신규 안내 효과 없이 receipt만 확정한다. 인증·설정 오류·409 입력 충돌·복구 불가능한 receipt 모순은 `SUSPENDED`로 보존한다. 장기 미완료는 관측 자료로 남기고 임의 성공/자동 삭제하지 않는다. 제품의 재개·재처리·수동 종결은 018에서 연결한다.

HTTP 대역 장애는 이미 적재한 전달 작업의 재시도 대상이다. 정상 의뢰의 Inbox/파티션을 외부 수신 완료까지 붙들지 않는다. 다만 의뢰 자체의 형식/업무 충돌은 실패 원본을 저장해 013 방식으로 DLT/파티션 보류한다. 두 실패 경계를 구분한다.

<a id="runtime"></a>

## 메시징·실행 환경 연결

- 새 `notification-service`의 패키지는 `com.example.notification` 아래 `domain/application/interfaces/infrastructure/config`로 구성한다. application에 전달 포트·저장 포트를 두고 domain에 HTTP/JDBC/Kafka 의존성을 넣지 않는다. 설정·스케줄러는 조립/실행 책임만 맡는다.
- Inbox·DLT 코드는 013/015의 검증된 알고리즘을 알림 소유 구현으로 적용하고 서비스별 계약 테스트를 둔다. 이번 단계에서 전체 서비스를 공통 모듈로 옮기지 않는다. 안내 전송은 영속 작업이며 불필요한 완료 이벤트/알림 결과 토픽·Outbox를 추가하지 않는다.
- 알림용 decoder/내부 메시지 모델은 `context.groupPurchaseId/participationId`와 검증한 `payload.notificationId`를 연결하고, Inbox `business_id`는 안내 ID를 사용한다. `paymentAttemptId/refundId` 접근이나 결제 sequence 필수 가정을 옮기지 않는다. 봉투 `sequence`는 생략이어야 하며 Inbox의 sequence는 SQL NULL을 허용한다. payload의 명시 null은 공통 봉투의 선택 필드 null 금지와 분리해 검사한다. 016에서 나온 네 실제 표본을 **decoder → handler → DB 접수**까지 통과시켜 코덱 단독 성공과 구분한다.
- `gp.notification.requests.dlt.v1`를 3파티션·기존 DLT와 같은 7일/4 MiB 설정으로 명시 생성·검사한다. 기존 `gp.payment.commands.dlt.v1`도 제품 코드와 초기화 목록을 일치시키는 제한된 보완에 포함한다. `init-topics.sh`의 DLT 크기 분기와 Kafka 프로브 기대 목록을 함께 수정한다. 기존 토픽 ID/파티션/업무 메시지는 보존한다.
- 제품 소비는 기본 비활성·`auto.offset.reset=none`·자동 커밋/토픽 생성 비활성으로 시작한다. 실제 핸들러와 expected topic ID·3파티션·`from-origin` 명시 없이는 활성화하지 않는다. DB 완료 prefix·Kafka 보존 시작/끝의 불일치는 `OFFSET_GAP`으로 보류하며 `latest`/offset reset으로 건너뛰지 않는다.
- 기존 016 Outbox가 안내를 이미 발행했을 수 있다. 보존 기간 내 이력을 먼저 대조한다. 원본을 잃었다면 017만으로 소비 완료를 만들지 않고 018의 근거 있는 복구 대상으로 남긴다. 격리 017 검증은 새 프로젝트/토픽 ID에서 시작하며 기존 볼륨 삭제로 정상화하지 않는다.
- `config-repo/notification{,-local,-docker}.yml`, Config import·Eureka 등록·DB/secret·Actuator 기본 로그/지표/probes를 연결한다. 서비스 포트는 8084, 대역은 8085를 추천하며 호스트 공개는 `127.0.0.1`에 한정한다. 대역은 Config/Eureka/Kafka/업무 DB에 의존하지 않는다.
- Gateway 업무 라우트는 추가하지 않는다. 알림 서비스의 공개 업무 HTTP API·로그인/CSRF·새 회원 API도 추가하지 않는다. 운영·제어 경로는 공개 Gateway에서 404를 유지한다.
- 기존 DB/계정 secret을 재사용하고 대역 전달/제어 credential만 별도로 준비한다. readiness는 알림 DB 준비를 확인하되 대역/Kafka의 일시 장애로 앱 재시작을 유발하지 않는다. 소비 활성 상태·중단 원인은 info/기본 지표로 구분한다.
- Compose는 기존 서비스에 알림 앱과 대역을 누적한다. 정상 구성은 상시 12개 컨테이너와 일회성 `kafka-init`을 구분하고 수신 원장 named volume을 추가한다. down 시 기존 업무/PG/Kafka 볼륨과 대역 원장을 보존한다.
- 메트릭은 종류·채널·상태·고정 오류 코드의 완료/실패 counter, 미완료/중단 수·최장 대기·전달 지연을 제공한다. buyer/안내/참여 ID·본문·URL을 tag로 쓰지 않는다. Prometheus/Grafana·운영 알림 전달은 019다.

## 구현·검증 묶음

A/B/C는 017 내부 순서이며 일부 정상 경로만으로 전체 완료하지 않는다.

| 묶음 | 구현·검증 범위 |
|---|---|
| A 계약·접수·정상 전달 | 네 종류와 기존 null/입력, 서비스 DB/Inbox 원자성, 실제 Kafka→알림 DB→HTTP 대역→원장/receipt, 템플릿 의미 |
| B 전달 복구·기한 | 고정 키/원본, 중복·충돌, 실제 응답 유실, 수신/기한 경합, 두 앱·실행권·프로세스 종료·DB/대역/Kafka 장애 |
| C 제품·회귀·학습 | 격리 Compose 전체 기동/down/up·Windows 제품 JAR·검증 코드 격리·CI 연결, 직접 테스트·결과/설명, 여섯 Step 사용자 작성과 관련 재검증 |

<a id="guided-coding"></a>

## 핵심 직접 작성 6개

| Step | 작성 구간 | 확인할 선택 |
|---|---|---|
| 1 | 안내 입력·기존 업무 대조 | 같은 메시지/업무의 중복과 대상·금액·기한 충돌 구분 |
| 2 | 안내·전달 작업의 영속 접수 | Inbox 완료와 안내 생성의 원자성·고정 템플릿/요청 |
| 3 | 전달 작업 선점·외부 시작 기록 | due/실행권 만료·HTTP 전 커밋·잠금 없는 호출 |
| 4 | receipt 검증·복구 결정 | EOF/404·기한 경과에도 기존 수신 확인·고정 키 유지 |
| 5 | 전달 결과·상태 반영 | 실행권 fencing·늦은 응답·중복 결과·수신/만료 구분 |
| 6 | 영속 재시도·재선점 | 지수 대기/중단 보존·두 앱/재시작 후 같은 업무 복구 |

기준 구현 검증 후 같은 소스의 핵심 6개를 동시에 준비했고 사용자 작성·묶음 리뷰·관련 재검증·임시 표식 정리까지 마쳤다. [결과 문서의 여섯 Step](../017-notification-domain.md#guided-coding)은 [소스 링크 규칙](../README.md#source-links)에 맞는 상대 파일 링크를 갖는다. 그 완료 기준을 현재 사용자 실행 코드로 충족했다.

## 변경 예정 파일

- `settings.gradle`, `services/notification-service/`의 Gradle·Dockerfile·계층별 소스·V1~V3 migration·테스트/검증 전용 source set.
- `infrastructure/notification-mock/`의 HTTP/원장·Dockerfile·격리 제어 override·대역 계약/종료 검증.
- `config-repo/notification.yml`, `notification-local.yml`, `notification-docker.yml`, `compose.yml`의 앱/대역/secret/원장 볼륨.
- `infrastructure/kafka/topics.txt`, `init-topics.sh`, 기존 Kafka 프로브의 DLT 초기화/메타데이터 검사. 변경 없는 승인/환불 업무 로직과 공동구매 V1~V6는 유지한다.
- `scripts/prepare-local-secrets.ps1`, `prepare-ci-secrets.py`, `check-postgres.py` 등 새 서비스/secret에 영향받는 검사와 `scripts/check-notification.py`.
- `.github/workflows/ci.yml`의 빌드/이미지·Compose 및 격리 017 제품/실제 유실 검사. 기존 Saga 검증을 보존한다.
- `Docs/implementation/017-notification-domain.md`의 결과·직접 테스트·Step/HTTP 흐름, Git 제외 정책을 유지하는 `Docs/explanations/notification-domain.md`, 목록·짧은 인계.

## 필수 검증과 완료 기준

| 검증 | 통과 근거 |
|---|---|
| 실제 payload 호환 | 016 네 종류를 알림 decoder→handler→DB까지 접수. 결제 ID/sequence 없는 봉투·Inbox NULL sequence·개시 전 취소/무산 null·이전 회차 참여의 최종 결정 안내·필수/타입/시각·과대/중복 키·경로/ID 불일치·미지원 종류 |
| 메시지/업무 중복 | 같은 메시지 재전달·새 메시지 ID의 같은 안내·동시 접수/두 앱에도 작업/수신 원장 하나. 동일 ID/업무의 입력 변경은 보류 |
| 접수 원자성 | Inbox/안내/작업/파티션 위치 저장 중 부분 실패 시 전부 롤백. DB 커밋 후 Kafka 커밋 전 종료·재할당 후 중복 효과 없음 |
| 실제 전달 | Gateway에서 만든 016 업무→Outbox→Kafka→실제 알림 핸들러→HTTP→수신 원장/receipt를 안내 ID·대상·내용으로 대사 |
| 문구 의미 | 성사·무산 정리의 취소/미결제 수신자에게 본인 구매 확정·환불 완료를 잘못 안내하지 않음. 역순 도착도 현재 결제 가능을 보장하지 않음 |
| 실제 응답 유실 | 수신 원장 커밋 뒤 HTTP 응답을 끊어 EOF/reset을 확인. 내부 미완료→동일 키 복구→대역 수신 효과 하나를 함께 확인 |
| 기한 경계 | D 직전/동일/이후, D 전 요청→D 후 수신 판정, D 전 수신/응답 유실→D 후 복구. 신규 수신 억제와 기존 `ACCEPTED` 보존 |
| 기한 불변 | 다른 도착 시각·재시도·대역 장애·재시작에도 공동구매의 T0/D·시도 기한·수량·결제/환불 상태가 알림 때문에 바뀌지 않음 |
| 프로세스 종료 | 접수 커밋 후·외부 시작 기록 후 송신 전·대역 커밋 후 응답 전·응답 후 내부 저장 전·결과 커밋 후 각각 종료/복구 |
| 다중 실행자 | 두 실제 알림 JVM, 실행권 만료·재선점·이전 실행자 늦은 응답/DB 저장에도 수신 중복·상태 역행 없음 |
| 경합·HTTP/원장 계약 | 같은 ID/업무 동시 접수의 동일/충돌 구분·접수/선점 잠금 순서, GET+POST/느린 본문 총 예산·느린 GET 404 뒤 예산 소진/종료/재선점에도 다음 POST 진행, 잘못된 2xx/3xx/4xx, SQLite busy/커밋 실패·D 전후 판정과 커밋 시각 구분·WAL 포함 재시작. 템플릿 배포 변경 뒤에도 기존 요청/지문 유지 |
| 의존 장애 | 알림 DB·대역 프로세스/원장·Kafka 장애를 각각 분리. 이미 적재한 전달은 Kafka 장애 중에도 진행하고 외부 장애가 정상 Inbox를 막지 않음 |
| 보류/보존 | malformed/업무 충돌의 원본/DLT/파티션 보류, 알림·결제 명령 DLT의 실제 전송·메타데이터, 토픽 ID 변경·retention gap 안전 중단 |
| 제품·재현 | 관련 Gradle 검사·제품 JAR/이미지·Compose·Windows 제품 JAR·전체 down/up 원장 보존·제어/검증 코드 격리·기존 관련 회귀 |

단위 테스트의 예외 주입만으로 실제 유실·프로세스 종료·다중 JVM을 대체하지 않는다. 격리 제어/프록시와 검증 JAR로 경계별 중단을 재현하고 서비스 DB·대역 원장·소비 위치를 함께 보존한다. 바뀌지 않은 016 검증은 영향 분석 후 유효 근거를 재사용하며 새 실행과 구분한다. 11월 30일 설계 검토를 실행 근거로 세지 않는다. 실제 구현 검증·보완 실행·한계는 [결과](../017-notification-domain.md#final-results)에서 관리한다.

결과 문서의 직접 테스트는 PowerShell 기준 준비 사항·작업 디렉터리·복사 가능한 기동/명시 소비 활성화·정상 네 종류·실패/중복/기한·실제 유실·원장 대사·종료/원복을 제공한다. 사용자 업무는 기존 Gateway API로 재현하고, 충돌 메시지/장애 제어는 격리 도구에서만 수행한다. 아직 만들지 않은 스크립트의 명령을 검증된 절차로 안내하지 않는다.

외부 HTTP 경계가 추가되므로 정상 접수/전달과 응답 유실/기한 뒤 복구의 Mermaid 시퀀스를 결과 문서에 포함한다. 관련 설명 문서는 기본 개요·현재 역할·실제 적용 예시·소스/결과 링크로 작성한다. 필수 검증·여섯 Step·결과/직접 테스트/설명/인계를 마쳐야 로컬 완료다. 원격 PR·CI 성공과는 구분하며 PR/push 후 CI 완료 대기·반복 조회는 하지 않는다.

[017 구현 결과](../017-notification-domain.md) · [구현 로드맵과 잔여 범위](roadmap.md#mvp-status) · [구현 목록](../README.md) · [현재 인계](../../handoff.md)
