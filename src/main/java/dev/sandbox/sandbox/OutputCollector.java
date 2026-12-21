package dev.sandbox.sandbox;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Reads stdout and stderr of one run at the same time, sharing one byte budget.
 * When the budget is used up it keeps what fits, marks the run as over the limit
 * and calls {@code onExceeded} (which kills the process). Reading both streams
 * concurrently avoids the classic deadlock where a full pipe blocks the child.
 */
final class OutputCollector {

    private final int limit;
    private final Runnable onExceeded;
    private final ByteArrayOutputStream stdout = new ByteArrayOutputStream();
    private final ByteArrayOutputStream stderr = new ByteArrayOutputStream();
    private int used;
    private boolean exceeded;

    OutputCollector(int limit, Runnable onExceeded) {
        this.limit = limit;
        this.onExceeded = onExceeded;
    }

    Thread drainStdout(InputStream in) {
        return Thread.ofVirtual().start(() -> drain(in, stdout));
    }

    Thread drainStderr(InputStream in) {
        return Thread.ofVirtual().start(() -> drain(in, stderr));
    }

    private void drain(InputStream in, ByteArrayOutputStream target) {
        byte[] buffer = new byte[8192];
        try (in) {
            int n;
            while ((n = in.read(buffer)) != -1) {
                if (!append(target, buffer, n)) {
                    onExceeded.run();
                    return;
                }
            }
        } catch (IOException e) {
            // The process was killed and its pipes closed: keep what we have.
        }
    }

    /** Returns false once the budget is used up. */
    private synchronized boolean append(ByteArrayOutputStream target, byte[] buffer, int n) {
        if (exceeded) {
            return false;
        }
        int room = limit - used;
        int take = Math.min(room, n);
        target.write(buffer, 0, take);
        used += take;
        if (n > room) {
            exceeded = true;
            return false;
        }
        return true;
    }

    synchronized boolean exceeded() {
        return exceeded;
    }

    synchronized String stdout() {
        return stdout.toString(StandardCharsets.UTF_8);
    }

    synchronized String stderr() {
        return stderr.toString(StandardCharsets.UTF_8);
    }
}
