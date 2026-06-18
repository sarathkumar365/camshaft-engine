# How the Camshaft Engine Works — A Walkthrough

This is the end-to-end tour: follow one run from the moment a host asks the
engine to start it, down through the worker loop, step execution, templating,
transitions, and on to a terminal state. Everything here is grounded in the
code under `src/main/java/dev/sarathkumarks/camshaft/`.

If you want the dense reference (table DDL, JSON schema, interface signatures),
read [`architecture.md`](./architecture.md) alongside this.

---

## The one-paragraph version

A **workflow** is a directed acyclic graph (DAG) of **steps**, stored as JSON. A
host calls `WorkflowExecutionManager.plan(...)` to start a **run**: the engine
freezes a snapshot of the graph, writes one **run-step** row per node, and marks
the entry step due. A background **worker** polls for due steps, claims them with
Postgres `FOR UPDATE … SKIP LOCKED` (so many workers never collide), runs each
step's code, and follows the step's declared **transitions** to open the next
steps — until the run reaches a terminal state. Delays, retries, idempotency,
crash recovery, and per-subject supersession are all built in. The engine knows
nothing about your domain; you teach it steps and context through small
extension points (SPIs).

---

## The two levels to hold in your head

| Authoring time | Runtime |
|---|---|
| The **workflow definition** — a versioned row in `automation_workflows` whose `graph` column is the DAG. Immutable once a run starts (the run keeps its own frozen copy). | The **run** — a row in `workflow_runs` plus one **run-step** row per node in `workflow_run_steps`. This is the live state machine the worker advances. |

A workflow is a *template*. A run is one *execution* of that template. Editing a
workflow never disturbs runs already in flight — each run carries its own
`workflow_graph_snapshot`.

---

## The cast (the code that makes it go)

| Component | Role |
|---|---|
| `AutomationWorkflowService` | Authoring/CRUD: create, update, version, activate/deactivate/archive a workflow. Validates the graph and (via an SPI) the trigger before saving. |
| `WorkflowGraphValidator` | Structural gatekeeper — schema, node ids, transitions, config-required-keys, reachability, and cycle checks. Rejects a bad graph at save time and again at plan time. |
| `WorkflowExecutionManager` | **The entry point.** `plan(request)` turns "run workflow X for subject Y" into a persisted run plus materialized steps, with idempotency and supersession. |
| `WorkflowExecutionDueWorker` | The heartbeat. A `@Scheduled` poller that recovers stale steps, then claims and executes due steps in batches. |
| `WorkflowRunStepClaimRepository` (`Jdbc…` impl) | The concurrency-safe queue: `SELECT … FOR UPDATE OF steps SKIP LOCKED` to claim due steps and to recover stale ones. |
| `WorkflowStepExecutionService` | Runs one claimed step: builds context, resolves templates, calls the step, then applies the transition / retry / failure. |
| `WorkflowStepRegistry` + `WorkflowStepType` | The plugin system. Each step kind is a `WorkflowStepType` bean keyed by `id()`. The registry *tolerates* an empty list, but the engine bundles five example steps as `@Component` beans, so a host that component-scans the engine package registers all five (see §9). |
| `ExpressionScope` + `JsonataExpressionEvaluator` | Templating: expose run data as a JSONata-evaluable bag and resolve `{{ … }}` in step config. |
| `RunContext` + `RunContextContributor` | The data a step sees. Native fields plus host-contributed named slots. |
| `RunSupersedePolicy` / `WorkflowRunControlService` | Run-collision handling (a newer run supersedes an in-flight one for the same subject **when their change-sets overlap**) and operator cancel. |
| `WorkflowRunQueryService` | Read-only run/step inspection. |

> HTTP controllers are **not** part of the engine. A host exposes `plan(...)` and
> the CRUD/query services however it likes (REST, a queue consumer, a cron job).

---

## The example we'll trace

A neutral three-node workflow, keyed `PRIORITY_ALERT`:

```json
{
  "schemaVersion": 1,
  "entryNode": "wait",
  "nodes": [
    {
      "id": "wait",
      "type": "delay",
      "config": { "delayMinutes": 5 },
      "transitions": { "DONE": ["check_priority"] }
    },
    {
      "id": "check_priority",
      "type": "branch_on_field",
      "config": {
        "field": "event.payload.priority",
        "op": "equalsAny",
        "values": ["high"],
        "resultMapping": { "true": "HIGH", "false": "NORMAL" }
      },
      "transitions": {
        "HIGH": ["notify"],
        "NORMAL": { "terminal": "COMPLETED" }
      }
    },
    {
      "id": "notify",
      "type": "http_request",
      "config": {
        "method": "POST",
        "url": "https://example.test/hooks/alert",
        "body": "{{ 'subject ' & subjectId & ' flagged high priority' }}"
      },
      "transitions": {
        "SUCCESS": { "terminal": "COMPLETED" }
      }
    }
  ]
}
```

It waits five minutes, checks whether the triggering payload's `priority` is
`high`, and — only if so — fires an outbound HTTP call. All three step types
(`delay`, `branch_on_field`, `http_request`) ship as bundled examples.

---

## Lifecycle at a glance

```mermaid
flowchart TB
    A["Host calls<br/>WorkflowExecutionManager.plan(request)"] --> B{"Idempotency key<br/>already seen?"}
    B -- yes --> B2["return DUPLICATE_IGNORED"]
    B -- no --> C["Load ACTIVE workflow by key<br/>validate graph<br/>supersede older run for subject"]
    C --> D["INSERT workflow_runs (PENDING)<br/>freeze graph snapshot"]
    D --> E["materializeSteps():<br/>entry step → PENDING (due_at)<br/>others → WAITING_DEPENDENCY"]
    E --> F["return PLANNED + runId"]
    F -.5 min later.-> G["Worker tick:<br/>claimDuePendingSteps() — SKIP LOCKED"]
    G --> H["executeClaimedStep(wait)<br/>delay → success(DONE)"]
    H --> I["applyTransition(DONE → [check_priority])<br/>decrement dep count → PENDING"]
    I --> J["Next tick: execute check_priority<br/>branch → HIGH or NORMAL"]
    J -- NORMAL --> K["terminal → run COMPLETED"]
    J -- HIGH --> L["execute notify (http_request)"]
    L --> M["http expected status → terminal COMPLETED<br/>5xx/transport → retry (≤3 attempts)<br/>other status or retries exhausted → step+run FAILED"]
```

The rest of this document expands each box.

---

## 1. Planning a run — `plan(WorkflowPlanRequest)`

The host hands the engine a `WorkflowPlanRequest`:

```java
new WorkflowPlanRequest(
    "PRIORITY_ALERT",            // workflowKey
    "ORDERS",                    // source — opaque label for where this came from
    "evt-8821",                  // eventId — opaque correlation id (optional)
    null,                        // webhookEventId — optional host-correlation scalar (legacy name, opaque to the engine)
    "subject-42",                // subjectId — who/what this run is about (optional)
    Map.of("priority", "high"),  // triggerPayload — frozen, opaque to the engine
    null);                       // domainEventId — optional host-correlation scalar (legacy name)
```

`plan(...)` runs in its own transaction (`REQUIRES_NEW`) and does this, in order:

1. **Build the idempotency key** (see §"Idempotency" below) and check for an
   existing run. If one exists → `DUPLICATE_IGNORED` with the existing run id.
2. **Resolve the workflow.** Normalize the key, load the `ACTIVE` version (the
   latest by id, though the partial unique index guarantees at most one). None
   active → `BLOCKED` / `WORKFLOW_NOT_FOUND`.
3. **Validate the graph** again (it was validated at save time, but the snapshot
   is what will execute). Invalid → `FAILED` / `GRAPH_INVALID`.
4. **Supersede** any in-flight run for the same `(workflowKey, subjectId)` whose
   triggering change-set overlaps this one (see §"Supersession").
5. **Insert the run** (`PENDING`), copying the graph into
   `workflow_graph_snapshot` and the payload into `trigger_payload`.
6. **Materialize the steps.**

Outcome is a `WorkflowPlanningResult` with status `PLANNED`,
`DUPLICATE_IGNORED`, `BLOCKED`, or `FAILED`.

### Materializing steps

For each node in the graph, one `workflow_run_steps` row is written:

- The **entry node** starts `PENDING`, `pending_dependency_count = 0`, and its
  `due_at` is set (now, plus `delayMinutes` if the node's config carries one).
- **Every other node** starts `WAITING_DEPENDENCY`, with
  `pending_dependency_count` equal to how many nodes can transition *into* it
  (computed from a reverse-adjacency map over the graph's transition lists) and
  `due_at = null`.

So at the end of planning, our example has three step rows: `wait` is `PENDING`
and due in five minutes; `check_priority` and `notify` are `WAITING_DEPENDENCY`.

---

## 2. The worker claim loop — how steps actually run

`WorkflowExecutionDueWorker` is gated behind `workflow.worker.enabled=true`
(off unless set). On each `@Scheduled` tick (every **5s** as shipped — the
bundled `application.properties` sets `workflow.worker.poll-interval-ms=5000`;
the annotation's `:2000` is only a fallback when the property is unset) it:

1. Runs **stale-processing recovery** (see §5, "Worker crash → stale recovery").
2. Loops claiming batches of due steps until a claim returns empty (the usual
   steady-state exit) or the per-poll budget / max-cycle bound is spent.

The claim itself is the heart of concurrency safety:

```sql
WITH due AS (
    SELECT steps.id
    FROM workflow_run_steps steps
    JOIN workflow_runs runs ON runs.id = steps.run_id
    WHERE steps.status = 'PENDING'
      AND steps.due_at <= :now
      AND runs.status = 'PENDING'          -- never claim a canceled/finished run's steps
    ORDER BY steps.due_at, steps.id
    LIMIT :limit
    FOR UPDATE OF steps SKIP LOCKED        -- the concurrency primitive
)
UPDATE workflow_run_steps steps
SET status = 'PROCESSING', updated_at = :now
FROM due
WHERE steps.id = due.id
RETURNING steps.id, steps.run_id, steps.node_id, steps.step_type, steps.due_at, steps.status;
```

`SKIP LOCKED` is why you can run many worker instances: each transaction locks
the rows it's claiming and **skips** rows another worker already holds, so two
workers never grab the same step. The `runs.status = 'PENDING'` join is the
cancel-safety invariant — the instant a run is canceled or finalized, its
pending steps stop being claimable.

Five minutes after planning, `wait` becomes due and a worker claims it.

---

## 3. Executing a single step

`WorkflowStepExecutionService.executeClaimedStep(...)` runs in a transaction:

1. **Re-load** the step and its run. If the run is no longer `PENDING`, the step
   is marked `SKIPPED` and execution stops (a late claim on a canceled run).
2. **Look up the step type** in the registry by `step_type`. Unknown → the step
   and run fail with `STEP_TYPE_NOT_FOUND`.
3. **Build the `RunContext`** (next section).
4. **Resolve config templates** — walk the step's config and evaluate every
   `{{ … }}` expression against the context.
5. **Persist `resolved_config`** for the audit trail.
6. **Call `stepType.execute(context)`** and act on the result.

### 3a. Building `RunContext` — the data a step sees

`buildRunContext(run)` assembles:

- `metadata` — run id, workflow key, version, start time (plus a legacy
  `webhookEventId`).
- `triggerPayload` — the frozen payload the run was planned with.
- `subjectId` — the run's subject.
- **Two host-fillable slots, `person` and `now`** — each filled by a
  `RunContextContributor` bean registered under that key, invoked *once per step*
  so derived data reflects the latest state at step time, not plan time. The
  engine ships no contributors, so on a bare engine both are empty maps.
- `stepOutputs` — the `outputs` map of every already-`COMPLETED` step that
  produced outputs, keyed by node id (a step that completes with null outputs is
  omitted).

So a bare engine's run context exposes five top-level scope keys: `event`,
`subjectId`, `steps` (engine-native) plus `person` and `now` (the two
host-fillable slots, empty until a contributor fills them).

> **Current limitations (honest notes).** Only the `person` and `now` keys are
> wired into the scope — a `RunContextContributor` registered under any other
> key is invoked but its output is not surfaced. And `person` is a
> domain-flavoured slot name carried over from the engine's origin; generalizing
> the two reserved slots is a tracked follow-up.

### 3b. Resolving config templates — the expression system

`ExpressionScope.from(runContext)` flattens the context into the bag JSONata
evaluates against:

| Scope key | Contents |
|---|---|
| `event.payload` | the trigger payload |
| `subjectId` | the run's subject id (empty string if null) |
| `person` | host-fillable slot — empty map unless a `RunContextContributor` keyed `person` is registered |
| `now` | host-fillable slot — empty map unless a `RunContextContributor` keyed `now` is registered |
| `steps.<nodeId>.outputs.<key>` | outputs from prior completed steps |

`JsonataExpressionEvaluator` resolves templates in **two modes**:

- **Whole-value:** if a config value is *exactly* `{{ expr }}`, the raw evaluated
  value is substituted — type preserved (a number stays a number, an object stays
  an object).
- **Interpolation:** if `{{ expr }}` appears *inside* a larger string, each match
  is evaluated and stringified into place.

In our example, `notify`'s body `"{{ 'subject ' & subjectId & ' flagged high priority' }}"`
is a whole-value template; with `subjectId = "subject-42"` it resolves to the
string `subject subject-42 flagged high priority`.

### 3c. Calling `execute()`

The step receives a `StepExecutionContext` (run id, step id, node id,
`subjectId`, raw + resolved config, the `RunContext`, and any persisted
`stepState`) and returns a `StepExecutionResult` — four result shapes
(`success` has two overloads, `success(code)` and `success(code, outputs)`):

| Result | Meaning | What the engine does |
|---|---|---|
| `success(code, outputs)` | the step is done | persist outputs, follow the transition for `code` |
| `failure(code, msg)` | permanent failure | fail the step and the run |
| `transientFailure(code, msg)` | retryable failure | retry with backoff if the policy allows, else fail |
| `reschedule(nextDueAt, statePatch)` | "not yet — check again later" | requeue the step at `nextDueAt`, merging `statePatch` into `step_state` |

`reschedule` is how a polling/wait step is built without blocking a worker
thread: it parks itself back in the queue with a little persisted state and gets
re-executed when due. If `execute()` throws a `RuntimeException` instead of
returning, the engine catches it and fails the step and run with
`EXECUTION_EXCEPTION`.

For `wait` (a `delay` step), execution is trivial — the delay already happened
via `due_at`, so it just returns `success("DONE")`.

---

## 4. Transitions — choosing what runs next

After a successful step, `applyTransition(step, run, resultCode)` looks up
`transitions[resultCode]` on the node in the **snapshot** and finds one of:

**A list of node ids** → fan-out / single-next. Each target's
`pending_dependency_count` is decremented; when it reaches zero (the guard is
`≤ 0`) a `WAITING_DEPENDENCY` target flips to `PENDING` and gets a `due_at`
(immediately, or after its own `delayMinutes`). This is how join/merge points work: a node
with two predecessors waits for *both* before it becomes due.

**A terminal marker** `{ "terminal": "<reason>" }` → the run finalizes: any
still-pending or waiting steps are marked `SKIPPED`, and the run goes
**`COMPLETED`** with the marker string saved as its `reason_code`. The marker is
a *reason label, not a status* — a terminal transition **always** completes the
run (even a marker of `"FAILED"` yields a `COMPLETED` run with `reason_code =
FAILED`). A run only reaches `FAILED` status via a failed or retry-exhausted
step, never via a terminal transition.

**No entry for this result code** → the step and run fail with
`TRANSITION_NOT_DEFINED`. So a result code emitted at runtime must have a
transition entry — but note the validator does **not** guarantee that: it
rejects transitions keyed on *undeclared* codes, yet it does **not** require
every declared code to have a transition. A declared code left without a
transition passes validation and only fails if the step actually emits it at
runtime.

Tracing the example:

- `wait` → `DONE` → `["check_priority"]`: `check_priority`'s dep count drops to
  0, it becomes `PENDING`, due now.
- `check_priority` (`branch_on_field`) evaluates `event.payload.priority equalsAny ["high"]`.
  With payload `{priority: "high"}` the match is `true`, mapped to result code
  `HIGH` → `["notify"]`. (Had it been `NORMAL`, the transition is a terminal and
  the run completes here.)
- `notify` (`http_request`) POSTs to the URL. On a status in its expected set
  (default `200–208, 226`) it returns `success("SUCCESS")`, and the `SUCCESS`
  terminal marker completes the run. On a 5xx it returns a *transient* failure
  (retryable with backoff); on any other status it returns a permanent failure —
  and a failed step result fails the step and the run **directly**, without
  consulting a transition (which is why the node needs no `FAILED` transition).

When a fan-out completes, `checkRunCompletion` finalizes the run once **all**
steps are terminal (`COMPLETED` if none failed, else `FAILED`).

---

## 5. Failures, retries, and crash recovery

**Transient failure → retry with backoff.** If a step returns
`transientFailure(...)` and the effective `RetryPolicy` allows it, the step is
requeued `PENDING` with `due_at = now + backoff`, where
`backoff = initialBackoffMs × multiplier^retryCount`, capped at `maxBackoffMs`.
The policy is the step type's `defaultRetryPolicy()` — `NO_RETRY` at the
interface level, but a step type may override it (e.g. `http_request` and
`slack_notify` return a 3-attempt policy with `retryOnTransient = true`, which is
what makes the example's 5xx path retry). A node may further override it via a
`retryPolicy` block in its config. The retry gate is `retryCount < maxAttempts −
1`, so `maxAttempts` caps *total attempts*: a policy with `maxAttempts = 3`
allows **2 retries** (3 attempts in all).

**Permanent failure / retries exhausted → the run fails.** The step goes
`FAILED` and, if the run is still `PENDING`, the run goes `FAILED` with the
step's reason code.

**Worker crash → stale recovery.** A step is set `PROCESSING` the moment it's
claimed. If the worker dies mid-step, that row would be stuck `PROCESSING`
forever. Each poll first runs recovery: any `PROCESSING` step whose `updated_at`
is older than `staleProcessingTimeoutMinutes` (and whose run is still `PENDING`)
is either requeued to `PENDING` (while `stale_recovery_count <
staleProcessingRequeueLimit`, incrementing the count) or marked `FAILED`. With
the default limit of `1`, a stale step is requeued exactly once before it
`FAILED`s — so a poison step can't loop forever.

---

## 6. The database, in three tables

The engine owns exactly three tables and has **no** foreign keys to host data.

**`automation_workflows`** — the authored definitions. `key` + `version_number`
(append-only versioning), `graph` (JSONB DAG), `trigger` (JSONB, opaque to the
engine bar the `TriggerValidator` SPI), `status`
(`DRAFT`/`ACTIVE`/`INACTIVE`/`ARCHIVED`), and a JPA `@Version` optimistic lock.

**`workflow_runs`** — one row per execution. Carries the frozen
`workflow_graph_snapshot` and `trigger_payload`, the correlation scalars
(`source`, `event_id`, `subject_id`, plus the optional legacy
`webhook_event_id`/`domain_event_id`), the unique `idempotency_key`, and `status`
(`PENDING`/`BLOCKED`/`DUPLICATE_IGNORED`/`CANCELED`/`COMPLETED`/`FAILED`).

**`workflow_run_steps`** — one row per node per run; the live state machine.
`status` (`PENDING`/`WAITING_DEPENDENCY`/`PROCESSING`/`COMPLETED`/`FAILED`/`SKIPPED`),
`due_at`, `pending_dependency_count`, `config_snapshot` + `resolved_config`,
`outputs`, `step_state`, `retry_count`, `stale_recovery_count`. Unique on
`(run_id, node_id)`.

The full DDL is `src/main/resources/db/migration/V1__camshaft_schema.sql`.

---

## 7. The thin layers — cross-cutting concerns

### Graph validation
`WorkflowGraphValidator` runs at save time *and* at plan time. It checks, in
order: graph non-empty, `schemaVersion == 1`, non-empty `nodes`, every node is
an object with a unique non-blank `id`, a valid `entryNode`, every node's `type`
is a registered step, every transition uses a declared result code (unless the
step declares *dynamic* codes via an empty `declaredResultCodes()`) and points at
either a terminal object or existing node ids, required config keys are present,
every node is **reachable** from the entry node, and the graph is **acyclic**
(DFS cycle check). Hosts can add domain checks via the `GraphValidationRule` SPI.

### Idempotency — the exact key
```
WEM1| + sha256Hex(  trim(workflowKey)
                  | upper(trim(source))
                  | upper(trim(subjectId))
                  | ("EVENT|" + trim(eventId)  OR  "FALLBACK|NO_EVENT") )
```
Each of workflowKey/source/subjectId is the empty string when null/blank;
`eventId` instead swaps the whole leg to the `FALLBACK|NO_EVENT` literal (as
shown above). `trim` strips surrounding whitespace and `upper` uppercases via
`Locale.ROOT`. A unique constraint on `workflow_runs.idempotency_key` is the hard
guarantee:
even under a race, the second insert violates the constraint and is converted to
`DUPLICATE_IGNORED` (the same outcome as the pre-insert lookup). So delivering
the same event twice produces one run, not two.

### The per-run graph snapshot
The run copies the graph into `workflow_graph_snapshot` at plan time and
executes only from that copy. Editing or archiving the workflow afterward never
changes a run already in flight — and the snapshot is what makes deterministic
re-execution possible.

### Outputs as downstream inputs
A step's `outputs` map is persisted and exposed to later steps as
`steps.<nodeId>.outputs.<key>` in the expression scope. That's the whole
data-flow contract: a `set_variable` step writing `{ "tier": "gold" }` can be
read three steps later as `{{ steps.classify.outputs.tier }}`.

### Supersession and cancel
`RunSupersedePolicy` handles run collisions: when a newer triggering event
arrives for a `(workflowKey, subjectId)` that already has an in-flight run, and
their change-sets overlap, the older run is canceled
(`SUPERSEDED_BY_NEWER_EVENT`) so the engine converges on the newest state with a
single run. `WorkflowRunControlService.cancelRun(runId)` is the operator-facing
cancel — only a `PENDING` run can be canceled; its pending/waiting steps go
`SKIPPED` and the run goes `CANCELED`.

### What the engine does while idle
Nothing but poll. With no due steps, each worker tick runs the (cheap) stale
sweep, claims zero rows, and returns. Work is entirely `due_at`-driven — there
are no in-memory timers to lose on restart, which is what makes the engine
crash-safe.

---

## 8. The five mechanisms, one sentence each

1. **Plan** freezes a graph snapshot and writes one step row per node, entry due.
2. **Claim** uses `FOR UPDATE … SKIP LOCKED` so any number of workers drain the
   due queue without colliding.
3. **Execute** builds context, resolves `{{ }}` templates, runs the step, and
   records its outputs.
4. **Transition** decrements dependency counts to open the next steps, or
   terminates the run.
5. **Recover** retries transient failures with backoff and resurrects steps
   orphaned by a crashed worker.

---

## 9. What's *not* in the engine (and why it matters)

The engine deliberately stops at `plan(...)`. It does **not** ingest events,
match triggers, or know what a step *does*. That boundary is the whole point —
it's what lets the same engine drive any domain:

- **Triggering** — deciding *when* to call `plan(...)` and with what payload is
  the host's job. The workflow's `trigger` JSON is opaque to the engine; the only
  hook is the `TriggerValidator` SPI (validate the trigger's shape at save time;
  ships as a no-op that accepts anything).
- **Steps** — the engine bundles five example steps (`delay`, `set_variable`,
  `branch_on_field`, `http_request`, `slack_notify`) as `@Component` beans. The
  registry *tolerates* an empty list, but it is **not** empty by default: a host
  that component-scans `dev.sarathkumarks.camshaft` registers all five. Exclude
  (or don't scan) the `steps` package to start empty; real work is added as host
  `WorkflowStepType` beans.
- **Context data** — domain data enters through `RunContextContributor` beans;
  the engine contributes none.
- **Transport** — outbound HTTP goes through the `WorkflowHttpClient` port so the
  host controls timeouts, auth, and egress.
- **The HTTP/API surface** — controllers, auth, and serialization are the host's.

Everything the engine *does* own — durable runs, the claim queue, idempotency,
retries, crash recovery, supersession — is domain-agnostic by construction.

---

## Appendix — file map

| Concern | File |
|---|---|
| Entry point / planning | `service/workflow/WorkflowExecutionManager.java` |
| Authoring / CRUD | `service/workflow/AutomationWorkflowService.java` |
| Graph validation | `service/workflow/WorkflowGraphValidator.java` |
| Worker poll loop | `service/workflow/WorkflowExecutionDueWorker.java` |
| Claim / stale-recovery SQL | `persistence/repository/JdbcWorkflowRunStepClaimRepository.java` |
| Step execution + transitions | `service/workflow/WorkflowStepExecutionService.java` |
| Step SPI | `service/workflow/WorkflowStepType.java`, `WorkflowStepRegistry.java`, `StepExecutionContext.java`, `StepExecutionResult.java`, `RetryPolicy.java` |
| Templating | `service/workflow/expression/ExpressionScope.java`, `JsonataExpressionEvaluator.java` |
| Run context SPI | `service/workflow/spi/RunContextContributor.java`, `RunContextRequest.java` |
| Validation / trigger SPIs | `service/workflow/spi/GraphValidationRule.java`, `TriggerValidator.java` |
| Supersede / cancel | `service/workflow/RunSupersedePolicy.java`, `WorkflowRunControlService.java` |
| Schema | `src/main/resources/db/migration/V1__camshaft_schema.sql` |
| Example steps | `service/workflow/steps/*.java` |
