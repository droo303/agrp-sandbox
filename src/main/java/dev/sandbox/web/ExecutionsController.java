package dev.sandbox.web;

import dev.sandbox.api.ExecutionsApi;
import dev.sandbox.api.model.ExecutionRequest;
import dev.sandbox.api.model.ExecutionResult;
import dev.sandbox.sandbox.SandboxService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

/** {@code POST /executions}: the sandbox on its own, no AI involved. */
@RestController
public class ExecutionsController implements ExecutionsApi {

    private final SandboxService sandbox;

    public ExecutionsController(SandboxService sandbox) {
        this.sandbox = sandbox;
    }

    @Override
    public ResponseEntity<ExecutionResult> createExecution(ExecutionRequest request) {
        try {
            return ResponseEntity.ok(sandbox.run(request.getCode()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Request was interrupted", e);
        }
    }
}
