package dev.sandbox.sandbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The container CLI never gets the app's secrets in its environment. */
class CliEnvironmentTest {

    @Test
    void onlyAllowlistedVariablesReachTheCli() {
        Map<String, String> env = new HashMap<>(Map.of(
                "ANTHROPIC_API_KEY", "sk-ant-secret",
                "AWS_SECRET_ACCESS_KEY", "secret",
                "DATABASE_PASSWORD", "secret",
                "PATH", "/usr/bin",
                "HOME", "/home/app",
                "XDG_RUNTIME_DIR", "/run/user/1000"));

        ContainerRuntime.restrictEnvironment(env);

        assertThat(env).containsOnlyKeys("PATH", "HOME", "XDG_RUNTIME_DIR");
    }

    @Test
    void processBuilderUsesTheRestrictedEnvironment() {
        ContainerRuntime runtime = new ContainerRuntime(SandboxIntegrationTest.props("podman", 4));
        Map<String, String> env =
                runtime.processBuilder(List.of("podman", "version")).environment();
        assertThat(env.keySet()).isSubsetOf(ContainerRuntime.CLI_ENVIRONMENT);
    }
}
