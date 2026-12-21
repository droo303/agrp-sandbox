package dev.sandbox.agent;

import static dev.sandbox.agent.ScriptedModel.answer;
import static dev.sandbox.agent.ScriptedModel.code;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.sandbox.agent.AgentModel.ModelReply;
import dev.sandbox.agent.AgentModel.ToolCall;
import dev.sandbox.agent.AgentModel.ToolOutcome;
import dev.sandbox.api.model.Decision;
import dev.sandbox.api.model.ExecutionResult;
import dev.sandbox.api.model.ExecutionStatus;
import dev.sandbox.api.model.TaskResponse;
import dev.sandbox.api.model.TaskStatus;
import dev.sandbox.api.model.TraceStep;
import dev.sandbox.sandbox.SandboxService;
import dev.sandbox.sandbox.UnavailableException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.mockito.Mockito;
import tools.jackson.databind.json.JsonMapper;

/** The loop's rules, with a scripted model and a stub sandbox: fast and repeatable. */
class AgentServiceTest {

    SandboxService sandbox;

    @BeforeEach
    void setUp() throws Exception {
        sandbox = mock(SandboxService.class);
        when(sandbox.run(anyString())).thenAnswer(inv -> ok("out:" + inv.getArgument(0) + "\n"));
    }

    TaskResponse run(ScriptedModel model) throws InterruptedException {
        return service(model, Duration.ofMinutes(2)).run("task");
    }

    AgentService service(ScriptedModel model, Duration deadline) {
        return new AgentService(
                ScriptedModel.provider(model),
                sandbox,
                JsonMapper.builder().build(),
                new AgentProperties("test", 5, deadline, 1000));
    }

    @Test
    void answersDirectlyWithoutCode() throws Exception {
        TaskResponse r = run(ScriptedModel.of(answer("A prime is ...", "definition")));
        assertThat(r.getStatus()).isEqualTo(TaskStatus.COMPLETED);
        assertThat(r.getDecision()).isEqualTo(Decision.DIRECT);
        assertThat(r.getAnswer()).isEqualTo("A prime is ...");
        assertThat(r.getTrace()).isEmpty();
        verify(sandbox, never()).run(anyString());
    }

    @Test
    void runsCodeOnceAndAnswers() throws Exception {
        ScriptedModel model = ScriptedModel.of(code("t1", "print(78498)"), answer("78498", "sieve"));
        TaskResponse r = run(model);
        assertThat(r.getStatus()).isEqualTo(TaskStatus.COMPLETED);
        assertThat(r.getDecision()).isEqualTo(Decision.CODE);
        assertThat(r.getTrace()).hasSize(1);
        // The result went back to the model as a tool_result for the same call id.
        ToolOutcome sent = model.received.get(1).getFirst();
        assertThat(sent.toolUseId()).isEqualTo("t1");
        assertThat(sent.content()).contains("status: OK", "out:print(78498)");
        assertThat(sent.isError()).isFalse();
    }

    @Test
    void retriesAfterAnErrorAndKeepsDecisionCode() throws Exception {
        when(sandbox.run("import dateutil"))
                .thenReturn(
                        new ExecutionResult(ExecutionStatus.ERROR, "", "ModuleNotFoundError", 50L, false).exitCode(1));
        ScriptedModel model = ScriptedModel.of(
                code("t1", "import dateutil"),
                code("t2", "import datetime"),
                answer("Thursday", "rewrote with datetime"));
        TaskResponse r = run(model);
        assertThat(r.getStatus()).isEqualTo(TaskStatus.COMPLETED);
        assertThat(r.getDecision()).isEqualTo(Decision.CODE);
        assertThat(r.getTrace())
                .extracting(e -> e.getResult().getStatus())
                .containsExactly(ExecutionStatus.ERROR, ExecutionStatus.OK);
        assertThat(model.received.get(1).getFirst().isError()).isTrue();
    }

    @Test
    void modelApiFailureIsModelError() throws Exception {
        TaskResponse r = run(new ScriptedModel(i -> null));
        assertThat(r.getStatus()).isEqualTo(TaskStatus.MODEL_ERROR);
        assertThat(r.getDecision()).isNull();
    }

    @Test
    void refuseToolEndsTheTaskWithoutRunningAnything() throws Exception {
        TaskResponse r = run(ScriptedModel.of(
                ModelReply.toolUse(new ToolCall("r", AgentModel.REFUSE, Map.of("reason", "network scanning")))));
        assertThat(r.getStatus()).isEqualTo(TaskStatus.REFUSED);
        assertThat(r.getDecision()).isEqualTo(Decision.REFUSED);
        assertThat(r.getReason()).isEqualTo("network scanning");
        verify(sandbox, never()).run(anyString());
    }

    @Test
    void refuseWinsOverExecuteCodeInTheSameResponse() throws Exception {
        ModelReply both = ModelReply.toolUse(
                new ToolCall("c", AgentModel.EXECUTE_CODE, Map.of("code", "print(1)")),
                new ToolCall("r", AgentModel.REFUSE, Map.of("reason", "no")));
        TaskResponse r = run(ScriptedModel.of(both));
        assertThat(r.getStatus()).isEqualTo(TaskStatus.REFUSED);
        assertThat(r.getDecision()).isEqualTo(Decision.REFUSED);
        verify(sandbox, never()).run(anyString());
    }

    @Test
    void twoToolCallsInOneResponseRunInOrder() throws Exception {
        ModelReply two = ModelReply.toolUse(
                new ToolCall("a", AgentModel.EXECUTE_CODE, Map.of("code", "first")),
                new ToolCall("b", AgentModel.EXECUTE_CODE, Map.of("code", "second")));
        ScriptedModel model = ScriptedModel.of(two, answer("done", "ran both"));
        TaskResponse r = run(model);
        assertThat(r.getTrace()).extracting(TraceStep::getCode).containsExactly("first", "second");
        assertThat(model.received.get(1)).extracting(ToolOutcome::toolUseId).containsExactly("a", "b");
        InOrder order = Mockito.inOrder(sandbox);
        order.verify(sandbox).run("first");
        order.verify(sandbox).run("second");
    }

    @Test
    void modelThatNeverStopsHitsTheIterationLimit() throws Exception {
        ScriptedModel model = new ScriptedModel(i -> code("t" + i, "step " + i));
        TaskResponse r = run(model);
        assertThat(r.getStatus()).isEqualTo(TaskStatus.ITERATION_LIMIT);
        assertThat(r.getDecision()).isEqualTo(Decision.CODE);
        assertThat(model.responses()).isEqualTo(5);
        // Responses 1-4 ran; the 5th response's request did not.
        assertThat(r.getTrace()).extracting(TraceStep::getCode).containsExactly("step 1", "step 2", "step 3", "step 4");
        verify(sandbox, never()).run("step 5");
    }

    @Test
    void finalAnswerOnTheFifthResponseCompletes() throws Exception {
        ScriptedModel model = new ScriptedModel(i -> i < 5 ? code("t" + i, "step " + i) : answer("ok", "done"));
        TaskResponse r = run(model);
        assertThat(r.getStatus()).isEqualTo(TaskStatus.COMPLETED);
        assertThat(r.getDecision()).isEqualTo(Decision.CODE);
    }

    @Test
    void safetyRefusalAfterExecutionsIsRefused() throws Exception {
        ModelReply refusal = new ModelReply(ModelReply.Stop.REFUSAL, List.of(), null, "cyber: explanation");
        TaskResponse r = run(ScriptedModel.of(code("t1", "x"), refusal));
        assertThat(r.getStatus()).isEqualTo(TaskStatus.REFUSED);
        assertThat(r.getDecision()).isEqualTo(Decision.REFUSED);
        assertThat(r.getReason()).contains("Model safety refusal", "cyber");
        assertThat(r.getTrace()).hasSize(1);
    }

    @Test
    void malformedFinalAnswerIsModelError() throws Exception {
        TaskResponse r = run(ScriptedModel.of(ModelReply.text("The answer is 42.")));
        assertThat(r.getStatus()).isEqualTo(TaskStatus.MODEL_ERROR);
        assertThat(r.getReason()).contains("did not match");
    }

    @Test
    void runningOutOfTokensIsModelError() throws Exception {
        TaskResponse r =
                run(ScriptedModel.of(new ModelReply(ModelReply.Stop.MAX_TOKENS, List.of(), "{\"answer\":\"cut", null)));
        assertThat(r.getStatus()).isEqualTo(TaskStatus.MODEL_ERROR);
        assertThat(r.getReason()).contains("output tokens");
    }

    @Test
    void toolCallCutOffByTheTokenLimitDoesNotRun() throws Exception {
        ModelReply cut = new ModelReply(
                ModelReply.Stop.MAX_TOKENS,
                List.of(new ToolCall("t1", AgentModel.EXECUTE_CODE, Map.of("code", "print(1)"))),
                null,
                null);
        TaskResponse r = run(ScriptedModel.of(cut));
        assertThat(r.getStatus()).isEqualTo(TaskStatus.MODEL_ERROR);
        assertThat(r.getTrace()).isEmpty();
        verify(sandbox, never()).run(anyString());
    }

    @Test
    void unknownToolGetsAToolErrorAndNothingRuns() throws Exception {
        ScriptedModel model = ScriptedModel.of(
                ModelReply.toolUse(new ToolCall("x", "run_shell", Map.of("cmd", "ls"))), answer("sorry", "no shell"));
        TaskResponse r = run(model);
        assertThat(r.getStatus()).isEqualTo(TaskStatus.COMPLETED);
        assertThat(r.getDecision()).isEqualTo(Decision.DIRECT);
        assertThat(r.getTrace().getFirst().getError()).contains("Unknown tool 'run_shell'");
        assertThat(model.received.get(1).getFirst().isError()).isTrue();
        verify(sandbox, never()).run(anyString());
    }

    @Test
    void executeCodeWithoutCodeGetsAToolErrorAndNothingRuns() throws Exception {
        ScriptedModel model = ScriptedModel.of(
                ModelReply.toolUse(new ToolCall("t1", AgentModel.EXECUTE_CODE, Map.of())), answer("sorry", "no code"));
        TaskResponse r = run(model);
        assertThat(r.getStatus()).isEqualTo(TaskStatus.COMPLETED);
        assertThat(r.getTrace().getFirst().getError()).isEqualTo("Missing argument 'code'.");
        assertThat(model.received.get(1).getFirst().isError()).isTrue();
        verify(sandbox, never()).run(anyString());
    }

    @Test
    void refusalWithABlankReasonStillExplainsItself() throws Exception {
        TaskResponse r =
                run(ScriptedModel.of(ModelReply.toolUse(new ToolCall("r", AgentModel.REFUSE, Map.of("reason", " ")))));
        assertThat(r.getStatus()).isEqualTo(TaskStatus.REFUSED);
        assertThat(r.getReason()).isEqualTo("The agent declined the task.");
    }

    @Test
    void unavailableSandboxIsAToolErrorNotACrash() throws Exception {
        when(sandbox.run(anyString())).thenThrow(new UnavailableException("runtime missing"));
        ScriptedModel model = ScriptedModel.of(code("t1", "print(1)"), answer("could not run", "sandbox down"));
        TaskResponse r = run(model);
        assertThat(r.getStatus()).isEqualTo(TaskStatus.COMPLETED);
        assertThat(r.getTrace().getFirst().getError()).isEqualTo("runtime missing");
        assertThat(model.received.get(1).getFirst().content()).contains("Tool error: runtime missing");
    }

    @Test
    void slowModelHitsTheDeadlineWithTheTraceSoFar() throws Exception {
        ScriptedModel model = new ScriptedModel(i -> {
            if (i == 2) {
                try {
                    Thread.sleep(10_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return code("t" + i, "step " + i);
        });
        long start = System.nanoTime();
        TaskResponse r = service(model, Duration.ofMillis(500)).run("task");
        assertThat(r.getStatus()).isEqualTo(TaskStatus.DEADLINE_EXCEEDED);
        assertThat(r.getDecision()).isEqualTo(Decision.CODE);
        assertThat(r.getTrace()).hasSize(1);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(3));
    }

    static ExecutionResult ok(String stdout) {
        return new ExecutionResult(ExecutionStatus.OK, stdout, "", 10L, false).exitCode(0);
    }
}
