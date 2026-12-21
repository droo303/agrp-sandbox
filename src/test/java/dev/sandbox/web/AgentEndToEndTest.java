package dev.sandbox.web;

import static org.assertj.core.api.Assertions.assertThat;

import dev.sandbox.agent.AgentModel;
import dev.sandbox.agent.ScriptedModel;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code POST /tasks} through the HTTP layer with a scripted model standing in for Claude
 * and the real sandbox: the agent's code really runs in a container.
 */
@EnabledIf("dev.sandbox.ContainerRuntimeCheck#podmanAvailable")
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"ANTHROPIC_API_KEY=", "sandbox.instance=test-agent-web"})
@Import(AgentEndToEndTest.Model.class)
class AgentEndToEndTest {

    @TestConfiguration
    static class Model {
        /** Asks to count primes below 100, then answers with what the sandbox printed. */
        @Bean
        AgentModel scriptedModel() {
            return new ScriptedModel(i -> i == 1
                    ? ScriptedModel.code("t1", "print(sum(all(n % d for d in range(2, n)) for n in range(2, 100)))")
                    : ScriptedModel.answer("25", "Counted in the sandbox."));
        }
    }

    @LocalServerPort
    int port;

    final HttpClient http = HttpClient.newHttpClient();
    final JsonMapper json = JsonMapper.builder().build();

    @Test
    void agentRunsItsCodeInTheRealSandbox() throws Exception {
        JsonNode body = null;
        for (int i = 0; i < 120; i++) {
            body = json.readTree(post("{\"prompt\":\"How many primes are below 100?\"}"));
            JsonNode step = body.get("trace").get(0);
            if (step.get("result") != null && !step.get("result").isNull()) {
                break;
            }
            Thread.sleep(500); // the sandbox may still be pulling its image
        }
        assertThat(body.get("status").asText()).isEqualTo("COMPLETED");
        assertThat(body.get("decision").asText()).isEqualTo("CODE");
        assertThat(body.get("model").asText()).isEqualTo("scripted-test-model");
        assertThat(body.get("answer").asText()).isEqualTo("25");
        JsonNode result = body.get("trace").get(0).get("result");
        assertThat(result.get("status").asText()).isEqualTo("OK");
        assertThat(result.get("stdout").asText()).isEqualTo("25\n");
    }

    String post(String body) throws Exception {
        return http.send(
                        HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/tasks"))
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString(body))
                                .build(),
                        HttpResponse.BodyHandlers.ofString())
                .body();
    }
}
