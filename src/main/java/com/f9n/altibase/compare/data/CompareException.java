package com.f9n.altibase.compare.data;

/** A failure while streaming rows; it ends the comparison of one table, not the whole run. */
public class CompareException extends RuntimeException {

    public CompareException(String message) {
        super(message);
    }

    public CompareException(String message, Throwable cause) {
        super(message, cause);
    }
}
