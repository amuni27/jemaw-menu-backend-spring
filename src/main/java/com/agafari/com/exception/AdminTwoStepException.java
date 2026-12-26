package com.agafari.com.exception;

import lombok.Getter;
import org.springframework.http.HttpStatus;

/** AGF-S2-69: a refused second step of the Super Admin sign-in. Messages never say more than the admin needs. */
@Getter
public class AdminTwoStepException extends RuntimeException {

    private final HttpStatus status;
    private final String code;

    private AdminTwoStepException(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public static AdminTwoStepException wrongCode() {
        return new AdminTwoStepException(HttpStatus.BAD_REQUEST, "TWO_STEP_CODE_INVALID",
                "That code isn't right, or it was already used. Wait for the next code and try again.");
    }

    /** The first step expired, or the password or the second step changed since. */
    public static AdminTwoStepException signInAgain() {
        return new AdminTwoStepException(HttpStatus.BAD_REQUEST, "TWO_STEP_SIGN_IN_AGAIN", "This sign-in has expired. Enter your password again.");
    }

    /** The server has no usable encryption key; the reason is in its log. */
    public static AdminTwoStepException unavailable() {
        return new AdminTwoStepException(HttpStatus.SERVICE_UNAVAILABLE, "TWO_STEP_UNAVAILABLE",
                "Super Admin sign-in isn't available: two-step sign-in needs attention on the server.");
    }
}
