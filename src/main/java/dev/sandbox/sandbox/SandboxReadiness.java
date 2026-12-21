package dev.sandbox.sandbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Prepares the sandbox in the background, so the app starts even without a container runtime:
 * checks the runtime, removes leftover containers of this instance and pulls the image, so the
 * first run does not spend its timeout on a download.
 */
@Component
public class SandboxReadiness {

    private static final Logger log = LoggerFactory.getLogger(SandboxReadiness.class);

    public enum State {
        STARTING,
        READY,
        UNAVAILABLE
    }

    private final ContainerRuntime runtime;
    private final SandboxProperties props;
    private volatile State state = State.STARTING;
    private volatile String problem = "The sandbox is starting up.";
    private volatile long checkedAt;

    public SandboxReadiness(ContainerRuntime runtime, SandboxProperties props) {
        this.runtime = runtime;
        this.props = props;
    }

    public State state() {
        return state;
    }

    public String message() {
        return state == State.READY ? "Ready to run code." : problem;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void prepareInBackground() {
        Thread.ofVirtual().name("sandbox-prepare").start(this::prepare);
    }

    void prepare() {
        check(true);
    }

    /** Leftovers are removed only at startup: later, a labelled container may be a run in progress. */
    private synchronized void check(boolean removeLeftovers) {
        checkedAt = System.currentTimeMillis();
        if (!runtime.isAvailable()) {
            fail(unreachable());
            return;
        }
        if (removeLeftovers) {
            for (String name : runtime.labelledContainers()) {
                log.info("Removing leftover sandbox container {}", name);
                runtime.forceRemove(name);
            }
        }
        if (!runtime.imageExists()) {
            problem = "The sandbox image " + props.image() + " is being pulled. Try again shortly.";
            String error = runtime.pullImage();
            if (error != null) {
                fail(error);
                return;
            }
        }
        state = State.READY;
        log.info("Sandbox ready: runtime={}, image={}, instance={}", props.runtime(), props.image(), props.instance());
    }

    /** Called when a run could not start: throws when the runtime or its image is gone. */
    synchronized void confirmReady() {
        String broken = !runtime.isAvailable()
                ? unreachable()
                : !runtime.imageExists() ? "The sandbox image " + props.image() + " is not available." : null;
        if (broken != null) {
            checkedAt = System.currentTimeMillis();
            fail(broken);
            throw new UnavailableException(broken);
        }
    }

    private String unreachable() {
        return "Container runtime '" + props.runtime() + "' is not installed or not reachable.";
    }

    private void fail(String message) {
        state = State.UNAVAILABLE;
        problem = message;
        log.warn("Sandbox unavailable: {}", message);
    }

    /** Throws when the sandbox cannot run code; re-checks a failed runtime now and then. */
    void requireReady() {
        if (state == State.UNAVAILABLE
                && System.currentTimeMillis() - checkedAt > props.recheckAfter().toMillis()) {
            check(false);
        }
        if (state != State.READY) {
            throw new UnavailableException(problem);
        }
    }
}
