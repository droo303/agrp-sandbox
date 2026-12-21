package dev.sandbox.sandbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.sandbox.api.model.ExecutionResult;
import dev.sandbox.api.model.ExecutionStatus;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The sandbox against a real rootless Podman. Each test checks one claim the README makes.
 * Skipped (with a message) when Podman is not available.
 */
@EnabledIf("dev.sandbox.ContainerRuntimeCheck#podmanAvailable")
class SandboxIntegrationTest {

    static final String INSTANCE = "test";
    static final String WORKING_RUNTIME = "#!/bin/sh\nexec podman \"$@\"\n";

    static SandboxProperties props(String runtime, int maxConcurrent) {
        return props(runtime, maxConcurrent, Duration.ofSeconds(30), Duration.ofSeconds(10));
    }

    static SandboxProperties props(String runtime, int maxConcurrent, Duration queueTimeout, Duration recheckAfter) {
        return new SandboxProperties(
                runtime,
                "docker.io/library/python:3.12-slim",
                INSTANCE,
                Duration.ofSeconds(10),
                "256m",
                "0.5",
                64,
                "16m",
                65536,
                20480,
                maxConcurrent,
                queueTimeout,
                recheckAfter);
    }

    static SandboxService sandbox;
    static ContainerRuntime runtime;

    @BeforeAll
    static void start() {
        SandboxProperties p = props("podman", 4);
        runtime = new ContainerRuntime(p);
        SandboxReadiness readiness = new SandboxReadiness(runtime, p);
        readiness.prepare();
        sandbox = new SandboxService(p, runtime, readiness);
    }

    @AfterEach
    void noContainerLeft() throws Exception {
        // Removal after a kill can finish just after the result is returned.
        for (int i = 0; i < 20 && !SandboxReadinessAccess.containers(INSTANCE).isEmpty(); i++) {
            Thread.sleep(250);
        }
        assertThat(SandboxReadinessAccess.containers(INSTANCE))
                .as("containers left behind")
                .isEmpty();
    }

    @Test
    void printsOutput() throws Exception {
        ExecutionResult r = sandbox.run("print(1+1)");
        assertThat(r.getStatus()).isEqualTo(ExecutionStatus.OK);
        assertThat(r.getStdout()).isEqualTo("2\n");
        assertThat(r.getExitCode()).isZero();
    }

    @Test
    void exceptionIsAnErrorResultWithStderr() throws Exception {
        ExecutionResult r = sandbox.run("raise Exception('boom')");
        assertThat(r.getStatus()).isEqualTo(ExecutionStatus.ERROR);
        assertThat(r.getExitCode()).isEqualTo(1);
        assertThat(r.getStderr()).contains("Exception: boom");
    }

    @Test
    void infiniteLoopTimesOutAndIsKilled() throws Exception {
        ExecutionResult r = sandbox.run("while True: pass");
        assertThat(r.getStatus()).isEqualTo(ExecutionStatus.TIMEOUT);
        assertThat(r.getExitCode()).isNull();
        assertThat(r.getDurationMs()).isBetween(9_000L, 12_000L);
    }

    @Test
    void codeSizeLimitCountsUtf8Bytes() throws Exception {
        assertThat(sandbox.run("#".repeat(20_480)).getStatus()).isEqualTo(ExecutionStatus.OK);
        assertThatThrownBy(() -> sandbox.run("#".repeat(20_481))).isInstanceOf(CodeTooLargeException.class);
        // 10,241 characters, 20,481 bytes.
        assertThatThrownBy(() -> sandbox.run("#" + "é".repeat(10_240))).isInstanceOf(CodeTooLargeException.class);
    }

    @Test
    void hasNoNetwork() throws Exception {
        ExecutionResult r = sandbox.run("""
                import os, socket
                print(sorted(os.listdir('/sys/class/net')))
                try:
                    socket.create_connection(('1.1.1.1', 53), timeout=3)
                    print('CONNECTED')
                except OSError as e:
                    print('blocked', e)
                """);
        assertThat(r.getStdout()).contains("['lo']").contains("blocked").doesNotContain("CONNECTED");
    }

    @Test
    void hostFilesAndEnvironmentAreNotVisible() throws Exception {
        String marker = "sandbox-sentinel-" + UUID.randomUUID();
        Path sentinel = Files.writeString(Files.createTempFile("sentinel", ".txt"), marker);
        try {
            ExecutionResult r = sandbox.run("""
                    import os
                    print(os.path.exists(%s))
                    found = False
                    # Every place a host mount could appear (the image's own /usr is skipped for speed).
                    for top in ['/tmp', '/home', '/root', '/mnt', '/media', '/run', '/var', '/srv', '/opt', '/etc']:
                        for root, dirs, files in os.walk(top, onerror=lambda e: None):
                            for f in files:
                                try:
                                    if %s in open(os.path.join(root, f), errors='ignore').read():
                                        found = True
                                except OSError:
                                    pass
                    print('found' if found else 'not found')
                    print(sorted(os.environ))
                    """.formatted(pyString(sentinel.toString()), pyString(marker)));
            assertThat(r.getStdout()).startsWith("False\nnot found\n");
            // The app's environment (PATH aside) is not passed in: only the image's own variables.
            assertThat(r.getStdout())
                    .doesNotContain("ANTHROPIC")
                    .doesNotContain("JAVA_HOME")
                    .doesNotContain("USER'");
        } finally {
            Files.deleteIfExists(sentinel);
        }
    }

    @Test
    void onlyTmpIsWritable() throws Exception {
        ExecutionResult r = sandbox.run("""
                for p in ['/evil', '/usr/evil', '/run/evil', '/var/tmp/evil', '/dev/shm/evil', '/tmp/ok']:
                    try:
                        open(p, 'w').write('x'); print('wrote', p)
                    except OSError:
                        print('denied', p)
                import os; print('uid', os.getuid())
                """);
        assertThat(r.getStdout())
                .contains(
                        "denied /evil",
                        "denied /usr/evil",
                        "denied /run/evil",
                        "denied /var/tmp/evil",
                        "denied /dev/shm/evil",
                        "wrote /tmp/ok",
                        "uid 65534");
    }

    @Test
    void codeHasNoCapabilitiesAndCannotGainPrivileges() throws Exception {
        ExecutionResult r = sandbox.run("""
                for line in open('/proc/self/status'):
                    if line.startswith(('CapBnd', 'CapEff', 'NoNewPrivs')):
                        print(*line.split())
                """);
        assertThat(r.getStdout().lines())
                .containsExactlyInAnyOrder("CapEff: 0000000000000000", "CapBnd: 0000000000000000", "NoNewPrivs: 1");
    }

    @Test
    void cpuAndTmpSizeAreLimited() throws Exception {
        ExecutionResult r = sandbox.run("""
                quota, period = open('/sys/fs/cgroup/cpu.max').read().split()
                print('cpus', int(quota) / int(period))
                try:
                    with open('/tmp/big', 'wb') as f:
                        f.write(bytes(17 * 1024 * 1024))
                    print('wrote 17 MB')
                except OSError as e:
                    print(e.strerror)
                """);
        assertThat(r.getStdout()).isEqualTo("cpus 0.5\nNo space left on device\n");
    }

    @Test
    void forkBombIsStoppedByThePidLimit() throws Exception {
        ExecutionResult r = sandbox.run("""
                import os, time
                n = 0
                try:
                    while True:
                        if os.fork() == 0:
                            time.sleep(3); os._exit(0)
                        n += 1
                except OSError:
                    print('stopped at', n)
                """);
        assertThat(r.getStdout()).startsWith("stopped at");
        int n = Integer.parseInt(r.getStdout().replaceAll("\\D", ""));
        assertThat(n).isLessThan(64);
    }

    @Test
    void memoryLimitKillsTheRun() throws Exception {
        ExecutionResult r = sandbox.run("x = bytearray(400 * 1024 * 1024)\nprint('allocated')");
        assertThat(r.getStatus()).isEqualTo(ExecutionStatus.ERROR);
        assertThat(r.getExitCode()).isEqualTo(137);
        assertThat(r.getStdout()).doesNotContain("allocated");
    }

    @Test
    void floodingOutputIsCutAndKilled() throws Exception {
        ExecutionResult r = sandbox.run("print('x' * 1_000_000)");
        assertThat(r.getStatus()).isEqualTo(ExecutionStatus.LIMIT_EXCEEDED);
        assertThat(r.getTruncated()).isTrue();
        assertThat(r.getStdout().length() + r.getStderr().length()).isEqualTo(65536);
    }

    @Test
    void fourContainersRunAtOnceAndNeverMore() throws Exception {
        List<Future<ExecutionResult>> runs = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 8; i++) {
                runs.add(pool.submit(
                        () -> sandbox.run("import time; print(time.time()); time.sleep(2); print(time.time())")));
            }
        }
        List<double[]> spans = new ArrayList<>();
        for (Future<ExecutionResult> run : runs) {
            assertThat(run.get().getStatus()).isEqualTo(ExecutionStatus.OK);
            spans.add(run.get()
                    .getStdout()
                    .lines()
                    .mapToDouble(Double::parseDouble)
                    .toArray());
        }
        // The most runs in progress at any run's start.
        long peak = spans.stream()
                .mapToLong(s ->
                        spans.stream().filter(o -> o[0] <= s[0] && s[0] < o[1]).count())
                .max()
                .orElseThrow();
        assertThat(peak).isEqualTo(4);
    }

    @Test
    void stdoutAndStderrShareOneOutputBudget() throws Exception {
        ExecutionResult r = sandbox.run(
                "import sys\nfor _ in range(10):\n    print('o' * 4000)\n    sys.stderr.write('e' * 4000 + '\\n')");
        assertThat(r.getStatus()).isEqualTo(ExecutionStatus.LIMIT_EXCEEDED);
        assertThat(r.getStdout()).isNotEmpty();
        assertThat(r.getStderr()).isNotEmpty();
        assertThat(r.getStdout().length() + r.getStderr().length()).isEqualTo(65536);
    }

    @Test
    void fullQueueAnswersUnavailableAfterTheWait() throws Exception {
        SandboxProperties one = props("podman", 1, Duration.ofMillis(300), Duration.ofSeconds(10));
        SandboxReadiness readiness = new SandboxReadiness(runtime, one);
        readiness.prepare();
        SandboxService single = new SandboxService(one, runtime, readiness);
        Thread busy = Thread.ofVirtual().start(() -> {
            try {
                single.run("import time; time.sleep(3)");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        Thread.sleep(500);
        assertThatThrownBy(() -> single.run("print(1)"))
                .isInstanceOf(UnavailableException.class)
                .hasMessageContaining("slots stayed busy");
        busy.join();
    }

    @Test
    void leftoverContainersAreRemovedOnStartup() throws Exception {
        Process p = new ProcessBuilder(
                        "podman",
                        "run",
                        "-d",
                        "--label",
                        SandboxProperties.INSTANCE_LABEL + "=" + INSTANCE,
                        "docker.io/library/python:3.12-slim",
                        "sleep",
                        "300")
                .start();
        assertThat(p.waitFor()).isZero();
        assertThat(SandboxReadinessAccess.containers(INSTANCE)).hasSize(1);

        SandboxProperties props = props("podman", 4);
        new SandboxReadiness(new ContainerRuntime(props), props).prepare();

        assertThat(SandboxReadinessAccess.containers(INSTANCE)).isEmpty();
    }

    @Test
    void codeCannotFakeARuntimeFailure() throws Exception {
        // Exit 125 + "Error:" is what the container CLI prints for its own failures.
        ExecutionResult r =
                sandbox.run("import sys\nsys.stderr.write('Error: fake runtime failure\\n')\nsys.exit(125)");
        assertThat(r.getStatus()).isEqualTo(ExecutionStatus.ERROR);
        assertThat(r.getExitCode()).isEqualTo(125);
        // The sandbox stays usable for everyone else.
        assertThat(sandbox.run("print('still fine')").getStdout()).isEqualTo("still fine\n");
    }

    @Test
    void missingRuntimeMeansUnavailableNotACrash() {
        SandboxProperties props = props("no-such-runtime-" + UUID.randomUUID(), 4);
        ContainerRuntime missing = new ContainerRuntime(props);
        SandboxReadiness readiness = new SandboxReadiness(missing, props);
        readiness.prepare();
        SandboxService broken = new SandboxService(props, missing, readiness);
        assertThatThrownBy(() -> broken.run("print(1)"))
                .isInstanceOf(UnavailableException.class)
                .hasMessageContaining("not installed or not reachable");
    }

    /** Podman fails completely, loses its images, or is uninstalled. */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "#!/bin/sh\nexit 125\n",
                "#!/bin/sh\ncase $1 in run|image) exit 125;; esac\nexec podman \"$@\"\n",
                "",
            })
    void runtimeThatBreaksAfterStartupIsUnavailableNotAFailedRun(String broken, @TempDir Path dir) throws Exception {
        Path podman = dir.resolve("podman");
        installRuntime(podman, WORKING_RUNTIME);
        SandboxProperties props = props(podman.toString(), 4);
        ContainerRuntime breaking = new ContainerRuntime(props);
        SandboxReadiness readiness = new SandboxReadiness(breaking, props);
        readiness.prepare();
        SandboxService service = new SandboxService(props, breaking, readiness);
        assertThat(service.run("print(1)").getStatus()).isEqualTo(ExecutionStatus.OK);

        if (broken.isEmpty()) {
            Files.delete(podman);
        } else {
            installRuntime(podman, broken);
        }

        assertThatThrownBy(() -> service.run("print(1)")).isInstanceOf(UnavailableException.class);
        assertThat(readiness.state()).isEqualTo(SandboxReadiness.State.UNAVAILABLE);
    }

    @Test
    void sandboxRecoversOnceTheRuntimeIsBack(@TempDir Path dir) throws Exception {
        SandboxService recovering = sandboxWhoseRuntimeAppearsLate(dir, Duration.ofMillis(200));
        Thread.sleep(250);
        assertThat(recovering.run("print('back')").getStdout()).isEqualTo("back\n");
    }

    @Test
    void runtimeIsNotCheckedAgainBeforeTheDelay(@TempDir Path dir) throws Exception {
        SandboxService waiting = sandboxWhoseRuntimeAppearsLate(dir, Duration.ofMinutes(1));
        assertThatThrownBy(() -> waiting.run("print(1)")).isInstanceOf(UnavailableException.class);
    }

    /** Starts without a runtime, then installs a working one. */
    private static SandboxService sandboxWhoseRuntimeAppearsLate(Path dir, Duration recheckAfter) throws Exception {
        Path podman = dir.resolve("podman");
        SandboxProperties props = props(podman.toString(), 4, Duration.ofSeconds(30), recheckAfter);
        SandboxService late = SandboxReadinessAccess.readySandbox(props, new ContainerRuntime(props));
        assertThatThrownBy(() -> late.run("print(1)")).isInstanceOf(UnavailableException.class);
        installRuntime(podman, WORKING_RUNTIME);
        return late;
    }

    private static void installRuntime(Path path, String script) throws Exception {
        Files.writeString(path, script);
        assertThat(path.toFile().setExecutable(true)).isTrue();
    }

    private static String pyString(String s) {
        return "'" + s.replace("\\", "\\\\").replace("'", "\\'") + "'";
    }
}
