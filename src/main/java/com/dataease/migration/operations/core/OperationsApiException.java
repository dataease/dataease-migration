package com.dataease.migration.operations.core;

import org.springframework.http.HttpStatus;

public final class OperationsApiException extends RuntimeException {
    private final HttpStatus status;
    private final OperationDiagnostic diagnostic;

    public OperationsApiException(HttpStatus status, String message) {
        this(status, message, null);
    }

    public OperationsApiException(HttpStatus status, String message, OperationDiagnostic diagnostic) {
        super(message);
        this.status = status;
        this.diagnostic = diagnostic;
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
