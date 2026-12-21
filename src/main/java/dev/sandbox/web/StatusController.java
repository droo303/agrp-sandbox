package dev.sandbox.web;

import dev.sandbox.agent.AgentModel;
import dev.sandbox.agent.AgentProperties;
import dev.sandbox.api.StatusApi;
import dev.sandbox.api.model.AgentStatus;
import dev.sandbox.api.model.Limits;
import dev.sandbox.api.model.SandboxStatus;
import dev.sandbox.api.model.Status;
import dev.sandbox.sandbox.SandboxProperties;
import dev.sandbox.sandbox.SandboxReadiness;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

/** {@code GET /status}: is the sandbox ready, is the agent on. Nothing secret in it. */
@RestController
public class StatusController implements StatusApi {

    private final SandboxReadiness readiness;
    private final SandboxProperties sandbox;
    private final ObjectProvider<AgentModel> model;
    private final AgentProperties agent;

    public StatusController(
            SandboxReadiness readiness,
            SandboxProperties sandbox,
            ObjectProvider<AgentModel> model,
            AgentProperties agent) {
        this.readiness = readiness;
        this.sandbox = sandbox;
        this.model = model;
        this.agent = agent;
    }

    @Override
    public ResponseEntity<Status> getStatus() {
        Limits limits = new Limits(
                (int) sandbox.timeout().toSeconds(),
                sandbox.memory(),
                sandbox.cpus(),
                sandbox.pidsLimit(),
                sandbox.outputLimitBytes(),
                sandbox.codeLimitBytes());
        SandboxStatus sandboxStatus = new SandboxStatus(
                SandboxStatus.StateEnum.valueOf(readiness.state().name()),
                readiness.message(),
                sandbox.runtime(),
                sandbox.image(),
                sandbox.maxConcurrent(),
                limits);
        AgentModel m = model.getIfAvailable();
        AgentStatus agentStatus = new AgentStatus(m != null)
                .model(m == null ? null : m.name())
                .maxIterations(agent.maxIterations())
                .deadlineSeconds((int) agent.deadline().toSeconds());
        return ResponseEntity.ok(new Status(sandboxStatus, agentStatus));
    }
}
