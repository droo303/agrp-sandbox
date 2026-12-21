package dev.sandbox.agent;

import dev.sandbox.agent.AgentModel.ModelReply;
import dev.sandbox.agent.AgentModel.ToolCall;
import dev.sandbox.agent.AgentModel.ToolOutcome;
import dev.sandbox.api.model.Decision;
import dev.sandbox.api.model.ExecutionResult;
import dev.sandbox.api.model.ExecutionStatus;
import dev.sandbox.api.model.ModelCall;
import dev.sandbox.api.model.TaskResponse;
import dev.sandbox.api.model.TaskStatus;
import dev.sandbox.api.model.TraceStep;
import dev.sandbox.sandbox.CodeTooLargeException;
import dev.sandbox.sandbox.SandboxService;
import dev.sandbox.sandbox.UnavailableException;
import jakarta.annotation.PreDestroy;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * The agent loop: ask the model, run the tools it asks for, send the results back, repeat.
 * The model is not trusted: every way it can misbehave ends in a defined status.
 *
 * <p>The loop runs in its own thread under the task deadline. When the deadline passes, that
 * thread is interrupted, which cancels the model call and kills any running container.
 */
@Service
public class AgentService {

    private static final Logger log = LoggerFactory.getLogger(AgentService.class);

    private final ObjectProvider<AgentModel> model;
    private final SandboxService sandbox;
    private final ObjectMapper json;
    private final AgentProperties props;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public AgentService(
            ObjectProvider<AgentModel> model, SandboxService sandbox, ObjectMapper json, AgentProperties props) {
        this.model = model;
        this.sandbox = sandbox;
        this.json = json;
        this.props = props;
    }

    public TaskResponse run(String prompt) throws InterruptedException {
        AgentModel model = this.model.getIfAvailable();
        if (model == null) {
            throw new UnavailableException(
                    "The agent needs a Claude API key: start the app with ANTHROPIC_API_KEY set. "
                            + "The sandbox works without one: try POST /executions.");
        }
        TaskProgress progress = new TaskProgress(model.name());
        Future<TaskResponse> task = executor.submit(() -> loop(model.start(prompt), progress));
        try {
            return task.get(props.deadline().toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            TaskResponse result = progress.end(
                    TaskStatus.DEADLINE_EXCEEDED,
                    progress.decision(),
                    null,
                    "Stopped: the task took longer than the " + props.deadline().toSeconds() + " s deadline.");
            task.cancel(true);
            return result;
        } catch (InterruptedException e) {
            task.cancel(true);
            throw e;
        } catch (ExecutionException e) {
            throw new IllegalStateException("Agent loop failed", e.getCause());
        }
    }

    /** Checks each response in a fixed order, the safer outcome first. */
    private TaskResponse loop(AgentModel.Session session, TaskProgress progress) throws InterruptedException {
        int max = props.maxIterations();
        List<ToolOutcome> results = List.of();
        for (int iteration = 1; iteration <= max; iteration++) {
            stopIfCancelled();
            ModelReply reply;
            try {
                reply = session.next(results);
            } catch (ModelException e) {
                log.warn("Model API failed: {}", e.getMessage());
                return progress.end(
                        TaskStatus.MODEL_ERROR, progress.decision(), null, "The model API failed: " + e.getMessage());
            } finally {
                String[] raw = session.lastRaw();
                if (raw != null) {
                    progress.addModelCall(new ModelCall(iteration, raw[0]).response(raw[1]));
                }
            }

            // 1. The model itself declined (stop_reason: refusal).
            if (reply.stop() == ModelReply.Stop.REFUSAL) {
                String detail = reply.refusalDetail() == null ? "" : " (" + reply.refusalDetail() + ")";
                return progress.end(TaskStatus.REFUSED, Decision.REFUSED, null, "Model safety refusal" + detail + ".");
            }
            // 2. The agent called refuse: nothing in this response runs.
            Optional<ToolCall> refuse = reply.toolCalls().stream()
                    .filter(c -> AgentModel.REFUSE.equals(c.name()))
                    .findFirst();
            if (refuse.isPresent()) {
                String reason = refuse.get().stringArg("reason");
                return progress.end(
                        TaskStatus.REFUSED,
                        Decision.REFUSED,
                        null,
                        reason == null || reason.isBlank() ? "The agent declined the task." : reason);
            }
            // 3. Cut off by the token limit: its tool calls may be incomplete, so nothing runs.
            if (reply.stop() == ModelReply.Stop.MAX_TOKENS) {
                return progress.end(
                        TaskStatus.MODEL_ERROR,
                        progress.decision(),
                        null,
                        "The model ran out of output tokens before finishing its response. Nothing from it was run.");
            }
            // 4. No tool calls: the final answer.
            if (reply.toolCalls().isEmpty()) {
                return finish(reply.text(), progress);
            }
            // 5. Tool calls. Asking for execute_code makes the decision CODE, run or not.
            if (reply.toolCalls().stream().anyMatch(c -> AgentModel.EXECUTE_CODE.equals(c.name()))) {
                progress.decideCode();
            }
            if (iteration == max) {
                return progress.end(
                        TaskStatus.ITERATION_LIMIT,
                        progress.decision(),
                        null,
                        "Stopped: the model still asked to run code in its " + max
                                + "th response, the limit. That request was not run.");
            }
            List<ToolOutcome> outcomes = new ArrayList<>();
            for (ToolCall call : reply.toolCalls()) {
                stopIfCancelled();
                outcomes.add(runTool(iteration, call, progress));
            }
            results = outcomes;
        }
        throw new IllegalStateException("unreachable: the last iteration always returns");
    }

    private static void stopIfCancelled() throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("Task cancelled");
        }
    }

    private TaskResponse finish(String text, TaskProgress progress) {
        FinalAnswer answer = null;
        try {
            answer = text == null ? null : json.readValue(text, FinalAnswer.class);
        } catch (RuntimeException e) {
            // Not the expected JSON: handled below.
        }
        if (answer == null || answer.answer() == null || answer.reason() == null) {
            return progress.end(
                    TaskStatus.MODEL_ERROR,
                    progress.decision(),
                    null,
                    "The model's final answer did not match the expected JSON {answer, reason}.");
        }
        Decision decision = progress.decision() == Decision.CODE ? Decision.CODE : Decision.DIRECT;
        return progress.end(TaskStatus.COMPLETED, decision, answer.answer(), answer.reason());
    }

    private ToolOutcome runTool(int iteration, ToolCall call, TaskProgress progress) throws InterruptedException {
        TraceStep step = new TraceStep(iteration, call.name());
        String error;
        if (!AgentModel.EXECUTE_CODE.equals(call.name())) {
            error = "Unknown tool '" + call.name() + "'. Available tools: " + AgentModel.EXECUTE_CODE + ", "
                    + AgentModel.REFUSE + ".";
        } else if (call.stringArg("code") == null || call.stringArg("code").isEmpty()) {
            error = "Missing argument 'code'.";
        } else {
            step.code(call.stringArg("code"));
            try {
                ExecutionResult r = sandbox.run(step.getCode());
                progress.addTrace(step.result(r));
                return new ToolOutcome(call.id(), describe(r), r.getStatus() != ExecutionStatus.OK);
            } catch (CodeTooLargeException | UnavailableException e) {
                error = e.getMessage();
            }
        }
        progress.addTrace(step.error(error));
        return new ToolOutcome(call.id(), "Tool error: " + error, true);
    }

    /** The text the model reads for one run. */
    static String describe(ExecutionResult r) {
        StringBuilder s = new StringBuilder();
        s.append("status: ").append(r.getStatus()).append('\n');
        s.append("exit code: ")
                .append(r.getExitCode() == null ? "none (killed)" : r.getExitCode())
                .append('\n');
        s.append("duration: ").append(r.getDurationMs()).append(" ms\n");
        if (r.getStatus() == ExecutionStatus.TIMEOUT) {
            s.append("The run was killed at the time limit.\n");
        }
        if (Boolean.TRUE.equals(r.getTruncated())) {
            s.append("Output was cut at the output limit and the run was killed.\n");
        }
        s.append("stdout:\n").append(r.getStdout());
        if (!r.getStderr().isEmpty()) {
            s.append("\nstderr:\n").append(r.getStderr());
        }
        return s.toString();
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }
}
