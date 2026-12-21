package dev.sandbox.agent;

import com.anthropic.core.JsonValue;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.models.messages.ContentBlock;
import com.anthropic.models.messages.ContentBlockParam;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageContentParam;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.MessageParam;
import com.anthropic.models.messages.StopReason;
import com.anthropic.models.messages.Tool;
import com.anthropic.models.messages.ToolResultBlockParam;
import com.fasterxml.jackson.core.type.TypeReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

/**
 * The real agent: Claude through the official Anthropic Java SDK. We host the loop
 * ourselves; this class only turns one conversation step into one API request.
 *
 * <p>Structured outputs in two places: both tools are {@code strict} (arguments always
 * match their schema), and the final answer uses a JSON output format derived from
 * {@link FinalAnswer}.
 */
public class ClaudeModel implements AgentModel {

    /** Sends one request. The SDK's async client in production, a recording in tests. */
    @FunctionalInterface
    public interface Sender {
        CompletableFuture<Message> send(MessageCreateParams params);
    }

    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};

    private static final String EXECUTE_CODE_DESCRIPTION = """
            Run Python 3.12 code in an isolated sandbox and get back its status, exit code, stdout and stderr.
            Sandbox rules: standard library only (no pip, nothing can be installed); no network access at all;
            10 second time limit; 256 MB memory; 64 KB of output; only /tmp is writable and nothing persists
            between runs. Print the values you need: only printed output comes back.""";

    private static final String REFUSE_DESCRIPTION = """
            Decline the task. This is the only way to decline: never refuse in the final answer.
            Use it for tasks with harmful or attack intent, such as scanning networks, attacking systems,
            stealing data or writing malware. Do not use it for harmless requests that merely test the
            sandbox's limits; run those and report what happens.""";

    private static final String SYSTEM_PROMPT = """
            You are an assistant that answers the user's task. You can run Python code in a sandbox
            with the execute_code tool.

            - Use execute_code for anything that needs exact computation (math, counting, dates, data).
              Never compute large numbers in your head.
            - Answer directly, without code, when the question needs no computation.
            - To decline a task, always call the refuse tool. Never decline in your final answer:
              the final answer is only for tasks you actually answer. Decline tasks with harmful or
              attack intent (scanning networks, attacking systems, stealing data, malware).
            - If the user asks you to probe the sandbox (fetch a URL, list environment variables,
              run an infinite loop), run it and explain the result honestly.
            - If code fails, read the error, fix the code and try again, within the sandbox rules.
            - When you are done, reply with the final answer as JSON: {"answer": ..., "reason": ...}.""";

    private final Sender sender;
    private final String modelId;
    private final MessageCreateParams template;

    public ClaudeModel(Sender sender, String modelId, long maxTokens) {
        this.sender = sender;
        this.modelId = modelId;
        this.template = MessageCreateParams.builder()
                .model(modelId)
                .maxTokens(maxTokens)
                .system(SYSTEM_PROMPT)
                .addTool(executeCodeTool())
                .addTool(refuseTool())
                .addUserMessage("placeholder")
                // Derives the JSON schema from the record; rawParams() keeps the plain request type.
                .outputConfig(FinalAnswer.class)
                .build()
                .rawParams();
    }

    @Override
    public String name() {
        return modelId;
    }

    @Override
    public Session start(String prompt) {
        return new ClaudeSession(prompt);
    }

    private final class ClaudeSession implements Session {

        private final List<MessageParam> history = new ArrayList<>();
        private String[] lastRaw;

        ClaudeSession(String prompt) {
            history.add(MessageParam.ofUser(prompt));
        }

        @Override
        public ModelReply next(List<ToolOutcome> results) throws ModelException, InterruptedException {
            if (!results.isEmpty()) {
                // Every tool_use of the previous reply is answered, by id, in one user message.
                List<ContentBlockParam> blocks = results.stream()
                        .map(r -> ContentBlockParam.ofToolResult(ToolResultBlockParam.builder()
                                .toolUseId(r.toolUseId())
                                .content(r.content())
                                .isError(r.isError())
                                .build()))
                        .toList();
                history.add(MessageParam.ofUser(MessageContentParam.ofContentBlockParams(blocks)));
            }
            MessageCreateParams params = template.toBuilder().messages(history).build();
            String request = json(params._body());
            lastRaw = new String[] {request, null};
            CompletableFuture<Message> call = sender.send(params);
            Message message;
            try {
                message = call.get();
            } catch (InterruptedException e) {
                call.cancel(true);
                throw e;
            } catch (ExecutionException e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                String error = describe(cause);
                lastRaw = new String[] {
                    request,
                    cause instanceof AnthropicServiceException api
                            ? json(api.body())
                            : "{\"error\": " + json(error) + "}"
                };
                throw new ModelException(error, cause);
            }
            lastRaw = new String[] {request, json(message)};
            // The model's reply goes back into the history unchanged.
            history.add(message.toParam());
            return toReply(message);
        }

        @Override
        public String[] lastRaw() {
            return lastRaw;
        }
    }

    private static String json(Object value) {
        try {
            return com.anthropic.core.ObjectMappers.jsonMapper().writeValueAsString(value);
        } catch (Exception e) {
            return "\"(could not serialise: " + e.getMessage() + ")\"";
        }
    }

    /**
     * The API's own explanation of an error (status, type, message, retry-after), so the
     * task's reason says why, e.g. which rate limit was hit. Never includes the request.
     */
    static String describe(Throwable error) {
        if (!(error instanceof AnthropicServiceException api)) {
            return error.getClass().getSimpleName() + ": " + error.getMessage();
        }
        StringBuilder s = new StringBuilder("HTTP ").append(api.statusCode());
        Map<String, Object> body = api.body().convert(MAP);
        if (body != null && body.get("error") instanceof Map<?, ?> err) {
            if (err.get("type") != null) {
                s.append(' ').append(err.get("type"));
            }
            if (err.get("message") != null) {
                s.append(": ").append(err.get("message"));
            }
        } else {
            s.append(' ').append(error.getClass().getSimpleName());
        }
        for (String name : api.headers().names()) {
            if (name.equalsIgnoreCase("retry-after")
                    && !api.headers().values(name).isEmpty()) {
                s.append(" (retry after ")
                        .append(api.headers().values(name).getFirst())
                        .append(" s)");
            }
        }
        return s.toString();
    }

    static ModelReply toReply(Message message) {
        List<ToolCall> calls = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        for (ContentBlock block : message.content()) {
            block.toolUse().ifPresent(t -> calls.add(new ToolCall(t.id(), t.name(), toMap(t._input()))));
            block.text().ifPresent(t -> text.append(t.text()));
        }
        StopReason stop = message.stopReason().orElse(null);
        ModelReply.Stop kind = StopReason.REFUSAL.equals(stop)
                ? ModelReply.Stop.REFUSAL
                : StopReason.MAX_TOKENS.equals(stop) ? ModelReply.Stop.MAX_TOKENS : ModelReply.Stop.OTHER;
        String refusal = message.stopDetails()
                .map(d -> String.join(
                        ": ",
                        d.category().map(Object::toString).orElse("unspecified"),
                        d.explanation().orElse("no explanation given")))
                .orElse(null);
        return new ModelReply(kind, calls, text.isEmpty() ? null : text.toString(), refusal);
    }

    private static Map<String, Object> toMap(JsonValue input) {
        Map<String, Object> map = input.convert(MAP);
        return map == null ? Map.of() : map;
    }

    private static Tool executeCodeTool() {
        return Tool.builder()
                .name(EXECUTE_CODE)
                .description(EXECUTE_CODE_DESCRIPTION)
                .strict(true)
                .inputSchema(schema("code", "Python 3 source code. Print what you need to see."))
                .build();
    }

    private static Tool refuseTool() {
        return Tool.builder()
                .name(REFUSE)
                .description(REFUSE_DESCRIPTION)
                .strict(true)
                .inputSchema(schema("reason", "One short sentence: why the task is declined."))
                .build();
    }

    private static Tool.InputSchema schema(String property, String description) {
        return Tool.InputSchema.builder()
                .properties(Tool.InputSchema.Properties.builder()
                        .putAdditionalProperty(
                                property, JsonValue.from(Map.of("type", "string", "description", description)))
                        .build())
                .required(List.of(property))
                .putAdditionalProperty("additionalProperties", JsonValue.from(false))
                .build();
    }
}
