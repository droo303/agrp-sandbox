package dev.sandbox.sandbox;

/** The sandbox or the agent cannot serve the request right now (HTTP 503). */
public class UnavailableException extends RuntimeException {

    public UnavailableException(String message) {
        super(message);
    }
}
