package com.dataease.migration.operations.core;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.BindException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.Map;
import java.util.UUID;

@RestControllerAdvice
public final class OperationsErrors {
    private final PlatformLogs logs;

    public OperationsErrors(PlatformLogs logs) {
        this.logs = logs;
    }

    @ExceptionHandler(OperationsApiException.class)
    public ResponseEntity<?> operations(OperationsApiException exception, HttpServletRequest request) {
        if (exception.diagnostic() != null && !exception.loggedReference().isBlank())
            return ResponseEntity.status(exception.status()).body(Map.of("message", exception.getMessage(),
                    "diagnostic", exception.diagnostic().view(exception.loggedReference())));
        if (exception.diagnostic() != null)
            return diagnosed(exception.status(), exception.getMessage(), exception.diagnostic(), exception, request);
        return ResponseEntity.status(exception.status())
                .body(Map.of("message", exception.getMessage()));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, String>> status(ResponseStatusException exception) {
        String message =
                exception.getStatusCode().is5xxServerError()
                        ? "服务暂时不可用，请查看运维日志"
                        : exception.getReason() == null ? "请求未完成" : exception.getReason();
        return ResponseEntity.status(exception.getStatusCode()).body(Map.of("message", message));
    }

    @ExceptionHandler({
        MethodArgumentNotValidException.class,
        BindException.class,
        HttpMessageNotReadableException.class
    })
    public ResponseEntity<Map<String, String>> validation(Exception exception) {
        return ResponseEntity.badRequest().body(Map.of("message", "请求参数不完整或格式不正确"));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> argument(IllegalArgumentException exception) {
        return ResponseEntity.badRequest().body(Map.of("message", "请求参数无效"));
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<Map<String, String>> notFound(NoResourceFoundException exception) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "接口不存在"));
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Map<String, String>> method(
            HttpRequestMethodNotSupportedException exception) {
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
                .body(Map.of("message", "此接口不支持该请求方法"));
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<Map<String, String>> contentType(
            HttpMediaTypeNotSupportedException exception) {
        return ResponseEntity.status(HttpStatus.UNSUPPORTED_MEDIA_TYPE)
                .body(Map.of("message", "请使用支持的请求内容类型"));
    }

    @ExceptionHandler({MultipartException.class, MissingServletRequestPartException.class})
    public ResponseEntity<Map<String, Object>> upload(Exception exception, HttpServletRequest request) {
        HttpStatus status = HttpStatus.BAD_REQUEST;
        OperationDiagnostic diagnostic;
        if (exception instanceof MaxUploadSizeExceededException) {
            status = HttpStatus.PAYLOAD_TOO_LARGE;
            diagnostic = new OperationDiagnostic("接收上传文件", "上传请求超过运维中心的大小限制。",
                    "请核对文件大小和运维中心的 OPERATIONS_UPLOAD_LIMIT 设置。", "HTTP 413");
        } else if (exception instanceof MissingServletRequestPartException) {
            diagnostic = new OperationDiagnostic("接收上传文件", "上传请求缺少必要的表单项。",
                    "请重新选择文件并提交。", "");
        } else {
            diagnostic = new OperationDiagnostic("接收上传文件", "未能完整读取上传请求。",
                    "请确认文件已下载完成，上传期间未被修改。若重试仍失败，请检查网络连接和服务器临时空间。", "");
        }
        return diagnosed(status, diagnostic.summary(), diagnostic, exception, request);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> internal(
            Exception exception, HttpServletRequest request) {
        var diagnostic = OperationDiagnostic.find(exception);
        if (diagnostic == null) diagnostic = OperationDiagnostic.unexpected("处理运维请求");
        return diagnosed(HttpStatus.INTERNAL_SERVER_ERROR, diagnostic.summary(), diagnostic, exception, request);
    }

    private ResponseEntity<Map<String, Object>> diagnosed(HttpStatus status, String message,
            OperationDiagnostic diagnostic, Exception exception, HttpServletRequest request) {
        String reference = UUID.randomUUID().toString();
        boolean serverFailure = status.is5xxServerError();
        if (serverFailure) {
            Object route = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
            logs.publishFailure("接口请求", request.getMethod() + " " + (route == null ? "" : route)
                    + " · HTTP " + status.value() + " · " + diagnostic.retainedMessage(), reference, exception);
        } else {
            logs.publish(PlatformLogs.Level.WARN, "接口请求", diagnostic.retainedMessage(), reference);
        }
        return ResponseEntity.status(status).body(Map.of("message", message,
                "diagnostic", diagnostic.view(reference)));
    }
}
