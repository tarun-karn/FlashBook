# Operating FlashBook

The [container quick start](README.md#run-the-container-demo) runs the local booking demo. Keep the demo on loopback. Its startup synchronizes two test accounts, payments are simulated and JWT signing keys last for one process. A public production environment would require separate identity, secret management and payment configuration.

## Follow a request

1. Send a request without a token in PowerShell 7. A 401 is expected.

```powershell
$response = Invoke-WebRequest http://127.0.0.1:8081/api/v1/events -SkipHttpErrorCheck
$id = $response.Headers['X-Trace-Id'][0]
docker compose --profile app logs --no-log-prefix app | Select-String -SimpleMatch $id
```

2. Compare the response header with the problem body's `traceId` and the corresponding JSON log. [RequestLog](src/main/java/com/flashbook/shared/RequestLog.java) creates a server-side UUID before security and removes it from the logging context when the request finishes. The ID follows a single HTTP request. Retrying a booking with the same idempotency key produces a new trace ID.
3. Read `method`, `route`, `status` and `durationMs`. The route is a template such as `/api/v1/bookings/{id}`. A rejection before MVC routing appears as `unmapped`. The access logger omits request bodies, raw URLs, query strings and headers. Successful health polls are quiet. The container uses JSON on stdout, while the host uses text logs.
4. [The smoke check](api/smoke.ps1) verifies a missing token, a failed login, a successful login and an authenticated catalog read. It checks the trace IDs and searches recent logs for a synthetic password/query marker and the test JWT.

## Health and recovery

| GET endpoint | Question | Local result |
| --- | --- | --- |
| `/actuator/health` | What is the aggregate state? | Status and names of the public groups |
| `/actuator/health/liveness` | Is Spring running? | 200 while PostgreSQL is stopped |
| `/actuator/health/readiness` | Can the app accept work that depends on PostgreSQL? | 200 normally, 503 during the outage |

Compose waits for PostgreSQL to pass `pg_isready`. Spring starts, Flyway applies migrations, and Docker polls readiness. A database outage should stop traffic without forcing a JVM restart. The Docker health flag alone does not route traffic or block requests. Successful recovery still requires a working database.

An isolated local Compose run stopped only its test PostgreSQL container. Liveness stayed at 200, readiness returned 503 and both returned 200 after PostgreSQL restarted. The same app container reported zero restarts and passed login and catalog checks again. Avoid stopping a shared database to reproduce this exercise.

The runtime runs as UID 10001 with a read-only root filesystem, writable temporary storage and dropped Linux capabilities in Compose. Only the packaged application JAR enters the Docker build context. Credentials come from environment variables at runtime. Avoid sharing the output of `docker compose config`, which can include resolved passwords.

## How a change reaches the registry

[The workflow](.github/workflows/ci.yml) runs on pushes, pull requests targeting main and manual dispatch.

1. The verification job sets up Java 21 and generates temporary passwords. PostgreSQL 17 hosts a dedicated `flashbook_test` database for integration tests. The Compose smoke test uses a separate `flashbook` database on that runner.
2. Maven runs `verify` with the default pessimistic strategy and repeats `BookingHttpTest` with optimistic locking. The [performance benchmark](benchmarks/README.md) stays manual because shared runner timing varies.
3. Docker packages the verified JAR in a pinned Java runtime. The health and authentication checks must pass. The runtime digest in the Dockerfile needs periodic review when Java updates are released.
4. Only a successful push to `main` hands the tested image archive to a second job with package write access. This job loads the same image and publishes `ghcr.io/tarun-karn/flashbook:sha-<full-commit-sha>`. The package must permit GitHub Actions to write it. Pull requests and feature branches only verify. The pipeline stops at continuous delivery to the registry. No server deployment is configured.

The Actions run retains the verified image archive for seven days. If the registry refuses a release, inspect package access for this repository. The delivery job checks the image source label and publishes the runtime platform exercised by the smoke test. For an offline check, download the verified-image artifact from the run, extract it and run `docker image load -i flashbook.tar.gz` before `docker compose --profile app up -d --no-build --wait`.

### Try a delivered build locally

After a successful main-branch delivery, use the full tag printed in the workflow summary. Authenticate to GHCR first if the package is private. The example below uses PowerShell and the existing local demo environment.

```powershell
$env:FLASHBOOK_IMAGE = 'ghcr.io/tarun-karn/flashbook:sha-<full-commit-sha>'
docker compose --profile app pull app
docker compose --profile app up -d --no-build --wait --wait-timeout 120
.\api\smoke.ps1 -Port 8081
Remove-Item Env:FLASHBOOK_IMAGE
```

To return to local code, follow the quick start again after clearing the override. Before choosing an older image check that the current database schema is compatible. Changing the image leaves PostgreSQL migrations in place.

See the [Spring Boot health group documentation](https://docs.spring.io/spring-boot/reference/actuator/endpoints.html) and [GitHub's container publishing guide](https://docs.github.com/en/actions/tutorials/publish-packages/publish-docker-images) for the underlying configuration options.
