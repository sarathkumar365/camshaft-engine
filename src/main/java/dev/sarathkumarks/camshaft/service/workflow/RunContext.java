package dev.sarathkumarks.camshaft.service.workflow;

import java.time.OffsetDateTime;
import java.util.Map;

/**
 * Per-step execution context. Built fresh in
 * {@code WorkflowStepExecutionService.buildRunContext} before each step runs,
 * so any pre-resolved data ({@code person}, {@code now}, future {@code config})
 * reflects the latest state at the moment of step execution.
 *
 * <p>{@link dev.sarathkumarks.camshaft.service.workflow.expression.ExpressionScope}
 * is a pure mapper that exposes these fields under JSONata-friendly top-level
 * keys; data resolution lives in {@code buildRunContext}, not in the scope.
 *
 * @param metadata        run-identifying metadata
 * @param triggerPayload  the opaque payload the run was planned with
 * @param subjectId       the subject ID this run operates on (may be null
 *                        for triggers not scoped to a subject)
 * @param person          opaque block filled by a host
 *                        {@link dev.sarathkumarks.camshaft.service.workflow.spi.RunContextContributor}
 *                        registered under the key {@code person}; empty map when
 *                        none is registered (the slot name is a carryover slated
 *                        for generalization)
 * @param now             opaque block filled by a host {@code RunContextContributor}
 *                        registered under the key {@code now}; empty map when
 *                        none is registered
 * @param stepOutputs     outputs produced by previously-completed steps in
 *                        this run, keyed by node id
 */
public record RunContext(
        RunMetadata metadata,
        Map<String, Object> triggerPayload,
        String subjectId,
        Map<String, Object> person,
        Map<String, Object> now,
        Map<String, Map<String, Object>> stepOutputs) {

    public record RunMetadata(
            long runId,
            String workflowKey,
            long workflowVersion,
            OffsetDateTime runStartedAt,
            Long webhookEventId) {}
}
