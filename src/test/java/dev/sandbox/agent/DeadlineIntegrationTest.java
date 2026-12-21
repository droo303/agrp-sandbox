package dev.sandbox.agent;

import static org.assertj.core.api.Assertions.assertThat;

import dev.sandbox.api.model.TaskResponse;
import dev.sandbox.api.model.TaskStatus;
import dev.sandbox.sandbox.ContainerRuntime;
import dev.sandbox.sandbox.SandboxReadinessAccess;
import dev.sandbox.sandbox.SandboxService;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import tools.jackson.databind.json.JsonMapper;

/** The deadline stops a task while a real container runs, and the container is removed. */
@EnabledIf("dev.sandbox.ContainerRuntimeCheck#podmanAvailable")
class DeadlineIntegrationTest {

    @Test
    void deadlineKillsTheRunningContainer() throws Exception {
        var props = SandboxReadinessAccess.props("test-deadline");
        ContainerRuntime runtime = new ContainerRuntime(props);
        SandboxService sandbox = SandboxReadinessAccess.readySandbox(props, runtime);
        ScriptedModel model = ScriptedModel.of(ScriptedModel.code("t1", "while True: pass"));
        AgentService service = new AgentService(
                ScriptedModel.provider(model),
                sandbox,
                JsonMapper.builder().build(),
                new AgentProperties("test", 5, Duration.ofSeconds(3), 1000));

        long start = System.nanoTime();
        TaskResponse r = service.run("loop forever");

        assertThat(r.getStatus()).isEqualTo(TaskStatus.DEADLINE_EXCEEDED);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
        for (int i = 0;
                i < 40 && !SandboxReadinessAccess.containers("test-deadline").isEmpty();
                i++) {
            Thread.sleep(250);
        }
        assertThat(SandboxReadinessAccess.containers("test-deadline"))
                .as("containers left behind")
                .isEmpty();
    }
}
