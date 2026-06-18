# Imported engine implementation notes

Engine-internal implementation notes carried over **verbatim** from the project
Camshaft was extracted from. Each was verified to contain core-engine mechanics
only — run/step lifecycle, the step-claim queue, cancel controls, the engine
tables — with no business/domain content. They are dated implementation
snapshots, not living reference docs.

- [`wave-1-phase-1-implementation.md`](./wave-1-phase-1-implementation.md) —
  foundations: the engine tables migration, core runtime modules, worker
  activation, the `workflow_runs` FK, and baseline tests.
- [`wave-4c-implementation-plan.md`](./wave-4c-implementation-plan.md) —
  operator run-cancel control: design (cancel endpoint, `CANCELED` status, the
  worker-safety invariant that canceled runs are never claimed or executed).
- [`wave-4c-implementation.md`](./wave-4c-implementation.md) — operator
  run-cancel control: implementation log.
