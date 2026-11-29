# Ecom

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

## Design decisions and trade-offs

- **Synchronous calls with careful failure handling, not events.** The order service calls product, inventory and payment through OpenFeign clients, each with its own mutual-TLS and timeout configuration, and handles every outcome explicitly. It is easier to follow and test than a saga over a message broker; the cost is that a slow payment provider holds the request. An outbox with events would be the next step at scale.
- **Authorise, then capture.** Money is only captured once stock is reserved, so most failures can be undone by voiding an authorisation instead of refunding a charge.
- **Never guess after a timeout.** Releasing stock or refunding after a timeout could oversell or refund a payment that never happened; the order is left for reconciliation instead.
- **JWT checked at every hop.** The gateway rejects bad tokens early, but each service validates again, so a request that bypasses the gateway is still refused.

## Running it locally

The services need Java 25, MySQL, TLS keystores and truststores for mutual TLS, and the environment variables used in `config-repo/` (database credentials, keystore paths and passwords, the JWT key path, service URLs). Start order: `discovery-server`, `config-server`, then the four services, then `api-gateway`. Each service runs with `./mvnw spring-boot:run` from its folder.

The config server (`http://localhost:8000/config-server`) reads a separate configuration repository over SSH, with the key in `CONFIG_SERVER_GIT_PRIVATE_KEY`; `config-repo/` in this repository holds the same files.

Manual end-to-end checks are shell scripts: `test-full-system-e2e.sh` at the root for the whole system, and one per service (`user-service/test-auth.sh`, `order-service/test-order-service.sh`, ...). They read the test accounts' credentials from environment variables.

## Tests

| Service | Tests |
|---|---|
| `identity-service` | about 140: unit, repository, security, and controller integration tests with Testcontainers (MySQL, Redis) |
| other services | the generated context-load test only |

The order and payment logic has no automated tests yet.

## Status and roadmap

- `identity-service` is the earlier standalone authentication service (port 8081, Redis refresh tokens). It does not register with Eureka and the gateway does not route to it; `user-service` now does authentication.
- Next: Docker Compose with generated development certificates, so the whole system starts with one command; automated tests for the order flow (each payment outcome) and the inventory reservations; CI; database migrations with Flyway instead of `ddl-auto=update`; splitting the largest service classes.

## Licence

No licence has been chosen yet.
