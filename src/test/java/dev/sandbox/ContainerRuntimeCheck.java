package dev.sandbox;

import java.util.concurrent.TimeUnit;

/**
 * Sandbox integration tests need a container runtime; without one they are skipped,
 * or fail with {@code -DrequirePodman=true}.
 */
public final class ContainerRuntimeCheck {

    private static Boolean available;

    private ContainerRuntimeCheck() {}

    public static synchronized boolean podmanAvailable() {
        if (Boolean.getBoolean("requirePodman")) {
            return true;
        }
        if (available == null) {
            try {
                Process p = new ProcessBuilder("podman", "version")
                        .redirectErrorStream(true)
                        .start();
                available = p.waitFor(20, TimeUnit.SECONDS) && p.exitValue() == 0;
            } catch (Exception e) {
                available = false;
            }
            if (!available) {
                System.err.println("SKIPPING sandbox integration tests: 'podman' is not installed or not working.");
            }
        }
        return available;
    }
}
