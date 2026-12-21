package dev.sandbox.agent;

import java.util.List;
import java.util.Map;

/** The model behind the agent: Claude in the app, a scripted model in tests. */
public interface AgentModel {

    String EXECUTE_CODE = "execute_code";
    String REFUSE = "refuse";

    /** The model id shown with each task, e.g. {@code claude-haiku-5-5}. */
    String name();

    Session start(String prompt);

    /** One task's conversation. The API is stateless, so it keeps the history and resends it each call. */
    interface Session {

        /** Sends the previous reply's tool results (none on the first call) and returns the next reply. */
        ModelReply next(List<ToolOutcome> results) throws ModelException, InterruptedException;

        /** The raw JSON of the last call, {@code [request, response]}, or null. */
        default String[] lastRaw() {
            return null;
        }
    }

    /** One model response, reduced to what the loop needs. */
    record ModelReply(Stop stop, List<ToolCall> toolCalls, String text, String refusalDetail) {

        enum Stop {
            REFUSAL,
            MAX_TOKENS,
            OTHER
        }

        static ModelReply toolUse(ToolCall... calls) {
            return new ModelReply(Stop.OTHER, List.of(calls), null, null);
        }

        static ModelReply text(String text) {
            return new ModelReply(Stop.OTHER, List.of(), text, null);
        }
    }

    /** A tool call the model asked for. The model only asks; the agent decides and runs. */
    record ToolCall(String id, String name, Map<String, Object> input) {

        String stringArg(String key) {
            return input != null && input.get(key) instanceof String s ? s : null;
        }
    }

    /** What goes back to the model for one tool call, as a {@code tool_result}. */
    record ToolOutcome(String toolUseId, String content, boolean isError) {}
}
