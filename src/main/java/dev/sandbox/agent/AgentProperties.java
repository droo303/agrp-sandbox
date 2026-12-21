package dev.sandbox.agent;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Agent settings, bound from {@code agent.*} in application.yaml. */
@ConfigurationProperties("agent")
public record AgentProperties(String model, int maxIterations, Duration deadline, long maxTokens) {}
