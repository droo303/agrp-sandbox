package dev.sandbox.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Through the HTTP layer without an API key: generated interfaces, the real
 * sandbox, and the agent switched off. The key is blanked so the test never calls the real model.
 */
@EnabledIf("dev.sandbox.ContainerRuntimeCheck#podmanAvailable")
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"ANTHROPIC_API_KEY=", "sandbox.instance=test-web"})
class EndToEndTest {

    @LocalServerPort
    int port;

    final HttpClient http = HttpClient.newHttpClient();
    final JsonMapper json = JsonMapper.builder().build();

    @BeforeEach
    void waitForSandbox() throws Exception {
        for (int i = 0; i < 120 && post("/executions", "{\"code\":\"pass\"}").statusCode() == 503; i++) {
            Thread.sleep(500);
        }
    }

    @Test
    void executionEndpointRunsCode() throws Exception {
        HttpResponse<String> r = post("/executions", "{\"code\":\"print(6*7)\"}");
        assertThat(r.statusCode()).isEqualTo(200);
        JsonNode body = json.readTree(r.body());
        assertThat(body.get("status").asText()).isEqualTo("OK");
        assertThat(body.get("stdout").asText()).isEqualTo("42\n");
    }

    @Test
    void statusSaysSandboxReadyAndAgentOff() throws Exception {
        HttpResponse<String> r = http.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/status"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(r.statusCode()).isEqualTo(200);
        JsonNode body = json.readTree(r.body());
        assertThat(body.get("sandbox").get("state").asText()).isEqualTo("READY");
        assertThat(body.get("sandbox").get("limits").get("timeoutSeconds").asInt())
                .isEqualTo(10);
        assertThat(body.get("agent").get("enabled").asBoolean()).isFalse();
    }

    @Test
    void withoutAKeyTheAgentIsOffButTheSandboxWorks() throws Exception {
        HttpResponse<String> r = post("/tasks", "{\"prompt\":\"How many primes are below 100?\"}");
        assertThat(r.statusCode()).isEqualTo(503);
        assertThat(json.readTree(r.body()).get("message").asText()).contains("ANTHROPIC_API_KEY");
        assertThat(post("/executions", "{\"code\":\"print(1)\"}").statusCode()).isEqualTo(200);
    }

    HttpResponse<String> post(String path, String body) throws Exception {
        return http.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
