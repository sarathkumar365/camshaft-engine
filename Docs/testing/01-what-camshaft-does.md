# Camshaft Engine — What It Does (Behavioural Reference)

> Audience: test engineers about to write a brutal, full-stack test suite. This
> document describes **what the code actually does**, derived by reading every
> source file — not what the README aspires to. Where behaviour is surprising or
> diverges from the docs, it is called out with **⚠**. Document 2 ranks the risk;
> Document 3 turns it into test scenarios.

Version analysed: `0.1.0-SNAPSHOT` (Spring Boot 4.0.3 / Java 21), first written at
commit `d53b928`, re-audited against current `HEAD` (corrections flagged with ✎).

---

## 1. One paragraph

Camshaft is a **domain-agnostic, Postgres-backed, durable workflow execution
engine** delivered as a **Spring library** (not a runnable app — there is no
`@SpringBootApplication`). A *workflow definition* is a versioned JSONB **DAG of
steps**. A host calls `WorkflowExecutionManager.plan(...)` with a trigger; the
engine **idempotently** creates one durable *run*, **materialises** one *run step*
row per node, and a polling **worker** drains *due* steps off a Postgres queue
(`FOR UPDATE … SKIP LOCKED`), executes each via a pluggable `WorkflowStepType`,
follows the node's **transitions** to activate successors, and drives the run to a
terminal state. Crash safety comes from **stale-processing recovery**; correctness
under concurrent triggers comes from an **idempotency key** and **per-subject
supersession**. The engine ships zero domain knowledge — steps, context data,
extra validation, and outbound HTTP are all **SPIs** the host supplies as beans.

---

## 2. Tech stack & hard constraints

| Concern | Reality | Test implication |
|---|---|---|
| Packaging | **Library, no boot class, no controllers** (only DTOs) | Integration tests must supply their own `@SpringBootConfiguration`/test app. The public surface is the **service layer**, not HTTP. |
| Database | **PostgreSQL only.** The claim queue uses `FOR UPDATE … SKIP LOCKED`; README states **no H2 fallback** | Integration tests need **Testcontainers-Postgres** (Docker confirmed running). No in-memory shortcut. |
| Schema | **Flyway** `V1__camshaft_schema.sql` is the single baseline; `spring.jpa.hibernate.ddl-auto=validate` | If entity ↔ DDL drift, **context startup fails** — that is itself a test. |
| JSON | Map/List columns persisted via `@JdbcTypeCode(SqlTypes.JSON)` (Hibernate native, no converter) | JSONB round-tripping (nulls, nesting, unicode, big docs) is in scope. |
| Expressions | JSONata (`com.dashjoin:jsonata` 0.9.8) | Untyped, error-swallowing (see §9). |
| Time | All time goes through an injected `java.time.Clock` (`TimeConfig` → `Clock.systemUTC()`) | Tests can inject a **fixed/adjustable Clock** to control `due_at`, backoff, staleness, delays — no `Thread.sleep`. |
| Lombok | `@Getter/@Setter` on entities/properties | — |

---

## 3. Data model — the three tables the engine owns

No foreign keys to business entities. `subject_id`, `event_id`, `webhook_event_id`,
`domain_event_id` are **opaque correlation scalars** (the engine never interprets
them). Internal FKs (`workflow_id`, `run_id`) are kept.

### 3.1 `automation_workflows` — definitions
- `id`, `key` (≤128), `name` (≤256), `description`, `trigger` JSONB, `graph` JSONB **NOT NULL**, `status`, `version` BIGINT (**JPA `@Version` optimistic lock**), `version_number` INT (**semantic, append-only version**), timestamps.
- `CHECK status IN ('DRAFT','ACTIVE','INACTIVE','ARCHIVED')`.
- **`uk_automation_workflows_active_per_key`** — partial unique index `(key) WHERE status='ACTIVE'` → **at most one ACTIVE row per key** (DB-enforced).
- `uk_automation_workflows_key_version_number` — unique `(key, version_number)`.

### 3.2 `workflow_runs` — one row per execution
- `id`, `workflow_id` (FK), `workflow_key`, `workflow_version`, `workflow_graph_snapshot` JSONB **NOT NULL** (frozen copy), `trigger_payload` JSONB, `source`, `event_id`, `webhook_event_id`, `domain_event_id`, `subject_id`, `status`, `reason_code` (≤64), `idempotency_key` **NOT NULL UNIQUE**, timestamps.
- **No `@Version`.** (Important — see §11 invariants and Doc 2.)
- `uk_workflow_runs_idempotency_key` is the **dedupe backstop**.

### 3.3 `workflow_run_steps` — one row per node instance
- `id`, `run_id` (FK, **ON DELETE CASCADE**), `node_id`, `step_type`, `status`, `due_at`, `depends_on_node_ids` JSONB, `pending_dependency_count` INT **default 0**, `config_snapshot` JSONB, `resolved_config` JSONB, `result_code`, `outputs` JSONB, `step_state` JSONB, `error_message` (≤512), `retry_count` INT **default 0**, `stale_recovery_count` INT **default 0**, timestamps.
- **No `@Version`.**
- `uk_workflow_run_steps_run_node` — unique `(run_id, node_id)`.
- `idx_workflow_run_steps_status_due_at` backs the claim query.

---

## 4. The graph (workflow authoring contract)

A `graph` JSONB object:

```jsonc
{
  "schemaVersion": 1,                 // must be a number whose intValue()==1
  "entryNode": "a",                   // must reference an existing node id
  "nodes": [
    {
      "id": "a",                      // unique, non-blank
      "type": "http_request",         // must be a registered WorkflowStepType id
      "config": { ... },              // step-specific; required-key presence validated
      "transitions": {                // REQUIRED map (even for leaves)
        "SUCCESS": ["b"],             // result code → list of successor node ids
        "FAILED":  { "terminal": "GIVE_UP" }   // …or a terminal object
      }
    },
    { "id": "b", "type": "delay", "config": {"delayMinutes": 60}, "transitions": {"DONE": {"terminal":"DONE"}} }
  ]
}
```

Transition values are **either** a **list of successor node ids** (fan-out) **or** a
**terminal object** `{"terminal": "<reason>"}`. A node's `transitions` keys are the
**result codes** its step can return.

**Materialisation** (`WorkflowExecutionManager.materializeSteps`): build a reverse
adjacency map from `transitions`; the `entryNode` step starts **PENDING** with a
`due_at` (honouring `config.delayMinutes`), every other step starts
**WAITING_DEPENDENCY** with `pending_dependency_count = number of distinct
predecessors`. This is a **fan-in join counter**: a node becomes runnable only once
every predecessor has fired into it.

**⚠ Delay is literal-only.** `delayMinutes` is read from the **raw graph snapshot**
at materialise/activate time (`resolveEntryDueAt` / `resolveStepDueAt`), as a
`Number`, **before** JSONata template resolution (which happens at execute time). A
templated `delayMinutes` (`"{{ … }}"`) is a String, not a Number → **no delay**.

---

## 5. Workflow-definition lifecycle (`AutomationWorkflowService`, `@Transactional`)

States: `DRAFT → ACTIVE ⇄ INACTIVE → ARCHIVED` (plus direct creation into any state).

| Operation | Behaviour | Sharp edges |
|---|---|---|
| `create` | New **key only** (rejects if `findMaxVersionNumberByKey` present). Validates graph. `version_number=1`. Status from `statusStr`, **defaulting to `DRAFT`**; an **invalid** status string silently becomes DRAFT. **Trigger is optional on create** (null ⇒ no error). | ⚠ You can `create` directly as `ACTIVE`. ⚠ `create` accepts a null trigger but the `validate()` dry-run **requires** trigger+`trigger.on` — inconsistent. |
| `update` | Appends a **new INACTIVE version** (`version_number = max+1`); never mutates the active one. Null trigger ⇒ inherits latest's trigger. | Update ≠ in-place edit. |
| `rollback(key, toVersion)` | Forward-copies an old version's content into a **new INACTIVE version**. | Old version stays; rollback is append. |
| `activate` | Acts on the **latest** version only. Bulk-sets other ACTIVE→INACTIVE (`@Modifying`, **clears context**), then sets latest ACTIVE via **detached-merge** `saveAndFlush`. | ⚠ Concurrent activate of different keys/versions can hit `uk_…_active_per_key` → unhandled `DataIntegrityViolationException`. Can only activate the **latest** (rollback first to revive an old one). |
| `deactivate` | Bulk ACTIVE→INACTIVE for key. | — |
| `archive` | Bulk-deactivate actives, then set **latest**→ARCHIVED. | ⚠ If the ACTIVE version ≠ latest, the active becomes INACTIVE while **latest** becomes ARCHIVED — neither cleanly "archived". |
| `list` | `findLatestByStatusFilter`: **latest version per key**; with no filter, **excludes ARCHIVED**. | ⚠ A key whose *latest* is ARCHIVED hides an older still-ACTIVE version from listings. `size` lower-bounded at 1, **no upper bound**. |
| `validate` | Dry-run: graph + trigger (`trigger.on` required) + per-node unknown-step-type. | Stricter than `create`. |

`@Modifying` updates use `clearAutomatically=true, flushAutomatically=true` → they
**bypass `@Version`** and **detach** managed entities; subsequent saves are merges.

---

## 6. Run planning & idempotency (`WorkflowExecutionManager.plan`, the public entry point)

`plan(WorkflowPlanRequest)` runs in `@Transactional(propagation = REQUIRES_NEW)`
(its real caller fires inside a host's after-commit hook). Outcomes
(`WorkflowPlanningResult.PlanningStatus`): `PLANNED`, `DUPLICATE_IGNORED`,
`BLOCKED`, `FAILED`.

Flow:
1. `request == null` → `FAILED` / `NULL_REQUEST`.
2. Build **idempotency key** (§6.1). If a run already has it → `DUPLICATE_IGNORED`.
3. Normalise workflow key; null → `BLOCKED` / `WORKFLOW_NOT_FOUND`.
4. Load **single ACTIVE** workflow by key; none → `BLOCKED` / `WORKFLOW_NOT_FOUND`.
5. Validate the graph; invalid → `FAILED` / `GRAPH_INVALID`.
6. **Supersede** overlapping in-flight runs for the subject (§7).
7. Insert run (status `PENDING`, `created_at` from the injected Clock), materialise steps.
8. On `DataIntegrityViolationException` whose message contains the idempotency
   constraint → treat as a **race**, `entityManager.clear()`, re-read, return
   `DUPLICATE_IGNORED`; any other DIV is **re-thrown**.

### 6.1 Idempotency key
`"WEM1|" + sha256Hex( normWorkflowKey | UPPER(source) | UPPER(subjectId) | (eventId? "EVENT|"+trim(eventId) : "FALLBACK|NO_EVENT") )`.

- Workflow key normalised (trim; null→empty). `source`, **`subjectId` upper-cased**. `eventId` **trimmed only (case-sensitive)**.
- ⚠ **Asymmetry:** `subjectId` is folded to upper-case here, so `"abc"` and `"ABC"` produce the **same** key and the second triggers **DUPLICATE_IGNORED** — yet supersession (§7) queries `subject_id` **case-sensitively**. Same subject, two different behaviours.
- No `eventId` ⇒ the fallback collapses all event-less triggers for one `(key,source,subject)` into **one** run forever (intentional dedupe, easy to trip over in tests).

---

## 7. Supersession (`RunSupersedePolicy` + `WorkflowRunControlService.supersede`)

Called inside `plan` after the idempotency check. **Field-aware, subject-scoped:**

- No-op if `subjectId` blank, or the incoming `trigger_payload.changed_fields` set is empty.
- Loads **PENDING** runs for `(workflowKey, subjectId)`; for each whose own
  `changed_fields` **overlaps** the incoming set, cancels it as
  `CANCELED` / `SUPERSEDED_BY_NEWER_EVENT` (attributing `domainEventId`).
- `finalizeCanceled` marks each **PENDING/WAITING_DEPENDENCY** step **SKIPPED**
  (clears `due_at`); a **PROCESSING** step is *not* touched.

So a newer event with overlapping change-fields kills the older in-flight run; a
non-overlapping event (e.g. phone change vs assignment) does not.

---

## 8. Run execution — the queue, the worker, the executor

### 8.1 The claim queue (`JdbcWorkflowRunStepClaimRepository`, raw SQL)
Two atomic statements:

- **Claim** — CTE selects steps `status=PENDING AND due_at<=:now AND run.status=PENDING`, `ORDER BY due_at, id LIMIT :limit FOR UPDATE OF steps SKIP LOCKED`, then `UPDATE … SET status=PROCESSING, updated_at=:now … RETURNING`. So only **due** steps of **PENDING runs** are claimed; concurrent workers never double-claim (`SKIP LOCKED`); a step with `due_at IS NULL` is **never** claimed.
- **Recover stale** — CTE selects `status=PROCESSING AND updated_at<=:staleBefore AND run.status=PENDING … FOR UPDATE SKIP LOCKED`; per row, if `stale_recovery_count < requeueLimit` → requeue (`PENDING`, `due_at=now`, clear error, `++count`); else → `FAILED` with `STALE_PROCESSING_TIMEOUT`-style message.

### 8.2 The worker (`WorkflowExecutionDueWorker`)
- **`@ConditionalOnProperty(workflow.worker.enabled=true, matchIfMissing=false)` → OFF by default.** ⚠ The bean default field `enabled=true` is irrelevant to the conditional; the property must be set. Tests typically leave the scheduler off and **invoke `executeClaimedStep` / the claim repo directly**, or enable it explicitly.
- `@Scheduled(fixedDelay = poll-interval-ms)`. Each poll: run stale recovery, then loop claim-batches up to `maxStepsPerPoll` (cycles = ceil(max/batch)).
- Each claimed step → `stepExecutionService.executeClaimedStep(...)`. If that **throws out** (rolls back the PROCESSING-clearing transaction), the worker runs **compensation** (`markClaimedStepFailedAfterWorkerException`, `REQUIRES_NEW`, up to 3× with 25 ms backoff) to mark step+run FAILED.

**Worker properties** (`workflow.worker.*`, defaults): `enabled=true(field)`,
`pollIntervalMs=2000`, `claimBatchSize=50`, `maxStepsPerPoll=200`,
`staleProcessingEnabled=true`, `staleProcessingTimeoutMinutes=15`,
`staleProcessingRequeueLimit=1`, `staleProcessingBatchSize=50`.
✎ **Corrected (was dead config at `d53b928`).** `application.properties` now ships
`workflow.worker.claim-batch-size=50`, which **binds correctly** to `claimBatchSize`.
The earlier `workflow.worker.batch-size` key bound to no field; that has been fixed.
(NF-06 in Doc 3 is inverted accordingly.)

### 8.3 The executor (`WorkflowStepExecutionService.executeClaimedStep`, `@Transactional`)
For a claimed step:
1. Load step; missing → log+return. Load run; missing → step **FAILED**(`RUN_NOT_FOUND`) (**run not touched — it doesn't exist**).
2. Run not `PENDING` → `skipClaimedStepForNonPendingRun` (non-terminal step→SKIPPED).
3. Step type not in registry → step+run **FAILED**(`STEP_TYPE_NOT_FOUND`).
4. **Build `RunContext`** (§8.4) and `ExpressionScope`.
5. **Resolve config templates** via JSONata over every string/map/list in `config_snapshot`; persist as `resolved_config` (audit). ⚠ This runs **outside** the executor try/catch — a throwing evaluator escapes to the worker → rollback → compensation.
6. `stepType.execute(context)`. A thrown `RuntimeException` here → step+run **FAILED**(`EXECUTION_EXCEPTION`).
7. Dispatch on the `StepExecutionResult`:
   - **reschedule** → step `PENDING`, `due_at = nextDueAt ?? now`, merge `statePatch` into `step_state`. (Long-poll / self-delay mechanism.)
   - **success** → mark step COMPLETED (+`resultCode`,`outputs`), then **apply transition** (§8.5).
   - **failure** → resolve effective `RetryPolicy`; if `transientFailure && retryOnTransient && retryCount < maxAttempts-1` → schedule retry with exponential backoff; else step+run FAILED.

### 8.4 RunContext (per-step, eager)
Rebuilt **before every step**: gathers `outputs` of all **COMPLETED** steps, run
metadata, and runs **every** `RunContextContributor` once (with `clock.instant()`),
slotting blocks under their `key()`. ⚠ Two keys are **hard-wired**: `person` and
`now` (`RunContext.person()/now()` read exactly those). The Javadoc still references
host concepts (`PersonSnapshotResolver`, `BusinessHoursService`) — a domain leak in
an allegedly domain-agnostic kernel.

### 8.5 Transitions (`applyTransition`)
- Find the current node in the **frozen graph snapshot**. Missing node, or `transitions` map lacking the returned `resultCode` → step+run **FAILED**(`TRANSITION_NOT_DEFINED`). **⚠ A step's result code MUST exist as a transition key or the whole run fails.**
- Terminal object → `applyTerminalTransition`: if run still PENDING, mark all WAITING/PENDING steps SKIPPED and run **COMPLETED** with `reason = terminal value`. ⚠ Terminal **always** completes (status COMPLETED) regardless of the reason text.
- List → `activateNextNodes`: for each target, **decrement** `pending_dependency_count`; when it reaches ≤0 **and** the target is still WAITING_DEPENDENCY, flip it to PENDING with a `due_at`. Then `checkRunCompletion`: if all steps terminal, run COMPLETED (or FAILED if any step FAILED) — guarded to only act while run is PENDING.

---

## 9. Expressions & templating (`JsonataExpressionEvaluator`)

- `resolveTemplate(s, scope)`:
  - **Whole string is one `{{ expr }}`** → returns the **raw typed value** (Map/List/Number/Boolean/String) — **type-preserving**.
  - **Mixed text** → interpolates each `{{ … }}` with `String.valueOf(value)` (null→`""`), returns a String.
  - **No `{{ }}`** → returned unchanged.
- `evaluatePredicate(expr, scope)` — blank→null; else evaluate.
- **⚠ Degrades to `null` — but two distinct paths.** A *thrown* evaluation
  exception (e.g. invalid JSONata syntax) is **caught and logged** (`log.warn`),
  then returns `null` ("known issue #10", whose referenced
  `Docs/engineering-reference/known-issues.md` **does not exist** in this repo). A
  *valid* expression referencing an **unknown/missing path** returns `null`
  straight from the library — **no exception, no log line**. So a typo'd path fails
  *silently and without a warning*; only malformed syntax leaves a log trail. (Doc 3
  U-JE-04a/04b split these; do not assert a warning on the unknown-path case.)
- Scope keys (`ExpressionScope`): `event.payload`, `subjectId`, `person`, `now`,
  `steps.<nodeId>.outputs.<key>`. Built immutably (`Map.copyOf`).

---

## 10. SPIs (the only sanctioned extension points)

| SPI | Contract | Default when host supplies none |
|---|---|---|
| `WorkflowStepType` | `id, displayName, description, configSchema, declaredResultCodes, defaultRetryPolicy()=NO_RETRY, execute()` | **Empty list** (registry empty). |
| `RunContextContributor` | `key()`, `contribute(RunContextRequest)` (never null) | Empty list. Keys must be unique or **construction throws**. |
| `GraphValidationRule` | `validateNode(node,id,errors)` | Empty list. |
| `TriggerValidator` | `validate(trigger) → errors` | `EngineSpiDefaults` registers a **no-op** (`@ConditionalOnMissingBean`). |
| `WorkflowHttpClient` | `execute(WorkflowHttpRequest) → WorkflowHttpResponse` (throws `WorkflowHttpClientException` with a `transientFailure` flag) | `WorkflowRestHttpClientAdapter` (RestClient + `SimpleClientHttpRequestFactory`, timeouts `max(1,ms)`; `ResourceAccessException`→transient; bad method/null→non-transient; body-read `IOException`→`""`). |

**⚠ Registry-empty caveat:** the five example steps below are `@Component`, so any
context that scans this package **does register them** — contradicting README's
"registry is empty by default" for a host that component-scans the engine.

---

## 11. The example steps (`service/workflow/steps`)

| id | result codes | default retry | Notable behaviour |
|---|---|---|---|
| `branch_on_field` | **dynamic** (empty set) | NO_RETRY | Two **mutually exclusive** modes: `expression` (JSONata) **or** a declarative matcher tree (`op` leaf / `allOf` / `anyOf`). Stringifies the result and routes via `resultMapping` → else `defaultResultCode` → else **`NO_MATCHING_RESULT` failure**. |
| `http_request` | `SUCCESS,FAILED` | (3,500,2.0,5000,retry) | `expectedStatusCodes` (default 2xx) ⇒ SUCCESS; `≥500` ⇒ **transient** (retry); other non-expected ⇒ permanent FAILED. |
| `slack_notify` | `SUCCESS,FAILED` | (3,500,2.0,5000,retry) | POSTs a Jackson-serialised `{text,channel?,username?}`; 2xx SUCCESS, 5xx transient, else FAILED. |
| `set_variable` | `DONE` | NO_RETRY | Emits `outputs = {variableName: value ?? ""}` for downstream `steps.<id>.outputs`. |
| `delay` | `DONE` | NO_RETRY | **No-op at execute time** — the wait is realised by `due_at` at materialise/activate (literal `delayMinutes` only, §4). |

**Branch matcher semantics** (`Leaf`): ops `containsAny`/`equalsAny` (require
`values`), `exists`/`missing` (forbid `values`); match rules `ci-exact` (default),
`ci-contains`, `cs-exact`; numeric compare is cross-type (`Integer 1 == Long 1 ==
Double 1.0`). ⚠ `ci-contains` with `""` matches everything; `equalsAny` on a
list-valued field throws → `CONFIG_INVALID`; with the default evaluator, eval errors
degrade to null so `EXPRESSION_EVAL_ERROR` is nearly unreachable and a typo'd field
silently reads as "missing".

---

## 12. Retry & at-least-once durability

- `RetryPolicy(maxAttempts, initialBackoffMs, backoffMultiplier, maxBackoffMs, retryOnTransient)`; presets `NO_RETRY=(1,0,1.0,0,false)`, `DEFAULT_FUB=(3,500,2.0,5000,true)` (a naming relic of the host "Follow Up Boss"). `fromMap` clamps invalid values to the fallback; **no upper bound** on `maxAttempts` (retry-storm surface).
- Effective policy = step config `retryPolicy` map merged over `stepType.defaultRetryPolicy()`.
- Backoff = `min(initial × mult^retryCount, maxBackoff)`, floored at 0; `Math.pow` overflow is bounded by the cap.
- **Stale recovery ⇒ at-least-once.** A long-but-alive executor does not bump
  `updated_at` during `stepType.execute()`, so if execution exceeds
  `staleProcessingTimeoutMinutes` the step is re-queued and a second worker can run
  it **concurrently with the first**. **Steps must be idempotent.** This is the
  engine's delivery guarantee, not a bug — but it is the single most important thing
  to pin down with tests.

---

## 13. Status state machines (the invariants tests must defend)

**Run** (`WorkflowRunStatus`: PENDING, BLOCKED, DUPLICATE_IGNORED, CANCELED, COMPLETED, FAILED):
```
        plan() ─► PENDING ─┬─► COMPLETED        (all steps terminal / terminal transition)
                           ├─► FAILED           (step+run fail, stale exhaustion, worker exception)
                           └─► CANCELED         (operator cancel / supersede)
```
Runs are only ever **created** as PENDING. ⚠ `BLOCKED` and `DUPLICATE_IGNORED` are
**planning** outcomes (`PlanningStatus`) — they are **never written to a run row**;
as run statuses they appear dead. Terminal run states are not re-entered (guards
check `status==PENDING`).

**Step** (`WorkflowRunStepStatus`: PENDING, WAITING_DEPENDENCY, PROCESSING, COMPLETED, FAILED, SKIPPED):
```
entry:      PENDING ─► PROCESSING ─► COMPLETED / FAILED / (retry→PENDING) / (reschedule→PENDING)
non-entry:  WAITING_DEPENDENCY ─► PENDING (deps satisfied) ─► PROCESSING ─► …
any pending/waiting step ─► SKIPPED  (terminal transition, cancel, supersede, non-pending run)
stale PROCESSING ─► PENDING (requeue) | FAILED (limit exceeded)
```

---

## 14. Config knobs (host-overridable)

`spring.datasource.*` (Postgres), `spring.jpa.hibernate.ddl-auto=validate`,
`spring.flyway.enabled=true`, `workflow.worker.*` (§8.2),
`workflow.step-http.connect-timeout-ms=3000`, `…read-timeout-ms=5000`.

---

## 15. Quick glossary

- **Run** — one durable execution of a workflow version for a trigger.
- **Step / node** — a unit of work; one DB row per node per run.
- **Due** — `status=PENDING AND due_at<=now`; the only thing a worker claims.
- **Transition** — `resultCode → successors | terminal`; the edge of the DAG.
- **Supersede** — a newer overlapping trigger cancels an in-flight run for a subject.
- **Stale recovery** — re-queue/fail steps stuck in PROCESSING past the timeout.
- **Idempotency key** — SHA-256 fingerprint that dedupes triggers into one run.
