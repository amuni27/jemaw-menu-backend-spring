package com.agafari.com.exception;

import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.exception.SdkServiceException;

/** The image storage can't be reached, so nothing was decided about the image (AGF-S2-65). */
public class StorageUnavailableException extends RuntimeException {

    public static final String CODE = "STORAGE_UNAVAILABLE";
    public static final String MESSAGE = "Image storage isn't answering right now. Please try again in a few minutes.";

    public StorageUnavailableException(Exception cause) {
        super(MESSAGE, cause);
    }

    /** No answer in time, no connection, or a storage server error. Any other answer, such as "not found", is about the file. */
    public static boolean isCause(Exception e) {
        return e instanceof SdkClientException || e instanceof SdkServiceException answer && answer.statusCode() >= 500;
    }
}
