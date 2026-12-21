package dev.sandbox.sandbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

/** Test helper: builds a ready sandbox from outside the package. */
public final class SandboxReadinessAccess {

    private SandboxReadinessAccess() {}

    public static SandboxProperties props(String instance) {
        return new SandboxProperties(
                "podman",
                "docker.io/library/python:3.12-slim",
                instance,
                Duration.ofSeconds(10),
                "256m",
                "0.5",
                64,
                "16m",
                65536,
                20480,
                4,
                Duration.ofSeconds(30),
                Duration.ofSeconds(10));
    }

    public static SandboxService readySandbox(SandboxProperties props, ContainerRuntime runtime) {
        SandboxReadiness readiness = new SandboxReadiness(runtime, props);
        readiness.prepare();
        return new SandboxService(props, runtime, readiness);
    }

    /** Asks Podman directly and fails when it cannot answer: no answer must not look like no containers. */
    public static List<String> containers(String instance) throws IOException, InterruptedException {
        Process p = new ProcessBuilder(
                        "podman",
                        "ps",
                        "--all",
                        "--format",
                        "{{.Names}}",
                        "--filter",
                        "label=" + SandboxProperties.INSTANCE_LABEL + "=" + instance)
                .redirectErrorStream(true)
                .start();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor()).as("podman ps: %s", output).isZero();
        return output.lines().toList();
    }
}
