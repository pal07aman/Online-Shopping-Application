# Online Shopping Application

A microservices-based e-commerce backend built with **Spring Boot 3** and **Spring Cloud**, demonstrating service discovery, an API gateway with OAuth2, synchronous inter-service calls with circuit breaking, event-driven messaging, distributed tracing, and metrics.

---

## Architecture

```
                       ┌──────────┐
                       │ Keycloak │  issues JWTs
                       └────┬─────┘
                            │
   client ──── JWT ───►┌────▼────────┐        ┌──────────────────┐
                       │ API Gateway │◄──────►│ Discovery Server │
                       │   :8181     │ lookup │  (Eureka) :8761  │
                       └──┬───────┬──┘        └────────▲─────────┘
                          │       │                    │ register
              /api/product│       │/api/order          │
                          ▼       ▼                    │
              ┌───────────────┐  ┌──────────────┐      │
              │ product-svc   │  │  order-svc   │──────┤
              └───────┬───────┘  └───┬──────┬───┘      │
                      │              │      │          │
                   ┌──▼───┐   WebClient   Kafka        │
                   │Mongo │    (lb://)      │          │
                   └──────┘          │      ▼          │
                                     │  ┌────────────────────┐
                          ┌──────────▼─┐ │ notification-svc  │──┤
                          │inventory-svc│└────────────────────┘
                          └──────┬──────┘
                                 ▼
                            ┌──────────┐
                            │ Postgres │
                            └──────────┘

   Observability: all services ──► Zipkin (traces) + Prometheus ──► Grafana
```

### Services

| Service | Port (local / docker) | Responsibility | Data store |
|---|---|---|---|
| `discovery-server` | 8761 | Eureka service registry, HTTP Basic protected | — |
| `api-gateway` | 8181 / 8080 | Routing, JWT validation via Keycloak | — |
| `product-service` | random / 8080 | Product catalog | MongoDB |
| `order-service` | 8081 / 8080 | Places orders, checks stock, emits events | Postgres (JPA) |
| `inventory-service` | random / 8080 | Stock lookup by SKU | Postgres (JPA) |
| `notification-service` | random / 8080 | Consumes `notificationTopic` | — |

### Key patterns demonstrated

- **Service discovery** — every service self-registers with Eureka; `order-service` reaches `inventory-service` through a `@LoadBalanced WebClient` using the logical address `lb://inventory-service`.
- **Atomic stock reservation** — `POST /api/inventory/reserve` checks and decrements stock in one transaction, locking the affected rows with `SELECT ... FOR UPDATE` (always in sorted SKU order, so concurrent reservations cannot deadlock). Reservations are all-or-nothing. If the order fails to persist afterwards, `order-service` calls the compensating `/api/inventory/release`. Verified: 20 simultaneous orders of 10 units against 100 in stock yield exactly 10 × `201`, 10 × `409`, and a final quantity of exactly 0 — no overselling.
- **Resilience** — order placement is wrapped in Resilience4j `@CircuitBreaker`, `@TimeLimiter` (3s), and `@Retry` (3 attempts). `inventory-service` deliberately sleeps 1s on the read-only `GET /api/inventory` endpoint to make the behaviour observable; the order path is not delayed. Business outcomes (out of stock) are excluded via `ignoreExceptions` so they don't trip the breaker, and the fallback returns `503`, never a success status.
- **Input validation** — Bean Validation on the request DTOs, with a `@RestControllerAdvice` turning constraint violations into `400` responses that name the offending fields.
- **Idempotent retries** — `POST /api/order` accepts an `Idempotency-Key` header, used as both the order number and the reservation key. Replaying a key returns the original outcome without taking stock or writing an order twice; unique constraints on both `t_orders.order_number` and `t_reservation.reservation_key` make the database, not the application, the guarantee. Verified: 10 concurrent requests sharing one key yield 10 × `201`, one decrement, one order row.
- **Event-driven messaging** — a successful order publishes an `OrderPlacedEvent` to Kafka, consumed by `notification-service`. Cross-service type mapping is handled by `spring.json.type.mapping`.
- **Distributed tracing** — Micrometer Tracing + Brave export spans to Zipkin, including a manual `InventoryServiceLookUp` span.
- **Metrics** — each service exposes `/actuator/prometheus`; Prometheus scrapes and Grafana visualises.

---

## Prerequisites

- **JDK 17+** (see the JDK note under *Building*)
- **Maven 3.8+**
- **A container runtime** — Docker Desktop, OrbStack, colima, or Rancher Desktop

The stack runs about 15 containers, so give the runtime at least **6 CPUs and 8 GB of RAM**. On macOS with colima:

```bash
brew install colima docker docker-compose
mkdir -p ~/.docker/cli-plugins
ln -sf /opt/homebrew/lib/docker/cli-plugins/docker-compose ~/.docker/cli-plugins/docker-compose
colima start --cpu 6 --memory 10 --disk 60 --vm-type=vz --vz-rosetta
```

---

## Quick start

```bash
# 1. Build all modules and create local Docker images (via Jib)
mvn clean package -DskipTests

# 2. Start everything
docker compose up -d

# 3. Wait for services to become healthy
docker compose ps

# 4. Verify the whole flow end to end
./scripts/smoke-test.sh
```

Expected result: **38 passed, 0 failed**.

First boot takes a couple of minutes — Compose health gates hold each service back until its dependencies are actually ready.

`smoke-test.sh` runs 38 assertions across the whole system: Keycloak token issuance, gateway authentication, the product catalogue, input validation, atomic stock reservation, concurrent ordering without overselling, idempotent retries, the Kafka event reaching `notification-service`, Prometheus targets, Zipkin cross-service traces, and circuit-breaker fallback. It is idempotent — it resets stock as it goes, so it can be run repeatedly.

Pass `--quick` to skip the resilience section, which stops and restarts `inventory-service` and adds about a minute.

### Configuration

Every credential has a working local-development default, so the quick start needs no setup. To override any of them, copy [`.env.example`](.env.example) to `.env` — Compose reads it automatically, and `.env` is gitignored.

```bash
cp .env.example .env
```

The defaults are intentionally weak and are committed on purpose. Nothing in this repository is a secret; set real values before running it anywhere but your own machine.

### Endpoints

| What | URL | Credentials |
|---|---|---|
| API Gateway | http://localhost:8181 | JWT bearer token |
| Eureka dashboard | http://localhost:8761 | `eureka` / `password` (browser prompt) |
| Keycloak admin | http://localhost:8080 | `admin` / `admin` |
| Zipkin | http://localhost:9411 | — |
| Prometheus | http://localhost:9090 | — |
| Grafana | http://localhost:3000 | `admin` / `password` |

---

## Authentication

The realm `spring-boot-microservices-realm` is imported automatically from [`realms/realm-export.json`](realms/realm-export.json) on Keycloak's first boot. It defines:

- a confidential client `spring-cloud-client` (secret `SEcTLPFvtLLnZfSSNlIiFNJhSDPGXeSU`) with the **client-credentials** and **password** grants enabled
- a test user `testuser` / `password`

```bash
# Client-credentials grant (machine-to-machine)
TOKEN=$(curl -s -X POST \
  'http://localhost:8080/realms/spring-boot-microservices-realm/protocol/openid-connect/token' \
  -d 'grant_type=client_credentials' \
  -d 'client_id=spring-cloud-client' \
  -d 'client_secret=SEcTLPFvtLLnZfSSNlIiFNJhSDPGXeSU' | jq -r .access_token)
```

> **Eureka dashboard.** It is protected with HTTP Basic, so browse to `http://localhost:8761` and enter the credentials in the dialog. Do not put them in the URL (`http://eureka:password@localhost:8761`) — Chrome and Safari block or strip inline credentials.

> **Grafana password.** `GF_SECURITY_ADMIN_PASSWORD` only seeds the password when Grafana initialises a *new* database. This repository ships a committed `grafana/grafana.db` and bind-mounts it, so the password stored in that file wins and the environment variable is ignored. If the login is rejected, reset it (this keeps the datasource and dashboard):
>
> ```bash
> docker exec grafana grafana cli --homepath /usr/share/grafana \
>   admin reset-admin-password password
> ```
>
> `scripts/demo-reset.sh` checks this and repairs it automatically.

> **Note on the `iss` claim.** Keycloak's public URL is pinned to `http://localhost:8080` (`KC_HOSTNAME_URL`) so tokens carry the same issuer whether requested from the host or from inside the Docker network. The gateway validates `iss` against that URL while fetching signing keys over the Docker network via `jwk-set-uri`. Changing one without the other will cause every request to fail with `401`.

---

## API usage

**Create a product**

```bash
curl -X POST http://localhost:8181/api/product \
  -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"name":"iPhone 13","description":"iPhone 13","price":140000}'
```

**List products**

```bash
curl http://localhost:8181/api/product -H "Authorization: Bearer $TOKEN"
```

**Place an order** — inventory is seeded with `iphone_13` (qty 100) and `iphone_14` (qty 0).

```bash
# 201 Created
curl -X POST http://localhost:8181/api/order \
  -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"orderLineItemsDtoList":[{"skuCode":"iphone_13","price":140000,"quantity":1}]}'

# 409 Conflict - {"error":"Out of stock","message":"Not in stock: iphone_14"}
curl -X POST http://localhost:8181/api/order \
  -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"orderLineItemsDtoList":[{"skuCode":"iphone_14","price":140000,"quantity":1}]}'
```

**Retry the same order safely** — pass an `Idempotency-Key`. Replaying it returns the original outcome instead of placing a second order or taking stock twice.

```bash
KEY=$(uuidgen)
for i in 1 2 3; do
  curl -s -X POST http://localhost:8181/api/order \
    -H "Authorization: Bearer $TOKEN" \
    -H "Idempotency-Key: $KEY" \
    -H 'Content-Type: application/json' \
    -d '{"orderLineItemsDtoList":[{"skuCode":"iphone_13","price":140000,"quantity":10}]}'
done
# three 201s, but stock drops by 10 once and exactly one order row is written
```

---

## Running locally (without containerising the services)

Start the backing infrastructure in Docker, then run each module on the host. **Order matters** — `discovery-server` must be up first.

```bash
docker compose up -d mongo postgres-order postgres-inventory broker zookeeper keycloak zipkin

mvn -pl discovery-server      spring-boot:run
mvn -pl api-gateway           spring-boot:run
mvn -pl product-service       spring-boot:run
mvn -pl inventory-service     spring-boot:run
mvn -pl order-service         spring-boot:run
mvn -pl notification-service  spring-boot:run
```

The local profiles point at the ports Compose publishes: Postgres on **5431** (order) and **5432** (inventory), MongoDB on 27017, Kafka on 9092.

---

## Building

```bash
mvn clean compile -DskipTests    # compile all modules
mvn clean package -DskipTests    # build jars + Docker images via Jib
mvn verify                       # run all tests
```

### Tests

| Layer | Where | Needs |
|---|---|---|
| Unit (Mockito) | `InventoryServiceTest`, `OrderServiceTest`, `OrderProcessorTest` | nothing — run in under a second |
| Integration (Testcontainers + MockMvc) | `ProductServiceApplicationTests` | a Docker daemon |
| Context smoke | `OrderServiceApplicationTests`, `InventoryServiceApplicationTests` | the Compose infrastructure running (Postgres, Eureka, Kafka) |
| End to end | `scripts/smoke-test.sh` (38 assertions) | the full Compose stack |

The unit tests pin down the business rules: all-or-nothing reservation, summing duplicate SKU lines, sorted lock order, idempotent replay, compensation (release) when persisting an order fails, and the fallback's split between `409` (out of stock) and `503` (outage). Behaviour that only exists at runtime — row locking under real concurrency, Resilience4j retries and the circuit breaker, Kafka delivery, trace propagation — is covered by `smoke-test.sh`.

Run just the fast unit tests with:

```bash
mvn test -pl order-service,inventory-service -Dtest='*ServiceTest,*ProcessorTest' -Dsurefire.failIfNoSpecifiedTests=false
```

Testcontainers is pinned to **1.21.4**: earlier versions request Docker API 1.32, which Docker Engine 29+ rejects (`client version 1.32 is too old`).

### JDK note

The build pins bytecode to Java 17 but runs on newer JDKs too. Two things make that work, and both are easy to trip over:

1. **Lombok is overridden to 1.18.38** (`<lombok.version>` in the root `pom.xml`). Spring Boot 3.0.5 manages 1.18.26, which does not support JDK 22+.
2. **The annotation processor path is declared explicitly** in `maven-compiler-plugin`. Since **JDK 23**, javac no longer runs annotation processors discovered on the classpath, so without this Lombok silently generates nothing and every `@Data` / `@Builder` / `@Slf4j` member fails to resolve.

If you see `cannot find symbol: method builder()` or `cannot find symbol: variable log`, one of those two is missing.

### Image architecture note

The originally pinned `mysql:5.7`, `mongo:4.4`, and `cp-kafka:7.0.1` images have no `linux/arm64` build and cannot run natively on Apple Silicon. Compose now uses `postgres:16-alpine`, `mongo:7`, `cp-kafka:7.6.1`, and `keycloak:24`, all multi-arch.

Jib builds `linux/arm64` images by default. For an x86 host or registry:

```bash
mvn clean package -DskipTests -Djib.platform.architecture=amd64
```

### Tracing note

`management.zipkin.tracing.endpoint` must include the full path — `http://zipkin:9411/api/v2/spans`, not just `http://zipkin:9411`. Pointing it at the host root makes Zipkin answer with a `302` and every span is silently discarded, with nothing logged.

---

## Known limitations

Deliberate simplifications and work still outstanding:

- **Eureka clients do not always recover from eviction.** If an instance's lease expires, the client can keep renewing a lease the server has forgotten (`Not Found (Renew)`) instead of re-registering, because it fails to parse the 404 body. The service then looks healthy while every call through the gateway returns `503`. `scripts/demo-reset.sh` detects this and restarts the affected containers.
- **`inventory-service` sleeps 1s** on the read-only `GET /api/inventory` endpoint on purpose, to make circuit-breaker behaviour observable. The order path is unaffected.
- **`GET /api/product` is unpaginated** and returns the entire catalogue.
- **No authorization below the gateway.** The downstream services have no Spring Security, so anyone with network access to them bypasses JWT entirely. Compose also publishes every database port to the host.
- **Credentials are committed in plaintext**, including the Keycloak client secret. Fine for local development; move them to environment variables or Docker secrets before deploying anywhere real.
- **`mongo-data/` and `grafana/grafana.db` are still tracked in git** from earlier commits. They are now in `.gitignore`, but removing them from the index (`git rm -r --cached`) is a separate step.
- **No controller-level or repository-level tests for `order-service` / `inventory-service`.** Their business logic is unit tested, and the HTTP and database behaviour is covered end to end by `smoke-test.sh`, but there are no `@WebMvcTest` slices or Testcontainers-backed Postgres tests, and their `contextLoads()` tests still need the Compose infrastructure running.

---

## Tech stack

Spring Boot 3.0.5 · Spring Cloud 2022.0.1 · Spring Cloud Gateway · Netflix Eureka · Spring Data JPA · Spring Data MongoDB · Spring Kafka · Resilience4j · Keycloak · PostgreSQL · MongoDB · Apache Kafka · Micrometer Tracing · Zipkin · Prometheus · Grafana · Lombok · Testcontainers · Jib · Docker Compose
