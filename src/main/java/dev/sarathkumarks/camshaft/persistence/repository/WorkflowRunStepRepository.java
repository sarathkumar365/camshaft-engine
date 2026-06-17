package dev.sarathkumarks.camshaft.persistence.repository;

import dev.sarathkumarks.camshaft.persistence.entity.WorkflowRunStepEntity;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface WorkflowRunStepRepository extends JpaRepository<WorkflowRunStepEntity, Long> {

    List<WorkflowRunStepEntity> findByRunId(Long runId);

    Optional<WorkflowRunStepEntity> findByRunIdAndNodeId(Long runId, String nodeId);
}
