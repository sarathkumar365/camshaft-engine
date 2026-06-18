# Agent Working Agreement

This file guides any agent (or human) working on **Camshaft**, a domain-agnostic
workflow execution engine packaged as a standalone Spring Boot library. It is
adapted from the conventions of the project Camshaft was extracted from, keeping
only what applies to a reusable engine.

## Project context

- Artifact: `dev.sarathkumarks:camshaft-engine` (Apache-2.0).
- What it is: define a workflow as a DAG of steps, hand it a trigger, and the
  engine plans, persists, schedules, retries, and resumes the run — durably, with
  idempotency and per-subject run supersession.
- Public entry point: `WorkflowExecutionManager.plan(WorkflowPlanRequest)`.
- Status: `0.1.0-SNAPSHOT`, early.

## The core rule: the engine stays domain-agnostic

This is the rule that makes Camshaft reusable. Everything else is secondary.

- **The engine never imports business/host code.** It knows nothing about any
  particular domain (people, leads, CRMs, webhooks, …). If a change needs a
  concept the engine shouldn't own, it goes behind an SPI, not into the kernel.
- **Extension happens through the SPIs**, never by editing the core:
  | SPI | Purpose |
  |---|---|
  | `WorkflowStepType` | a step the engine can execute (registry is empty by default) |
  | `RunContextContributor` | contributes named slots (e.g. `subject`, `now`) into run context |
  | `GraphValidationRule` | extra graph-validation passes at authoring time |
  | `TriggerValidator` | validates a workflow's trigger definition |
  | `WorkflowHttpClient` | outbound HTTP for HTTP-shaped steps |
- **The engine owns exactly three tables** — `automation_workflows`,
  `workflow_runs`, `workflow_run_steps` — with no foreign keys to business
  entities. Opaque JSONB/scalar columns may *carry* host-shaped data; the engine
  never interprets it.
- A clean `./mvnw compile` with zero non-Spring/JPA/JSONata dependencies is the
  guardrail. If a change introduces a business import, it's in the wrong place.

## Workspace quick commands

- Compile: `./mvnw -B compile`
- Test: `./mvnw -B test` (Testcontainers spins up Postgres; Docker must be running)
- Package: `./mvnw -B package`

## Delivery style and workflow

- Make small, reviewable, incremental changes; avoid large one-shot rewrites
  unless explicitly requested.
- Prefer vertical slices (small end-to-end behavior) over broad scaffolding.
- Keep each increment coherent: code + tests where the behavior is testable.

## Engineering and architecture standards

- Follow clean-code, SOLID, and YAGNI principles.
- Keep module boundaries clear: core orchestration, SPI ports, persistence, config.
- Favor composition and interface-driven design where extension is expected.
- Use explicit DTOs at the public surface; do not leak internal entities outward.
- Handle idempotency, retries, and failure states explicitly — this is an engine
  for durable automation; those concerns are first-class, not afterthoughts.
- Never log secrets (datasource credentials, tokens, signing keys).
- Use Lombok getters/setters to reduce boilerplate while keeping code readable.
- Prefer constructor injection; use `@Autowired` only for genuine optional/lazy
  edge cases.

### Architecture pattern

A pragmatic combination of:

1. **Layered** — `service (orchestration) → persistence (repository/entity)`.
   Keep orchestration, expression evaluation, and DB access separated.
2. **Ports and adapters (hexagonal)** — the SPIs above are ports; a host supplies
   adapters as Spring beans. The engine injects `List<T>` and tolerates an empty
   list (it ships zero steps and zero contributors by default).
3. **Registry/strategy** — `WorkflowStepRegistry` selects a `WorkflowStepType` by
   its registry key; new step behavior arrives as new implementations, never as
   edits to the dispatch core.
4. **Repository** — persistence access lives in repository interfaces/entities;
   the service layer orchestrates and does not embed query details.

## Module boundary usage rule

- Route work through the boundary: `WorkflowExecutionManager / *Service →
  SPI port → host adapter → repository`.
- "Add a new kind of step" → implement `WorkflowStepType` (as an example in this
  repo, or in the host); do not special-case it in the execution core.
- "Add data to the templating scope" → implement `RunContextContributor`; do not
  hard-wire a new field into `RunContext` for a domain concept.
- "Persist or query" → repository + entity modules only; no query logic in
  services-as-controllers or step implementations.
- Add new behavior by adding implementations behind existing ports, not by
  changing core contracts.

## Reuse-first policy

- Reuse existing modules, conventions, and patterns before adding new ones.
- Before writing custom utility/parsing/infra code, look for an existing,
  well-maintained library that solves it.
- Introduce a new abstraction only when it reduces complexity or improves
  testability.

## Scope discipline

- **Re-read the relevant code/contract before editing.** Don't rely on memory of
  what a method or SPI guarantees; open it and read the lines that constrain the
  change.
- **Do not widen scope from "fix X" to "also improve Y."** A fix addresses the
  reported defect and nothing else. Record adjacent issues as follow-ups instead
  of bundling them.
- **Surface any behavior change to the public API loudly, before shipping it.**
  The step SPI, `RunContext`, `WorkflowPlanRequest`, and the JSONata scope keys
  are the public contract — renaming or reshaping them is a breaking change and
  must be called out explicitly, not buried under "cleanup."

## Unknowns, assumptions, and confirmation

- If requirements are ambiguous, stop and confirm before implementing.
- When uncertain, document assumptions clearly and ask for approval.

## Tech stack

- **Language/runtime:** Java 21
- **Build:** Maven Wrapper (`mvnw`), Spring Boot 4.0.3
- **Framework:** Spring MVC (`spring-boot-starter-webmvc`, DTO surface), Spring
  Validation
- **Persistence:** Spring Data JPA, PostgreSQL JDBC, Flyway
  (`V1__camshaft_schema.sql` is the consolidated baseline). PostgreSQL is
  required — the step-claim queue uses `FOR UPDATE … SKIP LOCKED`; there is no
  H2 fallback.
- **Expressions:** JSONata (`com.dashjoin:jsonata`)
- **Tooling:** Lombok
- **Testing:** JUnit/Spring Boot Test, Testcontainers-Postgres

## Code quality expectations

- Add or update tests with behavior changes; tests live in `src/test`.
- Run the suite before declaring a change done. If test execution is blocked
  (e.g. Docker not running), report the blocker — do not claim validation.
- Keep methods focused and naming explicit; guard edge cases.
- Update docs (README, this file) when behavior or setup changes.

## Comment minimally

Add a comment only where it earns its place — a non-obvious *why*, a subtle
constraint, a gotcha. Do not restate what the code already says, narrate each
field/step, or summarize a change (that belongs in the commit message). Match —
don't exceed — the surrounding file's existing comment density. When unsure,
leave it out.
