package dev.sandbox.agent;

import com.anthropic.client.AnthropicClientAsync;
import com.anthropic.client.okhttp.AnthropicOkHttpClientAsync;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;

/**
 * Creates the Claude model when ANTHROPIC_API_KEY is set. Without a key there is no model:
 * {@code POST /tasks} answers 503, while the sandbox keeps working on its own.
 * The key is read from the environment only, never logged, and never passed to the sandbox.
 */
@Configuration
public class AgentConfig {

    private static final Logger log = LoggerFactory.getLogger(AgentConfig.class);

    @Bean
    @ConditionalOnExpression("!'${ANTHROPIC_API_KEY:}'.isBlank()")
    AgentModel claudeModel(@Value("${ANTHROPIC_API_KEY}") String key, AgentProperties props) {
        AnthropicClientAsync client = AnthropicOkHttpClientAsync.builder()
                .apiKey(key)
                .timeout(props.deadline())
                .maxRetries(2)
                .build();
        log.info("Agent uses Claude model {}.", props.model());
        return new ClaudeModel(params -> client.messages().create(params), props.model(), props.maxTokens());
    }

    @EventListener(ApplicationReadyEvent.class)
    void reportMissingKey(ApplicationReadyEvent event) {
        if (event.getApplicationContext().getBeanProvider(AgentModel.class).getIfAvailable() == null) {
            log.warn("No ANTHROPIC_API_KEY set: the agent (POST /tasks) is off. The sandbox (POST /executions) works.");
        }
    }
}
