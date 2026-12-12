# Presenting Ecom

## The 30-second version

> I built an e-commerce backend as Spring Boot microservices, around one hard problem: taking an order and a payment across services without double charging, overselling, or losing track of money when a call times out. The order service runs the checkout as a sequence: reserve stock, save the order, authorize the payment, capture it, commit the stock. Each step uses an idempotency key, and each failure is handled by what is actually known about it. A declined card releases the stock; a payment timeout does not, because the customer may have been charged. The whole system starts with one `docker compose up`, and CI runs it from an empty database on every push: 32 end-to-end checks through the gateway, plus unit tests that pin every payment and stock outcome.

## The two-minute version

1. **Problem.** A checkout touches three services: product (stock), payment and order. There is no shared transaction, and any call can fail or time out. A naive version double charges on a retry, oversells when two orders race, or releases stock for an order that was actually paid.
2. **Approach.** Authorize, then capture. Stock is reserved first, the payment is captured only after that, and the stock is committed last. Every call carries an idempotency key derived from the order, so a retry repeats the same operation instead of a new one.
3. **The rule that shapes everything.** A *known* failure is undone; an *unknown* outcome is not. A decline cancels the order and releases the stock. A timeout leaves the order as it is, for a retry or for reconciliation, because releasing stock that was paid for is worse than holding it.
4. **Security.** RS256 JWTs in `__Host-` cookies with CSRF protection, checked at the gateway and again in every service. Service-to-service calls use mutual TLS, and the internal endpoints (reserve stock, authorize payment) accept only the order service's certificate.
5. **Proof.** 11 unit tests, one per payment and stock outcome, each checking the final state, which compensations ran and which must not; 96 more in the payment service. To show the tests catch real mistakes I planted bugs in both services, and each made the matching tests fail. CI then builds every service and runs the full system on a clean Linux machine.
6. **Honesty.** Making it reproducible found three bugs that never showed on my laptop, and checking these notes against the code found a design flaw in how two timeouts interact. I proved it with a test, fixed it, and the test now guards it in CI. All four are below.

## Numbers

| | |
|---|---|
| Stack | Java 25, Spring Boot 4.1, Spring Cloud 2025.1 (Gateway, Config, Eureka, OpenFeign), MySQL 8.4, Flyway |
| Services | gateway, user, product (with inventory), order, payment; config server; discovery server |
| Size (main classes) | order 80, user 52, payment 51, product 35, gateway 5 |
| Tests | order: 11 checkout-outcome unit tests and a cross-service timing guard; payment: 96 (all 36 status transitions, 20 service tests); identity-service (the earlier auth service): 135; end to end: 32 checks |
| CI | GitHub Actions: build and test every service on JDK 25, then `docker compose up` and the 32 checks from an empty database |
| Timeouts (dev) | product: connect 5 s, read 10 s; payment: connect 5 s, read 15 s; gateway response 30 s |
| Reservations | held 10 minutes; an expiry job runs every 60 s and returns expired stock |
| Idempotency | keys up to 128 characters; an unfinished attempt blocks retries for 5 minutes; a finished one is replayed indefinitely |

## Walkthrough for a screen share

1. README: the order-flow diagram and "Design decisions and trade-offs".
2. `OrderServiceImpl.createOrder` and `payAndConfirm`: about 100 lines that read like the diagram. Point at the outer `catch`: compensation runs only when the exception is not a `DownstreamServiceException`.
3. `OrderServiceImplTest`: `authorizationTimeoutLeavesOrderForReconciliation` (nothing released, nothing cancelled), then `retryAfterAuthorizationTimeoutRecoversSameOrder`.
4. `OrderTransactions`: each database change is its own short transaction with a row lock, so no lock is held across a network call.
5. `InventoryServiceImpl.createReservation` in product-service: `SELECT ... FOR UPDATE` on the product row, stock check, decrement, reservation row with an expiry.
6. `docker compose up -d --build` and `docker/smoke-test.sh`, or the green CI run on GitHub.

## Questions you should expect

**Why microservices? Wouldn't a monolith be simpler?**
Yes, for a shop this size a modular monolith would be simpler and faster, and I would start there in a real company. I chose services because the problem I wanted to work on only exists across service boundaries: no shared transaction, partial failure, timeouts with unknown outcomes. The split follows data ownership: stock, payments, orders and users each have their own database, and nothing reads another service's tables.

**Why synchronous calls instead of a saga over Kafka?**
It is easier to follow, test and debug: one request, one thread, every outcome handled in one place you can read top to bottom. The cost is that a slow payment provider holds the request, up to the 15-second read timeout, and the order service's availability depends on payment and product being up. With events and an outbox, the order would be accepted at once and finished asynchronously. That is the next step at scale; the idempotency keys and the state machine on `Order` are what an event-driven version would need anyway.

**What happens if the payment call times out?**
The order stays `PLACED` with payment `PENDING`, the stock stays reserved, and the client gets 503. The authorization may or may not have happened, so the service does not guess. Releasing the stock could sell goods that were paid for; cancelling could abandon a real charge. A retry with the same `Idempotency-Key` derives the same order ID, finds the saved order and resumes it, re-sending the authorization with the same payment key. The payment service derives the payment ID from that key and keeps one payment per order, so the repeat finds the existing payment instead of charging again. One detail: the idempotency record of the failed attempt stays `IN_PROGRESS` until it expires, so a retry in the first 5 minutes gets 409 "already being processed"; after that it takes the record over and resumes. That window has to be shorter than the 10-minute stock reservation, which is the fourth bug story below.

**How do you prevent a double charge?**
Three layers. The client sends an `Idempotency-Key`; the order service stores the key with a hash of the request, returns the stored response for a repeat, and rejects the same key with a different body. The order ID is derived from user and key (`UUID.nameUUIDFromBytes`), so a retry finds the same order rather than creating a second. Every call to payment and inventory uses a key derived from the order and the operation (`order:<id>:payment:authorize`), so the order service's own retries are safe too. And the payment service derives the payment ID from that key and allows one payment per order, so even a repeat after its own idempotency record has expired finds the same payment.

**How do you prevent overselling?**
Reservation locks the product row (`SELECT ... FOR UPDATE`), checks the stock and decrements it in the same transaction, so two concurrent orders for the last item cannot both succeed. Reservations are idempotent by key; a race between two identical requests is caught by the unique constraint on the key, and the loser returns the winner's reservation. Abandoned reservations expire after 10 minutes and the stock goes back.

**Why authorize, then capture?**
Because most failures can then be undone by voiding an authorization, which costs nothing and never shows on the customer's statement, instead of refunding a charge. Money is captured only once stock is reserved and the order saved.

**What if the stock cannot be committed after the money was captured?**
That is the worst case, and it is a test. The service tries a refund straight away. If the refund works the order shows payment `REFUNDED`; if the refund also fails, it logs CRITICAL. Either way it raises an error saying the order requires reconciliation, and it does not release the stock, because it no longer knows what state every item is in.

**Why check the JWT in every service if the gateway already does?**
So a request that reaches a service without passing the gateway, from inside the network or through a misconfigured route, is still refused. The gateway rejects bad tokens early; each service is an OAuth2 resource server and validates again. Zero trust between services.

**How does the payment service know a call comes from the order service?**
Mutual TLS. Every service presents a client certificate whose CN is the service name. The payment and inventory internal endpoints map `CN=order-service` to `ROLE_SERVICE_ORDER` and refuse everything else, and the gateway blocks `/internal/**` paths from outside.

**Why cookies instead of a bearer token in local storage?**
`__Host-` cookies are `HttpOnly` and `Secure`, so script injected into the page cannot read the token. The cost is CSRF, handled with the double-submit token (`XSRF-TOKEN` cookie, `X-XSRF-TOKEN` header). Refresh tokens rotate on every use; presenting an already-used one revokes the whole token family, which detects a stolen token. Five failed logins lock the account for 15 minutes.

**Why Flyway, and why `ddl-auto=validate`?**
Flyway owns the schema in versioned files, so every database, including CI's empty one, gets exactly the same tables. Hibernate only checks that the entities match and stops the service at startup if they do not, instead of silently adding columns. I generated `V1__init.sql` from the schema Hibernate created on an empty database, so the first migration matches the entities exactly.

**How do you know the tests test anything?**
I planted bugs: compensating on an unknown outcome, skipping the stock release on a decline, skipping the refund. Each made the matching tests fail (3, 1 and 2). After splitting `OrderServiceImpl` into an orchestrator and coordinators I ran the same bugs against the new structure and got the same failures, which is how I know the refactor kept the behaviour.

In the payment service I planted three more. Switching off idempotency replay failed the two capture replay tests, but no authorize test: authorize cannot double charge even without idempotency, because the payment ID is derived from user and key and an existing payment is returned without calling the provider, and the entity refuses to capture twice. That is defence in depth, shown by an experiment. Not storing a provider rejection, and trusting a provider success without a payment ID, each failed exactly the test I predicted. The first test I wrote there also found a latent bug: the transition table was a `Map.copyOf`, whose `get(null)` throws, so the method's own null check never ran. The status column is `NOT NULL`, so it could not happen yet, but the method broke its contract; I fixed it and a test pins it.

**What was the hardest bug?**
Three, all found by making the project run anywhere other than my laptop:
- **MySQL's healthcheck lied.** On first start the MySQL image runs a temporary server, with networking off, to run the init scripts. The healthcheck pinged `localhost`, which uses the socket, so it passed against that temporary server. Compose started the services, they connected over TCP while MySQL restarted, crashed and came back through `restart: on-failure`. Pinging `127.0.0.1` forces TCP; first start on Docker Desktop then took over 150 seconds, so it also needed a `start_period`. Evidence: the log shows the temporary server on `port: 0`.
- **A 90-second blind spot in service discovery.** On a cold start the first checkout failed with 503 although product-service was up: the gateway could reach it, the order service could not. Three caches sit between a new instance and its callers (Eureka's read-only response cache, the client's registry copy, the load balancer's cache), about 30 seconds each. The same checks passed 40 minutes later, which confirmed it. Shorter caches in the Docker profile fixed it. It came back once more in CI: the smoke test treated "the gateway returns products" as "the system is up", and the next request, to user-service, got 503 because user-service had not registered yet. The test now waits until every service is `UP` in Eureka and the gateway routes to each one it uses. The lesson: a readiness check has to cover every path the test takes, not the first one that answers.
- **Linux CI and the executable bit.** The end-to-end job failed with exit code 126 right after the system came up. Git stored every script as mode 644; Git Bash on Windows ignores that, Linux does not. Anyone cloning on Linux or a Mac would have hit it.

And one I found by reading my own configuration:
- **Two timeouts in the wrong order.** Stock reservations were held 10 minutes; a failed attempt's idempotency record blocked retries for 15. So after a payment timeout, by the time a retry was allowed to resume the order, product-service had already returned its stock: recovery captured the money, could not commit the stock, refunded, and failed the order. Nothing was lost, but that order could never succeed. The settings live in two different services, so no single test could see both. I wrote `TimeoutOrderingTest`, which reads both from `config-repo` and failed on the old values with a message naming the two settings, then shortened the window to 5 minutes. A unit test shows what the guard prevents: a retry whose reservations have expired ends in capture, refund and a reconciliation error.

**Why is `PaymentServiceImpl` still about 1,200 lines?**
Because the tests came first. I split `OrderServiceImpl` only after the outcome tests were in place and proven to catch bugs. The payment service now has that net too (96 tests, checked with planted bugs), so splitting it is the next step, with the tests showing the behaviour stayed the same.

**What would you do next?**
- A reconciliation job that finds orders stuck in `PLACED` and resolves them against the payment service.
- In recovery, commit the stock before capturing, so expired stock leads to a free void instead of a refund.
- Unit tests for the inventory reservations; split `PaymentServiceImpl` behind its new tests.
- A Testcontainers integration test for the order flow against real MySQL.
- An outbox with events, so a slow payment provider no longer holds the request; a circuit breaker on the payment client in the meantime.

## Known weaknesses (say them before they are found)

- **The timeout fix narrows the problem; it does not remove it.** The 5-minute window guarantees a retry *can* arrive before the stock expires, but a client that retries after 10 minutes still gets capture, refund and a reconciliation error. The robust fix is in recovery: commit the stock first and void the authorization if that fails, which costs nothing, instead of capturing and refunding. The payment service's own in-progress window is still 15 minutes; it only matters if the payment service itself died mid-request.
- **No reconciliation job.** Orders left by an unknown outcome are resolved only when the client retries with the same key. Nothing sweeps them.
- **A retry within 5 minutes of a failure gets 409.** Safe (no duplicate processing) but unfriendly. A known failure could release the key immediately; only an unknown outcome needs to hold it.
- **The payment provider is simulated** (`MockPaymentProvider`), with its own idempotent operations table. A real provider adds webhooks and asynchronous outcomes.
- **Unit tests cover the order flow and the payment service.** Inventory and user services are covered by the end-to-end run, not by their own tests.
- **Synchronous calls:** payment latency is the user's latency, up to the 15-second timeout, and there is no circuit breaker yet.
- **The 10 unit tests mock the remote clients**, so they prove the order service's decisions, not the other services' behaviour. The end-to-end run covers the real calls (checkout, security boundaries, idempotent replay, lifecycle rules), but not timeouts or partial failures.
- **Development setup only:** one MySQL server holding all four databases, generated certificates, and discovery timings tuned for fast starts. Production would need its own values for all three.
