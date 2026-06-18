# Camshaft Engine — Critical Paths & Major Components (Risk Map)

> Audience: the same brutal test engineer. This document ranks **where the bugs
> live**, states the **invariants each component must hold**, and names the
> **failure modes** to attack. It is the bridge between Document 1 (what it does)
> and Document 3 (the scenario catalog). Every row in Doc 3 traces back to a
> component and an invariant here.

A finding marked **⚠ suspected defect** is a concrete hypothesis to *prove or
disprove* with a test — not an established bug. Brutal testing means writing the
test that settles it.

---

## 1. Risk ranking (attack in this order)

| # | Component | Why it's the sharp end | Blast radius | Priority |
|---|---|---|---|---|
| 1 | **Step claim queue** `JdbcWorkflowRunStepClaimRepository` | Raw SQL, `SKIP LOCKED`, the only real concurrency primitive; Postgres-specific | Double-execution, stuck steps, lost work | **P0** |
| 2 | **Executor + transitions** `WorkflowStepExecutionService` | 562 LOC; DAG fan-in/out, run finalisation, retry, **no `@Version` on runs/steps** | Hung runs, lost updates, wrong terminal state | **P0** |
| 3 | **Planning & idempotency** `WorkflowExecutionManager` | TOCTOU read-then-write + unique-constraint backstop; entry point | Duplicate runs / wrongly-deduped runs | **P0** |
| 4 | **Stale recovery** (queue + `applyStaleProcessingRecovery`) | Defines the **at-least-once** guarantee; timing-sensitive | Double-execution, premature FAIL | **P0** |
| 5 | **Supersession** `RunSupersedePolicy` + `WorkflowRunControlService` | Field-overlap logic; races on concurrent triggers | Two live runs / wrong cancel | **P1** |
| 6 | **Graph validation** `WorkflowGraphValidator` | Gatekeeper; recursive DFS; validate-vs-runtime gaps | Valid-but-doomed graphs, stack overflow | **P1** |
| 7 | **Branch step** `BranchOnFieldWorkflowStep` | 456 LOC parser+evaluator; most config surface | Silent mis-branch, run failure | **P1** |
| 8 | **Definition lifecycle** `AutomationWorkflowService` | Versioning, bulk `@Modifying` + detached merge, partial unique index | Wrong active version, lost updates, integrity violations | **P1** |
| 9 | **Expression/JSONata** `JsonataExpressionEvaluator` | Error-swallowing, type-preserving vs interpolating | Silent null, wrong types | **P2** |
| 10 | **HTTP adapter** `WorkflowRestHttpClientAdapter` + steps | Real I/O behind a port; transient classification | Mis-retry, hangs | **P2** |
| 11 | **Persistence mapping** entities / Flyway / JSONB | `ddl-auto=validate`, JSONB round-trip, timestamp hooks | Startup failure, data corruption | **P2** |
| 12 | **Query/read surface** `WorkflowRunQueryService` + repos | Null-safe filters, pagination, derived completedAt | Wrong listings, unbounded pages | **P3** |

---

## 2. Component deep-dives

### 2.1 Step claim queue — `JdbcWorkflowRunStepClaimRepository` (P0)

**Does:** atomically claims due steps (PENDING + `due_at<=now` + run PENDING) into
PROCESSING via `FOR UPDATE … SKIP LOCKED`; separately recovers stale PROCESSING rows.

**Invariants:**
- **I-CLAIM-1:** a given step row is claimed by **at most one** worker per claim cycle (no double-claim).
- **I-CLAIM-2:** only steps of **PENDING runs** are claimed (canceled/completed/failed runs are inert).
- **I-CLAIM-3:** a step with `due_at IS NULL` or `due_at > now` is **never** claimed.
- **I-CLAIM-4:** ordering is `due_at, id` (FIFO-ish), and `LIMIT` is honoured.
- **I-STALE-1:** recovery requeues `PROCESSING` rows `updated_at<=staleBefore` up to `requeueLimit`, then FAILs; `stale_recovery_count` increments only on requeue.

**Failure modes to attack:** two workers + one due step → exactly one claim (the
other returns empty, not blocks). Claiming across many runs. `due_at` exactly `==now`
boundary. `requeueLimit=0` → immediate FAIL on first staleness. Postgres timezone:
`OffsetDateTime` ↔ `TIMESTAMPTZ` round-trip with non-UTC offsets. The whole thing is
**unmockable** — it must run on real Postgres (Testcontainers).

### 2.2 Executor & transitions — `WorkflowStepExecutionService` (P0)

**Does:** loads claimed step+run, builds context, resolves templates, executes the
step type, then advances the DAG (retry / reschedule / complete / fail / activate
successors / finalise run).

**Invariants:**
- **I-EXEC-1 (fan-in join):** a node with N predecessors becomes runnable exactly once, after the Nth predecessor fires into it.
- **I-EXEC-2:** result code with no matching transition ⇒ run FAILED (`TRANSITION_NOT_DEFINED`).
- **I-EXEC-3:** terminal transition ⇒ run COMPLETED and all remaining steps SKIPPED.
- **I-EXEC-4:** a run reaches a terminal status **exactly once**; terminal status is never overwritten (guards check `status==PENDING`). **⚠ This invariant is only enforced for the in-memory run entity loaded once at executor entry; it is NOT safe under concurrency** — see the terminal-overwrite defect below (C-FIN-01).
- **I-EXEC-5:** retry only when `transientFailure && retryOnTransient && retryCount < maxAttempts-1`; backoff is bounded.
- **I-EXEC-6:** `resolved_config` is persisted for audit before execution.
- **I-LIVE-1 (liveness — NOT currently guaranteed):** every run eventually reaches a terminal status. The engine has **no stuck-run detector**: a reachable node whose runtime path never traverses the edge satisfying its dependency count is starved forever, leaving the run PENDING with no error (see IT-EX-16).

**⚠ suspected defect — fan-in lost update (the headline).** `activateNextNodes`
does read-modify-write on `pending_dependency_count` with **no `@Version` on
`workflow_run_steps`** and no row lock on the *target*. If two predecessors of the
same join node complete in **parallel** transactions (two workers), both read
`count=2`, both write `count=1` under `READ COMMITTED` → the join node **never
reaches 0** → it stays WAITING_DEPENDENCY forever → the **run hangs indefinitely**
(PENDING, but nothing is ever due). This is the highest-value test in the suite:
construct a diamond `A→{B,C}→D`, run B and C concurrently, assert D activates.
(Counter-hypothesis to test: does some serialization — e.g. all of a run's steps
being claimed in one worker thread, or batch ordering — mask it in practice? Prove
it under genuinely parallel workers.)

**⚠ suspected defect — terminal overwrite (C-FIN-01).** `executeClaimedStep` loads
the run **once** at entry, checks `status==PENDING`, then never re-reads it.
`checkRunCompletion` / `applyTerminalTransition` guard on that **stale in-memory**
entity, and `workflow_runs` has **no `@Version`**. If a cancel/supersede commits
*after* the entry check, the finalizing step writes `COMPLETED`/`FAILED` over
`CANCELED` (unguarded `UPDATE`). The success/transition path is asymmetric with the
compensation path (`markClaimedStepFailedAfterWorkerException`), which **does**
re-read the run before writing. This is a real I-EXEC-4 violation under concurrency;
the catalog previously tested only the safe sequential ordering (IT-EX-15).

**Other failure modes:** template resolution **and `RunContextContributor`**
throwing **outside** the try/catch (rolls back, step stays PROCESSING, compensation
path — CH-02 / CH-10). `RUN_NOT_FOUND` fails the step but not a (non-existent) run.
Cancel/supersede arriving while a step is PROCESSING — the *sequential* case is safe
(re-load + SKIP), but the *concurrent* case is the C-FIN-01 defect above.
`reschedule` loops (self-delay) merging `step_state` — and an *always-reschedule*
step never terminates (IT-EX-18). `pending_dependency_count` going negative on
duplicate successor ids (IT-EX-14); a duplicate edge to a multi-predecessor join
fires it **early** (IT-EX-17). A branch emitting a code wired to an empty/other
path starves a downstream join → silent hang (IT-EX-16).

### 2.3 Planning & idempotency — `WorkflowExecutionManager` (P0)

**Invariants:**
- **I-PLAN-1:** identical `(key,source,subjectId,eventId)` ⇒ at most **one** run; the second is `DUPLICATE_IGNORED` (whether caught early or via the unique-constraint race path).
- **I-PLAN-2:** no ACTIVE workflow for the key ⇒ `BLOCKED`, **no** run row.
- **I-PLAN-3:** invalid graph ⇒ `FAILED`, **no** run row.
- **I-PLAN-4:** a `PLANNED` run has exactly one step row per node, correct entry/dep wiring and `due_at`.
- **I-PLAN-5:** the run snapshots the graph (`workflow_graph_snapshot`) — later edits to the definition do **not** affect in-flight runs.

**Failure modes:** the **concurrent-duplicate race** — two `plan` calls with the same
key insert simultaneously; one wins, the other must catch the DIV and return
`DUPLICATE_IGNORED` (not throw, not orphan steps). Non-idempotency DIV must
propagate. `subjectId` case-folding (§Doc1 6.1) vs supersession case-sensitivity.
`delayMinutes` on the entry node. Graph missing `entryNode`/`nodes` at materialise
(should be caught by validation first — verify the ordering can't be bypassed).

### 2.4 Stale recovery — queue + `applyStaleProcessingRecovery` (P0)

**Invariant I-STALE-2:** the engine guarantees **at-least-once**, not exactly-once.
Recovery may run a step that is still executing.

**Failure modes:** timeout boundary; `requeueLimit` exhaustion → run FAILED with
`STALE_PROCESSING_TIMEOUT`; recovery only touching steps of PENDING runs; the
"alive but slow" executor being wrongly reclaimed → **double side effects** (prove
it, then assert the documented idempotency requirement). Disabled recovery
(`staleProcessingEnabled=false`) → stuck PROCESSING never recovers.

### 2.5 Supersession — `RunSupersedePolicy` + `WorkflowRunControlService` (P1)

**Invariants:**
- **I-SUP-1:** overlap of `changed_fields` ⇒ older PENDING run CANCELED/`SUPERSEDED_BY_NEWER_EVENT`; no overlap ⇒ untouched.
- **I-SUP-2:** empty/absent `changed_fields` ⇒ no-op (append events never supersede).
- **I-SUP-3:** cancel/supersede SKIPs only PENDING/WAITING steps; PROCESSING survives.

**⚠ suspected defect — supersession race.** Two concurrent `plan` calls for the same
subject with overlapping fields and different `eventId`s: each may run its
supersede scan **before** the other's run row exists → **neither cancels the other**
→ two in-flight runs for one subject (the very thing supersession prevents). Prove
under concurrency.

### 2.6 Graph validation — `WorkflowGraphValidator` (P1)

**Invariants:** rejects null/empty graph, `schemaVersion≠1`, empty/duplicate/blank
node ids, missing/unknown `entryNode`, unknown step types, malformed transitions,
missing required config keys, **unreachable nodes**, **cycles**.

**⚠ gaps to weaponise:**
- `schemaVersion` check is `intValue()==1` → **`1.5`, `1.9` pass** (truncation).
- Required-config validation checks **presence only**, not type/range (`delayMinutes:"abc"` passes authoring, breaks/► ignored at runtime).
- A **single-node graph with empty `transitions`** validates but **fails at runtime** with `TRANSITION_NOT_DEFINED` (no terminal). Validation accepts graphs that can't run.
- Cycle detection is **recursive DFS** → a deep linear chain (thousands of nodes) risks **`StackOverflowError`** (validation crashes rather than failing cleanly).
- Reachability/cycles run only from `entryNode`; behaviour for disconnected components and self-loops needs pinning.

### 2.7 Branch step — `BranchOnFieldWorkflowStep` (P1)

**Invariants:** exactly one of `expression` / matcher; result is stringified and
routed via `resultMapping` → `defaultResultCode` → `NO_MATCHING_RESULT`. Matcher
parse rejects mixed modes, bad ops/match-rules, wrong `values` cardinality.

**Failure modes / sharp edges:** `ci-contains` with `""` always true; `equalsAny` on
a list ⇒ `CONFIG_INVALID`; numeric cross-type equality (and **NaN never equals
itself**); typo'd `field` path ⇒ silent "missing" (evaluator swallows); routing a
result code that has **no graph transition** ⇒ run FAILED downstream; deep
`allOf/anyOf` nesting (recursion); `resultMapping` keys must match the **stringified**
form (`"true"`/`"false"`/`"null"`/`"5"`).

### 2.8 Definition lifecycle — `AutomationWorkflowService` (P1)

**Invariants:** one ACTIVE version per key (DB partial unique index); `create` only
for new keys; `update`/`rollback` append INACTIVE versions; `activate` promotes the
**latest** and demotes others.

**⚠ suspected defects / edges:** concurrent `activate` → `uk_…_active_per_key`
violation surfaces as **unhandled `DataIntegrityViolationException`**; bulk
`@Modifying` clears the context then `activate` saves a **detached** entity (merge
semantics, `@Version`); `archive` when ACTIVE≠latest leaves a half-state; an archived
*latest* **hides** an older ACTIVE version from `list`; `create` accepts null trigger
but `validate` rejects it; invalid status string silently → DRAFT.

### 2.9 Expression/JSONata — `JsonataExpressionEvaluator` (P2)

**Invariants:** whole-`{{expr}}` preserves type; mixed interpolates to String;
no-template returns input; **errors → null** (documented). Scope exposes
`event.payload`, `subjectId`, `person`, `now`, `steps.*.outputs.*`.

**Failure modes:** object/array literals and `}}` boundaries in templates; null/empty
scope values; numbers vs strings after interpolation; unicode/large payloads; the
silent-null degradation cascading into wrong branches.

### 2.10 HTTP adapter & steps (P2)

**Invariants:** 2xx (or `expectedStatusCodes`) ⇒ SUCCESS; `≥500`/transport ⇒
transient (retryable); 4xx/other ⇒ permanent. Timeouts `max(1,ms)`.

**Failure modes:** invalid `expectedStatusCodes` silently fall back to 2xx; **500 can
be whitelisted as success**; 3xx default-fails; body-read `IOException`→`""`; timeout
classification (`ResourceAccessException`→transient); retry interaction with the
executor's `RetryPolicy`. Use a stub `WorkflowHttpClient` for unit tests and a real
local HTTP server / WireMock-style double for integration.

### 2.11 Persistence / Flyway / JSONB (P2)

**Invariants:** Flyway `V1` applies on a clean DB; `ddl-auto=validate` passes (entity
↔ DDL match); JSONB columns round-trip arbitrary nested Maps/Lists; `@PrePersist`
sets timestamps and zero-defaults counters; `ON DELETE CASCADE` removes steps with a
run.

**Failure modes:** entity/DDL drift → **startup failure** (a test in itself); JSONB
nulls/unicode/deep nesting; `OffsetDateTime` precision/timezone; reserved-word
columns `"key"`/`"trigger"` quoting; counter null-safety.

### 2.12 Query/read surface — `WorkflowRunQueryService` + repos (P3)

**Invariants:** null status filter ⇒ all; invalid filter ⇒ INVALID_INPUT; ordering
`createdAt desc, id desc`; `latest-per-key` listing excludes ARCHIVED by default.

**Failure modes:** **unbounded page `size`** (`max(1,size)` only) → resource
exhaustion; `completedAt` is a **proxy for `updatedAt`** (moves if a terminal row is
re-touched); pagination off-by-one; the latest-archived-hides-active edge (§2.8).

---

## 3. Cross-cutting properties worth a dedicated test pass

- **Determinism under a fixed Clock** — `due_at`, backoff, staleness, delays are all Clock-derived; nothing should depend on wall-clock.
- **Idempotency of side-effecting steps** — mandated by at-least-once delivery.
- **Snapshot isolation of runs** — definition edits never mutate in-flight runs.
- **Domain-agnosticism** — the engine compiles/runs with **zero** contributors/steps; assert the `person`/`now` hard-wiring and the `EngineSpiDefaults` no-ops are the only "domain-ish" couplings.
- **No secret logging** — AGENTS.md forbids logging datasource creds/tokens; a log-scraping test is cheap insurance.

---

## 4. Test-infrastructure consequences (drives Doc 3 §0)

1. **No boot class** → provide a test `@SpringBootConfiguration` (+ `@EntityScan`/`@EnableJpaRepositories` or a thin test app) to stand up a context.
2. **Postgres-only** → Testcontainers-Postgres base class; Flyway runs `V1`; one container reused across the class/suite for speed.
3. **Worker off by default** → drive execution by calling the claim repo + `executeClaimedStep` directly, or enable `workflow.worker.enabled=true` deliberately for end-to-end timing tests.
4. **Injectable Clock** → a mutable test `Clock` bean to advance time without sleeping.
5. **Stubbable SPIs** → test doubles for `WorkflowHttpClient`, `RunContextContributor`, `WorkflowStepType` (incl. a programmable "scripted" step that returns success/transient/permanent/throw/reschedule on command).
6. **Concurrency harness** → ability to run two real transactions in parallel (separate threads/connections) to exercise `SKIP LOCKED`, fan-in, supersession, and activate races — `@Transactional` test methods **cannot** see these; use non-transactional tests with explicit `TransactionTemplate`/threads.
