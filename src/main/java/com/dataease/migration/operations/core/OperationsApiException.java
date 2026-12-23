package com.dataease.migration.operations.core;

import org.springframework.http.HttpStatus;

public final class OperationsApiException extends RuntimeException {
    private final HttpStatus status;
    private final OperationDiagnostic diagnostic;
    private final String loggedReference;

    public OperationsApiException(HttpStatus status, String message) {
        this(status, message, null);
    }

    public OperationsApiException(HttpStatus status, String message, OperationDiagnostic diagnostic) {
        this(status, message, diagnostic, "");
    }

    // A workflow may already have recorded the failure together with its task.
    public OperationsApiException(HttpStatus status, String message, OperationDiagnostic diagnostic, String loggedReference) {
        super(message);
        this.loggedReference = loggedReference;
        this.status = status;
        this.diagnostic = diagnostic;
    }

    public String loggedReference() {
        return loggedReference;
    }

    public HttpStatus status() {
        return status;
    }

    public OperationDiagnostic diagnostic() {
        return diagnostic;
    }

    public static OperationsApiException badRequest(String message) {
        return new OperationsApiException(HttpStatus.BAD_REQUEST, message);
    }

    public static OperationsApiException notFound(String message) {
        return new OperationsApiException(HttpStatus.NOT_FOUND, message);
    }

    public static OperationsApiException conflict(String message) {
        return new OperationsApiException(HttpStatus.CONFLICT, message);
    }
}
