<<<<<<< .mine
# Real-Time Instant Payment Fraud & AML Decisioning Engine

A Kotlin + Spring Boot event-driven service that scores every instant payment for fraud and AML risk
=======
# Real-Time-Fraud-AML-Decisioning
Real-Time Instant Payment Fraud &amp; AML Decisioning Engine

>>>>>>> .theirs


# Real-Time Instant Payment Fraud & AML Decisioning Engine

A Kotlin + Spring Boot event-driven service that scores every instant payment for fraud and AML risk
**before** it is released, and returns one of four decisions: `APPROVE`, `STEP_UP`, `HOLD` or `REJECT`.

> **Status:** starter with a working demo. The pipeline, seed data, rules, demo scenario runner, REST API
> and web UI are in place; live Redis velocity, p50/p95/p99 latency metrics and ISO 20022
> `pacs.008` ingestion are implemented; remaining production pieces (real sanctions list, outbox, DLT)
> are marked with `// TODO` and map onto the 10-day roadmap below.

## Architecture

```
                 +----------------------+
 UI / REST API / ¦   payments.raw       ¦
 demo runner --? ¦  (Payment)           ¦
                 +----------------------+
                            ¦ RawPaymentConsumer
                            ?
                 +----------------------+        +---------------+
                 ¦  EnrichmentService   ¦?------?¦ Redis         ¦  velocity counters
                 ¦  - customer baseline ¦        +---------------+
                 ¦  - payee history     ¦        +---------------+
                 ¦  - velocity snapshot ¦?------?¦ Profile store ¦  (TODO)
                 +----------------------+        +---------------+
                            ¦ PaymentEventProducer
                            ?
                 +----------------------+
                 ¦ payments.enriched    ¦
                 ¦ (EnrichedPayment)    ¦
                 +----------------------+
                            ¦ EnrichedPaymentConsumer
                            ?
                 +----------------------+
                 ¦  DecisionService     ¦
                 ¦  +----------------+  ¦
                 ¦  ¦ RuleEngine     ¦  ¦  NewPayeeRule · AmountAnomalyRule
                 ¦  ¦ List<FraudRule>¦  ¦  VelocityRule · SanctionsFuzzyMatchRule
                 ¦  +----------------+  ¦  MulePatternRule
                 ¦  score ? action      ¦
                 +----------------------+
                        ¦         ¦
             audit      ¦         ¦ publish
                        ?         ?
              +--------------+  +----------------------+
              ¦ PostgreSQL   ¦  ¦ decisions            ¦
              ¦decision_audit¦  ¦ (RiskDecision)       ¦
              +--------------+  +----------------------+
```

Mermaid version:

```mermaid
flowchart LR
    A[Payment rails / simulator] -->|Payment| B[(payments.raw)]
    B --> C[RawPaymentConsumer]
    C --> D[EnrichmentService]
    D <-->|velocity counters| R[(Redis)]
    D -->|EnrichedPayment| E[(payments.enriched)]
    E --> F[EnrichedPaymentConsumer]
    F --> G[DecisionService]
    G --> H[RuleEngine]
    H --> H1[NewPayeeRule]
    H --> H2[AmountAnomalyRule]
    H --> H3[VelocityRule]
    H --> H4[SanctionsFuzzyMatchRule]
    H --> H5[MulePatternRule]
    G -->|audit| P[(PostgreSQL)]
    G -->|RiskDecision| I[(decisions)]
```

### Pipeline stages

| Stage | Input | Component | Output |
|---|---|---|---|
| Ingest | payment instruction | producer / upstream adapter | `payments.raw` |
| Enrich | `payments.raw` | `RawPaymentConsumer` ? `EnrichmentService` | `payments.enriched` |
| Decide | `payments.enriched` | `EnrichedPaymentConsumer` ? `DecisionService` ? `RuleEngine` | `decisions` + audit row |

Messages are keyed by **debtor customer id**, so one customer's payments stay on one partition and are
processed in order, which keeps velocity checks consistent.

### Decision mapping

| Condition | Action |
|---|---|
| Sanctions hard stop | `REJECT` |
| score = 85 | `REJECT` |
| score = 60 | `HOLD` |
| score = 30 | `STEP_UP` |
| otherwise | `APPROVE` |

Thresholds live in `fraud.engine.thresholds` in `application.yml`.

## Why instant payments fraud matters

- **SEPA Instant and the 10-second window.** Under the EU Instant Payments Regulation (EU) 2024/886,
  euro instant credit transfers must be credited to the payee within **10 seconds**, around the clock.
  The bank cannot call the customer back or hold the payment for hours of review the way it could with
  a next-day SEPA transfer. Fraud and AML checks must finish in a few hundred milliseconds, inline.
- **Irrevocability.** Once settled, an instant payment generally cannot be recalled without the
  beneficiary's consent. Prevention before release is the only reliable control.
- **Authorised Push Payment (APP) scams.** The victim is manipulated into authorising the payment
  themselves (invoice redirection, impersonation of a bank or official, romance or investment scams).
  Credentials and strong customer authentication look legitimate, so detection has to rely on
  behaviour: new payee, unusual amount, velocity, device and channel context.
- **Verification of Payee (VoP).** The regulation requires PSPs to check whether the payee name matches
  the account holder and warn the payer of a mismatch or close match before authorisation. VoP results
  are a strong feature for the decisioning engine (see `VopResult`, `VOP_NO_MATCH`).
- **Real-time AML and sanctions screening.** Screening against sanctions lists also has to happen
  before release, and fuzzy name matching produces false positives that need explainable reason codes.
- **Mule accounts and velocity.** Fraud proceeds are often moved quickly through mule accounts, so
  short-window velocity counters (Redis) are a core signal.

## Project structure

```
src/main/kotlin/com/fintech/fraud/
+-- FraudDecisioningApplication.kt   # Spring Boot entry point
+-- config/
¦   +-- FraudEngineProperties.kt     # fraud.engine.* typed properties
+-- domain/
¦   +-- Payment.kt                   # raw payment event
¦   +-- EnrichedPayment.kt           # payment + customer + payee + velocity context
¦   +-- Customer.kt                  # profile and behavioural baseline
¦   +-- RiskDecision.kt              # RuleHit, RuleEvaluationResult, RiskDecision
¦   +-- Enums.kt                     # DecisionAction, PaymentRail, CustomerRiskTier, RuleCategory, ReasonCode
+-- kafka/
¦   +-- KafkaConfig.kt               # topic beans
¦   +-- PaymentEventProducer.kt
¦   +-- RawPaymentConsumer.kt
¦   +-- EnrichedPaymentConsumer.kt
+-- api/
¦   +-- PaymentController.kt         # REST API for the web UI (+ POST /api/payments/iso20022)
+-- velocity/
¦   +-- VelocityTracker.kt           # live sliding-window interface
¦   +-- RedisVelocityTracker.kt      # Redis ZSET per customer + circuit breaker
¦   +-- InMemoryVelocityWindow.kt    # fallback window when Redis is down
+-- metrics/
¦   +-- PipelineMetrics.kt           # Micrometer e2e + rule latency timers, p50/p95/p99 snapshot
+-- iso20022/
¦   +-- Iso20022Pacs008Parser.kt     # XXE-safe pacs.008 -> Payment parser
+-- demo/
¦   +-- SyntheticDataGenerator.kt    # 4 scenario presets + payment builder
¦   +-- DemoScenarioRunner.kt        # @Profile("demo") runner, prints results table
+-- seed/
¦   +-- SeedData.kt                  # seeded customers, payee risk, stub sanctions list
+-- rules/
¦   +-- FraudRule.kt                 # pluggable rule interface
¦   +-- NewPayeeRule.kt
¦   +-- AmountAnomalyRule.kt
¦   +-- VelocityRule.kt
¦   +-- SanctionsFuzzyMatchRule.kt
¦   +-- MulePatternRule.kt
¦   +-- RuleEngine.kt
+-- service/
¦   +-- EnrichmentService.kt
¦   +-- DecisionService.kt
+-- persistence/
    +-- DecisionAuditEntity.kt
    +-- DecisionAuditRepository.kt

src/main/resources/
+-- application.yml
+-- static/                          # web demo UI: index.html, app.js, styles.css
```

## 10-day build roadmap

| Day | Milestone | Done when |
|---|---|---|
| 1 | Project skeleton, docker-compose infra, topics created | App starts against Kafka, Redis, Postgres; topics visible |
| 2 | Domain model + JSON serde + REST simulator endpoint that publishes to `payments.raw` | A posted payment shows up on `payments.raw` and is consumed |
| 3 | Enrichment: customer profile table + baseline seed data, payee history ? `isNewPayee` | `payments.enriched` carries real customer baseline |
| 4 | Redis velocity: sliding-window counters (sorted sets) per customer, snapshot in enrichment | Counters increase per payment and expire with the window ? (`RedisVelocityTracker`) |
| 5 | Rule engine: `NewPayeeRule`, `AmountAnomalyRule`, `VelocityRule`, score aggregation, thresholds | Unit tests per rule; decisions map to all four actions |
| 6 | Sanctions screening: load EU consolidated list, real fuzzy matching (Jaro-Winkler / token set), hard stop | Known sanctioned name ? `REJECT` with `SANCTIONS_MATCH` |
| 7 | Audit + reliability: Flyway migration, idempotent consumers, retry + dead-letter topics, transactional outbox | Replayed events do not create duplicate decisions |
| 8 | Observability: Micrometer metrics (decision counts, rule hits, p99 latency), structured logs, latency budget | Dashboard shows end-to-end decision latency ? (p50/p95/p99 on `/ops` + `/actuator/prometheus`) |
| 9 | Testing: Testcontainers integration tests (Kafka, Redis, Postgres), load test with a synthetic payment generator | Integration suite green in CI (GitHub Actions) |
| 10 | Polish: README diagrams, sample scenarios (APP scam, sanctions hit, normal payment), architecture decision notes | Repo publishable; demo script reproducible |

## Demo Scenarios

Four synthetic scenarios are defined in `SyntheticDataGenerator` and backed by seed data in `SeedData`
(four customers with different baselines; `CUST-1001` is low velocity, `CUST-1002` is a high-velocity
small business; one beneficiary account is flagged as a mule; a stub sanctions list holds fictional names).

| Scenario | Quick-fill button | Setup | Main signals | Score | Expected decision |
|---|---|---|---|---|---|
| `NORMAL_APPROVE` | Normal | `CUST-1001` pays known payee `NL02 ABNA 0123 4567 89`, €240 (typical) | none | 0 | `APPROVE` |
| `NEW_PAYEE_STEP_UP` | New Payee Step-Up | `CUST-1001` pays first-time payee, €1000 (~4x its €250 baseline) | `NEW_PAYEE` (+20), `AMOUNT_ANOMALY` (+30) | 50 | `STEP_UP` |
| `MULE_PATTERN_HOLD` | Mule Pattern | `CUST-1002` pays `LT12 1000 0111 0100 1000`, €1300 (normal for this customer) | `NEW_PAYEE` (+20), `MULE_ACCOUNT_PATTERN` (+45): 14 unrelated senders and 95% onward transfers in 6h | 65 | `HOLD` |
| `SANCTIONS_REJECT` | Sanctions Hit | `CUST-1001` pays "Viktor Petrov Exports", €300 | `SANCTIONS_MATCH` (fuzzy match to "Viktor Petrov Export", hard stop) | 100 (capped) | `REJECT` |

Rule weights: new payee 20, amount anomaly 30, velocity 25, mule pattern 45, sanctions 100 + hard stop.
Bands: = 30 `STEP_UP`, = 60 `HOLD`, = 85 `REJECT`.

### Run the demo scenario runner

The runner is a `CommandLineRunner` active only under the `demo` profile, so a normal `bootRun` never
fires it. It publishes the four payments to `payments.raw`, polls the audit table (default timeout 30s,
`fraud.demo.timeout-seconds`), prints a table of expected vs actual decision, score and reason codes,
then shuts the app down.

```bash
docker compose up -d

gradle runDemo
# equivalent:
gradle bootRun --args='--spring.profiles.active=demo'
# with a wrapper: ./gradlew runDemo   or   ./gradlew bootRun --args='--spring.profiles.active=demo'
```

Expected output (scores as designed):

```
SCENARIO               | EXPECTED | ACTUAL   | SCORE | RESULT | REASON CODES
NORMAL_APPROVE         | APPROVE  | APPROVE  |     0 | PASS   | -
NEW_PAYEE_STEP_UP      | STEP_UP  | STEP_UP  |    50 | PASS   | NEW_PAYEE,AMOUNT_ANOMALY
MULE_PATTERN_HOLD      | HOLD     | HOLD     |    65 | PASS   | NEW_PAYEE,MULE_ACCOUNT_PATTERN
SANCTIONS_REJECT       | REJECT   | REJECT   |   100 | PASS   | NEW_PAYEE,SANCTIONS_MATCH
```

## Web Demo UI

The public payment page is served by Spring Boot itself on port `8080`. The Bank Ops Dashboard lives separately at `/ops` behind a login (see below).

```bash
docker compose up -d
gradle bootRun          # default profile, no demo runner
```

Then open <http://localhost:8080>.

What you see: a header bar ("Instant Payments") with a **Bank Ops Portal ?** link, a left panel with the scenario quick-fill buttons and
the payment form, and a right panel with the live decision result and a session history table.

Live demo walkthrough:

1. Click **Normal**. The form fills with `CUST-1001`, €240, known payee. Click **Submit payment**.
   The result panel shows `PENDING`, then within about a second turns green **APPROVE**, score 0, no reason codes.
2. Click **New Payee Step-Up**, then **Submit payment**. Result: amber **STEP_UP**, score 50,
   reason codes `NEW_PAYEE`, `AMOUNT_ANOMALY`. Talk through the APP-scam angle: new payee plus an unusual amount.
3. Click **Mule Pattern**, then **Submit payment**. Result: orange **HOLD**, score 65,
   reason codes `NEW_PAYEE`, `MULE_ACCOUNT_PATTERN`. Talk through beneficiary-side mule intelligence.
4. Click **Sanctions Hit**, then **Submit payment**. Result: red **REJECT**,
   reason code `SANCTIONS_MATCH` (plus `NEW_PAYEE`). Talk through fuzzy matching and the hard stop.
5. Optionally edit any field by hand (for example change the amount) and submit to show the rules reacting.
   Each submission is added to the session history table.

The page never reloads: submit calls `POST /api/payments`, and the browser polls
`GET /api/payments/{paymentId}/decision` every 400 ms until the status is `DECIDED` (or 20 s pass).
The quick-fill buttons are loaded from `GET /api/demo/scenarios`, so the UI always matches the seed data.

### REST API

| Method | Path | Description |
|---|---|---|
| `POST` | `/api/payments` | Body: `senderCustomerId`, `amount`, `currency`, `payeeName`, `payeeAccount`, optional `note`. Publishes to `payments.raw`, returns `202` with `paymentId` and `status: PENDING`. |
| `POST` | `/api/payments/iso20022` | Body: ISO 20022 `pacs.008` XML (`Content-Type: application/xml` or `text/xml`). Parsed into the same `Payment` model and published to `payments.raw`; returns `202` with `paymentId`, `status: PENDING` and the parsed fields, or `400` with a JSON `message` for malformed / incomplete / unsafe XML. Public (no ops login). |
| `GET` | `/api/payments/{paymentId}/decision` | `status: PENDING`, or `DECIDED` with `decision`, `riskScore`, `reasonCodes`, `latencyMs`. |
| `GET` | `/api/demo/scenarios` | The four scenario presets used by the quick-fill buttons. |

```bash
curl -i -X POST http://localhost:8080/api/payments \
  -H 'Content-Type: application/json' \
  -d '{"senderCustomerId":"CUST-1001","amount":1000.00,"currency":"EUR","payeeName":"Secure Account Services","payeeAccount":"DE89370400440532013000","note":"demo"}'

curl http://localhost:8080/api/payments/<paymentId>/decision
```

## Public Payment Page vs. Bank Ops Dashboard

The payment submission page and the ops dashboard are separate URL spaces with separate access:

| URL | Who | What |
|---|---|---|
| <http://localhost:8080/> | Anyone (public) | Payment submission page: scenario quick-fill, new payment form, live decision result, session history. Header link **Bank Ops Portal ?** leads to `/ops`. |
| <http://localhost:8080/ops/login> | Bank staff | Ops login page (form login). |
| <http://localhost:8080/ops> | Signed-in `OPS_ADMIN` users only | Live Ops Dashboard with manual approve/reject. |

Unauthenticated visits to `/ops` redirect to `/ops/login`. Unauthenticated calls to `/api/admin/**` return
`401 Unauthorized` (no HTML redirect), and `ops.js` sends the browser to `/ops/login` if that happens.

### Ops login

| Setting | Environment variable | Default (dev only) |
|---|---|---|
| `fraud.ops.username` | `FRAUD_OPS_USERNAME` | `ops-analyst` |
| `fraud.ops.password` | `FRAUD_OPS_PASSWORD` | `ops-demo-123` |

The user is held in memory with a BCrypt-hashed password and the role `OPS_ADMIN`.
TODO: replace with OIDC/SSO (Keycloak / Okta / Entra ID) before any real deployment.

```bash
FRAUD_OPS_USERNAME=analyst1 FRAUD_OPS_PASSWORD='change-me' gradle bootRun
```

Sign out with the **Sign Out** button (POST `/ops/logout`), which returns to `/ops/login?logout`.

CSRF protection is disabled for `/api/**`, `/ops/login` and `/ops/logout` so plain `fetch()` and `curl`
work without CSRF tokens. TODO: enable cookie CSRF tokens before exposing publicly.

## Live Ops Dashboard & Manual Approval

The dashboard (at `/ops`, after signing in) shows:
- The signed-in analyst's username in the top bar (from `GET /api/admin/me`) and a **Sign Out** button.
- KPI cards: Total Transactions, Approved, Needs Review (`STEP_UP` + `HOLD`), Rejected, Manually Approved, Avg Risk Score, Avg Latency.
- A stacked decision-breakdown bar with percentages and legend.
- Filter pills (All, Needs Review, STEP_UP, HOLD, APPROVE, REJECT, Manually Approved), a search box
  (customer ID, payee name, payee account, payment ID), a **Live auto-refresh (2s)** toggle (on by default) and a Refresh button.
- A newest-first transactions table: time, customer, payee name + account, amount, risk score with mini bar,
  reason-code chips, status badge (with a small **Manual** tag after a manual review), and an Action column with
  green **Approve** and subtle **Reject** buttons on every `STEP_UP` and `HOLD` row.

Clicking **Approve** releases the payment: the audit row becomes `APPROVE` with `reviewStatus = MANUALLY_APPROVED`,
`reviewedBy` is set to the signed-in ops user (any `reviewer` in the request body is ignored when a user is signed in),
an updated `APPROVE` decision is published to the `decisions` topic, the row and KPIs refresh without a page
reload, and a toast confirms "Transaction approved & released to decisions topic". `REJECT` decisions
(for example sanctions hard stops) cannot be overridden: the API returns `409 Conflict`.

Every decided payment (UI form, `runDemo`, PaySim replay, Algoan poller) stores its payment summary
(customer, payee name/account, amount, currency) in `decision_audit`. The new columns are nullable or have a
default, so `ddl-auto: update` adds them to an existing table.

| Method | Path | Access | Description |
|---|---|---|---|
| `GET` | `/api/admin/me` | OPS_ADMIN | `{ "username": ..., "roles": [...] }` |
| `GET` | `/api/admin/summary` | OPS_ADMIN | `total`, `approved`, `stepUp`, `hold`, `rejected`, `manuallyApproved`, `manuallyRejected`, `pendingReview`, `avgRiskScore`, `avgLatencyMs` |
| `GET` | `/api/admin/transactions?filter=&query=&limit=` | OPS_ADMIN | `filter`: `ALL`, `NEEDS_REVIEW`, `APPROVE`, `STEP_UP`, `HOLD`, `REJECT`, `MANUALLY_APPROVED`, `MANUALLY_REJECTED`. `limit` default 100, max 200. Newest first. |
| `POST` | `/api/admin/transactions/{paymentId}/approve` | OPS_ADMIN | Optional body `{"note":"..."}`. `STEP_UP`/`HOLD` ? `APPROVE`. `404` if unknown, `409` if not reviewable. |
| `POST` | `/api/admin/transactions/{paymentId}/reject` | OPS_ADMIN | Same pattern, `STEP_UP`/`HOLD` ? `REJECT` (`MANUALLY_REJECTED`). |

`GET /api/payments/{paymentId}/decision` (public) additionally returns `reviewStatus` and `originalDecision`.

Admin API calls from the command line need a session cookie:

```bash
curl -c cookies.txt -d 'username=ops-analyst&password=ops-demo-123' http://localhost:8080/ops/login
curl -b cookies.txt http://localhost:8080/api/admin/summary
curl -b cookies.txt "http://localhost:8080/api/admin/transactions?filter=NEEDS_REVIEW"
curl -b cookies.txt -X POST http://localhost:8080/api/admin/transactions/<paymentId>/approve \
  -H 'Content-Type: application/json' -d '{"note":"verified by phone"}'
```

## Running locally

Prerequisites: JDK 21, Docker with Compose, Gradle 8.x (no wrapper is committed yet; run `gradle wrapper` to add one).

```bash
# 1. Start Kafka (KRaft), Redis and PostgreSQL
docker compose up -d
docker compose ps   # wait until all three are healthy

# 2. Build and run the service
gradle bootRun
# or: gradle build && java -jar build/libs/instant-payment-fraud-engine-0.1.0-SNAPSHOT.jar

# 3. Inspect topics
docker exec fraud-kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 --list

# 4. Send a sample payment to payments.raw (paste the JSON below, then Ctrl+D)
docker exec -it fraud-kafka /opt/kafka/bin/kafka-console-producer.sh \
  --bootstrap-server localhost:9092 --topic payments.raw \
  --property parse.key=true --property key.separator=:

# 5. Watch decisions
docker exec fraud-kafka /opt/kafka/bin/kafka-console-consumer.sh \
  --bootstrap-server localhost:9092 --topic decisions --from-beginning

# Stop and clean up
docker compose down -v
```

> Note: the consumers use Spring's `JsonDeserializer` with type headers. Messages produced by the
> console producer have no type header, so they only deserialize if a default type is configured
> (`spring.json.value.default.type`) or the payload carries a `@class` field. Prefer the web UI,
> `POST /api/payments`, or the demo runner, which publish through `PaymentEventProducer`.

### Sample payment event

Key: `CUST-1001` (the debtor customer id)

```json
{
  "paymentId": "6f1c2a3e-8b4d-4c1e-9a2f-3d5e7b9c1a20",
  "endToEndId": "E2E-2026-000123",
  "debtorCustomerId": "CUST-1001",
  "debtorIban": "NL91ABNA0417164300",
  "creditorName": "Example Beneficiary BV",
  "creditorIban": "DE89370400440532013000",
  "creditorBic": "COBADEFFXXX",
  "amount": 2450.00,
  "currency": "EUR",
  "rail": "SEPA_INSTANT",
  "remittanceInfo": "Invoice 2026-118",
  "channel": "MOBILE_APP",
  "initiatedAt": "2026-12-17T08:30:00Z"
}
```

### Sample decision

```json
{
  "decisionId": "0b7e...",
  "paymentId": "6f1c2a3e-8b4d-4c1e-9a2f-3d5e7b9c1a20",
  "endToEndId": "E2E-2026-000123",
  "action": "STEP_UP",
  "riskScore": 30,
  "reasonCodes": ["AMOUNT_ANOMALY"],
  "decidedAt": "2026-12-17T08:30:00.180Z",
  "latencyMs": 180
}
```

## Live Redis Sliding-Window Velocity

Every payment consumed from `payments.raw` is recorded by `RedisVelocityTracker` (behind the `VelocityTracker`
interface) before enrichment. Each customer has one Redis sorted set, `fraud:velocity:<customerId>`:

| Part | Value |
|---|---|
| member | `<paymentId>:<amount>` (unique per payment, so two identical amounts in the same millisecond never collide; a redelivered payment is counted once) |
| score | payment timestamp in epoch millis (`initiatedAt`) |
| per payment | `ZREMRANGEBYSCORE` (drop entries older than `window-seconds`) ? `ZADD` ? `EXPIRE window+60s` ? `ZRANGEBYSCORE` ? count + EUR sum |

The resulting `VelocitySnapshot` (count and cumulative amount in the last `fraud.engine.velocity.window-seconds`,
default 300 s, including the current payment) is carried on `payments.enriched` and evaluated by `VelocityRule`
(`max-count: 5`, `max-amount: 10000.00`). The window is anchored on the payment's own timestamp (event time), so
re-based replays and out-of-order deliveries are measured consistently. Seeded demo customers keep their
pre-loaded "typical" velocity as a floor so the four demo scenarios stay deterministic.

**Redis failures never break the consumer:** on any Redis error the tracker logs one warning, opens a 30 s circuit
breaker (so a dead Redis does not add a connection timeout to every payment) and serves snapshots from an
in-process sliding window with the same semantics, which is kept warm while Redis is healthy.

```bash
docker exec -it fraud-redis redis-cli ZRANGE fraud:velocity:CUST-1001 0 -1 WITHSCORES
```

## Decision Latency Metrics (p50 / p95 / p99)

`PipelineMetrics` registers two Micrometer timers, exported through `micrometer-registry-prometheus`:

| Timer | Measures |
|---|---|
| `fraud.decision.e2e.latency` | payment initiation (`initiatedAt`) ? decision completed in `EnrichedPaymentConsumer` (raw ? enriched ? decision), clamped at 0 for clock skew / re-based timestamps |
| `fraud.rules.eval.latency` | rule engine evaluation only (`DecisionService`) |

Both publish client-side p50/p95/p99, a percentile histogram (for `histogram_quantile()`) and SLO buckets
(50 ms, 100 ms, 250 ms, 500 ms, 1 s, 5 s, 10 s for the e2e timer, i.e. the SEPA Instant 10 s budget).

- `GET /api/admin/summary` now also returns `latency: { p50Ms, p95Ms, p99Ms, maxMs, count, slaMs }` (rolling window,
  1 decimal place, all `0.0` before the first decision). Existing fields are unchanged.
- The protected `/ops` dashboard shows a latency strip: p50 / p95 / p99 / max with a bar against the 10,000 ms SLA
  (green < 50 %, amber = 50 %, red = 100 %).

```bash
curl -s http://localhost:8080/actuator/prometheus | grep fraud_decision_e2e_latency
# e.g. Prometheus / Grafana:
# histogram_quantile(0.99, sum(rate(fraud_decision_e2e_latency_seconds_bucket[5m])) by (le))
```

## ISO 20022 pacs.008 Ingestion (SEPA Instant XML)

`POST /api/payments/iso20022` accepts a `pacs.008` `FIToFICustomerCreditTransfer` message (e.g.
`pacs.008.001.08` as exchanged over TIPS / RT1). `Iso20022Pacs008Parser` uses only the JDK XML parser with XXE
protection (DOCTYPE declarations rejected, external entities / DTDs / schemas disabled, secure processing on) and
matches elements by local name, so namespace versions and prefixes do not matter.

| pacs.008 element | `Payment` field |
|---|---|
| `PmtId/UETR` (fallback `TxId`, then `EndToEndId`, deterministic UUID; else random) | `paymentId` |
| `PmtId/EndToEndId` (fallback `TxId`, `GrpHdr/MsgId`) | `endToEndId` |
| `Dbtr/Id/.../Othr/Id` (fallback debtor IBAN, then `Dbtr/Nm`) | `debtorCustomerId` |
| `DbtrAcct/Id/IBAN` | `debtorIban` |
| `Cdtr/Nm` *(required)* | `creditorName` |
| `CdtrAcct/Id/IBAN` *(required)* | `creditorIban` |
| `CdtrAgt/FinInstnId/BICFI` | `creditorBic` |
| `IntrBkSttlmAmt` + `@Ccy` (default `EUR`) *(required, > 0)* | `amount`, `currency` |
| `PmtTpInf/LclInstrm/Cd` (`INST` or absent ? `SEPA_INSTANT`, else `SEPA_CREDIT_TRANSFER`) | `rail` |
| `GrpHdr/CreDtTm` (fallback receipt time) | `initiatedAt` |
| `RmtInf/Ustrd` | `remittanceInfo` |

Channel is `ISO20022_PACS008`. SEPA Instant messages carry exactly one `CdtTrfTxInf`; batches are rejected.
A `CreDtTm` older than 1 hour (e.g. the static sample) or more than 5 minutes in the future is re-based to the
receipt time so it does not distort the latency metrics. Malformed, incomplete or unsafe XML returns `400` with a
JSON body (`status`, `error`, `message`). The endpoint is public like `POST /api/payments`; the public page has a
collapsible "ISO 20022 pacs.008" panel with a sample generator.

```bash
curl -i -X POST http://localhost:8080/api/payments/iso20022 \
  -H 'Content-Type: application/xml' \
  --data-binary @data/sample-pacs008.xml

curl http://localhost:8080/api/payments/7f3c9a2e-4b1d-4e8a-9c6f-2d5e8b1a7c34/decision
```

## Tech stack

Kotlin 2.1 · Java 21 · Spring Boot 3.4 · Spring Kafka · Spring Data Redis · Spring Data JPA · Micrometer + Prometheus · PostgreSQL 16 · Redis 7 · Apache Kafka 3.9 (KRaft)


## Real-World Data Feeds

> **Status:** the real-data feed (Open Banking sandbox / PaySim replay into the `payments.raw` Kafka topic)
> is in progress and is being iterated on for live end-to-end testing.

### Researched public sources

| Source | What it is | Access / auth | Refresh | Limits | Used here |
|---|---|---|---|---|---|
| [Algoan fake-open-banking-data](https://github.com/algoan/fake-open-banking-data) | Fictitious open-banking personas (FR, UK, ES, NL, BE, PT, BR) as JSON: accounts with IBAN, balance and transactions (`amount`, `description`, `dates.debitedAt`). Example: [samples/nl/sarah_connor.json](https://raw.githubusercontent.com/algoan/fake-open-banking-data/main/samples/nl/sarah_connor.json) | Public raw GitHub URL, no API key | README: "Balance and transaction dates are automatically refreshed by a daily cron job." | Only GitHub's normal hosting limits | **Yes, default poller source** |
| [TrueLayer Data API sandbox](https://docs.truelayer.com/reference/getaccounttransactions) | `GET https://api.truelayer-sandbox.com/data/v1/accounts/{account_id}/transactions`; [mock users](https://docs.truelayer.com/docs/mock-users) `john`/`doe` return example data | TrueLayer Console app; auth link -> `code` -> `access_token` (Bearer). See [quickstart](https://docs.truelayer.com/docs/quickstart-retrieve-bank-data) | Not automatic; data is static mock data | [One hour cache](https://support.truelayer.com/hc/en-us/articles/360003994498-What-rate-limits-apply-to-the-Data-API) for identical requests; endpoint docs mention `X-PSU-IP` "to overcome 4 calls per day rate limits" and 429 responses | Optional provider (`TRUELAYER`) |
| [GoCardless Bank Account Data sandbox](https://developer.gocardless.com/bank-account-data/sandbox/) | "Sandbox Finance" mock bank, institution id `SANDBOXFINANCE_SFIN0000` | User secrets from the GoCardless portal -> access token; end-user link flow | Not documented as automatic | [Banks may impose rate limits, down to 4 API calls per day for every account](https://developer.gocardless.com/bank-account-data/overview), per endpoint | No |
| [Tink API](https://docs.tink.com/api-introduction) | Account/transaction APIs | App credentials / OAuth | Not verified | Per app ID; HTTP 429 when exceeded (no numeric limit published on that page) | No |
| [PaySim dataset on Kaggle](https://www.kaggle.com/datasets/ealaxi/paysim1) | "Synthetic Financial Datasets For Fraud Detection": mobile-money simulation modelled on real transaction logs. Columns `step,type,amount,nameOrig,oldbalanceOrg,newbalanceOrig,nameDest,oldbalanceDest,newbalanceDest,isFraud,isFlaggedFraud`; 1 step = 1 hour, 744 steps (30 days); types CASH-IN, CASH-OUT, DEBIT, PAYMENT, TRANSFER; ~6.36M rows; licence CC BY-SA 4.0 | Kaggle account to download | Static file | n/a | **Yes, streaming replay** |
| ISO 20022 `pacs.008` samples | e.g. [sebastienrousseau/pacs008](https://github.com/sebastienrousseau/pacs008) (pacs.008 library incl. SCT Inst rules), [BenjoNX/iso20022-examples](https://github.com/BenjoNX/iso20022-examples) (pain.001 / pain.008 examples) | Public GitHub | Static samples | n/a | Yes: `POST /api/payments/iso20022` (sample in `data/sample-pacs008.xml`) |

Algoan was chosen as the default Open Banking source because it is public, needs no key or OAuth dance, and its
dates move forward every day.

### PaySim streaming replay

`PaySimReplayService` reads the CSV line by line (constant memory), keeps `TRANSFER`, `CASH_OUT` and `PAYMENT`
rows, maps each row to a `Payment` and publishes it to `payments.raw` through `PaymentEventProducer`.
Each row is published once per run (no looping). Timestamps come from the PaySim step: step 1 starts at
`fraud.ingestion.replay.base-time`, each step adds one hour, and rows within a step are spaced one second apart.
By default the timestamps are shifted so the first replayed payment is stamped at replay start.

`data/paysim-sample.csv` is a **small starter slice** (600 real rows, the first 50 rows of each of steps 1-12,
taken from the public PaySim dataset) for quick local testing.

```bash
docker compose up -d

# Starter slice at 5 transactions/second (replay profile)
gradle runReplay
# or
gradle bootRun --args='--spring.profiles.active=replay'

# Custom rate / file
FRAUD_INGESTION_REPLAY_TPS=20 gradle bootRun --args='--fraud.ingestion.replay.enabled=true'

# Watch the feed
docker exec fraud-kafka /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server localhost:9092 --topic payments.raw --from-beginning
```

Full dataset: download "Synthetic Financial Datasets For Fraud Detection" from
<https://www.kaggle.com/datasets/ealaxi/paysim1> (Kaggle login required), unzip it, and point the replay at the CSV
(`PS_20174392719_1491204439457_log.csv`):

```bash
FRAUD_INGESTION_REPLAY_CSV_PATH=/path/to/PS_20174392719_1491204439457_log.csv FRAUD_INGESTION_REPLAY_TPS=50 \
  gradle bootRun --args='--spring.profiles.active=replay'
```

Replay settings (`fraud.ingestion.replay.*`): `enabled`, `csv-path`, `tps`, `types`, `base-time`,
`rebase-timestamps-to-now`, `max-events`, `max-rows`, `currency`, `start-delay-seconds`.

Note: PaySim customer ids (`C...`) are not in the seeded customer profiles, so enrichment uses the default
baseline for them. PaySim amounts are in an unspecified local currency and are labelled `EUR`.

### Scheduled Open Banking sandbox poller

`OpenBankingSandboxPoller` runs on a cron schedule (default `0 5 * * * *`, hourly at minute 5) plus once at startup.
It fetches the feed, skips transactions it has already published (bounded in-memory id set; Algoan rows have no
native id, so a stable id is hashed from account, date, amount, description and occurrence), keeps outgoing debits,
normalises them to `Payment`, and publishes to `payments.raw`. By default timestamps are re-based so the newest
transaction lands at poll time while the spacing between transactions is kept. It is **enabled by default**
(`fraud.ingestion.open-banking.enabled: ${FRAUD_INGESTION_OPEN_BANKING_ENABLED:true}`); the default Algoan provider needs no
keys. Set `FRAUD_INGESTION_OPEN_BANKING_ENABLED=false` to turn it off.

```bash
docker compose up -d

# Algoan (no key needed)
FRAUD_INGESTION_OPEN_BANKING_ENABLED=true gradle bootRun

# TrueLayer sandbox: obtain an access token via the Console auth-link flow, then list accounts to get an account id
FRAUD_INGESTION_OPEN_BANKING_ENABLED=true FRAUD_INGESTION_OPEN_BANKING_PROVIDER=TRUELAYER \
  TRUELAYER_ACCESS_TOKEN=<token> TRUELAYER_ACCOUNT_ID=<account_id> gradle bootRun
```

Rate limits to respect: hourly polling is plenty. Algoan data changes once a day. TrueLayer caches identical
requests for one hour, and unattended bank calls can be limited to 4 per day.

## Roadmap / Next Steps

1. ? **Done: ISO 20022 `pacs.008` XML parsing**: `POST /api/payments/iso20022` parses real SEPA Instant `pacs.008` messages (namespaces, optional fields, XXE-safe, `400` on malformed payloads) into the domain model. See "ISO 20022 pacs.008 Ingestion".
2. ? **Done: Live Redis velocity counters + latency metrics**: Redis ZSET sliding window per customer with in-memory fallback, and Micrometer p50/p95/p99 end-to-end decision latency on `/actuator/prometheus` and the `/ops` dashboard. See "Live Redis Sliding-Window Velocity" and "Decision Latency Metrics".
3. **Receiving-side mule-account freezer**: a new consumer that watches inbound credits to accounts flagged as mules and fires simulated holds, mirroring India's 1930-style receiving-end defence, adding protection on the beneficiary side where scam proceeds land.

## Deployment (Render Free + Aiven Free Tier)

The app is prepared for a free public deployment: **Render Free Web Service** (Docker, 512 MB RAM) for the
Spring Boot app, and **Aiven Free Tier** for managed PostgreSQL, Valkey (Redis-compatible) and Apache Kafka.

- Step-by-step guide: **[DEPLOY.md](DEPLOY.md)**
- Container build: `Dockerfile`, `docker-entrypoint.sh`, `.dockerignore`
- Cloud configuration: `src/main/resources/application-prod.yml` (`SPRING_PROFILES_ACTIVE=prod`)
- Optional Render Blueprint: `render.yaml`

Production hardening in the `prod` profile: CSRF protection for the ops login, logout and `/api/admin/**`
(public payment APIs stay open), `Secure`/`HttpOnly`/`SameSite=Lax` session cookie, HTTPS-aware redirects behind
Render's proxy, required `FRAUD_OPS_USERNAME` / `FRAUD_OPS_PASSWORD` (the local dev password is rejected),
Aiven Kafka mutual TLS via a Spring SSL bundle, and PaySim replay off.

Local development is unchanged (`application.yml`: `SERVER_PORT` default 8080, CSRF off, dev ops credentials).

> Note: Aiven announced (17 Dec 2026) that its free Apache Kafka tier is retired on 16 January 2027.<<<<<<< .mine

> **Status:** starter with a working demo. The pipeline, seed data, rules, demo scenario runner, REST API
> and web UI are in place; live Redis velocity, p50/p95/p99 latency metrics and ISO 20022
> `pacs.008` ingestion are implemented; remaining production pieces (real sanctions list, outbox, DLT)
> are marked with `// TODO` and map onto the 10-day roadmap below.

## Architecture

```
                 +----------------------+
 UI / REST API / ¦   payments.raw       ¦
 demo runner --? ¦  (Payment)           ¦
                 +----------------------+
                            ¦ RawPaymentConsumer
                            ?
                 +----------------------+        +---------------+
                 ¦  EnrichmentService   ¦?------?¦ Redis         ¦  velocity counters
                 ¦  - customer baseline ¦        +---------------+
                 ¦  - payee history     ¦        +---------------+
                 ¦  - velocity snapshot ¦?------?¦ Profile store ¦  (TODO)
                 +----------------------+        +---------------+
                            ¦ PaymentEventProducer
                            ?
                 +----------------------+
                 ¦ payments.enriched    ¦
                 ¦ (EnrichedPayment)    ¦
                 +----------------------+
                            ¦ EnrichedPaymentConsumer
                            ?
                 +----------------------+
                 ¦  DecisionService     ¦
                 ¦  +----------------+  ¦
                 ¦  ¦ RuleEngine     ¦  ¦  NewPayeeRule · AmountAnomalyRule
                 ¦  ¦ List<FraudRule>¦  ¦  VelocityRule · SanctionsFuzzyMatchRule
                 ¦  +----------------+  ¦  MulePatternRule
                 ¦  score ? action      ¦
                 +----------------------+
                        ¦         ¦
             audit      ¦         ¦ publish
                        ?         ?
              +--------------+  +----------------------+
              ¦ PostgreSQL   ¦  ¦ decisions            ¦
              ¦decision_audit¦  ¦ (RiskDecision)       ¦
              +--------------+  +----------------------+
```

Mermaid version:

```mermaid
flowchart LR
    A[Payment rails / simulator] -->|Payment| B[(payments.raw)]
    B --> C[RawPaymentConsumer]
    C --> D[EnrichmentService]
    D <-->|velocity counters| R[(Redis)]
    D -->|EnrichedPayment| E[(payments.enriched)]
    E --> F[EnrichedPaymentConsumer]
    F --> G[DecisionService]
    G --> H[RuleEngine]
    H --> H1[NewPayeeRule]
    H --> H2[AmountAnomalyRule]
    H --> H3[VelocityRule]
    H --> H4[SanctionsFuzzyMatchRule]
    H --> H5[MulePatternRule]
    G -->|audit| P[(PostgreSQL)]
    G -->|RiskDecision| I[(decisions)]
```

### Pipeline stages

| Stage | Input | Component | Output |
|---|---|---|---|
| Ingest | payment instruction | producer / upstream adapter | `payments.raw` |
| Enrich | `payments.raw` | `RawPaymentConsumer` ? `EnrichmentService` | `payments.enriched` |
| Decide | `payments.enriched` | `EnrichedPaymentConsumer` ? `DecisionService` ? `RuleEngine` | `decisions` + audit row |

Messages are keyed by **debtor customer id**, so one customer's payments stay on one partition and are
processed in order, which keeps velocity checks consistent.

### Decision mapping

| Condition | Action |
|---|---|
| Sanctions hard stop | `REJECT` |
| score = 85 | `REJECT` |
| score = 60 | `HOLD` |
| score = 30 | `STEP_UP` |
| otherwise | `APPROVE` |

Thresholds live in `fraud.engine.thresholds` in `application.yml`.

## Why instant payments fraud matters

- **SEPA Instant and the 10-second window.** Under the EU Instant Payments Regulation (EU) 2024/886,
  euro instant credit transfers must be credited to the payee within **10 seconds**, around the clock.
  The bank cannot call the customer back or hold the payment for hours of review the way it could with
  a next-day SEPA transfer. Fraud and AML checks must finish in a few hundred milliseconds, inline.
- **Irrevocability.** Once settled, an instant payment generally cannot be recalled without the
  beneficiary's consent. Prevention before release is the only reliable control.
- **Authorised Push Payment (APP) scams.** The victim is manipulated into authorising the payment
  themselves (invoice redirection, impersonation of a bank or official, romance or investment scams).
  Credentials and strong customer authentication look legitimate, so detection has to rely on
  behaviour: new payee, unusual amount, velocity, device and channel context.
- **Verification of Payee (VoP).** The regulation requires PSPs to check whether the payee name matches
  the account holder and warn the payer of a mismatch or close match before authorisation. VoP results
  are a strong feature for the decisioning engine (see `VopResult`, `VOP_NO_MATCH`).
- **Real-time AML and sanctions screening.** Screening against sanctions lists also has to happen
  before release, and fuzzy name matching produces false positives that need explainable reason codes.
- **Mule accounts and velocity.** Fraud proceeds are often moved quickly through mule accounts, so
  short-window velocity counters (Redis) are a core signal.

## Project structure

```
src/main/kotlin/com/fintech/fraud/
+-- FraudDecisioningApplication.kt   # Spring Boot entry point
+-- config/
¦   +-- FraudEngineProperties.kt     # fraud.engine.* typed properties
+-- domain/
¦   +-- Payment.kt                   # raw payment event
¦   +-- EnrichedPayment.kt           # payment + customer + payee + velocity context
¦   +-- Customer.kt                  # profile and behavioural baseline
¦   +-- RiskDecision.kt              # RuleHit, RuleEvaluationResult, RiskDecision
¦   +-- Enums.kt                     # DecisionAction, PaymentRail, CustomerRiskTier, RuleCategory, ReasonCode
+-- kafka/
¦   +-- KafkaConfig.kt               # topic beans
¦   +-- PaymentEventProducer.kt
¦   +-- RawPaymentConsumer.kt
¦   +-- EnrichedPaymentConsumer.kt
+-- api/
¦   +-- PaymentController.kt         # REST API for the web UI (+ POST /api/payments/iso20022)
+-- velocity/
¦   +-- VelocityTracker.kt           # live sliding-window interface
¦   +-- RedisVelocityTracker.kt      # Redis ZSET per customer + circuit breaker
¦   +-- InMemoryVelocityWindow.kt    # fallback window when Redis is down
+-- metrics/
¦   +-- PipelineMetrics.kt           # Micrometer e2e + rule latency timers, p50/p95/p99 snapshot
+-- iso20022/
¦   +-- Iso20022Pacs008Parser.kt     # XXE-safe pacs.008 -> Payment parser
+-- demo/
¦   +-- SyntheticDataGenerator.kt    # 4 scenario presets + payment builder
¦   +-- DemoScenarioRunner.kt        # @Profile("demo") runner, prints results table
+-- seed/
¦   +-- SeedData.kt                  # seeded customers, payee risk, stub sanctions list
+-- rules/
¦   +-- FraudRule.kt                 # pluggable rule interface
¦   +-- NewPayeeRule.kt
¦   +-- AmountAnomalyRule.kt
¦   +-- VelocityRule.kt
¦   +-- SanctionsFuzzyMatchRule.kt
¦   +-- MulePatternRule.kt
¦   +-- RuleEngine.kt
+-- service/
¦   +-- EnrichmentService.kt
¦   +-- DecisionService.kt
+-- persistence/
    +-- DecisionAuditEntity.kt
    +-- DecisionAuditRepository.kt

src/main/resources/
+-- application.yml
+-- static/                          # web demo UI: index.html, app.js, styles.css
```

## 10-day build roadmap

| Day | Milestone | Done when |
|---|---|---|
| 1 | Project skeleton, docker-compose infra, topics created | App starts against Kafka, Redis, Postgres; topics visible |
| 2 | Domain model + JSON serde + REST simulator endpoint that publishes to `payments.raw` | A posted payment shows up on `payments.raw` and is consumed |
| 3 | Enrichment: customer profile table + baseline seed data, payee history ? `isNewPayee` | `payments.enriched` carries real customer baseline |
| 4 | Redis velocity: sliding-window counters (sorted sets) per customer, snapshot in enrichment | Counters increase per payment and expire with the window ? (`RedisVelocityTracker`) |
| 5 | Rule engine: `NewPayeeRule`, `AmountAnomalyRule`, `VelocityRule`, score aggregation, thresholds | Unit tests per rule; decisions map to all four actions |
| 6 | Sanctions screening: load EU consolidated list, real fuzzy matching (Jaro-Winkler / token set), hard stop | Known sanctioned name ? `REJECT` with `SANCTIONS_MATCH` |
| 7 | Audit + reliability: Flyway migration, idempotent consumers, retry + dead-letter topics, transactional outbox | Replayed events do not create duplicate decisions |
| 8 | Observability: Micrometer metrics (decision counts, rule hits, p99 latency), structured logs, latency budget | Dashboard shows end-to-end decision latency ? (p50/p95/p99 on `/ops` + `/actuator/prometheus`) |
| 9 | Testing: Testcontainers integration tests (Kafka, Redis, Postgres), load test with a synthetic payment generator | Integration suite green in CI (GitHub Actions) |
| 10 | Polish: README diagrams, sample scenarios (APP scam, sanctions hit, normal payment), architecture decision notes | Repo publishable; demo script reproducible |

## Demo Scenarios

Four synthetic scenarios are defined in `SyntheticDataGenerator` and backed by seed data in `SeedData`
(four customers with different baselines; `CUST-1001` is low velocity, `CUST-1002` is a high-velocity
small business; one beneficiary account is flagged as a mule; a stub sanctions list holds fictional names).

| Scenario | Quick-fill button | Setup | Main signals | Score | Expected decision |
|---|---|---|---|---|---|
| `NORMAL_APPROVE` | Normal | `CUST-1001` pays known payee `NL02 ABNA 0123 4567 89`, €240 (typical) | none | 0 | `APPROVE` |
| `NEW_PAYEE_STEP_UP` | New Payee Step-Up | `CUST-1001` pays first-time payee, €1000 (~4x its €250 baseline) | `NEW_PAYEE` (+20), `AMOUNT_ANOMALY` (+30) | 50 | `STEP_UP` |
| `MULE_PATTERN_HOLD` | Mule Pattern | `CUST-1002` pays `LT12 1000 0111 0100 1000`, €1300 (normal for this customer) | `NEW_PAYEE` (+20), `MULE_ACCOUNT_PATTERN` (+45): 14 unrelated senders and 95% onward transfers in 6h | 65 | `HOLD` |
| `SANCTIONS_REJECT` | Sanctions Hit | `CUST-1001` pays "Viktor Petrov Exports", €300 | `SANCTIONS_MATCH` (fuzzy match to "Viktor Petrov Export", hard stop) | 100 (capped) | `REJECT` |

Rule weights: new payee 20, amount anomaly 30, velocity 25, mule pattern 45, sanctions 100 + hard stop.
Bands: = 30 `STEP_UP`, = 60 `HOLD`, = 85 `REJECT`.

### Run the demo scenario runner

The runner is a `CommandLineRunner` active only under the `demo` profile, so a normal `bootRun` never
fires it. It publishes the four payments to `payments.raw`, polls the audit table (default timeout 30s,
`fraud.demo.timeout-seconds`), prints a table of expected vs actual decision, score and reason codes,
then shuts the app down.

```bash
docker compose up -d

gradle runDemo
# equivalent:
gradle bootRun --args='--spring.profiles.active=demo'
# with a wrapper: ./gradlew runDemo   or   ./gradlew bootRun --args='--spring.profiles.active=demo'
```

Expected output (scores as designed):

```
SCENARIO               | EXPECTED | ACTUAL   | SCORE | RESULT | REASON CODES
NORMAL_APPROVE         | APPROVE  | APPROVE  |     0 | PASS   | -
NEW_PAYEE_STEP_UP      | STEP_UP  | STEP_UP  |    50 | PASS   | NEW_PAYEE,AMOUNT_ANOMALY
MULE_PATTERN_HOLD      | HOLD     | HOLD     |    65 | PASS   | NEW_PAYEE,MULE_ACCOUNT_PATTERN
SANCTIONS_REJECT       | REJECT   | REJECT   |   100 | PASS   | NEW_PAYEE,SANCTIONS_MATCH
```

## Web Demo UI

The public payment page is served by Spring Boot itself on port `8080`. The Bank Ops Dashboard lives separately at `/ops` behind a login (see below).

```bash
docker compose up -d
gradle bootRun          # default profile, no demo runner
```

Then open <http://localhost:8080>.

What you see: a header bar ("Instant Payments") with a **Bank Ops Portal ?** link, a left panel with the scenario quick-fill buttons and
the payment form, and a right panel with the live decision result and a session history table.

Live demo walkthrough:

1. Click **Normal**. The form fills with `CUST-1001`, €240, known payee. Click **Submit payment**.
   The result panel shows `PENDING`, then within about a second turns green **APPROVE**, score 0, no reason codes.
2. Click **New Payee Step-Up**, then **Submit payment**. Result: amber **STEP_UP**, score 50,
   reason codes `NEW_PAYEE`, `AMOUNT_ANOMALY`. Talk through the APP-scam angle: new payee plus an unusual amount.
3. Click **Mule Pattern**, then **Submit payment**. Result: orange **HOLD**, score 65,
   reason codes `NEW_PAYEE`, `MULE_ACCOUNT_PATTERN`. Talk through beneficiary-side mule intelligence.
4. Click **Sanctions Hit**, then **Submit payment**. Result: red **REJECT**,
   reason code `SANCTIONS_MATCH` (plus `NEW_PAYEE`). Talk through fuzzy matching and the hard stop.
5. Optionally edit any field by hand (for example change the amount) and submit to show the rules reacting.
   Each submission is added to the session history table.

The page never reloads: submit calls `POST /api/payments`, and the browser polls
`GET /api/payments/{paymentId}/decision` every 400 ms until the status is `DECIDED` (or 20 s pass).
The quick-fill buttons are loaded from `GET /api/demo/scenarios`, so the UI always matches the seed data.

### REST API

| Method | Path | Description |
|---|---|---|
| `POST` | `/api/payments` | Body: `senderCustomerId`, `amount`, `currency`, `payeeName`, `payeeAccount`, optional `note`. Publishes to `payments.raw`, returns `202` with `paymentId` and `status: PENDING`. |
| `POST` | `/api/payments/iso20022` | Body: ISO 20022 `pacs.008` XML (`Content-Type: application/xml` or `text/xml`). Parsed into the same `Payment` model and published to `payments.raw`; returns `202` with `paymentId`, `status: PENDING` and the parsed fields, or `400` with a JSON `message` for malformed / incomplete / unsafe XML. Public (no ops login). |
| `GET` | `/api/payments/{paymentId}/decision` | `status: PENDING`, or `DECIDED` with `decision`, `riskScore`, `reasonCodes`, `latencyMs`. |
| `GET` | `/api/demo/scenarios` | The four scenario presets used by the quick-fill buttons. |

```bash
curl -i -X POST http://localhost:8080/api/payments \
  -H 'Content-Type: application/json' \
  -d '{"senderCustomerId":"CUST-1001","amount":1000.00,"currency":"EUR","payeeName":"Secure Account Services","payeeAccount":"DE89370400440532013000","note":"demo"}'

curl http://localhost:8080/api/payments/<paymentId>/decision
```

## Public Payment Page vs. Bank Ops Dashboard

The payment submission page and the ops dashboard are separate URL spaces with separate access:

| URL | Who | What |
|---|---|---|
| <http://localhost:8080/> | Anyone (public) | Payment submission page: scenario quick-fill, new payment form, live decision result, session history. Header link **Bank Ops Portal ?** leads to `/ops`. |
| <http://localhost:8080/ops/login> | Bank staff | Ops login page (form login). |
| <http://localhost:8080/ops> | Signed-in `OPS_ADMIN` users only | Live Ops Dashboard with manual approve/reject. |

Unauthenticated visits to `/ops` redirect to `/ops/login`. Unauthenticated calls to `/api/admin/**` return
`401 Unauthorized` (no HTML redirect), and `ops.js` sends the browser to `/ops/login` if that happens.

### Ops login

| Setting | Environment variable | Default (dev only) |
|---|---|---|
| `fraud.ops.username` | `FRAUD_OPS_USERNAME` | `ops-analyst` |
| `fraud.ops.password` | `FRAUD_OPS_PASSWORD` | `ops-demo-123` |

The user is held in memory with a BCrypt-hashed password and the role `OPS_ADMIN`.
TODO: replace with OIDC/SSO (Keycloak / Okta / Entra ID) before any real deployment.

```bash
FRAUD_OPS_USERNAME=analyst1 FRAUD_OPS_PASSWORD='change-me' gradle bootRun
```

Sign out with the **Sign Out** button (POST `/ops/logout`), which returns to `/ops/login?logout`.

CSRF protection is disabled for `/api/**`, `/ops/login` and `/ops/logout` so plain `fetch()` and `curl`
work without CSRF tokens. TODO: enable cookie CSRF tokens before exposing publicly.

## Live Ops Dashboard & Manual Approval

The dashboard (at `/ops`, after signing in) shows:
- The signed-in analyst's username in the top bar (from `GET /api/admin/me`) and a **Sign Out** button.
- KPI cards: Total Transactions, Approved, Needs Review (`STEP_UP` + `HOLD`), Rejected, Manually Approved, Avg Risk Score, Avg Latency.
- A stacked decision-breakdown bar with percentages and legend.
- Filter pills (All, Needs Review, STEP_UP, HOLD, APPROVE, REJECT, Manually Approved), a search box
  (customer ID, payee name, payee account, payment ID), a **Live auto-refresh (2s)** toggle (on by default) and a Refresh button.
- A newest-first transactions table: time, customer, payee name + account, amount, risk score with mini bar,
  reason-code chips, status badge (with a small **Manual** tag after a manual review), and an Action column with
  green **Approve** and subtle **Reject** buttons on every `STEP_UP` and `HOLD` row.

Clicking **Approve** releases the payment: the audit row becomes `APPROVE` with `reviewStatus = MANUALLY_APPROVED`,
`reviewedBy` is set to the signed-in ops user (any `reviewer` in the request body is ignored when a user is signed in),
an updated `APPROVE` decision is published to the `decisions` topic, the row and KPIs refresh without a page
reload, and a toast confirms "Transaction approved & released to decisions topic". `REJECT` decisions
(for example sanctions hard stops) cannot be overridden: the API returns `409 Conflict`.

Every decided payment (UI form, `runDemo`, PaySim replay, Algoan poller) stores its payment summary
(customer, payee name/account, amount, currency) in `decision_audit`. The new columns are nullable or have a
default, so `ddl-auto: update` adds them to an existing table.

| Method | Path | Access | Description |
|---|---|---|---|
| `GET` | `/api/admin/me` | OPS_ADMIN | `{ "username": ..., "roles": [...] }` |
| `GET` | `/api/admin/summary` | OPS_ADMIN | `total`, `approved`, `stepUp`, `hold`, `rejected`, `manuallyApproved`, `manuallyRejected`, `pendingReview`, `avgRiskScore`, `avgLatencyMs` |
| `GET` | `/api/admin/transactions?filter=&query=&limit=` | OPS_ADMIN | `filter`: `ALL`, `NEEDS_REVIEW`, `APPROVE`, `STEP_UP`, `HOLD`, `REJECT`, `MANUALLY_APPROVED`, `MANUALLY_REJECTED`. `limit` default 100, max 200. Newest first. |
| `POST` | `/api/admin/transactions/{paymentId}/approve` | OPS_ADMIN | Optional body `{"note":"..."}`. `STEP_UP`/`HOLD` ? `APPROVE`. `404` if unknown, `409` if not reviewable. |
| `POST` | `/api/admin/transactions/{paymentId}/reject` | OPS_ADMIN | Same pattern, `STEP_UP`/`HOLD` ? `REJECT` (`MANUALLY_REJECTED`). |

`GET /api/payments/{paymentId}/decision` (public) additionally returns `reviewStatus` and `originalDecision`.

Admin API calls from the command line need a session cookie:

```bash
curl -c cookies.txt -d 'username=ops-analyst&password=ops-demo-123' http://localhost:8080/ops/login
curl -b cookies.txt http://localhost:8080/api/admin/summary
curl -b cookies.txt "http://localhost:8080/api/admin/transactions?filter=NEEDS_REVIEW"
curl -b cookies.txt -X POST http://localhost:8080/api/admin/transactions/<paymentId>/approve \
  -H 'Content-Type: application/json' -d '{"note":"verified by phone"}'
```

## Running locally

Prerequisites: JDK 21, Docker with Compose, Gradle 8.x (no wrapper is committed yet; run `gradle wrapper` to add one).

```bash
# 1. Start Kafka (KRaft), Redis and PostgreSQL
docker compose up -d
docker compose ps   # wait until all three are healthy

# 2. Build and run the service
gradle bootRun
# or: gradle build && java -jar build/libs/instant-payment-fraud-engine-0.1.0-SNAPSHOT.jar

# 3. Inspect topics
docker exec fraud-kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 --list

# 4. Send a sample payment to payments.raw (paste the JSON below, then Ctrl+D)
docker exec -it fraud-kafka /opt/kafka/bin/kafka-console-producer.sh \
  --bootstrap-server localhost:9092 --topic payments.raw \
  --property parse.key=true --property key.separator=:

# 5. Watch decisions
docker exec fraud-kafka /opt/kafka/bin/kafka-console-consumer.sh \
  --bootstrap-server localhost:9092 --topic decisions --from-beginning

# Stop and clean up
docker compose down -v
```

> Note: the consumers use Spring's `JsonDeserializer` with type headers. Messages produced by the
> console producer have no type header, so they only deserialize if a default type is configured
> (`spring.json.value.default.type`) or the payload carries a `@class` field. Prefer the web UI,
> `POST /api/payments`, or the demo runner, which publish through `PaymentEventProducer`.

### Sample payment event

Key: `CUST-1001` (the debtor customer id)

```json
{
  "paymentId": "6f1c2a3e-8b4d-4c1e-9a2f-3d5e7b9c1a20",
  "endToEndId": "E2E-2026-000123",
  "debtorCustomerId": "CUST-1001",
  "debtorIban": "NL91ABNA0417164300",
  "creditorName": "Example Beneficiary BV",
  "creditorIban": "DE89370400440532013000",
  "creditorBic": "COBADEFFXXX",
  "amount": 2450.00,
  "currency": "EUR",
  "rail": "SEPA_INSTANT",
  "remittanceInfo": "Invoice 2026-118",
  "channel": "MOBILE_APP",
  "initiatedAt": "2026-12-17T08:30:00Z"
}
```

### Sample decision

```json
{
  "decisionId": "0b7e...",
  "paymentId": "6f1c2a3e-8b4d-4c1e-9a2f-3d5e7b9c1a20",
  "endToEndId": "E2E-2026-000123",
  "action": "STEP_UP",
  "riskScore": 30,
  "reasonCodes": ["AMOUNT_ANOMALY"],
  "decidedAt": "2026-12-17T08:30:00.180Z",
  "latencyMs": 180
}
```

## Live Redis Sliding-Window Velocity

Every payment consumed from `payments.raw` is recorded by `RedisVelocityTracker` (behind the `VelocityTracker`
interface) before enrichment. Each customer has one Redis sorted set, `fraud:velocity:<customerId>`:

| Part | Value |
|---|---|
| member | `<paymentId>:<amount>` (unique per payment, so two identical amounts in the same millisecond never collide; a redelivered payment is counted once) |
| score | payment timestamp in epoch millis (`initiatedAt`) |
| per payment | `ZREMRANGEBYSCORE` (drop entries older than `window-seconds`) ? `ZADD` ? `EXPIRE window+60s` ? `ZRANGEBYSCORE` ? count + EUR sum |

The resulting `VelocitySnapshot` (count and cumulative amount in the last `fraud.engine.velocity.window-seconds`,
default 300 s, including the current payment) is carried on `payments.enriched` and evaluated by `VelocityRule`
(`max-count: 5`, `max-amount: 10000.00`). The window is anchored on the payment's own timestamp (event time), so
re-based replays and out-of-order deliveries are measured consistently. Seeded demo customers keep their
pre-loaded "typical" velocity as a floor so the four demo scenarios stay deterministic.

**Redis failures never break the consumer:** on any Redis error the tracker logs one warning, opens a 30 s circuit
breaker (so a dead Redis does not add a connection timeout to every payment) and serves snapshots from an
in-process sliding window with the same semantics, which is kept warm while Redis is healthy.

```bash
docker exec -it fraud-redis redis-cli ZRANGE fraud:velocity:CUST-1001 0 -1 WITHSCORES
```

## Decision Latency Metrics (p50 / p95 / p99)

`PipelineMetrics` registers two Micrometer timers, exported through `micrometer-registry-prometheus`:

| Timer | Measures |
|---|---|
| `fraud.decision.e2e.latency` | payment initiation (`initiatedAt`) ? decision completed in `EnrichedPaymentConsumer` (raw ? enriched ? decision), clamped at 0 for clock skew / re-based timestamps |
| `fraud.rules.eval.latency` | rule engine evaluation only (`DecisionService`) |

Both publish client-side p50/p95/p99, a percentile histogram (for `histogram_quantile()`) and SLO buckets
(50 ms, 100 ms, 250 ms, 500 ms, 1 s, 5 s, 10 s for the e2e timer, i.e. the SEPA Instant 10 s budget).

- `GET /api/admin/summary` now also returns `latency: { p50Ms, p95Ms, p99Ms, maxMs, count, slaMs }` (rolling window,
  1 decimal place, all `0.0` before the first decision). Existing fields are unchanged.
- The protected `/ops` dashboard shows a latency strip: p50 / p95 / p99 / max with a bar against the 10,000 ms SLA
  (green < 50 %, amber = 50 %, red = 100 %).

```bash
curl -s http://localhost:8080/actuator/prometheus | grep fraud_decision_e2e_latency
# e.g. Prometheus / Grafana:
# histogram_quantile(0.99, sum(rate(fraud_decision_e2e_latency_seconds_bucket[5m])) by (le))
```

## ISO 20022 pacs.008 Ingestion (SEPA Instant XML)

`POST /api/payments/iso20022` accepts a `pacs.008` `FIToFICustomerCreditTransfer` message (e.g.
`pacs.008.001.08` as exchanged over TIPS / RT1). `Iso20022Pacs008Parser` uses only the JDK XML parser with XXE
protection (DOCTYPE declarations rejected, external entities / DTDs / schemas disabled, secure processing on) and
matches elements by local name, so namespace versions and prefixes do not matter.

| pacs.008 element | `Payment` field |
|---|---|
| `PmtId/UETR` (fallback `TxId`, then `EndToEndId`, deterministic UUID; else random) | `paymentId` |
| `PmtId/EndToEndId` (fallback `TxId`, `GrpHdr/MsgId`) | `endToEndId` |
| `Dbtr/Id/.../Othr/Id` (fallback debtor IBAN, then `Dbtr/Nm`) | `debtorCustomerId` |
| `DbtrAcct/Id/IBAN` | `debtorIban` |
| `Cdtr/Nm` *(required)* | `creditorName` |
| `CdtrAcct/Id/IBAN` *(required)* | `creditorIban` |
| `CdtrAgt/FinInstnId/BICFI` | `creditorBic` |
| `IntrBkSttlmAmt` + `@Ccy` (default `EUR`) *(required, > 0)* | `amount`, `currency` |
| `PmtTpInf/LclInstrm/Cd` (`INST` or absent ? `SEPA_INSTANT`, else `SEPA_CREDIT_TRANSFER`) | `rail` |
| `GrpHdr/CreDtTm` (fallback receipt time) | `initiatedAt` |
| `RmtInf/Ustrd` | `remittanceInfo` |

Channel is `ISO20022_PACS008`. SEPA Instant messages carry exactly one `CdtTrfTxInf`; batches are rejected.
A `CreDtTm` older than 1 hour (e.g. the static sample) or more than 5 minutes in the future is re-based to the
receipt time so it does not distort the latency metrics. Malformed, incomplete or unsafe XML returns `400` with a
JSON body (`status`, `error`, `message`). The endpoint is public like `POST /api/payments`; the public page has a
collapsible "ISO 20022 pacs.008" panel with a sample generator.

```bash
curl -i -X POST http://localhost:8080/api/payments/iso20022 \
  -H 'Content-Type: application/xml' \
  --data-binary @data/sample-pacs008.xml

curl http://localhost:8080/api/payments/7f3c9a2e-4b1d-4e8a-9c6f-2d5e8b1a7c34/decision
```

## Tech stack

Kotlin 2.1 · Java 21 · Spring Boot 3.4 · Spring Kafka · Spring Data Redis · Spring Data JPA · Micrometer + Prometheus · PostgreSQL 16 · Redis 7 · Apache Kafka 3.9 (KRaft)


## Real-World Data Feeds

> **Status:** the real-data feed (Open Banking sandbox / PaySim replay into the `payments.raw` Kafka topic)
> is in progress and is being iterated on for live end-to-end testing.

### Researched public sources

| Source | What it is | Access / auth | Refresh | Limits | Used here |
|---|---|---|---|---|---|
| [Algoan fake-open-banking-data](https://github.com/algoan/fake-open-banking-data) | Fictitious open-banking personas (FR, UK, ES, NL, BE, PT, BR) as JSON: accounts with IBAN, balance and transactions (`amount`, `description`, `dates.debitedAt`). Example: [samples/nl/sarah_connor.json](https://raw.githubusercontent.com/algoan/fake-open-banking-data/main/samples/nl/sarah_connor.json) | Public raw GitHub URL, no API key | README: "Balance and transaction dates are automatically refreshed by a daily cron job." | Only GitHub's normal hosting limits | **Yes, default poller source** |
| [TrueLayer Data API sandbox](https://docs.truelayer.com/reference/getaccounttransactions) | `GET https://api.truelayer-sandbox.com/data/v1/accounts/{account_id}/transactions`; [mock users](https://docs.truelayer.com/docs/mock-users) `john`/`doe` return example data | TrueLayer Console app; auth link -> `code` -> `access_token` (Bearer). See [quickstart](https://docs.truelayer.com/docs/quickstart-retrieve-bank-data) | Not automatic; data is static mock data | [One hour cache](https://support.truelayer.com/hc/en-us/articles/360003994498-What-rate-limits-apply-to-the-Data-API) for identical requests; endpoint docs mention `X-PSU-IP` "to overcome 4 calls per day rate limits" and 429 responses | Optional provider (`TRUELAYER`) |
| [GoCardless Bank Account Data sandbox](https://developer.gocardless.com/bank-account-data/sandbox/) | "Sandbox Finance" mock bank, institution id `SANDBOXFINANCE_SFIN0000` | User secrets from the GoCardless portal -> access token; end-user link flow | Not documented as automatic | [Banks may impose rate limits, down to 4 API calls per day for every account](https://developer.gocardless.com/bank-account-data/overview), per endpoint | No |
| [Tink API](https://docs.tink.com/api-introduction) | Account/transaction APIs | App credentials / OAuth | Not verified | Per app ID; HTTP 429 when exceeded (no numeric limit published on that page) | No |
| [PaySim dataset on Kaggle](https://www.kaggle.com/datasets/ealaxi/paysim1) | "Synthetic Financial Datasets For Fraud Detection": mobile-money simulation modelled on real transaction logs. Columns `step,type,amount,nameOrig,oldbalanceOrg,newbalanceOrig,nameDest,oldbalanceDest,newbalanceDest,isFraud,isFlaggedFraud`; 1 step = 1 hour, 744 steps (30 days); types CASH-IN, CASH-OUT, DEBIT, PAYMENT, TRANSFER; ~6.36M rows; licence CC BY-SA 4.0 | Kaggle account to download | Static file | n/a | **Yes, streaming replay** |
| ISO 20022 `pacs.008` samples | e.g. [sebastienrousseau/pacs008](https://github.com/sebastienrousseau/pacs008) (pacs.008 library incl. SCT Inst rules), [BenjoNX/iso20022-examples](https://github.com/BenjoNX/iso20022-examples) (pain.001 / pain.008 examples) | Public GitHub | Static samples | n/a | Yes: `POST /api/payments/iso20022` (sample in `data/sample-pacs008.xml`) |

Algoan was chosen as the default Open Banking source because it is public, needs no key or OAuth dance, and its
dates move forward every day.

### PaySim streaming replay

`PaySimReplayService` reads the CSV line by line (constant memory), keeps `TRANSFER`, `CASH_OUT` and `PAYMENT`
rows, maps each row to a `Payment` and publishes it to `payments.raw` through `PaymentEventProducer`.
Each row is published once per run (no looping). Timestamps come from the PaySim step: step 1 starts at
`fraud.ingestion.replay.base-time`, each step adds one hour, and rows within a step are spaced one second apart.
By default the timestamps are shifted so the first replayed payment is stamped at replay start.

`data/paysim-sample.csv` is a **small starter slice** (600 real rows, the first 50 rows of each of steps 1-12,
taken from the public PaySim dataset) for quick local testing.

```bash
docker compose up -d

# Starter slice at 5 transactions/second (replay profile)
gradle runReplay
# or
gradle bootRun --args='--spring.profiles.active=replay'

# Custom rate / file
FRAUD_INGESTION_REPLAY_TPS=20 gradle bootRun --args='--fraud.ingestion.replay.enabled=true'

# Watch the feed
docker exec fraud-kafka /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server localhost:9092 --topic payments.raw --from-beginning
```

Full dataset: download "Synthetic Financial Datasets For Fraud Detection" from
<https://www.kaggle.com/datasets/ealaxi/paysim1> (Kaggle login required), unzip it, and point the replay at the CSV
(`PS_20174392719_1491204439457_log.csv`):

```bash
FRAUD_INGESTION_REPLAY_CSV_PATH=/path/to/PS_20174392719_1491204439457_log.csv FRAUD_INGESTION_REPLAY_TPS=50 \
  gradle bootRun --args='--spring.profiles.active=replay'
```

Replay settings (`fraud.ingestion.replay.*`): `enabled`, `csv-path`, `tps`, `types`, `base-time`,
`rebase-timestamps-to-now`, `max-events`, `max-rows`, `currency`, `start-delay-seconds`.

Note: PaySim customer ids (`C...`) are not in the seeded customer profiles, so enrichment uses the default
baseline for them. PaySim amounts are in an unspecified local currency and are labelled `EUR`.

### Scheduled Open Banking sandbox poller

`OpenBankingSandboxPoller` runs on a cron schedule (default `0 5 * * * *`, hourly at minute 5) plus once at startup.
It fetches the feed, skips transactions it has already published (bounded in-memory id set; Algoan rows have no
native id, so a stable id is hashed from account, date, amount, description and occurrence), keeps outgoing debits,
normalises them to `Payment`, and publishes to `payments.raw`. By default timestamps are re-based so the newest
transaction lands at poll time while the spacing between transactions is kept. It is **enabled by default**
(`fraud.ingestion.open-banking.enabled: ${FRAUD_INGESTION_OPEN_BANKING_ENABLED:true}`); the default Algoan provider needs no
keys. Set `FRAUD_INGESTION_OPEN_BANKING_ENABLED=false` to turn it off.

```bash
docker compose up -d

# Algoan (no key needed)
FRAUD_INGESTION_OPEN_BANKING_ENABLED=true gradle bootRun

# TrueLayer sandbox: obtain an access token via the Console auth-link flow, then list accounts to get an account id
FRAUD_INGESTION_OPEN_BANKING_ENABLED=true FRAUD_INGESTION_OPEN_BANKING_PROVIDER=TRUELAYER \
  TRUELAYER_ACCESS_TOKEN=<token> TRUELAYER_ACCOUNT_ID=<account_id> gradle bootRun
```

Rate limits to respect: hourly polling is plenty. Algoan data changes once a day. TrueLayer caches identical
requests for one hour, and unattended bank calls can be limited to 4 per day.

## Roadmap / Next Steps

1. ? **Done: ISO 20022 `pacs.008` XML parsing**: `POST /api/payments/iso20022` parses real SEPA Instant `pacs.008` messages (namespaces, optional fields, XXE-safe, `400` on malformed payloads) into the domain model. See "ISO 20022 pacs.008 Ingestion".
2. ? **Done: Live Redis velocity counters + latency metrics**: Redis ZSET sliding window per customer with in-memory fallback, and Micrometer p50/p95/p99 end-to-end decision latency on `/actuator/prometheus` and the `/ops` dashboard. See "Live Redis Sliding-Window Velocity" and "Decision Latency Metrics".
3. **Receiving-side mule-account freezer**: a new consumer that watches inbound credits to accounts flagged as mules and fires simulated holds, mirroring India's 1930-style receiving-end defence, adding protection on the beneficiary side where scam proceeds land.

## Deployment (Render Free + Aiven Free Tier)

The app is prepared for a free public deployment: **Render Free Web Service** (Docker, 512 MB RAM) for the
Spring Boot app, and **Aiven Free Tier** for managed PostgreSQL, Valkey (Redis-compatible) and Apache Kafka.

- Step-by-step guide: **[DEPLOY.md](DEPLOY.md)**
- Container build: `Dockerfile`, `docker-entrypoint.sh`, `.dockerignore`
- Cloud configuration: `src/main/resources/application-prod.yml` (`SPRING_PROFILES_ACTIVE=prod`)
- Optional Render Blueprint: `render.yaml`

Production hardening in the `prod` profile: CSRF protection for the ops login, logout and `/api/admin/**`
(public payment APIs stay open), `Secure`/`HttpOnly`/`SameSite=Lax` session cookie, HTTPS-aware redirects behind
Render's proxy, required `FRAUD_OPS_USERNAME` / `FRAUD_OPS_PASSWORD` (the local dev password is rejected),
Aiven Kafka mutual TLS via a Spring SSL bundle, and PaySim replay off.

Local development is unchanged (`application.yml`: `SERVER_PORT` default 8080, CSRF off, dev ops credentials).

> Note: Aiven announced (17 Dec 2026) that its free Apache Kafka tier is retired on 16 January 2027.
=======

































































































































































































































































































































































































































































































































































































































>>>>>>> .theirs
