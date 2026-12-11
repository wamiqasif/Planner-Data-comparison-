package com.vr.portfolioplanner.config;

/**
 * API-1 authentication could not be set up. Thrown instead of continuing without a token, so a
 * credential/login problem is reported as exactly that — never as a misleading downstream 401 or
 * business mismatch. The message names the failing step and HTTP status only; it never contains
 * credentials, tokens or response bodies.
 */
public final class AuthenticationSetupException extends RuntimeException {

    /** Which step of the login → token → Authorization flow failed. */
    public enum Step {
        CREDENTIALS_MISSING, LOGIN_FAILED, LOGIN_TOKEN_MISSING, TOKEN_CREATE_FAILED, ACCESS_TOKEN_MISSING
    }

    private final Step step;

    public AuthenticationSetupException(Step step, String message) {
        super("API-1 authentication setup failed at " + step + ": " + message);
        this.step = step;
    }

    public AuthenticationSetupException(Step step, String message, Throwable cause) {
        super("API-1 authentication setup failed at " + step + ": " + message, cause);
        this.step = step;
    }

    public Step getStep() { return step; }
}
