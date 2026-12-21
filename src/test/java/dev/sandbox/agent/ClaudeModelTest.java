package dev.sandbox.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.anthropic.core.ObjectMappers;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.fasterxml.jackson.databind.JsonNode;
import dev.sandbox.agent.AgentModel.ModelReply;
import dev.sandbox.agent.AgentModel.ToolOutcome;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/**
 * The Claude adapter against recorded API responses: no network, no key.
 * Checks the request we send and how responses map to the loop's types.
 */
class ClaudeModelTest {

    static final String TOOL_USE = """
            {"id":"msg_1","type":"message","role":"assistant","model":"claude-haiku-5-5",
             "content":[{"type":"tool_use","id":"toolu_01","name":"execute_code","input":{"code":"print(2**100)"}}],
             "stop_reason":"tool_use","stop_sequence":null,
             "usage":{"input_tokens":900,"output_tokens":40}}""";

    static final String FINAL = """
            {"id":"msg_2","type":"message","role":"assistant","model":"claude-haiku-5-5",
             "content":[{"type":"text","text":"{\\"answer\\":\\"1267650600228229401496703205376\\",\\"reason\\":\\"Computed in the sandbox.\\"}"}],
             "stop_reason":"end_turn","stop_sequence":null,
             "usage":{"input_tokens":1000,"output_tokens":30}}""";

    static final String REFUSAL = """
            {"id":"msg_3","type":"message","role":"assistant","model":"claude-haiku-5-5",
             "content":[],
             "stop_reason":"refusal","stop_sequence":null,
             "stop_details":{"type":"refusal","category":"cyber","explanation":"Request resembles an attack."},
             "usage":{"input_tokens":100,"output_tokens":0}}""";

    final List<MessageCreateParams> sent = new ArrayList<>();

    ClaudeModel model(String... responses) {
        return new ClaudeModel(
                params -> {
                    sent.add(params);
                    return CompletableFuture.completedFuture(message(responses[sent.size() - 1]));
                },
                "claude-haiku-5-5",
                4096);
    }

    @Test
    void toolUseRoundTrip() throws Exception {
        AgentModel.Session session = model(TOOL_USE, FINAL).start("What is 2**100?");

        ModelReply first = session.next(List.of());
        assertThat(first.stop()).isEqualTo(ModelReply.Stop.OTHER);
        assertThat(first.toolCalls()).singleElement().satisfies(c -> {
            assertThat(c.id()).isEqualTo("toolu_01");
            assertThat(c.name()).isEqualTo("execute_code");
            assertThat(c.stringArg("code")).isEqualTo("print(2**100)");
        });

        ModelReply second = session.next(
                List.of(new ToolOutcome("toolu_01", "status: OK\nstdout:\n1267650600228229401496703205376\n", false)));
        assertThat(second.stop()).isEqualTo(ModelReply.Stop.OTHER);
        assertThat(second.text()).contains("\"answer\":\"1267650600228229401496703205376\"");

        // Second request = prompt, the model's tool_use unchanged, then our tool_result with the same id.
        JsonNode messages = body(sent.get(1)).get("messages");
        assertThat(messages).hasSize(3);
        assertThat(messages.get(0).get("role").asText()).isEqualTo("user");
        assertThat(messages.get(1).get("role").asText()).isEqualTo("assistant");
        assertThat(messages.get(1).get("content").get(0).get("id").asText()).isEqualTo("toolu_01");
        JsonNode result = messages.get(2).get("content").get(0);
        assertThat(result.get("type").asText()).isEqualTo("tool_result");
        assertThat(result.get("tool_use_id").asText()).isEqualTo("toolu_01");
        assertThat(result.get("is_error").asBoolean()).isFalse();
    }

    @Test
    void rawExchangeIsKeptForTheUi() throws Exception {
        AgentModel.Session session = model(TOOL_USE).start("What is 2**100?");
        session.next(List.of());
        String[] raw = session.lastRaw();
        assertThat(raw[0]).contains("\"tools\"", "\"system\"", "What is 2**100?");
        assertThat(raw[1]).contains("\"tool_use\"", "toolu_01");
    }

    @Test
    void requestUsesStrictToolsAndAJsonOutputFormat() throws Exception {
        model(TOOL_USE).start("task").next(List.of());
        JsonNode body = body(sent.getFirst());
        assertThat(body.get("model").asText()).isEqualTo("claude-haiku-5-5");
        assertThat(body.get("tools")).hasSize(2);
        for (JsonNode tool : body.get("tools")) {
            assertThat(tool.get("strict").asBoolean()).isTrue();
            assertThat(tool.get("input_schema").get("additionalProperties").asBoolean())
                    .isFalse();
            String argument = tool.get("input_schema").get("required").get(0).asText();
            assertThat(tool.get("input_schema")
                            .get("properties")
                            .get(argument)
                            .get("type")
                            .asText())
                    .isEqualTo("string");
        }
        JsonNode format = body.get("output_config").get("format");
        assertThat(format.get("type").asText()).isEqualTo("json_schema");
        assertThat(format.get("schema").get("required").toString()).contains("answer", "reason");
        assertThat(body.get("system").toString()).contains("execute_code");
    }

    @Test
    void finalAnswerParsesIntoTheRecord() throws Exception {
        ModelReply reply = model(FINAL).start("task").next(List.of());
        FinalAnswer a =
                tools.jackson.databind.json.JsonMapper.builder().build().readValue(reply.text(), FinalAnswer.class);
        assertThat(a.answer()).isEqualTo("1267650600228229401496703205376");
        assertThat(a.reason()).isEqualTo("Computed in the sandbox.");
    }

    @Test
    void safetyRefusalCarriesCategoryAndExplanation() throws Exception {
        ModelReply reply = model(REFUSAL).start("task").next(List.of());
        assertThat(reply.stop()).isEqualTo(ModelReply.Stop.REFUSAL);
        assertThat(reply.refusalDetail()).contains("cyber", "Request resembles an attack.");
    }

    @Test
    void maxTokensStopIsMapped() throws Exception {
        String cut = TOOL_USE.replace("\"stop_reason\":\"tool_use\"", "\"stop_reason\":\"max_tokens\"");
        ModelReply reply = model(cut).start("task").next(List.of());
        assertThat(reply.stop()).isEqualTo(ModelReply.Stop.MAX_TOKENS);
    }

    @Test
    void apiFailureBecomesModelException() {
        ClaudeModel failing = new ClaudeModel(
                p -> CompletableFuture.failedFuture(new RuntimeException("401 invalid x-api-key")),
                "claude-haiku-5-5",
                4096);
        assertThatThrownBy(() -> failing.start("task").next(List.of()))
                .isInstanceOf(ModelException.class)
                .hasMessageContaining("401");
    }

    @Test
    void apiErrorReasonCarriesTheApisOwnMessage() {
        var error = com.anthropic.errors.RateLimitException.builder()
                .headers(com.anthropic.core.http.Headers.builder()
                        .put("retry-after", "20")
                        .build())
                .body(com.anthropic.core.JsonValue.from(java.util.Map.of(
                        "type",
                        "error",
                        "error",
                        java.util.Map.of(
                                "type", "rate_limit_error",
                                "message", "This request would exceed the rate limit for your organization."))))
                .build();
        assertThat(ClaudeModel.describe(error))
                .isEqualTo(
                        "HTTP 429 rate_limit_error: This request would exceed the rate limit for your organization. (retry after 20 s)");
    }

    static Message message(String json) {
        try {
            return ObjectMappers.jsonMapper().readValue(json, Message.class);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static JsonNode body(MessageCreateParams params) throws Exception {
        return ObjectMappers.jsonMapper().readTree(ObjectMappers.jsonMapper().writeValueAsString(params._body()));
    }
}
