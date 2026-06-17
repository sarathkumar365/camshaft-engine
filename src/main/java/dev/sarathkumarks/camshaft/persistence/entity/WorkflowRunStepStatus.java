package dev.sarathkumarks.camshaft.persistence.entity;

public enum WorkflowRunStepStatus {
    PENDING,
    WAITING_DEPENDENCY,
    PROCESSING,
    COMPLETED,
    FAILED,
    SKIPPED
}
