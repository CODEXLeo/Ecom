# identity-service (earlier, standalone)

This is the first authentication service written for Ecom. **It is not part of the running system.** It does not register with Eureka, the gateway does not route to it, and `docker compose` does not start it. Authentication in the current system is done by `user-service` (RS256 tokens in `__Host-` cookies); see the [main README](../README.md).

It is kept because it shows a different, complete design that is tested in depth:

- JWT access tokens (jjwt), with refresh tokens stored in Redis, plus login, refresh and logout (`/api/v1/auth/*`)
- profile endpoints for the signed-in user (`/api/v1/users/me`: get, update, delete)
- custom `401` and `403` handlers for the JWT filter

## Tests

There are 135 tests in 12 test classes:

- unit tests for the JWT service, the filter, and the authentication, refresh-token and user services
- repository tests
- security configuration and error-handler tests
- controller integration tests, which use Testcontainers to run real MySQL and Redis

Run them with:

```bash
./mvnw test   # needs Docker running, for Testcontainers
```

It runs on port 8081, with MySQL and Redis on localhost; see `src/main/resources/application.yml`.
