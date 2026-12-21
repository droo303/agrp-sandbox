package dev.sandbox.sandbox;

/** The submitted code is over the size limit. */
public class CodeTooLargeException extends RuntimeException {

    public CodeTooLargeException(int bytes, int limit) {
        super("Code is " + bytes + " bytes; the limit is " + limit + " bytes.");
    }
}
