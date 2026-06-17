# Camshaft Engine

A domain-agnostic workflow execution engine for Spring Boot. Define a workflow
as a DAG of steps, hand it a trigger, and Camshaft plans, persists, schedules,
retries, and resumes the run — durably, with idempotency and per-subject run
supersession baked in. The engine knows nothing about your domain; you teach it
steps and context through small extension points.

> Named for the camshaft: it drives a programmed sequence of timed steps.

## Status

`0.1.0-SNAPSHOT` — early. Extracted from a production automation engine and being
hardened into a standalone library. Spring Boot 4 / Java 21, Postgres-backed.

## What's in the box

- **Workflow definitions** — versioned, JSONB graph, lifecycle (draft/active/archived).
- **Durable runs** — one row per execution; crash-safe resume, retry, stale recovery.
- **Step queue** — Postgres `FOR UPDATE … SKIP LOCKED` claim, so multiple workers
  drain due steps without stepping on each other.
- **Idempotency & supersession** — duplicate triggers dedupe; a newer run for the
  same subject supersedes the older one.
- **JSONata templating** — resolve step config against run context at execution time.

## Extension points (SPIs)

The engine ships no domain knowledge. A host plugs in:

| SPI | Purpose |
|---|---|
| `WorkflowStepType` | a step the engine can execute (registry is empty by default) |
| `RunContextContributor` | contributes named slots (e.g. `subject`, `now`) into run context |
| `GraphValidationRule` | extra graph-validation passes at authoring time |
| `TriggerValidator` | validates a workflow's trigger definition |
| `WorkflowHttpClient` | outbound HTTP for HTTP-shaped steps |

## Requirements

- Java 21+
- Spring Boot 4
- PostgreSQL (the step-claim queue relies on `SKIP LOCKED`; there is no H2 fallback)

## License

Apache-2.0 — see [LICENSE](./LICENSE).
