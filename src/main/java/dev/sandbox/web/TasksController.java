package dev.sandbox.web;

import dev.sandbox.agent.AgentService;
import dev.sandbox.api.TasksApi;
import dev.sandbox.api.model.TaskRequest;
import dev.sandbox.api.model.TaskResponse;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

/** {@code POST /tasks}: the agent, synchronous. */
@RestController
public class TasksController implements TasksApi {

    private final AgentService agent;

    public TasksController(AgentService agent) {
        this.agent = agent;
    }

    @Override
    public ResponseEntity<TaskResponse> createTask(TaskRequest request) {
        try {
            return ResponseEntity.ok(agent.run(request.getPrompt()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Request was interrupted", e);
        }
    }
}
