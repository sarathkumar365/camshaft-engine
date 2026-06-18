package dev.sarathkumarks.camshaft.service.workflow.expression;

import dev.sarathkumarks.camshaft.service.workflow.RunContext;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The bag of variables that JSONata expressions evaluate against. Pure mapper:
 * each top-level key is plucked from a pre-resolved field on {@link RunContext}.
 * Any data resolution (DB reads, external calls, time computation, etc.) belongs
 * in the host's {@code RunContextContributor} beans, not here.
 *
 * <p>Top-level keys exposed to workflow authors:
 * <ul>
 *   <li>{@code event.payload} — the opaque payload the run was planned with</li>
 *   <li>{@code subjectId} — string ID of the subject the run operates on</li>
 *   <li>{@code person} — opaque block filled by a host RunContextContributor
 *       keyed {@code person}; empty map when none is registered. Always present
 *       in scope for consistency, even when empty.</li>
 *   <li>{@code now} — opaque block filled by a host RunContextContributor keyed
 *       {@code now}; empty map when none is registered. Always present.</li>
 *   <li>{@code steps.<nodeId>.outputs.<key>} — outputs from prior steps</li>
 * </ul>
 */
public record ExpressionScope(Map<String, Object> data) {

    public static ExpressionScope from(RunContext runContext) {
        Map<String, Object> scope = new LinkedHashMap<>();

        // Workflow expressions only see the trigger payload passed at plan time.
        // There is no automatic hydration of local person snapshots here.
        scope.put("event", Map.of("payload",
                runContext.triggerPayload() != null ? runContext.triggerPayload() : Map.of()));

        scope.put("subjectId", runContext.subjectId() != null ? runContext.subjectId() : "");

        scope.put("person", runContext.person() != null ? runContext.person() : Map.of());

        scope.put("now", runContext.now() != null ? runContext.now() : Map.of());

        Map<String, Object> stepsMap = new LinkedHashMap<>();
        if (runContext.stepOutputs() != null) {
            for (Map.Entry<String, Map<String, Object>> entry : runContext.stepOutputs().entrySet()) {
                Map<String, Object> stepData = new HashMap<>();
                stepData.put("outputs", entry.getValue() != null ? entry.getValue() : Map.of());
                stepsMap.put(entry.getKey(), stepData);
            }
        }
        scope.put("steps", stepsMap);

        return new ExpressionScope(Map.copyOf(scope));
    }
}
