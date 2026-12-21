package dev.sandbox.agent;

import dev.sandbox.api.model.Decision;
import dev.sandbox.api.model.ModelCall;
import dev.sandbox.api.model.TaskResponse;
import dev.sandbox.api.model.TaskStatus;
import dev.sandbox.api.model.TraceStep;
import java.util.ArrayList;
import java.util.List;

/**
 * A task's state so far, shared by the loop's thread and the request thread: a task stopped at
 * the deadline still returns its decision and trace. The first {@link #end} wins, so the loop's
 * thread (still stopping) can no longer change a result the deadline already returned.
 */
final class TaskProgress {

    private final String model;
    private final List<TraceStep> trace = new ArrayList<>();
    private final List<ModelCall> modelCalls = new ArrayList<>();
    private Decision decision;
    private TaskResponse result;

    TaskProgress(String model) {
        this.model = model;
    }

    synchronized void addTrace(TraceStep step) {
        if (result == null) {
            trace.add(step);
        }
    }

    synchronized void addModelCall(ModelCall call) {
        if (result == null) {
            modelCalls.add(call);
        }
    }

    synchronized void decideCode() {
        if (result == null) {
            decision = Decision.CODE;
        }
    }

    synchronized Decision decision() {
        return decision;
    }

    synchronized TaskResponse end(TaskStatus status, Decision decision, String answer, String reason) {
        if (result == null) {
            result = new TaskResponse(status, model, reason, List.copyOf(trace))
                    .decision(decision)
                    .answer(answer)
                    .modelCalls(List.copyOf(modelCalls));
        }
        return result;
    }
}
