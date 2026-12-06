# 로컬 Compose 인프라 (실제 실행 구성)

2026-12-06 KST · 기준 [compose.yml](../../../compose.yml), [020 포트 덮어쓰기](../../../infrastructure/verification/compose-020.yml). 단일 호스트·단일 Kafka 브로커·Docker Compose 구성이며 서버 배포나 HA 구성은 없다.

<a id="topology"></a>

## 구성·포트·볼륨

[SVG](local-compose.svg) · [원본](local-compose.mmd)

![로컬 Compose 구성](local-compose.svg)

- 서비스 17개: 상시 16개 + 일회성 `kafka-init`(토픽 6개 생성 후 `Exited (0)`, `up --wait` 직후엔 아직 실행 중일 수 있음).
- 네트워크: 별도 정의 없이 Compose 기본 네트워크 하나(일반 `group-purchase_default`, 020은 `group-purchase-020-<run>_default`). 컨테이너끼리는 서비스 이름과 **컨테이너 포트**로 통신한다(예: `kafka:19092`, `postgres:5432`).
- 모든 호스트 포트는 `127.0.0.1`에만 연다.

<a id="ports"></a>

| 서비스 | 컨테이너 포트 | 일반 호스트 포트 | 020 run 호스트 포트 |
|---|---|---|---|
| api-gateway (공개 업무) | 8000 | 8000 | 20000 |
| api-gateway (관리: health·metrics) | 9000 | 열지 않음 | 20900 |
| config-server | 8888 | 8888 | 20888 |
| eureka-server | 8761 | 8761 | 20761 |
| member-service | 8081 | 8081 | 20081 |
| group-purchase-service | 8080 | 8080 | 20080 |
| payment-service | 8083 | `PAYMENT_PORT` 기본 8083 | 20083 |
| notification-service | 8084 | `NOTIFICATION_PORT` 기본 8084 | 20084 |
| pg-mock | 8082 | `PG_MOCK_PORT` 기본 8082 | 20082 |
| notification-mock | 8085 | `NOTIFICATION_MOCK_PORT` 기본 8085 | 20085 |
| postgres | 5432 | `POSTGRES_PORT` 기본 5432 | 20432 |
| pg-mock-postgres | 5432 | `PG_MOCK_POSTGRES_PORT` 기본 55433 | 20433 |
| kafka (HOST 리스너) | 9092 (내부 INTERNAL 19092, CONTROLLER 9093은 미공개) | `KAFKA_PORT` 기본 9092 | 20092 (advertised도 `localhost:20092`) |
| prometheus | 9090 | 9090 | 20990 |
| alertmanager | 9093 | 9093 | 20993 |
| grafana | 3000 | 3000 | 20300 |
| operations-alert-receiver | 8090 | 8090 | 20090 |

<a id="volumes"></a>

named volume 8개는 `docker compose down`으로 지워지지 않는다(`down -v`·prune은 원장 손실이므로 쓰지 않는다, [데이터 보존](../../runbook.md#data-policy)).

| 볼륨 | 마운트 | 내용 |
|---|---|---|
| `postgres-data` | postgres `/var/lib/postgresql` | 업무 DB 4개 |
| `pg-mock-postgres-data` | pg-mock-postgres | PG 원장 |
| `kafka-data` | kafka `/var/lib/kafka/data` | 토픽 로그·topic ID·consumer offset |
| `notification-ledger` | notification-mock `/data` | 업무 알림 수신 SQLite |
| `operations-alert-ledger` | operations-alert-receiver `/data` | 운영 알림 SQLite |
| `prometheus-data` | prometheus `/prometheus` | TSDB(7일 · 2GB 보존) |
| `alertmanager-data` | alertmanager `/alertmanager` | 경보 상태 |
| `grafana-data` | grafana `/var/lib/grafana` | Grafana 상태 |

<a id="secrets"></a>

secret은 `./secrets/*` 파일을 Compose secret으로 `/run/secrets/`에 마운트한다([생성 스크립트](../../../scripts/prepare-local-secrets.ps1)). Spring 앱은 `target`으로 속성 이름(`spring.datasource.password`, `app.auth.internal-credential` 등)을 지정해 `configtree`로 읽는다. 각 앱은 자기 DB 비밀번호·자기 내부 credential·자기 scrape credential만 받고, Gateway만 네 업무 서비스의 내부 credential을 받는다. postgres 컨테이너는 초기화를 위해 서비스 DB 비밀번호 4개를 받는다. 설정 원본은 `./config-repo`(읽기 전용 bind), 관측·Kafka·DB 초기화 파일은 `infrastructure/` 아래를 읽기 전용으로 마운트한다.

<a id="startup"></a>

## 기동 의존성

[SVG](compose-startup.svg) · [원본](compose-startup.mmd)

![Compose 기동 의존성](compose-startup.svg)

- 모든 `depends_on`은 `condition: service_healthy`다. 업무 서비스 4개는 postgres·config-server·eureka-server, Gateway는 config-server·eureka-server, eureka-server는 config-server, pg-mock은 pg-mock-postgres, kafka-init은 kafka가 healthy일 때 시작한다.
- 업무 서비스는 Kafka를 `depends_on`으로 기다리지 않는다. 소비는 기본 비활성이고 Outbox는 Kafka 장애 동안 DB에 쌓였다가 복구 후 발행한다([020 B 장애 재현](../../implementation/020-full-system-verification.md#final-evaluation)).
- 이 조건은 **시작 순서**만 정한다. 실행 중 의존 대상이 멈췄을 때의 동작은 각 단계 검증 결과가 소유한다.

<a id="observation-path"></a>

## 직접 scrape·독립 운영 알림 경로

Prometheus는 같은 네트워크의 서비스 이름으로 각 앱을 직접 수집한다(Gateway는 관리 포트 9000). 운영 알림은 Alertmanager가 `http://operations-alert-receiver:8090/alerts`로 웹훅을 보내 별도 SQLite에 저장한다. 그림은 [시스템 구조 ③](../sa/system-architecture.md#observability).

[산출물 안내](../README.md) · [실행·재현 안내](../../runbook.md) · [CI 안내](../../ci.md)
