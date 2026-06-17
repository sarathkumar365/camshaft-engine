package dev.sarathkumarks.camshaft.persistence.repository;

import dev.sarathkumarks.camshaft.persistence.entity.WorkflowRunEntity;
import dev.sarathkumarks.camshaft.persistence.entity.WorkflowRunStatus;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface WorkflowRunRepository extends JpaRepository<WorkflowRunEntity, Long> {

    Optional<WorkflowRunEntity> findByIdempotencyKey(String idempotencyKey);

    @Query(
            value = """
                    select r
                    from WorkflowRunEntity r
                    where r.workflowKey = :workflowKey
                      and (:status is null or r.status = :status)
                    """,
            countQuery = """
                    select count(r)
                    from WorkflowRunEntity r
                    where r.workflowKey = :workflowKey
                      and (:status is null or r.status = :status)
                    """)
    Page<WorkflowRunEntity> findByWorkflowKeyAndStatusFilter(
            @Param("workflowKey") String workflowKey,
            @Param("status") WorkflowRunStatus status,
            Pageable pageable);

    @Query(
            value = """
                    select r
                    from WorkflowRunEntity r
                    where (:status is null or r.status = :status)
                    """,
            countQuery = """
                    select count(r)
                    from WorkflowRunEntity r
                    where (:status is null or r.status = :status)
                    """)
    Page<WorkflowRunEntity> findByStatusFilter(
            @Param("status") WorkflowRunStatus status,
            Pageable pageable);

    /**
     * Top 10 most recent runs for a person, ordered by created_at then id
     * (both DESC). Used by the persons detail endpoint's timeline aggregation.
     */
    List<WorkflowRunEntity> findTop10BySourcePersonIdOrderByCreatedAtDescIdDesc(String sourcePersonId);

    /**
     * Active runs for a (workflow, person) pair in a given status. Phase 5
     * field-aware supersede queries this for {@code PENDING} runs to find the
     * in-flight run a newer event should cancel.
     */
    List<WorkflowRunEntity> findByWorkflowKeyAndSourcePersonIdAndStatus(
            String workflowKey, String sourcePersonId, WorkflowRunStatus status);
}
