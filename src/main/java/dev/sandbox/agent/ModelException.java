package dev.sandbox.agent;

/** The model API failed: network, auth, rate limit, server error. */
public class ModelException extends Exception {

    public ModelException(String message, Throwable cause) {
        super(message, cause);
    }
}
