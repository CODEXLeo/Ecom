# Ecom

[![CI](https://github.com/CODEXLeo/Ecom/actions/workflows/ci.yml/badge.svg)](https://github.com/CODEXLeo/Ecom/actions/workflows/ci.yml)

**An e-commerce backend as Spring Boot microservices, built around one hard problem: taking an order and a payment across services without double charging, overselling, or losing track of money when a call times out.**

Java 25 · Spring Boot 4.1 · Spring Cloud 2025.1 (Gateway, Eureka, Config Server, OpenFeign) · Spring Security (OAuth2 resource server, RS256 JWT) · MySQL · mutual TLS between services

## What is interesting here

- **Order and payment as a careful sequence, not a single call.** Placing an order reserves stock, records the order, authorises the payment, captures it, then commits the stock. Each step is idempotent, and each failure is handled by what is actually known about it (see [the order flow](#the-order-flow)).
- **A timeout is an unknown, not a failure.** If the payment call times out, the payment may still have gone through. The order service then does **not** release the stock or refund blindly; it keeps the order for reconciliation. Only a *known* payment failure releases the reservation.
- **Idempotency keys end to end.** A client retrying `POST /api/v1/orders` with the same `Idempotency-Key` gets the original result instead of a second order; the order service passes derived keys on to inventory and payment calls, so its own retries are safe too.
- **Stock reservations that expire.** Inventory is reserved (`RESERVED`), then `COMMITTED` or `RELEASED`; a scheduled job marks abandoned reservations `EXPIRED`, so a crashed order cannot hold stock forever.
- **Zero-trust between services.** Users authenticate with RS256-signed JWTs in `__Host-` cookies, checked at the gateway and again by every service as an OAuth2 resource server. Service-to-service calls use **mutual TLS**: each service presents a client certificate, and internal endpoints (stock reservation, payment authorisation) accept only those.
- **Configuration as code.** A Spring Cloud Config Server serves per-service, per-profile properties (`local`, `dev`, `prod`); every secret is an environment variable, none is in the repository.

## Architecture

```mermaid
flowchart LR
    client([Client]) -->|HTTPS, JWT cookie| gw[API Gateway :8442]
    gw --> user[user-service :8443<br/>auth, accounts, admin]
    gw --> product[product-service :8444<br/>catalogue, inventory]
    gw --> order[order-service :8445<br/>orders]
    gw --> payment[payment-service :8446<br/>payments, mock provider]
    order -->|OpenFeign, mTLS| product
    order -->|OpenFeign, mTLS| payment
    user & product & order & payment --> db[(MySQL)]
    gw & user & product & order & payment -.register.-> eureka[discovery-server :8761<br/>Eureka]
    gw & user & product & order & payment -.config.-> config[config-server :8000]
```

| Service | Port | Responsibility |
|---|---|---|
| `api-gateway` | 8442 | Routing (`/api/v1/auth`, `users`, `admin`, `products`, `orders`, `payments`) and the first JWT check |
| `user-service` | 8443 | Registration, login, refresh and logout, account lockout after failed logins, session revocation, admin user management; issues RS256 JWTs |
| `product-service` | 8444 | Product catalogue, stock levels, stock reservations (reserve, commit, release, expire) |
| `order-service` | 8445 | Order placement and cancellation; coordinates inventory and payment |
| `payment-service` | 8446 | Payment authorise, capture, void, refund against a provider interface; a mock provider stands in for a real gateway |
| `discovery-server` | 8761 | Eureka service registry |
| `config-server` | 8000 | Spring Cloud Config, serving the properties in `config-repo/` |

Payment methods: card, UPI, net banking, wallet and cash on delivery (COD skips the payment service).

## The order flow

```mermaid
sequenceDiagram
    participant C as Client
    participant O as order-service
    participant P as product-service
    participant Pay as payment-service
    C->>O: POST /api/v1/orders (Idempotency-Key)
    O->>O: same key seen before? return the stored result
    O->>P: reserve stock (derived key)
    O->>O: save order as PLACED
    alt cash on delivery
        O->>P: commit reservation
        O->>O: order CONFIRMED
    else online payment
        O->>Pay: authorise (derived key)
        alt known failure
            O->>O: payment FAILED, order CANCELLED
            O->>P: release reservation
            O-->>C: payment failed
        else timeout or unknown outcome
            O-->>C: outcome unknown, kept for reconciliation (stock NOT released)
        end
        O->>Pay: capture
        O->>P: commit reservation
        alt commit fails after capture
            O->>Pay: refund attempt
            O-->>C: needs reconciliation
        end
        O->>O: order CONFIRMED
    end
```

Order states: `PENDING`, `PLACED`, `CONFIRMED`, `PROCESSING`, `SHIPPED`, `DELIVERED`, `CANCELLED`. Payment states: `NOT_REQUIRED`, `PENDING`, `AUTHORIZED`, `CAPTURED`, `FAILED`, `VOIDED`, `REFUNDED`. Reservation states: `RESERVED`, `COMMITTED`, `RELEASED`, `EXPIRED`.

In the code, `OrderServiceImpl` holds this sequence and the decision at each outcome; the mechanics are in `InventoryCoordinator` (reserve, commit, release), `PaymentCoordinator` (authorize, capture, refund, void), `OrderTransactions` (each database change in its own short transaction, so no row lock is held across a network call) and `OrderRecovery` (resuming an order that a retry finds part-way).

## Design decisions and trade-offs

- **Synchronous calls with careful failure handling, not events.** The order service calls product, inventory and payment through OpenFeign clients, each with its own mutual-TLS and timeout configuration, and handles every outcome explicitly. It is easier to follow and test than a saga over a message broker; the cost is that a slow payment provider holds the request. An outbox with events would be the next step at scale.
- **Authorise, then capture.** Money is only captured once stock is reserved, so most failures can be undone by voiding an authorisation instead of refunding a charge.
- **Never guess after a timeout.** Releasing stock or refunding after a timeout could oversell or refund a payment that never happened; the order is left for reconciliation instead.
- **JWT checked at every hop.** The gateway rejects bad tokens early, but each service validates again, so a request that bypasses the gateway is still refused.
- **Flyway owns the schema; Hibernate only checks it.** Each service with a database has versioned migrations in `src/main/resources/db/migration` (`V1__init.sql` is the schema the entities need). Hibernate runs with `ddl-auto=validate`, so an entity that no longer matches the tables stops the service at startup instead of drifting silently. CI applies the migrations to an empty database on every push. A schema change is a new `V2__...` file, never an edit to an applied one.

## Running it locally

With Docker Desktop (give it at least 6 GB of memory: seven JVMs and MySQL):

```bash
cp .env.example .env        # development passwords and the test accounts
docker compose up --build   # the first build downloads Maven dependencies and takes several minutes
```

In a second terminal, once the services are up:

```bash
docker/smoke-test.sh        # waits for the gateway, registers the test user, runs the full end-to-end test
```

The gateway is at `https://localhost:8442`; Eureka's dashboard at `http://localhost:8761`. The system uses a development certificate authority generated on first start, so clients must trust it or skip verification (`curl -k`).

What `docker compose up` does:

- **certs**: a one-off container generates a development certificate authority, one certificate per service (CN = service name, valid for the container name and `localhost`), a truststore and the RS256 key pair for JWTs, into a Docker volume. `docker compose down -v` removes them, and the database, for a clean start.
- **mysql**: one MySQL 8.4 server with a database per service. Each service creates its own tables with Flyway when it starts.
- **config-server**: serves the files in `config-repo/` (Spring Cloud Config's `native` mode) instead of the separate configuration repository it reads over SSH outside Docker.
- **discovery-server**, then the four services with the `dev` profile, then **api-gateway**. Every JVM trusts the development CA, as `mkcert -install` does on a developer machine.

`identity-service` is not part of the compose setup (see [Status](#status-and-roadmap)).

Without Docker, each service runs with `./mvnw spring-boot:run` from its folder, given MySQL, TLS keystores and the environment variables listed in `config-repo/`; the config server then reads the separate configuration repository over SSH, with the key in `CONFIG_SERVER_GIT_PRIVATE_KEY`.

Manual end-to-end checks are shell scripts: `test-full-system-e2e.sh` at the root for the whole system, and one per service (`user-service/test-auth.sh`, `order-service/test-order-service.sh`, ...). They read the test accounts' credentials from environment variables.

## Tests

| Service | Tests |
|---|---|
| `identity-service` | 135: unit, repository, security, and controller integration tests with Testcontainers (MySQL, Redis) |
| `order-service` | 11 unit tests for the checkout flow in `OrderServiceImplTest`, one per payment and inventory outcome (see below), and `TimeoutOrderingTest`, which guards a timing rule between order and product service |
| `payment-service` | 96: `PaymentStateMachineImplTest` checks all 36 (from, to) status pairs against an independently written table (76 cases); `PaymentServiceImplTest` has 20 tests for authorize, capture, void, refund and lookup (see below) |
| other services | none yet; their startup is covered by the end-to-end run below |

`OrderServiceImplTest` mocks only the product, inventory and payment clients and the idempotency store. Everything else is real: the coordinators the service delegates to, the `Order` entity, the mapper and the JSON mapper, with the repository as an in-memory map, so every state change goes through the real entity rules. Each test checks the final order state, which compensations ran, which must not run, and whether the idempotency key was completed:

- COD; online payment success; replay of a completed key
- payment declined (order cancelled, stock released); reservation rejected for a later item (earlier reservations released)
- authorization timeout and capture timeout (outcome unknown, so nothing is cancelled, released or refunded); retry after an authorization timeout (the same order is resumed with the same payment key, with no second reservation; in the running system this happens once the first attempt's idempotency record expires after 5 minutes, and a retry before that gets 409); retry after the stock reservations have already expired (captured, then refunded, order flagged for reconciliation)
- stock commit failing after capture (refund attempted, reconciliation error), including when the refund also fails

`TimeoutOrderingTest` reads `config-repo` and fails the build unless a failed attempt's idempotency record (`idempotency.record-ttl`, 5 minutes) expires before a stock reservation (`inventory.reservation.duration`, 10 minutes). The other way round, every retry after a payment timeout would find its stock already returned and end in a refund; that was the configuration until the test was written.

To check that the tests catch real mistakes, three deliberate bugs were put into the service in turn: compensating on an unknown outcome, skipping the stock release on a decline, and skipping the refund. Each one made the matching tests fail.

`PaymentServiceImplTest` mocks only the payment provider. The payments table is an in-memory map, and the idempotency store is an in-memory fake with the same rules as `IdempotencyServiceImpl` (same key and request replays, same key with a different request conflicts, an unfinished attempt blocks until it expires). The entity, state machine, mapper, JSON mapper and request hashing are real. The tests cover:

- authorize: success; replay without a second provider call; same key with a different amount (conflict); a second request while the first is unfinished; a known decline (FAILED, replayed); a provider timeout (payment stays `PENDING`, key left unfinished); retry after a timeout (same payment, same provider key); provider success without a payment ID (not trusted); one payment per order; COD, zero amount and bad keys refused before anything is stored
- capture, void and refund from the right states; a capture replay reaches the provider once; a provider rejection is stored as 502 and replayed; capture of a never-authorized payment is refused before the provider
- lookup: another user's payment is "not found"

The same planted-bug check was run here. Switching off idempotency replay made the two capture replay tests fail, but every authorize test still passed: the payment ID is derived from user and key, so an existing payment is returned without calling the provider, and the entity refuses to capture twice. Not storing a provider rejection, and trusting a provider success without a payment ID, each made the matching test fail. The first state-machine test also found a latent bug: the transition table was built with `Map.copyOf`, whose `get(null)` throws, so the method's own null check could never run. A payment's status is `NOT NULL` in the database, so it could not happen in practice; the method now returns `false` for a null status, and a test pins it.

The inventory side in product-service has no unit tests yet.

End to end: `docker/smoke-test.sh` starts from an empty database and runs `test-full-system-e2e.sh` through the gateway: 32 checks, covering login and gateway cookies, role boundaries, a full checkout (order `CONFIRMED`, payment `CAPTURED`, stock reduced), idempotent replay and key conflict, internal APIs blocked at the gateway, and order lifecycle rules. All 32 pass against the Docker setup (2026-11-29).

CI (`.github/workflows/ci.yml`) runs on every push and pull request. It builds and tests each service with JDK 25, then starts the whole system with `docker compose` on the runner and runs the same 32-check end-to-end test.

## Status and roadmap

- `identity-service` is the earlier standalone authentication service (port 8081, Redis refresh tokens). It does not register with Eureka and the gateway does not route to it; `user-service` now does authentication.
- Next: tests for the inventory reservations and a Testcontainers integration test for the order flow; then splitting `PaymentServiceImpl` (about 1,200 lines), now that tests protect it as they protect the order flow.

## Licence

MIT, see [LICENSE](LICENSE).
