-- =============================================================
-- Camshaft engine baseline schema.
--
-- Consolidates the host's V10 (create) + V11 (version_number / ARCHIVED)
-- + V16 (step_state) + V23 (domain_event_id). The host's run-subject column
-- (source_lead_id, later source_person_id) is generalized here to the
-- engine-neutral subject_id.
--
-- Two business foreign keys present in the host are intentionally DROPPED:
--   * workflow_runs.webhook_event_id -> webhook_events(id)
--   * workflow_runs.domain_event_id  -> events(id)
-- The engine never owns those tables. The columns remain as opaque loose
-- correlation scalars (no FK), so a host may still stamp its own ids there.
-- The internal FKs (workflow_id, run_id) are kept — the engine owns both ends.
-- =============================================================

-- =============================================================
-- Table: automation_workflows  (workflow definitions)
-- =============================================================
CREATE TABLE automation_workflows (
    id              BIGSERIAL       PRIMARY KEY,
    key             VARCHAR(128)    NOT NULL,
    name            VARCHAR(256)    NOT NULL,
    description     TEXT,
    trigger         JSONB,
    graph           JSONB           NOT NULL,
    status          VARCHAR(16)     NOT NULL,
    version         BIGINT          NOT NULL DEFAULT 0,
    version_number  INT             NOT NULL DEFAULT 1,
    created_at      TIMESTAMPTZ     NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ     NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_automation_workflows_status
        CHECK (status IN ('DRAFT', 'ACTIVE', 'INACTIVE', 'ARCHIVED'))
);

-- Only one ACTIVE workflow per key
CREATE UNIQUE INDEX uk_automation_workflows_active_per_key
    ON automation_workflows (key)
    WHERE status = 'ACTIVE';

CREATE INDEX idx_automation_workflows_key
    ON automation_workflows (key, id DESC);

CREATE UNIQUE INDEX uk_automation_workflows_key_version_number
    ON automation_workflows (key, version_number);


-- =============================================================
-- Table: workflow_runs  (one row per execution)
-- =============================================================
CREATE TABLE workflow_runs (
    id                      BIGSERIAL       PRIMARY KEY,
    workflow_id             BIGINT          NOT NULL,
    workflow_key            VARCHAR(128)    NOT NULL,
    workflow_version        BIGINT          NOT NULL,
    workflow_graph_snapshot JSONB           NOT NULL,
    trigger_payload         JSONB,
    source                  VARCHAR(32)     NOT NULL,
    event_id                VARCHAR(255),
    webhook_event_id        BIGINT,
    domain_event_id         BIGINT,
    subject_id              VARCHAR(255),
    status                  VARCHAR(32)     NOT NULL,
    reason_code             VARCHAR(64),
    idempotency_key         VARCHAR(255)    NOT NULL,
    created_at              TIMESTAMPTZ     NOT NULL DEFAULT NOW(),
    updated_at              TIMESTAMPTZ     NOT NULL DEFAULT NOW(),
    CONSTRAINT uk_workflow_runs_idempotency_key
        UNIQUE (idempotency_key),
    CONSTRAINT fk_workflow_runs_workflow
        FOREIGN KEY (workflow_id)
        REFERENCES automation_workflows (id)
);

CREATE INDEX idx_workflow_runs_status_created_at
    ON workflow_runs (status, created_at);

CREATE INDEX idx_workflow_runs_workflow_id
    ON workflow_runs (workflow_id, created_at DESC);


-- =============================================================
-- Table: workflow_run_steps  (one row per node instance)
-- =============================================================
CREATE TABLE workflow_run_steps (
    id                      BIGSERIAL       PRIMARY KEY,
    run_id                  BIGINT          NOT NULL,
    node_id                 VARCHAR(128)    NOT NULL,
    step_type               VARCHAR(128)    NOT NULL,
    status                  VARCHAR(32)     NOT NULL,
    due_at                  TIMESTAMPTZ,
    depends_on_node_ids     JSONB,
    pending_dependency_count INTEGER        NOT NULL DEFAULT 0,
    config_snapshot         JSONB,
    resolved_config         JSONB,
    result_code             VARCHAR(64),
    outputs                 JSONB,
    step_state              JSONB,
    error_message           VARCHAR(512),
    retry_count             INTEGER         NOT NULL DEFAULT 0,
    stale_recovery_count    INTEGER         NOT NULL DEFAULT 0,
    created_at              TIMESTAMPTZ     NOT NULL DEFAULT NOW(),
    updated_at              TIMESTAMPTZ     NOT NULL DEFAULT NOW(),
    CONSTRAINT fk_workflow_run_steps_run
        FOREIGN KEY (run_id)
        REFERENCES workflow_runs (id)
        ON DELETE CASCADE,
    CONSTRAINT uk_workflow_run_steps_run_node
        UNIQUE (run_id, node_id)
);

-- The claim query: WHERE status='PENDING' AND due_at <= now FOR UPDATE SKIP LOCKED
CREATE INDEX idx_workflow_run_steps_status_due_at
    ON workflow_run_steps (status, due_at);

CREATE INDEX idx_workflow_run_steps_run_id
    ON workflow_run_steps (run_id);
