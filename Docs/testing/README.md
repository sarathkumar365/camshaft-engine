# Camshaft Engine — Test Analysis & Strategy

This folder is the **pre-implementation** analysis for a full-stack test suite of the
Camshaft workflow engine. It was produced by reading every source file (~4,500 LOC)
before proposing a single test, so the scenarios target **what the code actually
does**, including where it diverges from its own docs.

Read in order:

1. **[01-what-camshaft-does.md](01-what-camshaft-does.md)** — behavioural reference:
   data model, graph contract, planning, execution queue, transitions, retry/stale
   recovery, supersession, expressions, SPIs, the five example steps, status state
   machines. Surprises flagged with **⚠**.
2. **[02-critical-paths-and-components.md](02-critical-paths-and-components.md)** —
   risk-ranked map: where bugs live, the **invariants** each component must hold, and
   the failure modes to attack. Includes the test-infrastructure consequences.
3. **[03-test-scenario-catalog.md](03-test-scenario-catalog.md)** — the brutal
   catalog: unit / integration / concurrency / failure-injection / property / e2e /
   non-functional, each with Given-When-Then and the bug it kills, plus a build-order
   priority matrix.

## Headline findings (suspected defects to confirm first)

| Ref | Finding | Impact |
|---|---|---|
| C-EX-01/02 | **Fan-in lost update** — concurrent `activateNextNodes` on a join node, no `@Version` on `workflow_run_steps` → `pending_dependency_count` lost-update under `READ COMMITTED` | **Run hangs forever** (P0) |
| C-FIN-01 | **Terminal overwrite** — a step finalizing on a stale run entity (loaded once, no re-read, no `@Version` on `workflow_runs`) clobbers a concurrent `CANCELED` with `COMPLETED`/`FAILED` | **Cancel silently lost** (P0) |
| C-SR-01 | **Stale recovery double-execution** — an alive-but-slow step is requeued and run again → engine is **at-least-once**, not exactly-once | Duplicate side effects unless steps are idempotent (P0) |
| C-SP-01 | **Supersession race** — two concurrent triggers for one subject may each miss the other → two in-flight runs survive | Defeats supersession (P1) |
| C-LC-01 | **Activate race** — concurrent `activate` can hit the one-active-per-key partial unique index as an **unhandled** `DataIntegrityViolationException` | 500-class error / leak (P1) |
| IT-EX-16 | **Silent hung run** — a branch emitting a code wired to an empty/other path starves a downstream join; no stuck-run detector → run stays PENDING forever | No liveness guarantee (P1) |
| IT-TR-02 / U-GV-13 | **Valid-but-doomed graph** — a single-node graph with empty `transitions` (or an empty transition list, U-GV-15) passes validation but fails/hangs at runtime | Authoring foot-gun (P1) |
| IT-PL-08 | **Silent no-delay** — templated `delayMinutes` is read pre-resolution as a String → no delay | Wrong scheduling (P1) |
| U-IK-02 / IT-SP-06 | **subjectId case asymmetry** — idempotency key folds case (`abc`==`ABC`) but supersession queries case-sensitively | Inconsistent dedupe/cancel (P1) |
| ~~NF-06~~ | ~~**Dead config** — `workflow.worker.batch-size` binds to no field~~ **RESOLVED** — shipped property is now `claim-batch-size` (binds correctly); NF-06 inverted to a binding regression guard | — |

Lower-severity sharp edges (graph `schemaVersion=1.5` passes, `ci-contains ""` always
matches, `equalsAny` on a list throws, JSONata errors degrade to null — silently for
an unknown path, with a log only on a syntax throw, multiline `{{ }}` doesn't match,
HTTP can whitelist 500 as success, `http_request` uses a *fixed* 2xx set while
`slack_notify` uses a 2xx *range*, an always-`reschedule` step never terminates,
unbounded page size, terminal-always-completes, `EXPRESSION_EVAL_ERROR` is dead code,
`BLOCKED`/`DUPLICATE_IGNORED` run statuses appear dead) are catalogued in Doc 3.

## Status

**Design phase complete; no test code written yet** (per the agreed "docs now, code
later" plan). The proposed build order is in Doc 3 §13 — Wave 1 (Testcontainers
harness + plan/execute/retry/recover happy+sad paths), then Wave 2 (the concurrency
bugs above).

**Re-audited against current `HEAD`** (first written at `d53b928`). The catalog was
verified scenario-by-scenario against the engine source: the vast majority of claims
hold; corrections and additions are summarised in the "Revision note" at the top of
Doc 3. Headline change: **C-FIN-01** (cancel-races-finalize terminal overwrite) is a
real, previously-untested P0 defect; the §8 concurrency scenarios now carry a
mandatory **barrier discipline** (without forced overlap they false-pass).
