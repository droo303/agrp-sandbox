package dev.sandbox.sandbox;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Talks to the container CLI ({@code podman} or {@code docker}) through ProcessBuilder.
 * Builds the locked-down {@code run} command and does the housekeeping calls.
 */
@Component
public class ContainerRuntime {

    private static final Logger log = LoggerFactory.getLogger(ContainerRuntime.class);
    private static final Duration ADMIN_TIMEOUT = Duration.ofSeconds(30);

    /**
     * The only variables the container CLI gets from the app's environment: what rootless
     * Podman (or a Docker client) needs to find its storage, config and socket. Everything
     * else, including ANTHROPIC_API_KEY, stays in the app.
     */
    static final Set<String> CLI_ENVIRONMENT = Set.of(
            "PATH",
            "HOME",
            "USER",
            "LOGNAME",
            "LANG",
            "TMPDIR",
            "XDG_RUNTIME_DIR",
            "XDG_CONFIG_HOME",
            "XDG_DATA_HOME",
            "DBUS_SESSION_BUS_ADDRESS",
            "CONTAINER_HOST",
            "CONTAINER_CONNECTION",
            "CONTAINERS_CONF",
            "CONTAINERS_STORAGE_CONF",
            "DOCKER_HOST",
            "DOCKER_CONFIG",
            "DOCKER_CONTEXT");

    private final SandboxProperties props;

    public ContainerRuntime(SandboxProperties props) {
        this.props = props;
    }

    /**
     * The command that runs one piece of code. The code itself is written to stdin
     * ({@code python3 -}), so nothing from the host is mounted into the container.
     */
    List<String> runCommand(String containerName) {
        List<String> cmd = new ArrayList<>(List.of(
                props.runtime(),
                "run",
                "--rm",
                "--interactive",
                "--name",
                containerName,
                "--label",
                SandboxProperties.INSTANCE_LABEL + "=" + props.instance(),
                "--pull=never",
                "--network=none",
                "--read-only",
                // No IPC namespace mounts: removes the writable /dev/shm.
                "--ipc=none",
                "--tmpfs",
                "/tmp:rw,size=" + props.tmpfsSize() + ",mode=1777",
                "--memory=" + props.memory(),
                "--memory-swap=" + props.memory(),
                "--cpus=" + props.cpus(),
                "--pids-limit=" + props.pidsLimit(),
                "--user",
                "65534:65534",
                "--cap-drop=ALL",
                "--security-opt=no-new-privileges",
                "--workdir",
                "/tmp",
                "--env",
                "PYTHONDONTWRITEBYTECODE=1",
                props.image(),
                "python3",
                "-"));
        if (isPodman()) {
            // Podman otherwise adds writable tmpfs mounts on /run and /var/tmp to read-only containers.
            cmd.add(cmd.indexOf("--read-only") + 1, "--read-only-tmpfs=false");
        }
        return cmd;
    }

    private boolean isPodman() {
        return props.runtime().endsWith("podman");
    }

    ProcessBuilder processBuilder(List<String> cmd) {
        ProcessBuilder builder = new ProcessBuilder(cmd);
        restrictEnvironment(builder.environment());
        return builder;
    }

    static void restrictEnvironment(Map<String, String> env) {
        env.keySet().retainAll(CLI_ENVIRONMENT);
    }

    boolean isAvailable() {
        return exec(List.of(props.runtime(), "version")).ok();
    }

    boolean imageExists() {
        return exec(List.of(props.runtime(), "image", "inspect", "--format", "{{.Id}}", props.image()))
                .ok();
    }

    /** Pulls the image; returns an error message, or null on success. */
    String pullImage() {
        log.info("Pulling sandbox image {}", props.image());
        CliResult r = exec(List.of(props.runtime(), "pull", "--quiet", props.image()), Duration.ofMinutes(10));
        return r.ok() ? null : "Image pull failed: " + r.output().strip();
    }

    /**
     * Kills (SIGKILL, no grace period) and removes a container by name. Safe to call when
     * it is already gone. A plain {@code rm --force} would first send SIGTERM and wait 10 s,
     * and Python running as PID 1 ignores SIGTERM.
     */
    void forceRemove(String containerName) {
        exec(List.of(props.runtime(), "kill", "--signal", "KILL", containerName));
        CliResult r = exec(List.of(props.runtime(), "rm", "--force", containerName));
        if (!r.ok() && !r.output().toLowerCase(Locale.ROOT).contains("no such container")) {
            log.warn(
                    "Could not remove container {}: {}",
                    containerName,
                    r.output().strip());
        }
    }

    /** Names of containers carrying this instance's label (leftovers after a crash). */
    List<String> labelledContainers() {
        CliResult r = exec(List.of(
                props.runtime(),
                "ps",
                "--all",
                "--filter",
                "label=" + SandboxProperties.INSTANCE_LABEL + "=" + props.instance(),
                "--format",
                "{{.Names}}"));
        if (!r.ok()) {
            return List.of();
        }
        return r.output().lines().map(String::strip).filter(s -> !s.isEmpty()).toList();
    }

    private CliResult exec(List<String> cmd) {
        return exec(cmd, ADMIN_TIMEOUT);
    }

    private CliResult exec(List<String> cmd, Duration timeout) {
        try {
            Process p = processBuilder(cmd).redirectErrorStream(true).start();
            p.getOutputStream().close();
            // Admin commands print little; reading after exit is fine.
            if (!p.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                p.destroyForcibly();
                return new CliResult(false, "timed out: " + String.join(" ", cmd));
            }
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            return new CliResult(p.exitValue() == 0, out);
        } catch (IOException e) {
            return new CliResult(false, e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new CliResult(false, "interrupted");
        }
    }

    private record CliResult(boolean ok, String output) {}
}
