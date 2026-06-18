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
| C-SR-01 | **Stale recovery double-execution** — an alive-but-slow step is requeued and run again → engine is **at-least-once**, not exactly-once | Duplicate side effects unless steps are idempotent (P0) |
| C-SP-01 | **Supersession race** — two concurrent triggers for one subject may each miss the other → two in-flight runs survive | Defeats supersession (P1) |
| C-LC-01 | **Activate race** — concurrent `activate` can hit the one-active-per-key partial unique index as an **unhandled** `DataIntegrityViolationException` | 500-class error / leak (P1) |
| IT-TR-02 / U-GV-13 | **Valid-but-doomed graph** — a single-node graph with empty `transitions` passes validation but fails at runtime (`TRANSITION_NOT_DEFINED`) | Authoring foot-gun (P1) |
| IT-PL-08 | **Silent no-delay** — templated `delayMinutes` is read pre-resolution as a String → no delay | Wrong scheduling (P1) |
| U-IK-02 / IT-SP-06 | **subjectId case asymmetry** — idempotency key folds case (`abc`==`ABC`) but supersession queries case-sensitively | Inconsistent dedupe/cancel (P1) |
| NF-06 | **Dead config** — `workflow.worker.batch-size` in `application.properties` binds to no field (the field is `claimBatchSize`) | Operator surprise (P2) |

Lower-severity sharp edges (graph `schemaVersion=1.5` passes, `ci-contains ""` always
matches, `equalsAny` on a list throws, JSONata errors degrade to null, HTTP can
whitelist 500 as success, unbounded page size, terminal-always-completes, `BLOCKED`/
`DUPLICATE_IGNORED` run statuses appear dead) are catalogued in Doc 3.

## Status

**Design phase complete; no test code written yet** (per the agreed "docs now, code
later" plan). The proposed build order is in Doc 3 §13 — Wave 1 (Testcontainers
harness + plan/execute/retry/recover happy+sad paths), then Wave 2 (the concurrency
bugs above).
