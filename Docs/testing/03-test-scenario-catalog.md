# Camshaft Engine — Brutal Test-Scenario Catalog

> Audience: the test engineer implementing the suite. This is the **what to test**,
> not yet the code. Every scenario lists **Given / When / Then** and **Kills:** —
> the specific bug or regression it exists to catch. Scenarios are grouped by layer
> and tagged with a priority (**P0** must-have … **P3** nice-to-have) and a type
> (`unit` / `it` integration / `conc` concurrency / `chaos` failure-injection /
> `prop` property/fuzz / `e2e` / `nf` non-functional).
>
> IDs are stable so Doc-3 ↔ test-method names ↔ Doc-2 invariants stay traceable.
> `⚠` marks a scenario expected to **expose a suspected defect** — if it passes,
> great; if it fails, you found a real bug.

Traceability: invariants referenced (e.g. **I-EXEC-1**) are defined in Document 2.

---

## 0. Test infrastructure & conventions (build this first)

| Item | Decision |
|---|---|
| **DB** | Testcontainers `PostgreSQL` (matches prod major version). Flyway applies `V1`. Reuse one container per suite; truncate the 3 tables between tests. |
| **Context** | A `src/test` `@SpringBootConfiguration` test app (the library has **no** boot class) enabling JPA repos + entity scan + the engine packages. A `@DataJpaTest` slice won't see the JDBC claim repo or services — prefer a focused `@SpringBootTest(classes = TestEngineApp.class)`. |
| **Clock** | A `MutableClock`/`Clock.fixed(...)` test bean (override `TimeConfig.systemClock`). Advance time explicitly; **never `Thread.sleep`** to cross a `due_at`. |
| **Worker** | Leave `workflow.worker.enabled` **unset** (off). Drive steps by calling `claimRepository.claimDuePendingSteps(now, n)` + `stepExecutionService.executeClaimedStep(row)`. Enable the scheduler only in dedicated `e2e` timing tests. |
| **Scripted step** | A test `WorkflowStepType` (`id="test_step"`) whose result is programmable per node/config: `SUCCESS(code,outputs)`, `transient`, `permanent`, `throw`, `reschedule(nextDueAt, patch)`, `sleep(ms)`. The workhorse for execution/retry/concurrency tests. |
| **HTTP double** | A stub `WorkflowHttpClient` (return code/body/throw transient|permanent) for unit; a real loopback HTTP server (e.g. JDK `HttpServer` or WireMock) for adapter `it`. |
| **Concurrency harness** | Helpers to run N tasks on a pool, each in its **own** `TransactionTemplate`/connection, with a `CyclicBarrier` to force overlap. Test methods themselves are **non-`@Transactional`** (otherwise everything shares one tx and races vanish). |
| **Builders** | Graph/Request builders: `graph(entry).node(id,type,config,transitions)…`; `planRequest(key,subject,event,fields…)`. |
| **Assertions** | Assert on DB state (status, counts, `due_at`, `reason_code`, `outputs`, `resolved_config`) **and** returned result records. |

---

## 1. Unit tests — pure logic, no Spring, no DB (`unit`)

### 1.1 `RetryPolicy.fromMap` / backoff
| ID | Given / When / Then | Kills |
|---|---|---|
| U-RP-01 | Empty/null map → returns the fallback verbatim. | Wrong default wiring. |
| U-RP-02 | Each invalid field (`maxAttempts<1`, `initialBackoffMs<0`, `multiplier<=0`, `maxBackoffMs<0`) individually → that field falls back, others honoured. | Clamp logic regressions. |
| U-RP-03 | String-typed numbers (`"3"`, `"2.0"`) parse; garbage (`"x"`) → fallback; `Double 3.9`→`intValue` truncates to 3. | `parseInt/Long/Double` edge handling. |
| U-RP-04 | `parseBoolean`: `"TRUE"/"false"` ok; `"yes"`/number → fallback. | Loose boolean parsing. |
| U-RP-05 | Backoff sequence for `(500,×2,cap5000)`: 500,1000,2000,4000,**5000**(cap),5000…; floored at 0; huge `retryCount` (pow→∞) bounded to cap, never negative/overflow. | Overflow / cap bugs. |
| U-RP-06 ⚠ | `maxAttempts = Integer.MAX_VALUE` accepted (no upper clamp) → retry-storm surface. Document expectation. | Missing upper bound. |

### 1.2 `JsonataExpressionEvaluator`
| ID | Given / When / Then | Kills |
|---|---|---|
| U-JE-01 | Whole-string `{{ event.payload.n }}` with `n=5` (int) → returns **Integer 5** (type preserved), not `"5"`. | Type-preservation regression (config values silently stringified). |
| U-JE-02 | Mixed `"hi {{ person.name }}!"` → `"hi Alice!"`; null result → empty segment. | Interpolation/stringify. |
| U-JE-03 | No braces → input returned unchanged (incl. strings containing `{`). | Over-eager matching. |
| U-JE-04 ⚠ | Syntactically invalid expr / unknown path → **null** (not throw), warn logged. | The "known issue #10" silent-null contract; ensures callers handle null. |
| U-JE-05 | Object/array literal `{{ {"a":1} }}` (full) → returns a Map; in interpolation → Java `toString`. | `}}` boundary / non-greedy regex. |
| U-JE-06 | Multiple templates in one string each replaced; `Matcher.quoteReplacement` handles `$`/`\` in values. | Replacement-escaping bugs. |
| U-JE-07 | `null` template → null; blank predicate → null; `isValidExpression` true/false on compile. | Null/blank contracts. |
| U-JE-08 | Unicode + very long (1MB) interpolated value round-trips. | Buffer/encoding. |

### 1.3 `BranchOnFieldWorkflowStep` (drive `execute` with a hand-built `StepExecutionContext`)
| ID | Given / When / Then | Kills |
|---|---|---|
| U-BR-01 | Both `expression` and `op` present → `CONFIG_INVALID`. Neither → `EXPRESSION_MISSING`. | Mode mutual-exclusion. |
| U-BR-02 | Expression mode: result mapped via `resultMapping` → mapped code; unmapped + `defaultResultCode` → default; neither → `NO_MATCHING_RESULT` failure. | Routing precedence. |
| U-BR-03 | Result stringification: boolean→`"true"/"false"`, null→`"null"`, number→`"5"`; `resultMapping` keyed on those exact strings. | Key-mismatch mis-branch. |
| U-BR-04 | Leaf `exists`/`missing`: null, blank string, non-blank, list, number, 0/false (note: `0` and `false` **exist**). | `existsCheck` semantics. |
| U-BR-05 | `equalsAny` matches with `ci-exact`(default)/`cs-exact`/`ci-contains`; cross-type numeric `1 == 1L == 1.0`. | Match-rule / numeric coercion. |
| U-BR-06 ⚠ | `ci-contains` with `values:[""]` → **always matches**. | Empty-substring foot-gun (assert + document). |
| U-BR-07 ⚠ | `equalsAny` on a **list-valued** field → throws → `CONFIG_INVALID` result. | List-vs-scalar op misuse. |
| U-BR-08 | `containsAny` over a list field, a scalar field, and null (→ no match). | Iterable coercion. |
| U-BR-09 | `values` cardinality: required for containsAny/equalsAny (missing→`CONFIG_INVALID`), forbidden for exists/missing (present→`CONFIG_INVALID`), empty list→`CONFIG_INVALID`. | Parse guards. |
| U-BR-10 | `allOf`/`anyOf`: empty list→`CONFIG_INVALID`; nested composite; mixed `op`+`allOf` at one level→`CONFIG_INVALID`; non-object child→`CONFIG_INVALID`. | Composite parser. |
| U-BR-11 | Unknown `op`/`match` string → `CONFIG_INVALID` with the allowed list. | Enum mapping. |
| U-BR-12 ⚠ | `field` resolves via the **real** Jsonata evaluator to null on a typo → leaf reads as "missing"/no-match (silent), **not** `EXPRESSION_EVAL_ERROR`. | Documents the silent-misconfig trap. |
| U-BR-13 | `NaN` numeric field never equals itself or any value. | IEEE comparison surprise. |
| U-BR-14 | `outputs` include `expressionResult` (+ `matchResult`, and `matchedValue` only for a top-level leaf). | Output contract for downstream steps. |

### 1.4 `WorkflowGraphValidator` (inject a registry with known test types)
| ID | Given / When / Then | Kills |
|---|---|---|
| U-GV-01 | null/empty graph → failure "must not be null or empty". | Guard. |
| U-GV-02 | `schemaVersion` missing / `"1"`(string) / `2` → fail; `1` → ok. | Version gate. |
| U-GV-03 ⚠ | `schemaVersion = 1.5` (or `1.9`) → **passes** (`intValue()==1`). | Truncation gap (assert current behaviour + flag as defect). |
| U-GV-04 | nodes not a list / empty → fail. Node not object / blank id / duplicate id → fail. | Node structural checks. |
| U-GV-05 | `entryNode` missing / blank / not-an-existing-node → fail. | Entry checks. |
| U-GV-06 | Unknown step `type` → fail; blank type → fail. | Registry gate. |
| U-GV-07 | Transitions: not a map → fail; undeclared result code (when step declares codes) → fail; terminal object missing `terminal` key → fail; list target unknown node → fail; scalar value → fail. | `validateTransitions`. |
| U-GV-08 | Dynamic-result-code step (empty `declaredResultCodes`) → any transition key allowed. | Branch-step looseness. |
| U-GV-09 | Required-config key present/absent (per `configSchema.required`). **Type not checked** (`delayMinutes:"x"` passes). | `validateConfig` scope. |
| U-GV-10 | Unreachable node (no path from entry) → fail; diamond all-reachable → ok. | BFS reachability. |
| U-GV-11 | Cycle reachable from entry → "Graph contains a cycle"; **self-loop** → cycle; back-edge to entry → cycle. | DFS coloring. |
| U-GV-12 ⚠ `prop` | **Deep linear chain** (e.g. 20k nodes) → recursive `dfsHasCycle` risks `StackOverflowError`. | Unbounded recursion (scalability). |
| U-GV-13 ⚠ | **Single node**, `transitions:{}` → **validates OK** (but will fail at runtime, see X-TR-02). | Validate-vs-runtime gap. |
| U-GV-14 | Custom `GraphValidationRule` beans are invoked per node and their errors surface. | SPI wiring. |

### 1.5 Small units
| ID | Given / When / Then | Kills |
|---|---|---|
| U-KN-01 | `KeyNormalizationHelper`: null→null, `"  "`→null, `"  k "`→`"k"`; `…OrEmpty` never null. | Key normalisation (feeds idempotency + lookups). |
| U-IK-01 | `buildIdempotencyKey` (via reflection or a thin seam): stable for same inputs; `source`/`subjectId` case-folded; `eventId` case-sensitive & trimmed; no-eventId fallback collapses. | Idempotency fingerprint. |
| U-IK-02 ⚠ | `subjectId="abc"` vs `"ABC"` → **same** idempotency key. | Case-folding asymmetry vs supersession. |
| U-ES-01 | `ExpressionScope.from`: all keys present even when fields null/empty (`subjectId`→`""`, maps→`{}`); immutability. | Scope contract. |
| U-SR-01 | `StepExecutionResult` factories set flags correctly (`reschedule` has `reschedule=true`; `transientFailure` flag). | Result record. |
| U-RC-01 | `WorkflowStepExecutionService` ctor throws on **duplicate `RunContextContributor.key()`**. | Startup invariant. |
| U-RG-01 | `WorkflowStepRegistry` ctor throws on **duplicate step id**; `get(null)`→empty. | Registry invariant. |

---

## 2. Persistence & mapping (`it`, Postgres)

| ID | Given / When / Then | Kills |
|---|---|---|
| IT-PM-01 | Flyway `V1` applies on a clean DB; all 3 tables, indexes, constraints, partial unique index exist. | Migration drift. |
| IT-PM-02 | `ddl-auto=validate` passes (entities match DDL). Deliberately drift an entity in a variant → context fails. | Entity↔schema mismatch. |
| IT-PM-03 | JSONB round-trip: deeply nested Map/List, null **values inside** JSON, unicode, empty `{}`/`[]`, 1MB doc → persisted and re-read equal. | `@JdbcTypeCode(JSON)` fidelity. |
| IT-PM-04 | `@PrePersist` sets `created_at`/`updated_at`; zero-defaults `pending/retry/stale` counts when null; `@PreUpdate` bumps `updated_at`. | Lifecycle hooks. |
| IT-PM-05 | `uk_workflow_runs_idempotency_key` rejects duplicate; `uk_workflow_run_steps_run_node` rejects dup `(run,node)`. | Unique constraints. |
| IT-PM-06 | Deleting a run **cascades** to its steps (`ON DELETE CASCADE`). | FK cascade. |
| IT-PM-07 | Reserved-word columns `"key"`,`"trigger"` read/write correctly. | Quoting. |
| IT-PM-08 | `OffsetDateTime` with non-UTC offset stored in `TIMESTAMPTZ` and re-read as the same instant; sub-second precision. | Time mapping. |
| IT-PM-09 | `AutomationWorkflowEntity.@Version` increments on update; stale-version save → `OptimisticLockingFailureException`. | Optimistic lock present where expected. |
| IT-PM-10 | Repos: `findFirstByKeyAndStatusOrderByIdDesc`, `findFirstByKeyOrderByVersionNumberDesc`, `findMaxVersionNumberByKey`, `findByIdempotencyKey`, `findByWorkflowKeyAndSubjectIdAndStatus`, `findByRunIdAndNodeId` return expected rows on a seeded set. | Derived-query semantics. |
| IT-PM-11 | `findLatestByStatusFilter`: latest-per-key; null filter excludes ARCHIVED; explicit ARCHIVED returns archived-latest; pagination/sort by key. | Custom JPQL. |
| IT-PM-12 | `(:status is null or r.status=:status)` run filters behave for null and each status. | Null-safe filter. |

---

## 3. Planning & idempotency (`it`)

| ID | Given / When / Then | Kills |
|---|---|---|
| IT-PL-01 | Happy path: ACTIVE workflow + valid request → `PLANNED`, one run PENDING, one step row per node, entry PENDING with `due_at`, others WAITING with correct `pending_dependency_count` and `depends_on_node_ids`. | **I-PLAN-4** materialisation. |
| IT-PL-02 | `null` request → `FAILED/NULL_REQUEST`. | Guard. |
| IT-PL-03 | No ACTIVE workflow / unknown key → `BLOCKED/WORKFLOW_NOT_FOUND`, **no run row**. | **I-PLAN-2**. |
| IT-PL-04 | DRAFT/INACTIVE/ARCHIVED-only key (no ACTIVE) → `BLOCKED`. | Active-only selection. |
| IT-PL-05 | Invalid graph on the ACTIVE workflow → `FAILED/GRAPH_INVALID`, no run. | **I-PLAN-3**. |
| IT-PL-06 | Second identical request → `DUPLICATE_IGNORED` with the **first** run's id; still exactly one run. | **I-PLAN-1** (fast path). |
| IT-PL-07 | Entry node with `delayMinutes:60` → entry `due_at == now+60m` (fixed Clock). | Delay-at-entry. |
| IT-PL-08 ⚠ | `delayMinutes:"{{…}}"` (template) → **no delay** (`due_at==now`). | Literal-only delay trap. |
| IT-PL-09 | Run snapshots the graph; edit+activate a new definition version afterwards → in-flight run still uses the **snapshot**. | **I-PLAN-5** isolation. |
| IT-PL-10 | `subjectId="abc"` planned, then `"ABC"` same other fields → **DUPLICATE_IGNORED** (case-folded key). | U-IK-02 at integration level. |
| IT-PL-11 | Event-less trigger twice → second deduped (FALLBACK collapse). | Fallback dedupe. |
| IT-PL-12 | Multi-predecessor (diamond) graph → join node `pending_dependency_count==2`. | Fan-in counting. |

---

## 4. Execution & DAG advance (`it`, single-threaded via direct calls)

| ID | Given / When / Then | Kills |
|---|---|---|
| IT-EX-01 | Claim entry step → PROCESSING; execute scripted SUCCESS with a defined transition → step COMPLETED (`result_code`,`outputs`,`resolved_config` set), successor activated PENDING. | Core success path. |
| IT-EX-02 | Linear A→B→C: drive each claim/execute; final run COMPLETED, all steps COMPLETED. | End-to-end DAG. |
| IT-EX-03 | Fan-out A→[B,C]: after A, both B and C PENDING and due. | Fan-out activation. |
| IT-EX-04 | Diamond A→[B,C]→D (single worker, sequential): after **both** B,C complete, D activates exactly once; run COMPLETED. | **I-EXEC-1** join (sequential baseline before the concurrency version C-EX-01). |
| IT-EX-05 | Terminal transition `{terminal:"X"}` → run COMPLETED `reason_code=X`, remaining WAITING/PENDING steps SKIPPED. | **I-EXEC-3**. |
| IT-EX-06 ⚠ | Terminal reason that *looks* like failure (e.g. `{terminal:"ABORTED"}`) → run still **COMPLETED** (not FAILED). | Terminal-always-completes semantics. |
| IT-TR-01 | Step returns a result code with **no** transition → run FAILED `TRANSITION_NOT_DEFINED`. | **I-EXEC-2**. |
| IT-TR-02 ⚠ | Single-node graph, step returns `DONE` but `transitions:{}` → run FAILED at runtime (despite passing validation, U-GV-13). | Validate-vs-runtime gap. |
| IT-EX-07 | Run already non-PENDING when its step is claimed → step SKIPPED (`skipClaimedStepForNonPendingRun`), no execution. | **I-CLAIM-2** at executor. |
| IT-EX-08 | `RUN_NOT_FOUND`: delete the run, then execute a claimed step → step FAILED, run row absent (not recreated). | Missing-run handling. |
| IT-EX-09 | `STEP_TYPE_NOT_FOUND`: run snapshot references a type later removed from the registry → step+run FAILED. | Registry-gap at runtime. |
| IT-EX-10 | `set_variable` then a downstream step reads `{{ steps.<id>.outputs.<var> }}` → resolved value flows through `resolved_config`. | Inter-step data flow. |
| IT-EX-11 | RunContext rebuilt per step: a contributor returning time-derived data sees the **advanced** Clock on the later step. | Per-step eager context. |
| IT-EX-12 | `reschedule(nextDueAt=now+10m, patch)` → step PENDING, `due_at` updated, `step_state` merged; re-execute after Clock advance continues. | Self-delay / long-poll loop. |
| IT-EX-13 | `reschedule(nextDueAt=null)` → `due_at=now` (immediate re-due). | Null next-due default. |
| IT-EX-14 ⚠ | Duplicate successor id in a transition list `["D","D"]` → `pending_dependency_count` decremented twice (can go negative) but D activates once. | Negative-count / double-decrement. |
| IT-EX-15 | Cancel a run while one step is PROCESSING; finish that step (success) → step COMPLETED, successors remain SKIPPED (WAITING-only guard), run stays CANCELED (terminal not overwritten). | **I-EXEC-4** + cancel-during-processing. |

---

## 5. Retry & stale recovery (`it`)

| ID | Given / When / Then | Kills |
|---|---|---|
| IT-RT-01 | Scripted `transientFailure` with `DEFAULT_HTTP_RETRY` → step back to PENDING, `retry_count=1`, `due_at=now+500ms`; advance Clock, re-execute; after `maxAttempts` exhausted → step+run FAILED. | **I-EXEC-5** retry loop. |
| IT-RT-02 | `transientFailure` but `retryOnTransient=false` (NO_RETRY default) → immediate FAILED, no retry. | Policy gate. |
| IT-RT-03 | Permanent `failure(...)` (non-transient) → FAILED immediately regardless of policy. | Transient vs permanent. |
| IT-RT-04 | Per-step `config.retryPolicy` overrides the step's default (e.g. raise maxAttempts). | Effective-policy merge. |
| IT-RT-05 | Backoff schedule observed across retries matches U-RP-05 with the fixed Clock. | Backoff in situ. |
| IT-SR-01 | Step stuck PROCESSING with `updated_at <= now-timeout`, `stale_recovery_count < limit` → recovery requeues (PENDING, `due_at=now`, error cleared, `++count`). | **I-STALE-1** requeue. |
| IT-SR-02 | Same step at `stale_recovery_count == limit` → recovery marks it **FAILED** with stale message; run FAILED via `applyStaleProcessingRecovery`. | Requeue exhaustion. |
| IT-SR-03 | `requeueLimit=0` → first staleness → immediate FAILED. | Zero-limit edge. |
| IT-SR-04 | `staleProcessingEnabled=false` → stuck PROCESSING never recovered. | Disabled-recovery behaviour. |
| IT-SR-05 | Recovery ignores PROCESSING steps of **non-PENDING** runs. | Run-status gate in SQL. |
| IT-SR-06 | Timeout boundary: `updated_at` exactly at `staleBefore` (`<=`) is recovered; one tick newer is not. | Off-by-one on staleness. |

---

## 6. Supersession & operator cancel (`it`)

| ID | Given / When / Then | Kills |
|---|---|---|
| IT-SP-01 | In-flight run for `(key,subject)` with `changed_fields:[assignee]`; new plan with overlapping `[assignee,phone]` → old run CANCELED `SUPERSEDED_BY_NEWER_EVENT`, `domain_event_id` stamped, its PENDING/WAITING steps SKIPPED; new run PLANNED. | **I-SUP-1**. |
| IT-SP-02 | New plan with **non-overlapping** `[phone]` → old run untouched, both run. | Field-overlap gating. |
| IT-SP-03 | Trigger with empty/absent `changed_fields` (append event) → no supersede. | **I-SUP-2**. |
| IT-SP-04 | Supersede skips only PENDING/WAITING steps; a PROCESSING step survives the cancel. | **I-SUP-3**. |
| IT-SP-05 | `cancelRun`: PENDING→SUCCESS(CANCELED, steps SKIPPED); already CANCELED→SUCCESS(idempotent); COMPLETED/FAILED→CONFLICT; null/≤0→INVALID_INPUT; missing→NOT_FOUND. | Operator-cancel state machine. |
| IT-SP-06 ⚠ | `subjectId` case: plan `"Abc"`, then `"abc"` overlapping fields → idempotency folds case (dedupe) but supersede query is case-sensitive — pin the observed behaviour. | Case asymmetry (U-IK-02). |

---

## 7. Definition lifecycle (`it`)

| ID | Given / When / Then | Kills |
|---|---|---|
| IT-LC-01 | `create` new key → SUCCESS v1, status default DRAFT. Duplicate key → INVALID_INPUT "already exists". | Create gating. |
| IT-LC-02 | `create` with invalid status string → silently DRAFT; with `"ACTIVE"` → created ACTIVE (one row). | parseStatus leniency. |
| IT-LC-03 ⚠ | `create` with **null trigger** → SUCCESS; but `validate(graph,null)` → invalid ("trigger required"). | Create-vs-validate inconsistency. |
| IT-LC-04 | `update` → new INACTIVE v(max+1); active version unchanged; null trigger inherits latest's. | Append-version semantics. |
| IT-LC-05 | `rollback(key, vN)` → new INACTIVE version copying vN's content; bad/absent target → NOT_FOUND/INVALID_INPUT. | Rollback append. |
| IT-LC-06 | `activate` latest → latest ACTIVE, previously-ACTIVE other version → INACTIVE; partial unique index holds (exactly one ACTIVE). | Activate promotion. |
| IT-LC-07 | `deactivate` → all ACTIVE for key → INACTIVE. | Bulk deactivate. |
| IT-LC-08 ⚠ | `archive` when ACTIVE ≠ latest → active→INACTIVE, latest→ARCHIVED (half-state). | Archive edge. |
| IT-LC-09 ⚠ | After archiving the latest, an older ACTIVE version exists → `list` (no filter) **hides** the key entirely. | Latest-archived-hides-active. |
| IT-LC-10 | `list` filters: invalid status → INVALID_INPUT; valid → latest-per-key, ARCHIVED excluded by default; pagination `page/size` normalised (`size` min 1). | Listing semantics. |
| IT-LC-11 ⚠ `nf` | `list(size=Integer.MAX_VALUE)` → no upper bound; document/needs a cap. | Unbounded page DoS. |
| IT-LC-12 | `validate` dry-run aggregates graph errors + trigger errors + unknown-step-type per node; dedup via LinkedHashSet. | Validate aggregation. |

---

## 8. Concurrency — the brutal core (`conc`, real threads + Postgres)

> These need genuinely parallel transactions. A `CyclicBarrier` forces overlap; each
> task uses its own connection/`TransactionTemplate`. **The headline bugs live here.**

| ID | Given / When / Then | Kills |
|---|---|---|
| C-CL-01 | One due step, **2 workers** claim concurrently → exactly **one** non-empty claim; the other gets empty (not blocked, not duplicate). | **I-CLAIM-1** `SKIP LOCKED`. |
| C-CL-02 | M due steps, N workers, batch limits → union of claims == M, **no overlap**, no step claimed twice; total honoured. | Claim partitioning under load. |
| C-CL-03 | While worker A holds a claimed (PROCESSING) row in an open tx, worker B's claim **skips** it. | Lock visibility. |
| **C-EX-01** ⚠ | **Diamond A→[B,C]→D.** Complete B and C in **two parallel transactions** → assert D's `pending_dependency_count` reaches 0 and D activates. | **I-EXEC-1 fan-in lost update** (no `@Version` on steps). *Expected to expose a hung-run defect.* |
| C-EX-02 ⚠ | Wide fan-in: A→[B1..B10]→D, complete all 10 Bi concurrently → D activates exactly once, count ends at 0 (not >0). | Same lost-update at scale. |
| C-PL-01 | Two `plan` calls, **same** `(key,source,subject,event)`, concurrent → exactly **one** run row; one `PLANNED`, one `DUPLICATE_IGNORED`; no orphan steps; non-idempotency DIVs would propagate. | **I-PLAN-1** race + unique-constraint backstop. |
| C-SP-01 ⚠ | Two `plan` calls, **same subject**, overlapping `changed_fields`, **different** eventIds, concurrent → does the system end with **one** in-flight run or **two**? | **Supersession race** (suspected: two survive). |
| C-LC-01 ⚠ | Two `activate` calls for the same key (different latest perceptions) concurrent → at most one ACTIVE; the loser surfaces `DataIntegrityViolationException` (partial unique index) — is it handled or leaked? | Activate race / integrity violation handling. |
| C-SR-01 ⚠ | A scripted step that **sleeps** past the stale timeout while still running; stale recovery requeues it; a second worker executes it → **two** executions of the same node (count side effects). | **I-STALE-2 at-least-once / double-execution.** Prove it, then assert idempotency requirement. |
| C-RC-01 | Concurrent claim+execute across **independent** runs → no cross-run interference; each finalises correctly. | Isolation between runs. |

---

## 9. Failure injection / chaos (`chaos`)

| ID | Given / When / Then | Kills |
|---|---|---|
| CH-01 | Scripted step **throws** `RuntimeException` inside `execute` → step+run FAILED `EXECUTION_EXCEPTION` (caught in executor), worker continues to next step. | Executor try/catch. |
| CH-02 | **Template resolution throws** (custom evaluator that throws) → escapes executor try/catch → execution tx rolls back (step stays PROCESSING) → worker compensation marks step+run FAILED `WORKER_UNHANDLED_EXCEPTION`. | The outside-try/catch hazard + compensation. |
| CH-03 | Compensation itself fails twice then succeeds (3-attempt loop, 25ms backoff) → eventually FAILED; fails all 3 → logged, worker survives. | Compensation retry. |
| CH-04 | Worker "crash" simulation: claim a step (PROCESSING) then **never** execute (drop it) → stale recovery later requeues/fails it. | Crash-between-claim-and-execute durability. |
| CH-05 | DB connection drop mid-poll (Testcontainers pause/network) → poll throws, next poll resumes; no corrupted state. | Resilience to transient DB outage. |
| CH-06 | `WorkflowHttpClient` throws transient vs permanent → `http_request`/`slack_notify` map to transient(retry) vs permanent(FAILED). | Transient classification. |
| CH-07 | HTTP returns 500 (→transient/retry), 404 (→permanent), 301 (default→permanent), 200 (→SUCCESS); `expectedStatusCodes:[500]` makes 500 a SUCCESS. | Status routing incl. whitelisting 5xx. |
| CH-08 | Malformed JSONB injected directly into a `config_snapshot` column (host bypass) → execution degrades predictably (resolve→null), not a crash loop. | Defensive JSONB handling. |
| CH-09 | Idempotency-constraint violation **not** matching the message substring → `handlePotentialDuplicate` rethrows (not silently swallowed). | DIV discrimination. |

---

## 10. Property-based & fuzz (`prop`)

| ID | Property | Kills |
|---|---|---|
| PR-01 | **Graph fuzz:** random node/edge sets → `validate` never throws (always returns a result); any graph it accepts and that has terminal transitions can be planned without exception. | Validator robustness / validate-vs-plan coherence. |
| PR-02 | **DAG execution model:** for any valid acyclic graph with deterministic scripted steps, sequential drain reaches a terminal run status and **every** step ends terminal (no PENDING/PROCESSING left). | Liveness: no run gets stuck (single-threaded). |
| PR-03 | **JSONata template fuzz:** random strings with balanced/unbalanced `{{ }}` → `resolveTemplate` never throws; full-match preserves type, mixed yields String. | Template robustness. |
| PR-04 | **Branch condition fuzz:** random nested allOf/anyOf/leaf configs → `execute` returns a result (success or a `*_INVALID`/`NO_MATCHING_RESULT`), never throws uncaught. | Parser/evaluator robustness. |
| PR-05 | **Idempotency:** for random requests, `key(r1)==key(r2)` ⇔ the normalised tuple matches; replays always `DUPLICATE_IGNORED`. | Idempotency determinism. |
| PR-06 | **Retry monotonicity:** backoff is non-decreasing until the cap and never exceeds `maxBackoffMs`. | Backoff invariant. |

---

## 11. End-to-end with the real worker (`e2e`)

| ID | Given / When / Then | Kills |
|---|---|---|
| E2E-01 | Enable `workflow.worker.enabled=true`, short poll; plan a linear workflow of scripted steps → worker drains to COMPLETED without manual claim calls. | Scheduler wiring + `@ConditionalOnProperty`. |
| E2E-02 | Workflow with a `delay` node (`delayMinutes`) + advanced Clock → step not claimed until `due_at`, then completes. | Due-time gating end-to-end. |
| E2E-03 | Two worker instances (two app contexts / two pools) against one DB drain a large batch of runs → all COMPLETED, no double-execution of any node (modulo the C-SR-01 stale caveat). | Multi-worker correctness. |
| E2E-04 | `http_request` against a real loopback server (200/500/timeout) → SUCCESS / retried / transient as configured. | Real HTTP path. |
| E2E-05 | Full realistic workflow: trigger → branch → fan-out (http + slack) → join → delay → terminal; assert run detail + step details via `WorkflowRunQueryService`. | Whole-engine smoke. |

---

## 12. Non-functional (`nf`)

| ID | Concern | Test |
|---|---|---|
| NF-01 | **Unbounded page size** (`list`, `listRunsForKey`) → assert behaviour and recommend a cap. | DoS surface. |
| NF-02 | **Retry storm** (`maxAttempts` huge) → assert no upper bound; recommend clamp. | Resource exhaustion. |
| NF-03 | **Deep-graph recursion** (U-GV-12) → cycle DFS stack limit. | Crash on adversarial graph. |
| NF-04 | **Secret hygiene:** seed datasource creds / a token-bearing header; scan logs across plan/execute/HTTP paths → no secret leakage. | AGENTS.md no-secret-logging rule. |
| NF-05 | **Claim throughput:** N due steps, measure claims/poll honour `claimBatchSize`/`maxStepsPerPoll`/cycle math. | Guardrail arithmetic (`resolveEffectiveGuardrails`). |
| NF-06 | **Config binding:** assert `workflow.worker.batch-size` is **ignored** (no field) — i.e. setting it does **not** change `claimBatchSize`. | Dead-config trap (regression guard). |
| NF-07 | **RestClient timeouts:** `connect/read-timeout-ms<=0` → `max(1,ms)`=1ms (fast-fail); positive values honoured. | Timeout config. |

---

## 13. Priority matrix (build order)

| Wave | Scenarios | Rationale |
|---|---|---|
| **Wave 1 (P0 foundation)** | §0 infra, IT-PM-01..05, IT-PL-01/03/05/06, IT-EX-01/02/04, IT-RT-01..03, IT-SR-01/02 | Stand up Testcontainers + happy/sad paths of plan→execute→retry→recover. |
| **Wave 2 (P0 concurrency)** | C-CL-01/02, **C-EX-01/02**, C-PL-01, C-SR-01 | The lost-update, claim-race, dedupe-race, double-exec — the bugs that matter. |
| **Wave 3 (P1)** | Branch (U-BR-*), Validator (U-GV-*), Supersession (IT-SP-*, C-SP-01), Lifecycle (IT-LC-*, C-LC-01) | Config-surface and lifecycle correctness. |
| **Wave 4 (P2/P3)** | JSONata units, HTTP adapter `it`, queries, e2e, property/fuzz, non-functional | Breadth, robustness, hygiene. |

**Suspected defects to confirm first (highest information value):** `C-EX-01/02`
(fan-in lost update → hung runs), `C-SR-01` (double-execution), `C-SP-01`
(supersession race), `C-LC-01` (activate integrity violation), `IT-TR-02`/`U-GV-13`
(valid-but-doomed graph), `IT-PL-08` (silent no-delay), `U-IK-02`/`IT-SP-06`
(subjectId case asymmetry). Each is a one-paragraph bug report if it fails.
