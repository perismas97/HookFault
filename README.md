# HookFault

A local webhook reliability lab built with Kotlin and Spring Boot.

HookFault is being developed to explore how webhook consumers handle duplicate
events, invalid signatures, and temporary delivery failures.

## Status

The current version supports webhook endpoint registration, paginated endpoint
inspection and run/attempt history, explicit live receiver-effect verification,
stored evidence-based reliability reports,
per-process execution admission and shared run deadlines,
synchronous happy-path, duplicate-delivery, invalid-signature, out-of-order, and
bounded transient-failure retry runs, a local destination allowlist, consistent
API errors, Swagger UI, bounded
signed HTTP delivery with persisted attempts, a versioned event model, and a
PostgreSQL schema managed by Flyway. A standalone demo receiver runs in SAFE
or deliberately non-idempotent BROKEN mode. Both verify signatures and
timestamps, simulate bounded temporary failures and slow responses, and expose
mode-isolated run inspection/reset.

## Stack

- Kotlin targeting Java 21
- Spring Boot 4.1.1 with Spring JDBC and Actuator
- PostgreSQL 16
- Flyway database migrations
- Springdoc OpenAPI 3.2.0 with Swagger UI
- Maven 3.9.16 via Maven Wrapper
- Docker Compose

## Run With Docker

Requires Docker Desktop running with Linux containers. The container build
provides Java and Maven; no separate host installation is required.

From the repository root:

```powershell
.\scripts\New-DemoSigningKey.ps1
docker compose up --build
```

Check application health from another PowerShell terminal:

```powershell
Invoke-RestMethod http://localhost:8080/actuator/health
Invoke-RestMethod http://localhost:8090/actuator/health
Invoke-RestMethod http://localhost:8091/actuator/health
```

The [health endpoint](http://localhost:8080/actuator/health) returns
`{"status":"UP"}` when the configured health checks pass.

View service status and logs:

```powershell
docker compose ps
docker compose logs backend
```

Stop the services while retaining database data:

```powershell
docker compose down
```

Adding `-v` deletes the database volume and its data.

## Build With Maven Wrapper

Requires JDK 21 or a compatible newer JDK. A separate Maven installation is not
required: the wrapper downloads Maven 3.9.16 on first use, verifies its checksum,
and caches it for subsequent runs. Internet access is required for the initial
download and any uncached build dependencies.

The `verify` phase also runs the integration tests and requires Docker Desktop
with Linux containers to be running.

From the repository root, on Windows PowerShell:

```powershell
.\backend\mvnw.cmd -f backend/pom.xml clean verify
```

On Linux or macOS, ensure `unzip` is available so the wrapper uses the
ZIP distribution that matches the pinned checksum:

```sh
./backend/mvnw -f backend/pom.xml clean verify
```

The wrapper scripts and their version configuration are in `backend/`, next to
`pom.xml`. The Docker build uses the same wrapper and Maven version.

Alternatively, run PostgreSQL in Docker and the backend with Maven:

```powershell
docker compose up -d postgres
.\backend\mvnw.cmd -f backend/pom.xml spring-boot:run
```

Do not run the containerized backend at the same time on port 8080.

## Demo Webhook Receiver

The receiver is a separate Kotlin/Spring Boot application in `demo-receiver/`
with its own executable JAR. It uses the Compose PostgreSQL service, but does
not need the backend running. To start the receiver and its database:

```powershell
.\scripts\New-DemoSigningKey.ps1
docker compose up --build -d demo-receiver
Invoke-RestMethod http://127.0.0.1:8090/actuator/health
curl.exe -i -H "Content-Type: application/json" -d '{}' http://127.0.0.1:8090/webhooks
```

The health endpoint reports `UP`. With the demo key configured, the unsigned
POST returns `401 Unauthorized`. The receiver reads raw bytes for signature
verification before parsing JSON. Bodies larger than 16 KiB return `413`,
including chunked bodies. It does not log, echo, or persist the raw body or
signing headers.

From another Compose service, use `http://demo-receiver:8090/webhooks`. From
the host, use `http://127.0.0.1:8090/webhooks`. Compose publishes the port on
loopback only. The full `docker compose up` command also starts
`demo-receiver-broken`, running the same application with a different startup
mode, on host port 8091.

Build and run the receiver tests with the existing Maven wrapper and Docker
Desktop running. Testcontainers starts a separate PostgreSQL database:

```powershell
.\backend\mvnw.cmd -f demo-receiver/pom.xml clean verify
```

Receiver tests cover authenticated fault routes, fixed budgets under concurrent
delivery, recovery after the budget is exhausted, run/profile isolation,
reset, PostgreSQL migration upgrades, and a sender timeout after the effect
has committed. Delayed responses are also checked not to hold the run lock.

## Compare SAFE And BROKEN Receivers

The BROKEN mode deliberately repeats the fictional action for every accepted
delivery. It demonstrates missing idempotency, not disabled authentication.
Both modes use the same signature/timestamp verification, event validation,
request limits, and bounded fault profiles. No real notification is sent.

| Mode | Compose destination | Host inspection base | Same event delivered three times |
| --- | --- | --- | --- |
| SAFE | `http://demo-receiver:8090/webhooks` | `http://127.0.0.1:8090` | One processed event and one notification |
| BROKEN | `http://demo-receiver-broken:8090/webhooks` | `http://127.0.0.1:8091` | Three processing records and three notifications |

Both return three `204` responses. HTTP success alone does not distinguish
the correct consumer behavior. With the full Compose stack running, inspect
the effects for each run:

```powershell
$targets = @(
    @{ name = "SAFE"; url = "http://demo-receiver:8090/webhooks"; inspect = "http://127.0.0.1:8090" },
    @{ name = "BROKEN"; url = "http://demo-receiver-broken:8090/webhooks"; inspect = "http://127.0.0.1:8091" }
)

$results = foreach ($target in $targets) {
    $endpoint = Invoke-RestMethod -Method Post -Uri http://127.0.0.1:8080/api/v1/webhook-endpoints -ContentType application/json -Body (@{
        name = $target.name
        url = $target.url
    } | ConvertTo-Json)

    $run = Invoke-RestMethod -Method Post -Uri http://127.0.0.1:8080/api/v1/test-runs -ContentType application/json -Body (@{
        endpointId = $endpoint.id
        scenario = "DUPLICATE_DELIVERY"
    } | ConvertTo-Json)

    $state = Invoke-RestMethod "$($target.inspect)/demo/runs/$($run.id)"
    [pscustomobject]@{
        RunId = $run.id
        Mode = $state.mode
        Http = $run.attempts.httpStatus -join ","
        Processed = $state.processedEventCount
        Notifications = $state.welcomeNotificationCount
    }
}
$results | Format-Table
```

The application defaults to `SAFE`. `HOOKFAULT_RECEIVER_MODE` accepts only
`SAFE` or `BROKEN` at startup; invalid values prevent startup. Compose fixes
the modes explicitly for the two named services. There is no API to change
mode while running. The backend accepts only the new explicit Docker origin,
not arbitrary new hosts or ports. For a backend running directly on the host,
explicitly configure the loopback origin on port 8091 before using BROKEN.

The instances share PostgreSQL and receiver migration history, but BROKEN
uses separate `broken_*` event, notification, and fault tables. Even the same
run/event IDs are independent across modes. Inspection includes `mode`;
`processedEventCount` counts successful processing records, so BROKEN can
count the same event ID repeatedly. A reset on one receiver does not delete
the other mode's data or rearm its fault budget.

`INVALID_SIGNATURE` is rejected with `401` and zero effects in either mode.
With `TRANSIENT_FAILURE` and `/webhooks/slow-response`, both may eventually
report `DELIVERED`, but SAFE records one notification while BROKEN records
two: the first timed-out delivery already processed the event, and its retry
performs the action again in BROKEN. These are local fictional examples,
not production receiver implementations.

## Register A Webhook Endpoint

With the backend running in Compose, register the receiver by service name:

```powershell
$body = @{
    name = "Demo receiver"
    url = "http://demo-receiver:8090/webhooks"
} | ConvertTo-Json

$endpoint = Invoke-RestMethod -Method Post -Uri http://localhost:8080/api/v1/webhook-endpoints -ContentType "application/json" -Body $body
$endpoint
```

A successful request returns HTTP `201 Created` with `id`, `name`, `url`, and
`createdAt`. The server generates the UUID, and the database provides the
creation timestamp. Both values are returned from the stored record.
The `Location` response header contains the relative URL for retrieving it.

`name` is required, non-blank, and limited to 100 characters. `url` is required,
limited to 2048 characters, and must be an absolute HTTP or HTTPS URL with a
host and a valid port if specified. URLs with credentials or fragments are
rejected. The URL's origin must also be explicitly allowed below. Invalid or
disallowed destinations return HTTP `400 Bad Request`.

Registration only stores the endpoint. It does not resolve the hostname,
contact the receiver, or send a webhook; the receiver need not be running.
For a backend running on the host, register `http://127.0.0.1:8090/webhooks`
instead.

## Execute A Happy-Path Run

With the Docker Compose services running and the shared demo signing key
configured, execute from PowerShell:

```powershell
$endpoint = Invoke-RestMethod -Method Post -Uri http://127.0.0.1:8080/api/v1/webhook-endpoints -ContentType application/json -Body (@{
    name = "Demo receiver"
    url = "http://demo-receiver:8090/webhooks"
} | ConvertTo-Json)

$run = Invoke-RestMethod -Method Post -Uri http://127.0.0.1:8080/api/v1/test-runs -ContentType application/json -Body (@{
    endpointId = $endpoint.id
} | ConvertTo-Json)

$run | ConvertTo-Json -Depth 8
Invoke-RestMethod "http://127.0.0.1:8080/api/v1/test-runs/$($run.id)"
Invoke-RestMethod "http://127.0.0.1:8090/demo/runs/$($run.id)"
```

The Docker hostname in the registered URL lets the backend contact the receiver
container. If both applications run directly on the host, use
`http://127.0.0.1:8090/webhooks` instead and configure their shared key file.

`POST /api/v1/test-runs` accepts a registered `endpointId` and an optional
`scenario`, defaulting to `HAPPY_PATH`. It generates the scenario's fictional
events, persists their exact UTF-8 bytes, signs them with the
configured key, sends the scenario's bounded requests, and records each
attempt and the run result. No arbitrary payload, URL, or repetition count is
accepted. The call is synchronous. Only the opt-in `TRANSIENT_FAILURE` scenario
retries eligible failures; the other scenarios keep their fixed send counts.

The response is `201 Created` with a relative `Location` pointing to
`GET /api/v1/test-runs/{id}`. It contains `id`, `endpointId`, `scenario`,
`status`, creation/completion timestamps, the fictional `event`, a
`plannedDeliveries` count, a total `maxAttempts` limit, and an ordered `attempts` array with status, timing,
and failure evidence for each delivery. `attempt` remains an alias for attempt
number one. Reading it does not send another webhook. Responses use
`Cache-Control: no-store`.
`signatureReaction` describes HTTP evidence for `INVALID_SIGNATURE` and is
`null` for the other scenarios.
`retryOutcome` describes the `TRANSIENT_FAILURE` result and is `null` otherwise.

| Run status | Meaning |
| --- | --- |
| `IN_PROGRESS` | Run/event committed, but no final run outcome recorded |
| `HTTP_ACCEPTED` | Every planned delivery was accepted, or the retry-enabled delivery eventually returned a complete bounded `2xx` |
| `FAILED` | A fixed-count scenario had a failed delivery, or the retry-enabled delivery stopped without acceptance |
| `TIMED_OUT` | The shared execution budget expired; recorded attempts may be only part of the scenario |
| `INTERRUPTED` | Cooperative cancellation stopped execution; recorded attempts are retained |

With the SAFE demo receiver, the example should produce `HTTP_ACCEPTED`, an
attempt HTTP status of `204`, and receiver counts of one processed event and
one welcome notification. These counts are separate consumer evidence:
`HTTP_ACCEPTED` alone does not verify side effects in any receiver.

An unrecovered receiver rejection or delivery failure still returns a created
run with `FAILED`; it is not confused with an API validation error. Missing endpoints return
`404`, invalid input or disallowed stored destinations return `400`, and
missing signing configuration returns `503` before a run is created.

Run/event persistence and attempt writes use short transactions outside HTTP.
A crash or persistence failure can leave `IN_PROGRESS` records,
possibly alongside a terminal attempt. Inspection never resumes them or
assumes a timeout means the receiver did nothing. Each new POST creates a
different run and event; it is not an idempotent retry of the previous POST.

## Execution Limits

The backend admits at most four active test runs per process by default, with
no application execution queue. When all slots are occupied, a new execute
request returns `429 RUN_CAPACITY_EXCEEDED` and `Retry-After: 1`, without
creating a run/event/attempt or sending a webhook. The client decides whether
to try again. History and stored-report reads do not consume execution slots.
Slots are released on completion, timeout, interruption, and storage errors.

Every admitted execution has one monotonic time budget, defaulting to 20 seconds.
It covers preparation, attempts, and retry backoff rather than restarting for
each attempt. Each HTTP exchange is capped by the smaller of five seconds and
the remaining budget, including the complete response body. Backoff is capped
by the remaining budget too. No further attempt starts after expiry.

Configure these bounded values in `backend/src/main/resources/application.yml`:

```yaml
hookfault:
  execution:
    max-concurrent-runs: 4
    max-run-duration: 20s
```

Capacity must be 1-8 and duration 100 ms-60 s; invalid settings fail startup.
The limit is local to one backend process, not a distributed quota. Each new
run stores its configured `executionTimeoutMs`, exposed in run detail, history,
and report delivery evidence. Legacy runs omit that field rather than receiving
an invented historical limit.

If the deadline expires after run creation, the API still returns a created
run with terminal `TIMED_OUT` status and a completion timestamp. An in-flight
attempt retains its observed response or transport failure; the sender cancels
its HTTP exchange rather than discarding the attempt. Expiry before creation
returns `408 RUN_DEADLINE_EXCEEDED`. A cooperative interrupt is recorded as
`INTERRUPTED` when storage is available and the thread's interrupt flag is
restored. Retry outcomes explicitly distinguish `TIMED_OUT`/`INTERRUPTED`, and
an interrupted invalid-signature scenario has reaction `NOT_COMPLETED`.

This is an execution budget, not a hard end-to-end HTTP response SLA: committing
the final state and reading it back require bounded database cleanup outside
that budget. The backend separately bounds pool acquisition to 2 s, PostgreSQL
statement execution to 2 s and lock waits to 1.5 s, with connection/socket
timeouts. An unavailable database can still prevent recording completion;
storage errors propagate without resending or claiming success. A process
crash can leave inspectable `IN_PROGRESS` evidence; there is no background replay.

Stopping the sender cannot roll back an already committed receiver effect or
prevent the receiver finishing work after HTTP cancellation. No automatic reset
is performed. Version 2 reports mark stopped runs `UNVERIFIED` with
`EXECUTION_NOT_COMPLETED` instead of judging a partial scenario against final
effect targets. Use receiver inspection separately to investigate actual state.

## Duplicate Delivery

Use the same registered endpoint to deliver one event three times:

```powershell
$duplicate = Invoke-RestMethod -Method Post -Uri http://127.0.0.1:8080/api/v1/test-runs -ContentType application/json -Body (@{
    endpointId = $endpoint.id
    scenario = "DUPLICATE_DELIVERY"
} | ConvertTo-Json)

$duplicate.attempts | Format-Table attemptNumber, outcome, httpStatus, durationMs
Invoke-RestMethod "http://127.0.0.1:8080/api/v1/test-runs/$($duplicate.id)"
Invoke-RestMethod "http://127.0.0.1:8090/demo/runs/$($duplicate.id)"
```

`DUPLICATE_DELIVERY` makes exactly three sequential, bounded delivery attempts.
All three use the same run ID, event ID, user ID, and serialized JSON bytes.
Each send is signed for its send time and has a distinct attempt ID and
`attemptNumber` (`1`, `2`, `3`). No new event is generated between deliveries.

The run stores `plannedDeliveries: 3`. Both POST and GET return its planned
attempts in number order; while a run is unfinished, the list may be empty or
partial. Existing `HAPPY_PATH` requests still send once, and `attempt` continues
to expose attempt number one for both scenarios.

With the SAFE demo receiver, expect three `204` attempt responses but only
one processed event and one welcome notification for this run. The receiver's
counts, not three HTTP successes alone, are the evidence of idempotency.

These are planned duplicates, not failure-triggered retries. A non-`2xx`
response or recorded transport failure does not add requests or skip the
remaining planned duplicates; it makes the final run `FAILED`, even if a later
delivery succeeds. Persistence errors and unexpected execution interruptions
stop the sequence; interruptions are recorded as `INTERRUPTED` when possible,
while storage failures may leave `IN_PROGRESS`. GET never resumes it.

Only the exact strings `HAPPY_PATH`, `DUPLICATE_DELIVERY`,
`INVALID_SIGNATURE`, and `TRANSIENT_FAILURE` are accepted.
Unknown names, numbers, objects, arrays, and explicit `null` return `400` before
execution. There is no request field for increasing the fixed delivery counts.

## Out-Of-Order Profile Updates

`OUT_OF_ORDER` generates two distinct `demo.user.profile.updated` events for
the same fictional user and run. It commits both immutable event bodies before
sending version **2**, then version **1**, once each. No retries are added.
Ordering is based on the explicit aggregate version, not arrival time or the
wall-clock timestamp.

The SAFE receiver records both event identities but updates profile state only
if the incoming version is greater than the stored version. Duplicate event
IDs and older/equal versions cannot replace an already applied profile.
BROKEN deliberately applies the last arrival without a version guard. Both
still enforce HMAC and timestamp verification. Profile updates do not create
welcome notifications.

With all Compose services rebuilt and running, compare the two modes:

```powershell
foreach ($target in @(
    @{ name = 'SAFE ordering'; url = 'http://demo-receiver:8090/webhooks' },
    @{ name = 'BROKEN ordering'; url = 'http://demo-receiver-broken:8090/webhooks' }
)) {
    $endpoint = Invoke-RestMethod -Method Post 'http://127.0.0.1:8080/api/v1/webhook-endpoints' `
        -ContentType application/json -Body ($target | ConvertTo-Json)
    $run = Invoke-RestMethod -Method Post 'http://127.0.0.1:8080/api/v1/test-runs' `
        -ContentType application/json -Body (@{ endpointId = $endpoint.id; scenario = 'OUT_OF_ORDER' } | ConvertTo-Json)
    $report = Invoke-RestMethod -Method Post "http://127.0.0.1:8080/api/v1/test-runs/$($run.id)/reports"
    [pscustomobject]@{
        Receiver = $target.name
        RunId = $run.id
        Verdict = $report.verdict
        ExpectedVersion = $report.effects.expected.profiles[0].version
        ObservedVersion = $report.effects.observed.profiles[0].version
    } | Format-Table
}
```

| Receiver | HTTP evidence | Processed events / notifications | Final profile | Report |
| --- | --- | --- | --- | --- |
| SAFE | Two complete `204` responses | 2 / 0 | Version 2, `Current demo profile` | `PASS` |
| BROKEN | Two complete `204` responses | 2 / 0 | Version 1, `Previous demo profile` | `FAIL` |

Run detail exposes `events` in delivery order; `event` remains the first-event
alias. Each out-of-order attempt includes its `eventId`, including in paginated
attempt history. Reports preserve the event IDs, user IDs, versions, delivery
positions, and expected/observed profile state (user, version, name, and event
identity). Thus identical counters and successful HTTP responses do not hide
an incorrect final state. A legacy receiver without profile inspection leaves
the effects check `UNVERIFIED`, not an invented missing profile. A confirmed
unexpected HTTP response can still make the overall report `FAIL`.
Stopped runs retain the existing
deadline/interruption behavior and are not judged as completed scenarios.

## Invalid Signature

After confirming a happy-path run works with the shared demo key, send one
event with an intentionally corrupted signature:

```powershell
$invalid = Invoke-RestMethod -Method Post -Uri http://127.0.0.1:8080/api/v1/test-runs -ContentType application/json -Body (@{
    endpointId = $endpoint.id
    scenario = "INVALID_SIGNATURE"
} | ConvertTo-Json)

$invalid | Select-Object id, status, signatureReaction
$invalid.attempts | Format-Table attemptNumber, outcome, httpStatus, failureReason, durationMs
Invoke-RestMethod "http://127.0.0.1:8080/api/v1/test-runs/$($invalid.id)"
Invoke-RestMethod "http://127.0.0.1:8090/demo/runs/$($invalid.id)"
```

`INVALID_SIGNATURE` makes exactly one bounded delivery. It changes one hex
digit of a correctly generated HMAC while preserving the `v1=` header format,
the signed timestamp, and the original JSON bytes. A configured development
key is still required. Normal signing and receiver verification are unchanged.
Signing headers, keys, and receiver response bodies are not returned or stored
in the run/attempt records.

With the SAFE receiver, expect a created run (`201`) whose delivery `status`
is `FAILED`, with one complete HTTP `401` attempt and
`signatureReaction: REJECTED_WITH_401`. Receiver counts should both be zero:
no processed event and no welcome notification. Here `FAILED` means the
delivery was not accepted; the `401` is the expected response to this scenario.

| `signatureReaction` | Recorded evidence |
| --- | --- |
| `PENDING` | No completed attempt yet |
| `REJECTED_WITH_401` | A complete bounded HTTP `401` response |
| `ACCEPTED_WITH_2XX` | A complete bounded HTTP `2xx` response despite the corrupted signature |
| `OTHER_HTTP_RESPONSE` | Another complete response, such as `403`, `404`, `500`, or `503` |
| `DELIVERY_FAILURE` | Timeout, connection failure, oversized/incomplete body, or another recorded execution failure |

These observations are derived from persisted attempt evidence on both POST
and GET; they are not a security pass/fail verdict. An HTTP `401` alone does
not establish why a receiver rejected a request or prove that it had no side
effects. Compare a working happy-path control and inspect the receiver state.
A timeout or unavailable receiver is never reported as a confirmed rejection.
Even observed `401` headers remain `DELIVERY_FAILURE` if the response could
not be read within the byte/time limits.

Run `HTTP_ACCEPTED` continues to mean successful HTTP delivery, not a passed
security test. For this scenario, accepting the corrupted signature is an
unexpected result worth investigating. The scenario never adds automatic
retries, bypasses the destination policy, or disables receiver verification.

## Temporary Receiver Failures

Choose a fault route when registering a demo endpoint. Faults are opt-in;
`/webhooks` retains its normal behavior. Both fault routes require the same
valid signature, fresh timestamp, supported event, and 16 KiB body limit.

| Receiver path | Behavior for each run ID |
| --- | --- |
| `/webhooks/temporary-failure` | First two valid deliveries return `500` without processing; subsequent deliveries return `204` and process according to the receiver mode |
| `/webhooks/slow-response` | First valid delivery commits the event, then waits 6 seconds before `204`; subsequent deliveries return `204` without that delay |

For example, with the applications running in Docker Compose:

```powershell
$flakyEndpoint = Invoke-RestMethod -Method Post -Uri http://127.0.0.1:8080/api/v1/webhook-endpoints -ContentType application/json -Body (@{
    name = "Temporary failures"
    url = "http://demo-receiver:8090/webhooks/temporary-failure"
} | ConvertTo-Json)

$flakyRun = Invoke-RestMethod -Method Post -Uri http://127.0.0.1:8080/api/v1/test-runs -ContentType application/json -Body (@{
    endpointId = $flakyEndpoint.id
    scenario = "DUPLICATE_DELIVERY"
} | ConvertTo-Json)

$flakyRun.attempts | Format-Table attemptNumber, outcome, httpStatus, failureReason, durationMs
Invoke-RestMethod "http://127.0.0.1:8090/demo/runs/$($flakyRun.id)"
Invoke-RestMethod "http://127.0.0.1:8090/demo/runs/$($flakyRun.id)/faults"
```

Expect `500`, `500`, `204`, with one processed event and one notification.
The run remains `FAILED` because not every planned delivery was accepted.
These are three planned duplicates, not automatic retries.

To observe a timeout, register `/webhooks/slow-response` instead and execute
`HAPPY_PATH`. Its one attempt should record `TIMEOUT` at the sender's 5-second
deadline, while receiver inspection shows one processed event and one
notification. Processing commits before the response delay; a timeout or
client disconnect does not undo that effect. A duplicate with the same run
and event IDs can be accepted immediately, even while the first response is
waiting. No transaction or run lock is held during the delay.

`GET /demo/runs/{runId}/faults` returns `runId`, `mode`, `temporaryFailuresApplied`,
and `responseDelaysApplied`, with `Cache-Control: no-store`. These are committed
fault claims, not proof that the sender received a response. An unknown run
returns zero counters. Inspection does not consume faults. Counts are bounded
to two failures and one delay per run, persist across receiver restarts, and
are claimed atomically with processing. Invalid requests consume no budget.
Different runs and the two profiles have independent budgets; ordinary
`/webhooks` deliveries consume neither.

Resetting `/demo/runs/{runId}` clears the effects and both fault counters for
only that run, rearming its budgets. Wait for in-flight deliveries/responses
before resetting; reset does not cancel a sleeping response. Each new backend
POST generates a new run ID and therefore starts with fresh fault budgets.
There are no request parameters for arbitrary delays or failure counts.
Use the receiver's loopback-bound management routes only for trusted local tests.

## Retry Transient Failures

Select `TRANSIENT_FAILURE` to allow a delivery to recover from temporary errors:

```powershell
$retryEndpoint = Invoke-RestMethod -Method Post -Uri http://127.0.0.1:8080/api/v1/webhook-endpoints -ContentType application/json -Body (@{
    name = "Retry demo"
    url = "http://demo-receiver:8090/webhooks/temporary-failure"
} | ConvertTo-Json)

$retryRun = Invoke-RestMethod -Method Post -Uri http://127.0.0.1:8080/api/v1/test-runs -ContentType application/json -Body (@{
    endpointId = $retryEndpoint.id
    scenario = "TRANSIENT_FAILURE"
} | ConvertTo-Json)

$retryRun | Select-Object id, status, retryOutcome, maxAttempts
$retryRun.attempts | Format-Table attemptNumber, outcome, httpStatus, failureReason, durationMs
Invoke-RestMethod "http://127.0.0.1:8080/api/v1/test-runs/$($retryRun.id)"
Invoke-RestMethod "http://127.0.0.1:8090/demo/runs/$($retryRun.id)"
```

Expect `500`, `500`, `204`, followed by `status: HTTP_ACCEPTED` and
`retryOutcome: DELIVERED`, with one receiver effect. Unlike planned duplicates,
failed preliminary attempts do not make a recovered retry run `FAILED`.

The limit is **three total attempts**, not three additional retries. Backoff
is 500 ms after the first eligible failure and 1 second after the second.
There is no wait after success, permanent failure, or the final attempt.
Each HTTP attempt retains the existing 2-second connect timeout, 5-second
overall HTTP deadline, 16 KiB response limit, and no-redirect policy.
The synchronous request can therefore spend about 16.5 seconds on HTTP calls
and backoff, plus database/processing time. Callers must allow enough time.

Only complete HTTP `408`, `429`, `500`, `502`, `503`, `504` responses and
recorded `TIMEOUT`/`NETWORK_ERROR` failures are eligible. Other responses,
including `401`, `403`, redirects, `501`, and oversized responses, stop the
sequence. Observed `500` headers on an oversized/incomplete response do not
override its transport outcome. This local lab uses fixed backoff, not
`Retry-After` scheduling; it never accepts arbitrary retry counts or delays.

One run, event ID, user ID, and original serialized body are reused throughout.
Each attempt has its own ID/number and freshly generated signing headers.
`plannedDeliveries` is one initial delivery; `maxAttempts: 3` is the cap, not
a requirement to send three times. POST and GET include all recorded attempts
in order, while `attempt` remains an alias for number one, even if a later
attempt succeeded. GET never sends or resumes work.

| `retryOutcome` | Meaning for `TRANSIENT_FAILURE` |
| --- | --- |
| `PENDING` | The run has not recorded a terminal result |
| `DELIVERED` | A complete bounded `2xx` response ended the sequence |
| `EXHAUSTED` | The third attempt still had an eligible transient failure |
| `NON_RETRYABLE` | A response or recorded failure outside the retry policy stopped execution |

Using the SAFE receiver's `/webhooks/slow-response` demonstrates a timeout followed by an immediate
accepted duplicate: the receiver has already committed the effect before the
first response is delayed. Retries do not guarantee exactly-once processing;
inspect receiver counts separately to verify its idempotent behavior.

No database transaction is held during HTTP or backoff. Persistence errors and
execution interruption stop work without another automatic send or false
completion. A crash or storage failure can leave `IN_PROGRESS` evidence;
there is no background recovery or restart replay. Reposting the API request
creates a different run, not a continuation of the old one.

## Inspect Run History

Read previous runs and their delivery attempts without sending another webhook:

| Method | Path | Result |
| --- | --- | --- |
| GET | `/api/v1/test-runs?limit=20&offset=0` | A page of run summaries, newest first |
| GET | `/api/v1/test-runs/{id}` | Original event and complete bounded delivery evidence |
| GET | `/api/v1/test-runs/{id}/attempts?limit=20&offset=0` | A page of that run's recorded attempts, in attempt-number order |

For example, after executing some runs:

```powershell
$history = Invoke-RestMethod "http://127.0.0.1:8080/api/v1/test-runs?limit=10&offset=0"
$history.items | Format-Table id, scenario, status, createdAt
$history.hasMore

if ($history.items.Count -gt 0) {
    $runId = $history.items[0].id
    Invoke-RestMethod "http://127.0.0.1:8080/api/v1/test-runs/$runId"

    $attempts = Invoke-RestMethod "http://127.0.0.1:8080/api/v1/test-runs/$runId/attempts?limit=2&offset=0"
    $attempts.items | Format-Table attemptNumber, outcome, httpStatus, failureReason, durationMs
    $attempts.hasMore
}
```

Both page responses contain `items`, `limit`, `offset`, and `hasMore`.
Attempt pages also include `runId`. Defaults are `limit=20` and `offset=0`;
limits outside 1-100 or negative offsets return `400`. Non-numeric or
overflowing parameters return `400` without echoing their rejected values.
Use the next offset with the same limit to read another page.

Run summaries contain only `id`, `endpointId`, `eventId`, `scenario`, `status`,
`createdAt`, `completedAt`, `plannedDeliveries`, `maxAttempts`, and, for bounded
runs, `executionTimeoutMs`. They do not
load event bodies or return endpoint URLs, signing headers, or receiver bodies.
Use the existing run detail route for the fictional event and final
`retryOutcome`/`signatureReaction` observations. A partial attempt page is not
the complete run result and does not derive a verdict from the visible subset.

Run order is `createdAt DESC, id DESC`, with UUIDs breaking timestamp ties.
Attempt order is `attemptNumber ASC`. Attempt pages match the run's stored
event ID, endpoint ID, and maximum attempt number, so unrelated records cannot
be mixed into that run's history. `IN_PROGRESS` runs and unfinished attempts
remain readable; inspection never resumes them or consumes retries.

An empty collection or a page beyond the end returns `200` with empty `items`.
A known run without attempts also returns an empty page. An unknown run returns
`404`, while a non-canonical run UUID returns `400`. Successful history/detail
responses use `Cache-Control: no-store`.

Each page is read in one SQL statement, including the extra row used to compute
`hasMore`. Offset pagination is not a frozen snapshot across requests: newly
created runs or attempts can change later pages, and active run outcomes can
change while being inspected. Stable ordering does not imply snapshot isolation
across separate HTTP requests. No signing key is needed to read stored history.

## Verify Receiver Effects

Explicitly compare a completed run's expected effects with the demo receiver's
current counters and any scenario-specific profile state. This is separate from the delivery status and sends no new
webhook:

```powershell
$history = Invoke-RestMethod "http://127.0.0.1:8080/api/v1/test-runs?limit=1"
if ($history.items.Count -gt 0) {
    $runId = $history.items[0].id
    $verification = Invoke-RestMethod -Method Post "http://127.0.0.1:8080/api/v1/test-runs/$runId/verify-effects"
    $verification | ConvertTo-Json -Depth 5
}
```

`POST /api/v1/test-runs/{id}/verify-effects` requires no request body. It returns
`200` with the run/event/endpoint IDs, scenario, original `runStatus`,
`checkedAt`, `status`, `reason`, expected counts, observed counts/mode when
available, and the inspection HTTP status. Responses use `Cache-Control: no-store`.
Invalid run UUIDs return `400`; unknown runs return `404`.

| Effect status | Meaning |
| --- | --- |
| `MATCH` | Receiver-reported counters and any profile-state target match |
| `MISMATCH` | Valid receiver evidence was obtained, but a counter or profile state differs |
| `UNVERIFIED` | The run is unfinished, evidence is missing, or receiver inspection is unavailable/unsupported/invalid |

The target is one processed event and one notification for `HAPPY_PATH`,
`DUPLICATE_DELIVERY`, and `TRANSIENT_FAILURE`; `INVALID_SIGNATURE` targets zero
of each. `OUT_OF_ORDER` targets two processed events, no welcome notifications,
and exactly one profile at the newest event's version, name, user and event ID.
The mode label does not determine the result. A BROKEN receiver can
match a single delivery but mismatch three duplicates. An HTTP-accepted run
can have mismatching effects, while a timed-out delivery can still have its
one expected effect.

The backend makes one bounded GET to `/demo/runs/{runId}` on the registered
endpoint's validated origin. Webhook paths and query strings are discarded;
no signing headers, URL tokens, credentials, or payloads are forwarded.
Inspection keeps the 2-second connect timeout, 5-second complete-response
deadline, 16 KiB response cap, no redirects, and no system proxy. It does not
retry or hold a database transaction during HTTP.

The supported demo protocol requires HTTP `200`, JSON, and exactly one
`X-HookFault-Receiver` response header. `demo-v1` supports legacy counters-only
inspection; `demo-v2` additionally supplies a bounded `profiles` array and is
required to verify out-of-order profile state. The body must contain the same
canonical `runId`, a known `SAFE`/`BROKEN` mode, and two nonnegative integer
counters. Missing/extra/duplicate fields, trailing JSON, invalid counters,
and another run's data are not accepted as observations. Version 2 allows up to
two distinct user profiles, each with a canonical user/event UUID, positive
integer version and bounded display name. More than one profile cannot match
this scenario's single-user target. The header identifies
the protocol, not authenticated receiver identity; use trusted local receivers.

Unavailable inspection reports `UNVERIFIED` with a bounded reason such as
`TIMEOUT`, `NETWORK_ERROR`, `UNSUPPORTED_RECEIVER`, `INVALID_RESPONSE`,
`RESPONSE_TOO_LARGE`, `HTTP_ERROR`, or `DESTINATION_NOT_ALLOWED`. Observed counts
remain `null`, never fabricated zeros. Unfinished runs or attempts are not
queried. Original run/attempt records, history, and the receiver state are not
modified by verification; ordinary detail/history GETs never trigger inspection.

This compares live receiver-reported counters, not a persisted reliability
report, independent audit, or security verdict. Matching zero effects does
not itself prove why an invalid-signature request was rejected. An unmet
one-effect target can result from delivery failure rather than a consumer bug.
After a receiver reset, a new check can change `MATCH` to `MISMATCH` without
changing the original HTTP outcome. `checkedAt` describes when this observation
was made; verification does not reconstruct deleted receiver state.

## Reliability Reports

Generate a report for an existing run, capturing its delivery records and one
bounded live receiver inspection:

```powershell
$report = Invoke-RestMethod -Method Post `
    "http://127.0.0.1:8080/api/v1/test-runs/$($run.id)/reports"
$report | Select-Object id, runId, generatedAt, ruleVersion, verdict
$report.checks | Format-Table code, verdict, reason, detail -Wrap
```

The API returns `201 Created` with a `Location` pointing to the stored report.
`FAIL` and `UNVERIFIED` are valid report conclusions, not API errors. Each POST
creates a new report ID; it does not send another webhook, resume retries, or
reset the receiver. An unfinished run can be reported, but incomplete checks
remain `UNVERIFIED`.

Rule version 3 evaluates two checks, preserving earlier completed-scenario
criteria and stopped-run handling while adding versioned profile-state evidence:

| Check | Evidence required for `PASS` |
| --- | --- |
| `DELIVERY_EXPECTATION` | Complete successful HTTP responses for every planned happy-path/duplicate delivery, a final successful response within the transient retry policy, or a complete HTTP 401 for the invalid-signature scenario |
| `RECEIVER_EFFECTS` | Receiver counters and any profile target match: one processed event/notification for single-event scenarios, zero for invalid signatures, or two events/no notifications plus the newest profile for out-of-order updates |

The overall verdict is `FAIL` if either check has a confirmed contradiction,
`PASS` only if both checks pass, and `UNVERIFIED` otherwise. A complete unexpected
HTTP response or an observed counter mismatch supplies failure evidence.
Transport failures, unavailable/unsupported receiver inspection, and incomplete
or inconsistent delivery records do not establish success. An unrelated error
such as HTTP 500 does not prove that an invalid signature was rejected correctly.

For example, three accepted duplicate deliveries with one notification yield
`PASS`; three notifications yield `FAIL`, even though all requests returned
success. A sender timeout with one observed notification remains `UNVERIFIED`
because the HTTP delivery check is not confirmed. These rules compare evidence,
not the receiver's SAFE/BROKEN label.

Each check includes a stable reason, a plain-language explanation, and references
to the captured attempt IDs or observation timestamp. The report stores run,
endpoint, and event IDs; attempt outcomes, statuses, durations, and timestamps;
expected/observed counters and receiver mode; and the observation's availability
reason. Out-of-order reports also capture the minimal fictional profile-state
values being compared. It excludes complete event payloads, destination URLs, response bodies, and signing
material. Snapshots are limited to 64 KiB and persisted with the policy version
in Flyway migration V8.

Read a stored report or list its run's reports without contacting the receiver:

```powershell
Invoke-RestMethod "http://127.0.0.1:8080/api/v1/reliability-reports/$($report.id)"
Invoke-RestMethod "http://127.0.0.1:8080/api/v1/test-runs/$($run.id)/reports?limit=20&offset=0"
```

Report reads return their original evidence and conclusions, not a new inspection
or a reinterpretation under current policy. A later receiver reset or outage
does not rewrite an earlier report; a new POST captures the new state. History
contains metadata only, ordered by `generatedAt DESC, id DESC`, with `limit`
1-100 (default 20), non-negative `offset`, and `hasMore`. An existing run with
no reports has an empty history; unknown runs/reports return `404`. Responses
use `Cache-Control: no-store`. Offset pages are not a frozen snapshot during
concurrent report creation.

Previously stored version 1 and 2 reports remain readable without re-evaluation
or optional new fields being added to their delivery snapshots. New reports
capture the run's configured execution budget when available. Reset deletes
receiver-side state for that run only; it does not delete backend run records,
attempts, or stored report evidence.

Verdicts apply to this local scenario's captured evidence. Receiver counters
are self-reported at inspection time, not an independent audit or a guarantee
about production behavior or cryptographic security. An HTTP 401 plus zero
effects matches the invalid-signature scenario's observable expectations;
it does not prove the internal cause of rejection. Resets or other changes
before inspection affect what a newly generated report observes.

## Inspect Webhook Endpoints

| Method | Path | Result |
| --- | --- | --- |
| `POST` | `/api/v1/webhook-endpoints` | Register an endpoint; `201 Created` |
| `GET` | `/api/v1/webhook-endpoints` | List a bounded page; `200 OK` |
| `GET` | `/api/v1/webhook-endpoints/{id}` | Retrieve a stored endpoint; `200 OK` |

List endpoints and retrieve the endpoint registered above:

```powershell
Invoke-RestMethod "http://localhost:8080/api/v1/webhook-endpoints?limit=20&offset=0"
Invoke-RestMethod "http://localhost:8080/api/v1/webhook-endpoints/$($endpoint.id)"
```

The list response has `items`, `limit`, `offset`, and `hasMore`. Each item has
only `id`, `name`, `url`, and `createdAt`. `limit` defaults to 20 and accepts
1 through 100; `offset` defaults to 0 and accepts non-negative 32-bit integers.
Use `offset + limit` to request the next page when `hasMore` is true. An empty
result returns an empty `items` array, not a `404`.

Endpoints are ordered by `createdAt` descending, then UUID descending to break
ties. Offset pagination is not a snapshot: concurrent registrations can move
items between pages. Lookup IDs must use canonical UUID format; uppercase hex
digits are accepted. A valid but unknown UUID returns `404`.

Inspection returns stored records even if a URL is no longer allowed by the
current destination policy. Reading a record does not contact its receiver or
authorize delivery to it.

## API Errors

Application API errors use `application/problem+json` with a stable `code`:

```json
{
  "type": "about:blank",
  "title": "Not Found",
  "status": 404,
  "detail": "No webhook endpoint exists with this ID.",
  "instance": "/api/v1/webhook-endpoints/00000000-0000-4000-8000-000000000001",
  "code": "ENDPOINT_NOT_FOUND",
  "errors": []
}
```

| HTTP status | Codes |
| --- | --- |
| `400` | `VALIDATION_FAILED`, `INVALID_JSON`, `DESTINATION_NOT_ALLOWED`, `INVALID_ENDPOINT_ID`, `INVALID_RUN_ID`, `INVALID_PAGINATION`, `INVALID_PARAMETER`, `INVALID_REQUEST` |
| `404` | `ENDPOINT_NOT_FOUND`, `RUN_NOT_FOUND`, `ROUTE_NOT_FOUND` |
| `405` | `METHOD_NOT_ALLOWED` (includes the `Allow` header) |
| `406` | `NOT_ACCEPTABLE` |
| `413` | `REQUEST_TOO_LARGE` |
| `408` | `RUN_DEADLINE_EXCEEDED` before run creation |
| `429` | `RUN_CAPACITY_EXCEEDED`, with `Retry-After: 1` |
| `415` | `UNSUPPORTED_MEDIA_TYPE` |
| `500` | `INTERNAL_ERROR` |
| `503` | `SIGNING_NOT_CONFIGURED` |

Validation errors include an `errors` array of `{ "field": "name", "message":
"must not be blank" }` entries. Other errors return an empty array. Responses
omit rejected body/query values, exception messages, SQL, and stack traces.
`instance` is the request path without its query string. Use `code` for client
logic rather than parsing the explanatory English text.

## Swagger And OpenAPI

With the backend running, open [Swagger UI](http://localhost:8080/swagger-ui.html).
The [OpenAPI JSON](http://localhost:8080/v3/api-docs) describes the endpoint and test run APIs,
request limits, pagination, public response fields, and error schemas. Actuator
endpoints are excluded from this specification.

Swagger UI loads its assets locally and uses the local API definition, without
the sample Petstore definition or remote schema validation. Its API calls use
the same destination policy and validation as any other client. A POST from
Swagger UI creates a real record in the local database.

## Webhook Event Envelope

The `com.hookfault.events` package provides versioned events for in-process
creation. A `demo.user.created` event has this structure (formatted here for
readability):

```json
{
  "schemaVersion": 1,
  "id": "00000000-0000-4000-8000-000000000001",
  "type": "demo.user.created",
  "occurredAt": "2026-11-06T10:00:00.123456789Z",
  "runId": "00000000-0000-4000-8000-000000000002",
  "payload": {
    "userId": "00000000-0000-4000-8000-000000000003",
    "displayName": "Demo user"
  }
}
```

| Field | Meaning |
| --- | --- |
| `schemaVersion` | Envelope format version; currently `1` |
| `id` | Logical event UUID, retained when the same event is sent again |
| `type` | `demo.user.created` or `demo.user.profile.updated` |
| `occurredAt` | Original event time as a UTC ISO-8601 instant |
| `runId` | Scenario-run UUID supplied by the caller |
| `payload` | Typed fictional user data: UUID `userId`, `displayName`, and a positive integer `version` for profile updates only |

All six envelope fields and the user/name payload fields are required. Profile
updates additionally require `version`; created events omit it. Unsupported
versions and event types are rejected when reading the model. `displayName`
must be non-blank and at most 100 characters. Use fictional data only; the
built-in factory uses the label `Demo user`.

`WebhookEventFactory.userCreated(runId, userId)` generates a new event UUID and
uses a UTC clock for its timestamp. `WebhookEventSerializer.serialize(event)`
produces compact UTF-8 JSON with a fixed field order, UTC textual timestamps,
and the existing 16 KiB payload limit. These writer settings do not change the
application's REST JSON settings.

The returned `SerializedWebhookEvent` retains the envelope and its original
bytes. `bodyBytes()` returns defensive copies of those bytes, and `size` is
their byte length. Reuse this serialized result for retries or deliberate
duplicates. Calling the factory again creates a different logical event,
even if its user and run IDs are unchanged.

This is HookFault's wire format, not a general JSON canonicalization algorithm.
Equivalent JSON can have different bytes after changes to whitespace, escaping,
or property order; retain the original bytes rather than parse and reserialize
them for signature verification.

## Webhook Signing

`WebhookEventSigner.sign(event, secret, sentAt)` signs a serialized event using
HMAC-SHA256. The caller supplies raw secret bytes (at least 32 bytes) and a send
time. Use a randomly generated shared secret; never commit it or include it
in an HTTP header. The signer has no default key.

| Header | Value |
| --- | --- |
| `X-HookFault-Timestamp` | Send time in decimal Unix seconds, without fractional digits |
| `X-HookFault-Signature` | `v1=` followed by 64 lowercase hexadecimal digits |

The signed input is the ASCII timestamp, one literal period, then the exact
JSON body bytes, with no extra separator or trailing newline:

```text
HMAC-SHA256(secret, ASCII(timestamp + ".") || rawBody)
```

`||` means byte concatenation. The `v1=` prefix identifies the signing format,
independently of the event's `schemaVersion`. The returned `SignedWebhookEvent`
holds both the headers and the serialized event so the same body can be used
without re-encoding it. A retry can sign the original body with a new send
timestamp; it retains the original event ID and `occurredAt`.

### Shared Demo Signing Key

Run the key generator before starting Compose. It creates
`.secrets/demo-signing-key` with 32 cryptographically random raw bytes, prints
no key material, and leaves an existing key unchanged. On Linux or macOS, the
equivalent is:

```sh
(umask 077; mkdir -p .secrets && set -C && openssl rand 32 > .secrets/demo-signing-key)
```

Compose mounts this same file into the backend and both receivers as
`/run/secrets/demo_signing_key`. The `HOOKFAULT_DEMO_SIGNING_KEY_FILE`
environment variable contains only the path. The secret directory is ignored
by Git and excluded from the Docker build contexts. Keep the file local, do
not put it in HTTP headers, and never reuse production credentials for this lab.

For direct launches outside Compose, set `HOOKFAULT_DEMO_SIGNING_KEY_FILE` to
the local file path in both processes. A configured file must be readable and
exactly 32 bytes; otherwise startup fails without logging its contents. If the
setting is absent, both apps can start, but configured signing is unavailable.
The backend signer can use the loaded key with `sign(event, sentAt)`.
Recreate the backend and both receiver containers after replacing the key so
all three load the new bytes.

### Receiver Verification

The receiver requires exactly one of each signing header. The timestamp must
be a nonnegative decimal Unix second with no leading zeros (except `0`).
It must be within 300 seconds of the receiver's current Unix second, including
both boundaries. The receiver computes the HMAC over the raw body using the
format above and compares the two 32-byte digests with `MessageDigest.isEqual`.

The normal `/webhooks` route responds as follows. The opt-in fault routes
apply their simulation only after the same authentication and event checks.

| Result | Response |
| --- | --- |
| Valid, supported event, including an already processed delivery | `204 No Content` |
| Valid signature and timestamp but invalid or unsupported JSON/event | `400 Bad Request` |
| Missing, duplicate, or malformed headers; invalid signature; timestamp outside the window | `401 Unauthorized` |
| No signing key configured | `503 Service Unavailable` |
| Body over 16 KiB | `413 Content Too Large` |

A valid `demo.user.created` event records a simulated welcome notification.
The receiver applies its own Flyway migration in the `hookfault_receiver`
schema. Event/effect records store only identifiers and database timestamps;
fault simulation additionally stores bounded run/profile counters. No real
notification is sent.

In SAFE mode, the primary key `(run_id, event_id)` survives process restarts and prevents
retries or simultaneous requests for the same event in the same run from
creating another notification. A single SQL statement claims the event and
inserts the notification together; a failed write does not keep the claim.
On `/webhooks`, both the first delivery and a valid duplicate return `204`.
The timestamp window still applies to every delivery, including duplicates.

### Inspect And Reset A Demo Run

Use the event's `runId` to inspect or clear only that run on the demo receiver:

| Method | Path | Response |
| --- | --- | --- |
| GET | `/demo/runs/{runId}` | `200` with `runId`, `processedEventCount`, and `welcomeNotificationCount` |
| GET | `/demo/runs/{runId}/faults` | `200` with the run's applied fault counters |
| DELETE | `/demo/runs/{runId}` | `204` after clearing event/effect rows and fault counters for that run |

Both inspection responses additionally include the receiver's `mode`.
Each endpoint operates only on the current mode's tables.
The run snapshot GET additionally returns `X-HookFault-Receiver: demo-v2` and
a `profiles` array for the backend's explicit effect-verification client.
The array contains up to two profile records, ordered by user ID; an exact
single-user target can only match exactly one record. Unknown/reset runs have
an empty array. All fields are read together in one database snapshot.

A valid but unknown run returns zero counts. Resetting it is a no-op. An invalid
UUID returns `400`. There is no bulk reset. Use these endpoints only on the local
demo receiver; they are not authenticated.

For example, use the following PowerShell commands with the UUID of your test run:

```powershell
$runId = '00000000-0000-4000-8000-000000000002'
$runUrl = "http://127.0.0.1:8090/demo/runs/$runId"
Invoke-RestMethod $runUrl
# Delete this run's receiver state only:
Invoke-RestMethod -Method Delete $runUrl
Invoke-RestMethod $runUrl
```

Inspection reads both counts in one database snapshot. Reset removes the
profile state, notifications, processed IDs, and fault counters in one transaction. Processing
and resets within the same mode/run are serialized in PostgreSQL; a valid delivery that runs
after reset can populate the run again. Pause deliveries before resetting
when you want the run to stay empty.

The receiver's `V2__create_receiver_faults.sql` adds the per-run/profile fault
table without modifying its published V1 migration or existing event/effect
rows. Database constraints also enforce the fixed fault limits.

`V3__create_broken_receiver_state.sql` creates the isolated BROKEN tables and
preserves the published V1/V2 migrations and all SAFE records. BROKEN assigns
a new processing UUID per accepted delivery instead of deduplicating on event
identity. Processing and its fictional notification still commit together.

`V4__create_profile_state.sql` adds mode-isolated profile tables without changing
old receipts, notifications, fault budgets, or published migrations. SAFE claims
an event and applies its version-guarded profile upsert atomically. BROKEN records
each delivery and replaces profile state with the last arrival. Profile reset
is scoped to the current mode/run and leaves other modes/runs untouched.

## Signed Webhook Delivery

`WebhookDeliveryClient.deliver(url, signedEvent)` sends a single HTTP POST with
the exact serialized event bytes and its `X-HookFault-Timestamp` and
`X-HookFault-Signature` headers. Sign the serialized event immediately before
delivery using the shared demo key; the key itself is never transmitted.

The client revalidates the destination on every call. It uses a 2-second
connection timeout and a 5-second overall deadline, including reading the
response body. Responses are limited to **16 KiB (16,384 bytes)** as bytes arrive,
including chunked responses without `Content-Length`. Exceeding either limit
cancels the exchange instead of waiting for the rest of the body. Redirects
are returned as HTTP responses, never followed.

The result distinguishes a complete HTTP response (status and bounded raw body)
from `TIMEOUT`, `RESPONSE_TOO_LARGE`, or `NETWORK_ERROR`. A failure includes an
HTTP status only if response headers were received. A `400` or `500` with a
complete body is still an HTTP response, not a transport failure. Partial bodies
and raw exception messages are not returned. The client does not retry.

A response is HTTP evidence only: even a `2xx` does not prove that the receiver
processed the event correctly. A timeout also does not prove that processing
failed; inspect the receiver's run state to check the fictional side effect.

## Delivery Attempt Records

`WebhookDeliveryService.deliver(endpointId, signedEvent, attemptNumber)` delivers
to a registered endpoint and records the attempt in PostgreSQL. It checks the
stored destination and payload limit before creating an `IN_PROGRESS` record,
then performs the signed HTTP call and stores its outcome.

Each record contains its ID, endpoint ID, run ID, event ID, attempt number,
start/completion timestamps, elapsed milliseconds, observed HTTP status, and
failure reason. Timestamps come from PostgreSQL; elapsed time is measured with
a monotonic clock around the HTTP call, excluding database writes.

| Outcome | Meaning |
| --- | --- |
| `IN_PROGRESS` | Recorded before the HTTP call; no final result recorded |
| `HTTP_RESPONSE` | A complete bounded response, including `3xx`, `4xx`, and `5xx` |
| `FAILED` | `TIMEOUT`, `RESPONSE_TOO_LARGE`, `NETWORK_ERROR`, `INTERRUPTED`, or `INTERNAL_ERROR` |

HTTP status is nullable: a connection failure has no status, while a body
timeout or size-limit failure can retain a status received with the headers.
Records contain no request/response bodies, URLs, signing headers, keys, or
raw exception messages. `HTTP_RESPONSE` does not imply successful processing;
inspect the status and the demo receiver's run state.

Attempt numbers are positive and supplied by the caller. Reusing the same
number for the same run, event, and endpoint is rejected before another HTTP
call. Intentional redeliveries use distinct numbers; the service does not retry.

The service rejects calls inside an existing database transaction. Each write
uses a short transaction: the initial insert commits before HTTP, and the
completion write happens afterward. If the
initial insert fails, nothing is sent. If the process stops or completion cannot
be recorded, the row remains `IN_PROGRESS`; it is not automatically retried or
reported as success. A database error after HTTP does not undo receiver effects.

## Destination And Request Policy

The default allowlist contains these exact origins:

| Origin | Intended receiver location |
| --- | --- |
| `http://localhost:8090` | Same host or container as the backend |
| `http://127.0.0.1:8090` | Same host or container, IPv4 loopback |
| `http://[::1]:8090` | Same host or container, IPv6 loopback |
| `http://demo-receiver:8090` | Docker service named `demo-receiver` |
| `http://demo-receiver-broken:8090` | Docker service named `demo-receiver-broken` |
| `http://host.docker.internal:8090` | Host machine from Docker Desktop |

Inside a container, `localhost` refers to that container, not to Windows. For a
receiver running on Windows while the backend runs in Docker Desktop, register
`http://host.docker.internal:8090/webhooks` instead of `localhost`.

Matching uses the parsed scheme, hostname, and effective port. Paths and query
strings do not grant access to a different origin. Other ports, private-network
addresses, public hosts, wildcard hosts, credentials, and fragments are not
accepted by default. Hostnames are case-insensitive; alternate numeric IP forms,
trailing-dot hostnames, and encoded hostnames are not aliases in the allowlist.

To use a different demo port, replace `hookfault.webhooks.allowed-origins` in
`backend/src/main/resources/application.yml` with explicit origins. Configuration
is restricted to the six supported hostnames above; an empty list or an origin
with a path, query, credentials, or fragment prevents application startup. There
is no API for changing this policy. Restrict the list to the receivers you use.

Incoming HTTP request bodies and prepared outbound JSON payloads are limited
to **16 KiB (16,384 bytes)**, independently of the field character limits. An
oversized incoming body returns HTTP `413 Content Too Large` before JSON
deserialization or database writes. The limit also applies when a request has
no `Content-Length`, including chunked requests.

The outbound request factory rechecks the destination, including URLs loaded
from existing database records. The HTTP client never follows redirects, even
to another allowed origin, and does not use system proxies. Its connection
timeout is 2 seconds; prepared requests have a 5-second HTTP request timeout.
The delivery client additionally enforces the overall response deadline and
byte limit described above, rather than relying on the request timeout alone.

This is a local-demo policy, not a production SSRF sandbox. It trusts the
machine's loopback configuration and Docker's hostname resolution. Only run
receivers you control, and do not expose the backend to untrusted callers.

## Database Migrations

Flyway applies versioned SQL migrations automatically when the backend starts
and records their versions and checksums in `flyway_schema_history`.

Migration files are in `backend/src/main/resources/db/migration/`.
`V1__create_webhook_endpoints.sql` creates the `webhook_endpoints` table:

| Column | Type | Constraints |
| --- | --- | --- |
| `id` | UUID | Primary key |
| `name` | VARCHAR(100) | Required, non-blank |
| `url` | VARCHAR(2048) | Required, non-blank |
| `created_at` | TIMESTAMPTZ | Required, defaults to the database transaction timestamp |

Already-applied migrations are not executed again on restart. Add a new
versioned migration for subsequent schema changes rather than editing one
that has already been applied.

`V2__create_webhook_delivery_attempts.sql` adds `webhook_delivery_attempts`,
with an endpoint foreign key, a unique run/event/endpoint/attempt-number
combination, and constraints on outcomes, status codes, and completion fields.
It preserves existing endpoints and does not change `V1`.

`V3__create_webhook_test_runs.sql` adds `webhook_test_runs` with the endpoint,
scenario, lifecycle timestamps/status, event ID, and immutable serialized event
bytes (at most 16 KiB). Existing endpoints and delivery attempts are preserved;
`V1` and `V2` remain unchanged.

`V4__add_duplicate_delivery_scenario.sql` adds `DUPLICATE_DELIVERY` and a
persisted `planned_deliveries` count constrained to the scenario's fixed count
(one or three). Existing happy-path runs keep their event bytes and default to
one planned delivery; earlier migration files are unchanged. Inspection reads
all planned attempts matching the run, event, and endpoint in one consistent
database snapshot and excludes attempt numbers outside the run's persisted cap.

`V5__add_invalid_signature_scenario.sql` permits `INVALID_SIGNATURE` with
exactly one planned delivery. It changes only scenario/count constraints and
preserves existing happy-path and duplicate runs. Earlier migrations remain
unchanged. No signatures or derived reaction fields are added to the tables.

`V6__add_transient_failure_retries.sql` permits `TRANSIENT_FAILURE` with one
initial delivery and three maximum attempts. It adds `max_attempts`, backfills
existing runs with their previous planned counts, and preserves their event
bytes, attempts, lifecycle, and scenario behavior. Earlier migrations remain
unchanged. Retry inspection uses the persisted cap rather than hiding attempts
beyond the initial delivery.

`V7__index_test_run_history.sql` adds the `(created_at DESC, id DESC)` index for
run-history pagination. It preserves existing events, run states, attempts,
and the published V1-V6 migrations. Attempt pages use the existing unique
run/event/endpoint/attempt-number index and read parent existence and page
contents in one statement.

`V8__create_reliability_reports.sql` adds bounded JSON evidence snapshots with
a run foreign key, policy version, stored verdict, and a
`(run_id, generated_at DESC, id DESC)` history index. Existing events, run
states, attempts, and published migrations are unchanged.

`V9__bound_run_execution.sql` adds nullable historical execution limits and
terminal `TIMED_OUT`/`INTERRUPTED` run states. It permits report rule versions
1 and 2, using version 2 for new reports without rewriting version 1 rows,
their JSON snapshots, timestamps, or conclusions. Earlier migrations are unchanged.

`V10__add_out_of_order_scenario.sql` adds an immutable ordered event plan per run,
backfills existing single-event bytes without reserialization, permits the fixed
two-delivery out-of-order scenario, and enables report rule version 3. Existing
run columns, attempts, and version 1/2 report snapshots remain unchanged.

## Tests

With Docker Desktop running, execute from the repository root:

```powershell
.\backend\mvnw.cmd -f backend/pom.xml test
```

Run and scenario tests can also be selected explicitly:

```powershell
.\backend\mvnw.cmd -f backend/pom.xml "-Dtest=DuplicateDeliveryScenarioTest,InvalidSignatureScenarioTest,TransientFailureScenarioTest,WebhookTestRunControllerTest,WebhookTestRunServiceTest,WebhookTestRunRepositoryTest,WebhookTestRunHttpTest,WebhookTestRunHistoryTest" test
```

They cover the real registration/run/inspection HTTP flow against PostgreSQL
and a signature-verifying loopback receiver, unchanged stored/sent bytes,
concurrent isolated runs, in-progress inspection, failed deliveries, safe API
errors, live OpenAPI schemas, and upgrades from V2/V3. Duplicate tests check
identical signed event bodies, three distinct ordered attempt records, partial
inspection, mixed HTTP outcomes, strict scenario validation, and isolation
between concurrent runs. Invalid-signature tests verify a well-formed but
incorrect HMAC with unchanged JSON/timestamp, explicit rejection, unexpected
acceptance, other responses, timeouts, unavailable receivers, incomplete
responses, and V4 upgrades. Controller and service tests alone do not require
Docker.

Retry tests verify exact backoff, the three-attempt cap, early success,
permanent rejection, transport failure classification, cancellation, storage
failures, concurrent run isolation, in-progress inspection, original signed
body bytes, and V5 migration upgrades. Real HTTP tests verify recovery after
a timeout and that inspection never triggers another send.

History tests cover default/maximum page sizes, timestamp ties, multiple pages,
empty versus unknown runs, retries beyond the initial attempt, unfinished
evidence, record isolation, safe parameter errors, live OpenAPI schemas, and
V6 migration upgrades. They also check that history reads neither deliver
webhooks nor change run/attempt records, and avoid deserializing stored event
bodies in metadata and attempt pages.

Effect-verification unit tests run without PostgreSQL:

```powershell
.\backend\mvnw.cmd -f backend/pom.xml "-Dtest=ReceiverSnapshotDecoderTest,ReceiverInspectionClientTest,ReceiverEffectVerificationServiceTest" test
```

They cover counter comparison independent of HTTP outcome/mode, strict response
decoding, missing evidence, unsupported receivers, query/header stripping,
redirect rejection, complete-response deadlines, byte limits, and network errors.
`ReceiverEffectVerificationHttpTest` requires Docker and verifies the live API,
unchanged stored evidence, reset-sensitive observations, and no inspection from
ordinary GETs. Receiver tests check the protocol header in both modes.

Report policy and service tests run without Docker:

```powershell
.\backend\mvnw.cmd -f backend/pom.xml "-Dtest=ReliabilityReportPolicyTest,ReliabilityReportServiceTest" test
```

They cover verdict precedence, accepted-but-duplicated effects, invalid-signature
expectations, bounded retry recovery, transport uncertainty, incomplete evidence,
and read/write behavior. `ReliabilityReportHttpTest` requires Docker and verifies
real PostgreSQL snapshots, unchanged delivery records, reset-sensitive new
reports versus immutable old reports, pagination and timestamp ties, safe API
errors, OpenAPI schemas, and V7 upgrades with storage constraints.

Execution-limit tests cover monotonic deadlines, admission without queues,
permit release, interruption preservation, clamped retry waits, and bounded
HTTP exchanges. `BoundedTestRunHttpTest` requires Docker and verifies real
`429` responses without writes/sends, persisted deadline outcomes, database
timeouts, V8 upgrades, and unchanged version 1 reports after receiver-state reset
and version 2 report generation.

Out-of-order tests cover distinct signed event identities, precommitted event
plans, attempt-to-event mapping, partial inspection, write rollback before any
send, legacy receiver capability, and final profile comparison despite identical
HTTP/counter outcomes. Receiver tests verify real authenticated updates, stale
and duplicate handling, concurrent SAFE updates, deliberate BROKEN regression,
mode/run/reset isolation, and profile inspection bounds. Migration tests preserve
legacy event bytes and reports. Both modules' complete suites require Docker.

The startup integration tests launch the application on a random HTTP port and
use a real PostgreSQL 16 database managed by Testcontainers. They verify the
database connection and the HTTP health response, including database health.

Migration integration tests also verify the schema, its constraints, Flyway
validation, and preservation of existing data when migrations run again.

Request validation, controller, destination policy, request-size, and HTTP
client tests run without Docker:

```powershell
.\backend\mvnw.cmd -f backend/pom.xml "-Dtest=ApiErrorContractTest,RegisterWebhookEndpointRequestValidationTest,WebhookEndpointControllerTest,WebhookEndpointServiceTest,WebhookDestinationPolicyTest,ApiRequestBodyLimitFilterTest,WebhookHttpPolicyTest,RequestLimitsHttpTest" test
```

Controller tests use Mockito's subclass mock maker with reflection-based member
access for Spring service mocks, without dynamically attaching a Java agent.

Registration integration tests use real HTTP requests and PostgreSQL to verify
persisted responses, rejection of invalid input without database writes, and
absence of outgoing webhooks during registration.

Local HTTP stubs verify that 301, 302, 303, 307, and 308 responses never trigger
a second request, including relative redirects and redirects to allowed origins.
The tests also cover request timeouts, destination parser bypass attempts,
exact-size bodies, multibyte input, and bodies sent without `Content-Length`.

Query integration tests verify stored-record lookup, the registration `Location`
header, stable ordering, pagination boundaries, empty results, and invalid IDs.
Error contract tests verify the shared response shape and that sensitive input
is not echoed. Real HTTP tests also check the generated OpenAPI schemas and
that Swagger UI and its assets are served successfully.

Signed delivery tests also run without Docker:

```powershell
.\backend\mvnw.cmd -f backend/pom.xml "-Dtest=BoundedResponseSubscriberTest,WebhookDeliveryClientTest" test
```

They use real loopback HTTP stubs to verify signed UTF-8 bytes, HTTP errors,
redirect rejection, exact/oversized fixed-length and chunked responses, stalled
headers, continuously slow bodies, connection failures, truncated bodies, and
interruption cleanup. Subscriber tests check cancellation and byte limits
across multiple buffers, including late subscriptions after cancellation.

Delivery persistence tests require Docker Desktop:

```powershell
.\backend\mvnw.cmd -f backend/pom.xml "-Dtest=WebhookDeliveryServiceTest,WebhookDeliveryAttemptRepositoryTest,WebhookDeliveryPersistenceTest" test
```

They verify upgrades from an existing V1 schema, database constraints, real HTTP
outcomes, concurrent attempts, committed in-progress records, cancellation,
and database-write failures without false success or duplicate HTTP sends.
`WebhookDeliveryServiceTest` alone runs without Docker.

Event tests run independently without Docker:

```powershell
.\backend\mvnw.cmd -f backend/pom.xml "-Dtest=WebhookEventEnvelopeTest,WebhookEventFactoryTest,WebhookEventSerializerTest" test
```

They verify required metadata, schema versions, fictional payload constraints,
the exact version-one JSON bytes, Unicode/escaping, round trips, and defensive
byte copies. A fixed test clock separates new-event identity from repeated
reads of the same serialized event.

Signing tests also run without Docker:

```powershell
.\backend\mvnw.cmd -f backend/pom.xml "-Dtest=WebhookEventSignerTest" test
```

They cover a known [RFC 4231 vector](https://www.rfc-editor.org/rfc/rfc4231#section-4.2),
an independent UTF-8 webhook vector, and changes to the body, timestamp, and key.

Testcontainers starts an isolated database on an available port and cleans it
up after the test run. No `docker compose up` is needed, and the tests do not
use the Compose database or its persistent volume. The first run may take
longer while Docker downloads the required images. Without Docker, the tests
fail rather than being silently skipped.

Maven and the forked test JVM each use a 64 MiB initial heap and a 512 MiB
maximum heap. Kotlin compilation runs inside the Maven process without a
separate compiler daemon. These limits apply to Java heaps, not total process
memory; Docker and the operating system also need available memory.

## Local Configuration And Safety

The published ports (8080, 8090, 8091, and 5432) are bound to loopback only. The database is
named `hookfault` and persists in the `hookfault-postgres` Docker volume.
When run directly on the host, the backend and demo receiver also bind to
`127.0.0.1` by default. Compose overrides their internal listening address,
but keeps the published host ports on loopback.

The default database password, `hookfault`, is a local development placeholder,
not a production credential. To override it, create a local `.env` using
`.env.example`; `.env` is ignored by Git. PostgreSQL only applies this password
when initializing an empty data volume. Changing `.env` alone does not rotate
an existing database password.

Intended for local development with fictional data and endpoints you own or
have permission to test. Do not expose this environment publicly or commit
real secrets.
