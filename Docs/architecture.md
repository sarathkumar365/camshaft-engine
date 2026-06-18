# Camshaft Engine — Architecture & Technical Reference

The dense companion to [`how-the-engine-works.md`](./how-the-engine-works.md).
This document gives the schema, the JSON graph format, the Java contracts, the
planning and execution flows, and the extension points — at reference depth.
Everything is current as of the code under
`src/main/java/dev/sarathkumarks/camshaft/`.

---

## 1. End-to-end data flow

```mermaid
flowchart TB
    HOST["Host<br/>(decides when to run, with what payload)"] -->|"plan(WorkflowPlanRequest)"| WEM["WorkflowExecutionManager"]
    WEM -->|idempotency check| RUNS[("workflow_runs")]
    WEM -->|validate| VAL["WorkflowGraphValidator"]
    WEM -->|"one row per node"| STEPS[("workflow_run_steps")]
    WORKER["WorkflowExecutionDueWorker<br/>@Scheduled"] -->|"claimDuePendingSteps()<br/>SKIP LOCKED"| STEPS
    WORKER -->|"executeClaimedStep()"| EXEC["WorkflowStepExecutionService"]
    EXEC -->|"registry.get(type)"| REG["WorkflowStepRegistry"]
    REG --> STEP["WorkflowStepType.execute(ctx)"]
    EXEC -->|"resolve {{ }}"| EXPR["JsonataExpressionEvaluator"]
    EXEC -->|"applyTransition()"| STEPS
    EXEC -->|"finalize"| RUNS
```

The host owns everything to the left of `plan(...)`; the engine owns everything
to the right. There is no event ingestion, trigger matching, or HTTP layer in
the engine.

---

## 2. The three tables

The engine owns exactly these, with **no** foreign keys to host tables. Source
of truth: `src/main/resources/db/migration/V1__camshaft_schema.sql`. In the
tables below, **every column is `NOT NULL` unless its Notes mark it *nullable***.

### `automation_workflows` — authored definitions

| Column | Type | Notes |
|---|---|---|
| `id` | BIGSERIAL PK | |
| `key` | VARCHAR(128) | logical workflow key (multiple versions share it) |
| `name` | VARCHAR(256) | |
| `description` | TEXT | *nullable* |
| `trigger` | JSONB | opaque to the engine except the `TriggerValidator` SPI; *nullable* |
| `graph` | JSONB | the DAG (see §3) |
| `status` | VARCHAR(16) | `DRAFT` / `ACTIVE` / `INACTIVE` / `ARCHIVED` |
| `version_number` | INT | append-only version (default 1); unique per `(key, version_number)` |
| `version` | BIGINT | JPA `@Version` optimistic lock (default 0; distinct from `version_number`) |
| `created_at`, `updated_at` | TIMESTAMPTZ | |

A partial unique index enforces **one `ACTIVE` version per key**.

### `workflow_runs` — one row per execution

| Column | Type | Notes |
|---|---|---|
| `id` | BIGSERIAL PK | |
| `workflow_id` | BIGINT | FK → `automation_workflows(id)` (internal, kept) |
| `workflow_key` | VARCHAR(128) | denormalized for queries |
| `workflow_version` | BIGINT | denormalized for queries |
| `workflow_graph_snapshot` | JSONB | the graph frozen at plan time |
| `trigger_payload` | JSONB | the payload the run was planned with; opaque; *nullable* |
| `source` | VARCHAR(32) | opaque origin label |
| `event_id` | VARCHAR(255) | opaque correlation id; *nullable* |
| `subject_id` | VARCHAR(255) | the run's subject; load-bearing (idempotency + supersession); *nullable* |
| `webhook_event_id`, `domain_event_id` | BIGINT | optional host-correlation scalars (no FK), *nullable*; legacy names, opaque to the engine, slated for generalization |
| `status` | VARCHAR(32) | `PENDING`/`BLOCKED`/`DUPLICATE_IGNORED`/`CANCELED`/`COMPLETED`/`FAILED` |
| `reason_code` | VARCHAR(64) | terminal reason; *nullable* |
| `idempotency_key` | VARCHAR(255) | **unique** |
| `created_at`, `updated_at` | TIMESTAMPTZ | |

### `workflow_run_steps` — one row per node per run (the live state machine)

| Column | Type | Notes |
|---|---|---|
| `id` | BIGSERIAL PK | |
| `run_id` | BIGINT | FK → `workflow_runs(id)` ON DELETE CASCADE |
| `node_id` | VARCHAR(128) | unique per `(run_id, node_id)` |
| `step_type` | VARCHAR(128) | the registry key |
| `status` | VARCHAR(32) | `PENDING`/`WAITING_DEPENDENCY`/`PROCESSING`/`COMPLETED`/`FAILED`/`SKIPPED` |
| `due_at` | TIMESTAMPTZ | when this step becomes claimable; *nullable* |
| `depends_on_node_ids` | JSONB | predecessors (informational); *nullable* |
| `pending_dependency_count` | INT | decremented as predecessors complete (default 0); 0 ⇒ ready |
| `config_snapshot` | JSONB | authored config from the node; *nullable* |
| `resolved_config` | JSONB | config after `{{ }}` resolution (audit); *nullable* |
| `result_code` | VARCHAR(64) | the code the step returned; *nullable* |
| `outputs` | JSONB | step outputs, exposed to downstream steps; *nullable* |
| `step_state` | JSONB | persisted state across `reschedule` cycles; *nullable* |
| `error_message` | VARCHAR(512) | *nullable* |
| `retry_count`, `stale_recovery_count` | INT | bound retries / crash-resurrection (default 0) |
| `created_at`, `updated_at` | TIMESTAMPTZ | `updated_at` drives stale detection |

Indexes that matter at runtime: `(status, due_at)` on steps (the claim query),
`(run_id)` on steps, and the unique `idempotency_key` on runs.

---

## 3. The graph JSON schema

The `graph` column is a single JSON object:

```json
{
  "schemaVersion": 1,
  "entryNode": "<node id>",
  "nodes": [
    {
      "id": "<unique node id>",
      "type": "<registered step type id>",
      "config": { "...": "step-specific; values may contain {{ expressions }}" },
      "transitions": {
        "<RESULT_CODE>": ["<next node id>", "..."],
        "<RESULT_CODE>": { "terminal": "<reason, e.g. COMPLETED>" }
      }
    }
  ]
}
```

Rules the validator enforces (called by `WorkflowExecutionManager.plan` in the §5 planning flow, and by `AutomationWorkflowService` create/update at save time):
- `schemaVersion` must be `1`.
- `nodes` is non-empty; every node has a unique non-blank `id` and a `type`
  that resolves in the registry.
- `entryNode` references an existing node.
- Each transition value is **either** a list of existing node ids (fan-out /
  single-next) **or** a `{ "terminal": "<reason>" }` object.
- Result codes must be among the step's `declaredResultCodes()` — unless that
  set is empty, which signals *dynamic* codes (e.g. `branch_on_field`).
- Required config keys (from the step's `configSchema().required`) are present.
- Every node is reachable from `entryNode`; the graph is acyclic.

A join/merge is implicit: a node listed as a transition target of two different
nodes gets `pending_dependency_count = 2` and only becomes ready once **both**
predecessors have transitioned into it.

---

## 4. The Java contracts

### `WorkflowStepType` — the plugin contract

```java
public interface WorkflowStepType {
    String id();                              // registry key, e.g. "http_request"
    String displayName();
    String description();
    Map<String, Object> configSchema();       // metadata; required-key presence is validated
    Set<String> declaredResultCodes();        // empty ⇒ dynamic result codes
    default RetryPolicy defaultRetryPolicy() { return RetryPolicy.NO_RETRY; }
    StepExecutionResult execute(StepExecutionContext context);
}
```

Beans implementing this are collected by `WorkflowStepRegistry`, keyed by `id()`
(duplicate ids fail fast at startup). The registry *accepts* an empty list, but
the engine bundles five example steps as `@Component` beans (see §11), so a host
that component-scans the engine package registers all five — it is **not** empty
by default. Exclude the `steps` package to start empty.

### `StepExecutionContext` — what a step receives

```java
record StepExecutionContext(
    long runId, long stepId, String nodeId,
    String subjectId,
    Map<String,Object> rawConfig,
    Map<String,Object> resolvedConfig,   // {{ }} already resolved
    RunContext runContext,
    Map<String,Object> stepState) { }    // persisted across reschedule cycles
```

### `StepExecutionResult` — what a step returns

Four result shapes (`success` has two overloads, so five factory methods):

| Factory | `success` | `transientFailure` | `reschedule` | Effect |
|---|---|---|---|---|
| `success(code[, outputs])` | true | – | – | complete, follow transition for `code` |
| `failure(code, msg)` | false | false | false | permanent fail |
| `transientFailure(code, msg)` | false | true | false | retry if policy allows |
| `reschedule(nextDueAt, statePatch)` | true | – | true | requeue at `nextDueAt`, merge `statePatch` into `step_state` |

### `RetryPolicy`

```java
record RetryPolicy(int maxAttempts, long initialBackoffMs,
                   double backoffMultiplier, long maxBackoffMs,
                   boolean retryOnTransient) { }

RetryPolicy.NO_RETRY;   // (1, 0, 1.0, 0, false) — the default
```

Backoff (computed in `WorkflowStepExecutionService.computeBackoffMs`, not on the
record) is `max(0, min(initialBackoffMs × multiplier^retryCount, maxBackoffMs))`.
A node may override its step type's default via a `retryPolicy` block in config,
parsed by `RetryPolicy.fromMap(map, fallback)`. A retry happens only when the
result is a `transientFailure`, the policy has `retryOnTransient = true`, and
`retryCount < maxAttempts − 1`. So `maxAttempts` caps *total attempts*:
`maxAttempts = 3` permits 2 retries (3 attempts in all).

---

## 5. Planning flow + idempotency

`WorkflowExecutionManager.plan(WorkflowPlanRequest)` (`@Transactional(REQUIRES_NEW)`):

```
1. idempotencyKey = "WEM1|" + sha256Hex(
       trim(workflowKey) | upper(trim(source)) | upper(trim(subjectId))
       | ("EVENT|"+trim(eventId)  if eventId present  else  "FALLBACK|NO_EVENT") )
   (workflowKey/source/subjectId are "" when null/blank; eventId falls back to FALLBACK|NO_EVENT; upper uses Locale.ROOT)
2. findByIdempotencyKey(key) present?         → DUPLICATE_IGNORED (existing runId)
3. normalize workflowKey; load latest ACTIVE by id (partial unique index ⇒ ≤1) → none ⇒ BLOCKED / WORKFLOW_NOT_FOUND
4. graphValidator.validate(graph)             → invalid ⇒ FAILED / GRAPH_INVALID
5. runSupersedePolicy.supersede(key, subjectId, triggerPayload, domainEventId)
6. INSERT workflow_runs (PENDING), snapshot graph + payload
7. materializeSteps(): entry → PENDING(due_at);  rest → WAITING_DEPENDENCY(depCount)
8. on the idempotency-key unique-constraint violation → DUPLICATE_IGNORED (race-safe; other DataIntegrityViolations propagate)
```

The unique constraint on `idempotency_key` makes step 2 and step 8 redundant on
purpose: a pre-check handles the common case, and the constraint catches the
race. Same event delivered twice ⇒ one run.

`materializeSteps()` computes a reverse-adjacency map from the transition lists
to set each non-entry node's `pending_dependency_count`. The entry node's
`due_at` is `now + delayMinutes` (0 if absent).

---

## 6. Worker claim + execution flow

`WorkflowExecutionDueWorker.pollAndProcessDueSteps()`
(`@Scheduled(fixedDelayString = "${workflow.worker.poll-interval-ms:2000}")`, gated by
`workflow.worker.enabled=true`):

```
1. runStaleProcessingRecovery()      // resurrect PROCESSING steps orphaned by a crash
2. loop while budget remains and cycles < maxCycles (= ceil(maxStepsPerPoll / claimBatchSize)):
     rows = claimDuePendingSteps(now, min(claimBatchSize, remainingBudget))  // SKIP LOCKED → PROCESSING
     if rows empty: break                               // usual steady-state exit
     for each row: executeClaimedStep(row)              // own transaction
       on unhandled exception: compensate → mark step+run failed
```

`executeClaimedStep` (`@Transactional`):

```
load step (missing → log + return); load run (missing → step FAILED, RUN_NOT_FOUND)
run not PENDING?                  → non-terminal step → SKIPPED (already-terminal left as-is), stop   (cancel-safe late claim)
registry.get(stepType) empty?     → step+run FAILED (STEP_TYPE_NOT_FOUND)
runContext = buildRunContext(run)
resolvedConfig = resolve {{ }} in config against ExpressionScope.from(runContext)
persist resolved_config
result = stepType.execute(context)     // throws RuntimeException ⇒ step+run FAILED (EXECUTION_EXCEPTION)
  reschedule        → step PENDING at nextDueAt, merge statePatch
  success           → step COMPLETED(+outputs), applyTransition(resultCode)
  transientFailure  → if shouldRetry: step PENDING at now+backoff (retryCount++)
                      else: step+run FAILED
  failure           → step+run FAILED
```

`applyTransition` resolves `transitions[resultCode]` on the snapshot node:

- **list** → `activateNextNodes`: decrement each target's
  `pending_dependency_count`; a `WAITING_DEPENDENCY` target whose count reaches 0
  (guard: `≤ 0`) becomes `PENDING` with a fresh `due_at`. Then `checkRunCompletion`.
- **`{terminal: X}`** → `applyTerminalTransition`: skip remaining
  pending/waiting steps, run → `COMPLETED` with reason `X`.
- **missing** → step+run `FAILED` (`TRANSITION_NOT_DEFINED`).

`checkRunCompletion` finalizes the run once every step is terminal —
`FAILED` if any step failed, otherwise `COMPLETED`. All run-finalization paths
guard on `run.status == PENDING`, so concurrent terminal transitions can't
double-finalize.

### Stale recovery (crash safety)

`recoverStaleProcessingSteps(staleBefore, limit, requeueLimit, now)` — same
`SKIP LOCKED` discipline — finds `PROCESSING` steps older than
`now − staleProcessingTimeoutMinutes` whose run is still `PENDING`, and:

- if `stale_recovery_count < requeueLimit` → back to `PENDING` now,
  `stale_recovery_count++`;
- else → `FAILED` (and its run is failed by `applyStaleProcessingRecovery`).

---

## 7. Run context + templating

`buildRunContext(run)` assembles the per-step view:

- `metadata` (run id, workflow key, version, start time, legacy `webhookEventId`);
- `triggerPayload`; `subjectId`;
- two host-fillable blocks, `person` and `now`, each filled by a
  `RunContextContributor` registered under that key and invoked **once per step**
  (so derived values are fresh, never cached). The engine ships none, and
  currently *only* these two keys are surfaced — a contributor under any other
  key is invoked but dropped. `person` is a domain-flavoured name slated for
  generalization;
- `stepOutputs` = the `outputs` of every `COMPLETED` step that produced non-null outputs, by node id.

`ExpressionScope.from(runContext)` exposes:

| Key | Value |
|---|---|
| `event.payload` | the trigger payload |
| `subjectId` | the subject id (or `""`) |
| `person` | host-fillable slot — empty unless a `RunContextContributor` keyed `person` is registered |
| `now` | host-fillable slot — empty unless a `RunContextContributor` keyed `now` is registered |
| `steps.<nodeId>.outputs.<key>` | prior step outputs |

`JsonataExpressionEvaluator`:
- `resolveTemplate(str, scope)` — **whole-value** mode when the string is exactly
  `{{ expr }}` (type preserved), else **interpolation** of each `{{ expr }}` into
  the surrounding text.
- `evaluatePredicate(expr, scope)` — raw evaluation (used by `branch_on_field`).
- `isValidExpression(expr)` — compile-only validity check.

> Known limitation: an invalid/throwing JSONata expression currently degrades to
> `null` (logged) rather than failing the step fast.

---

## 8. Run lifecycle state machine

```mermaid
stateDiagram-v2
    [*] --> PENDING: plan() creates the run
    PENDING --> COMPLETED: all steps terminal, none failed
    PENDING --> FAILED: a step fails / stale exhausted
    PENDING --> CANCELED: cancelRun() / supersede()
```

`PENDING`, `COMPLETED`, `FAILED`, and `CANCELED` are the **only** statuses a
`workflow_runs` row ever holds (verified: those are the only values ever passed
to `run.setStatus(...)`). The `WorkflowRunStatus` enum also declares `BLOCKED`
and `DUPLICATE_IGNORED`, but those two constants are **vestigial** — never
persisted as a run state and never referenced by name in engine code. (They
remain reachable only through the dynamic `WorkflowRunStatus.valueOf(...)`
status-filter lookup in `WorkflowRunQueryService`, where e.g. `?status=BLOCKED`
resolves to a valid but always-empty query.) Plan-time outcomes use a *separate* enum,
`WorkflowPlanningResult.PlanningStatus` (which happens to share the names): a
`BLOCKED` result means **no** run was created (the key didn't normalize, or no
`ACTIVE` workflow exists), and `DUPLICATE_IGNORED` means an existing run was
returned (idempotency hit). Neither is ever persisted as a run state.

Step states: `WAITING_DEPENDENCY → PENDING → PROCESSING → {COMPLETED | FAILED}`,
plus `SKIPPED` (run finalized/canceled before the step ran) and `PENDING`
re-entry (retry or `reschedule`).

---

## 9. Extension points (SPIs)

All under `service/workflow/spi/` (plus the step + HTTP ports). The engine ships
no domain behavior; a host registers Spring beans.

| SPI | Contract | Default |
|---|---|---|
| `WorkflowStepType` | `execute(StepExecutionContext) → StepExecutionResult` | five bundled example `@Component` beans (registry tolerates empty, but isn't by default — §11) |
| `RunContextContributor` | `key()` + `contribute(RunContextRequest) → Map` | none |
| `GraphValidationRule` | `validateNode(node, nodeId, errors)` | none |
| `TriggerValidator` | `validate(trigger) → List<error>` | no-op (accepts any) via `EngineSpiDefaults` |
| `WorkflowHttpClient` | `execute(WorkflowHttpRequest) → WorkflowHttpResponse` | bundled `RestClient`-based `WorkflowRestHttpClientAdapter` — a plain `@Component` (**not** `@ConditionalOnMissingBean`), so a host must exclude/replace it, not just register a competing bean |

`RunContextRequest` is deliberately business-free: `runId`, `workflowKey`,
`subjectId`, `triggerEventId`, `now` — loose scalars only, so the contributor
contract stays domain-agnostic.

---

## 10. Configuration

`WorkflowWorkerProperties` (`workflow.worker.*`):

| Property | Default | Meaning |
|---|---|---|
| `enabled` | `true`* | field default is `true`, but the worker is still opt-in via `@ConditionalOnProperty(matchIfMissing=false)` — see * |
| `poll-interval-ms` | `5000`† | `@Scheduled` `fixedDelayString`; fallback `2000` if the property is unset |
| `claim-batch-size` | `50` | steps claimed per query |
| `max-steps-per-poll` | `200` | per-tick execution budget |
| `stale-processing-enabled` | `true` | run the crash-recovery sweep |
| `stale-processing-timeout-minutes` | `15` | how long `PROCESSING` may sit before it's stale |
| `stale-processing-requeue-limit` | `1` | how many times a stale step is resurrected before it fails |
| `stale-processing-batch-size` | `50` | stale rows recovered per sweep |

\* The properties bean defaults `enabled` to `true`, but the worker's
`@ConditionalOnProperty(..., matchIfMissing = false)` means the bean is **not
created** unless `workflow.worker.enabled=true` is explicitly set — so the poller
is opt-in.

† The bundled `application.properties` ships `poll-interval-ms=5000`, so the
as-shipped tick is **5s**. The `WorkflowWorkerProperties.pollIntervalMs` field
default (`2000`) is *not* used for scheduling — the `@Scheduled` annotation reads
the raw property directly, falling back to `2000` only if it is absent.

Datasource: PostgreSQL is required (`FOR UPDATE … SKIP LOCKED`); there is no H2
fallback. Schema is Flyway-managed from `V1__camshaft_schema.sql`.

---

## 11. The bundled example steps

Not part of the kernel — illustrations of the `WorkflowStepType` contract under
`service/workflow/steps/`:

| `id` | Result codes | Behavior |
|---|---|---|
| `delay` | `DONE` | no-op at execute time; the wait is enforced by `due_at` at materialization |
| `set_variable` | `DONE` | writes `{ variableName: value }` to outputs for downstream steps |
| `branch_on_field` | *dynamic* | evaluates a JSONata expression **or** a declarative matcher (`field`/`op`/`values`, `allOf`/`anyOf`) and routes via `resultMapping` + `defaultResultCode` |
| `http_request` | `SUCCESS`, `FAILED` | outbound HTTP via `WorkflowHttpClient`; success = a status in the configurable `expectedStatusCodes` (default the fixed set `200–208, 226`); 5xx ⇒ transient (retryable), any other status ⇒ permanent fail; default retry: up to 3 attempts (2 retries) / 500ms / ×2 / 5s cap |
| `slack_notify` | `SUCCESS`, `FAILED` | posts a message to a configured Slack incoming-webhook URL via `WorkflowHttpClient`; success = **any** 2xx (`200–299`, unlike `http_request`'s fixed set); 5xx ⇒ transient, any other status ⇒ permanent fail; same default retry as `http_request` |
