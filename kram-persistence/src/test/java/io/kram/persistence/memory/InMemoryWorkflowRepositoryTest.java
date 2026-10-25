package io.kram.persistence.memory;

import io.kram.engine.port.out.WorkflowRepository;
import io.kram.persistence.WorkflowRepositoryContract;

class InMemoryWorkflowRepositoryTest extends WorkflowRepositoryContract {
    @Override
    protected WorkflowRepository repository() {
        return new InMemoryWorkflowRepository();
    }
}
