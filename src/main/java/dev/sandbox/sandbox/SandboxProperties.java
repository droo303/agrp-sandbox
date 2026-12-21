package dev.sandbox.sandbox;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Sandbox limits and container settings, bound from {@code sandbox.*} in application.yaml. */
@ConfigurationProperties("sandbox")
public record SandboxProperties(
        String runtime,
        String image,
        String instance,
        Duration timeout,
        String memory,
        String cpus,
        int pidsLimit,
        String tmpfsSize,
        int outputLimitBytes,
        int codeLimitBytes,
        int maxConcurrent,
        Duration queueTimeout,
        Duration recheckAfter) {

    /** Label key that marks containers created by this app. */
    public static final String INSTANCE_LABEL = "agent-sandbox.instance";
}
