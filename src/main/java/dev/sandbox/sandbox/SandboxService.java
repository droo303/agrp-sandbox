package dev.sandbox.sandbox;

import dev.sandbox.api.model.ExecutionResult;
import dev.sandbox.api.model.ExecutionStatus;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Service;

/**
 * Runs untrusted Python code, one fresh container per run. It knows nothing about AI:
 * the agent is just one of its clients. The code is not inspected; the container's limits
 * are what stop it.
 */
@Service
public class SandboxService {

    /** What podman and docker exit with when they fail themselves. */
    private static final int CLI_FAILURE = 125;

    private final SandboxProperties props;
    private final ContainerRuntime runtime;
    private final SandboxReadiness readiness;
    private final Semaphore slots;

    public SandboxService(SandboxProperties props, ContainerRuntime runtime, SandboxReadiness readiness) {
        this.props = props;
        this.runtime = runtime;
        this.readiness = readiness;
        this.slots = new Semaphore(props.maxConcurrent(), true);
    }

    public ExecutionResult run(String code) throws InterruptedException {
        byte[] bytes = code.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > props.codeLimitBytes()) {
            throw new CodeTooLargeException(bytes.length, props.codeLimitBytes());
        }
        readiness.requireReady();
        if (!slots.tryAcquire(props.queueTimeout().toMillis(), TimeUnit.MILLISECONDS)) {
            throw new UnavailableException("All " + props.maxConcurrent() + " sandbox slots stayed busy for "
                    + props.queueTimeout().toSeconds() + " s. Try again later.");
        }
        try {
            return runInContainer(bytes);
        } finally {
            slots.release();
        }
    }

    private ExecutionResult runInContainer(byte[] code) throws InterruptedException {
        String name = "agent-sandbox-" + UUID.randomUUID();
        Process process;
        try {
            process = runtime.processBuilder(runtime.runCommand(name)).start();
        } catch (IOException e) {
            readiness.confirmReady();
            throw new UnavailableException("Container runtime '" + props.runtime() + "' could not be started.");
        }
        long started = System.nanoTime();
        boolean finished = false;
        try {
            // The timeout covers container start + run.
            OutputCollector output = new OutputCollector(props.outputLimitBytes(), process::destroyForcibly);
            Thread stdoutReader = output.drainStdout(process.getInputStream());
            Thread stderrReader = output.drainStderr(process.getErrorStream());
            // Own thread, so a CLI that never reads stdin cannot stall the timer.
            Thread.ofVirtual().start(() -> writeStdin(process, code));
            boolean exited = process.waitFor(props.timeout().toMillis(), TimeUnit.MILLISECONDS);
            long durationMs = (System.nanoTime() - started) / 1_000_000;
            if (!exited || output.exceeded()) {
                kill(process, name);
            }
            finished = true;
            stdoutReader.join(2_000);
            stderrReader.join(2_000);

            ExecutionResult result = new ExecutionResult(
                    ExecutionStatus.OK, output.stdout(), output.stderr(), durationMs, output.exceeded());
            if (!exited) {
                return result.status(ExecutionStatus.TIMEOUT);
            }
            if (output.exceeded()) {
                return result.status(ExecutionStatus.LIMIT_EXCEEDED);
            }
            int exit = process.exitValue();
            if (exit == CLI_FAILURE) {
                // User code can exit with this too, so ask the runtime instead of trusting the code.
                readiness.confirmReady();
            }
            result.exitCode(exit);
            if (exit == 137) {
                result.stderr(result.getStderr() + "\n[sandbox] Process was killed (exit 137), most likely by the "
                        + props.memory() + " memory limit.\n");
            }
            return exit == 0 ? result : result.status(ExecutionStatus.ERROR);
        } finally {
            if (!finished) {
                // Interrupted (task deadline) or failed mid-run: never leave the container running.
                kill(process, name);
            }
        }
    }

    private static void writeStdin(Process process, byte[] code) {
        try (OutputStream stdin = process.getOutputStream()) {
            stdin.write(code);
        } catch (IOException e) {
            // The process ended before reading all input; its exit status tells the rest.
        }
    }

    /** Killing the CLI alone can leave the container running, so remove it too. */
    private void kill(Process process, String name) {
        process.destroyForcibly();
        runtime.forceRemove(name);
    }
}
