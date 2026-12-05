package com.zhishu.support.common.exception;

import com.zhishu.support.auth.exception.AuthException;
import com.zhishu.support.auth.exception.AuthRateLimitException;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.MessageSourceResolvable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * 统一错误响应：所有异常以 application/problem+json 返回。
 * 框架内置异常（含 ResponseStatusException）由父类按原状态码处理，这里只统一格式。
 */
@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(AuthException.class)
    public ResponseEntity<Object> handleAuthException(AuthException ex, WebRequest request) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(ex.status(), ex.getMessage());
        problem.setProperty("code", ex.errorCode());
        HttpHeaders headers = new HttpHeaders();
        if (ex instanceof AuthRateLimitException rateLimit) {
            headers.set(HttpHeaders.RETRY_AFTER, Long.toString(rateLimit.retryAfterSeconds()));
        }
        return handleExceptionInternal(ex, problem, headers, ex.status(), request);
    }

    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException ex,
                                                                   HttpHeaders headers,
                                                                   HttpStatusCode status,
                                                                   WebRequest request) {
        String detail = ex.getAllErrors().stream()
                .map(MessageSourceResolvable::getDefaultMessage)
                .filter(Objects::nonNull)
                .distinct()
                .collect(Collectors.joining("; "));
        ProblemDetail problemDetail = ProblemDetail.forStatusAndDetail(status,
                detail.isBlank() ? "请求参数校验失败" : detail);
        // 参数级错误列表：只暴露字段路径（列表/嵌套字段保留框架给出的完整路径）和提示，不含提交的原值
        List<Map<String, String>> errors = ex.getBindingResult().getFieldErrors().stream()
                .map(error -> {
                    Map<String, String> item = new LinkedHashMap<>();
                    item.put("field", error.getField());
                    item.put("message", Objects.requireNonNullElse(error.getDefaultMessage(), ""));
                    return item;
                })
                .toList();
        problemDetail.setProperty("errors", errors);
        return handleExceptionInternal(ex, problemDetail, headers, status, request);
    }

    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception ex,
                                                             Object body,
                                                             HttpHeaders headers,
                                                             HttpStatusCode statusCode,
                                                             WebRequest request) {
        ProblemDetail problemDetail;
        if (body instanceof ProblemDetail existing) {
            problemDetail = existing;
        } else if (ex instanceof ResponseStatusException statusException) {
            // 框架为 ErrorResponseException 传入 null，保留调用方在 ProblemDetail 上添加的安全字段。
            problemDetail = statusException.getBody();
        } else if (statusCode.is5xxServerError()) {
            problemDetail = ProblemDetail.forStatusAndDetail(statusCode, "服务器内部错误");
        } else {
            problemDetail = ProblemDetail.forStatusAndDetail(statusCode,
                    ex.getMessage() != null ? ex.getMessage() : statusCode.toString());
        }
        // ResponseStatusException 的 message 带状态码前缀（如 401 UNAUTHORIZED "..."），detail 只保留原因本身
        if (ex instanceof ResponseStatusException statusException && statusException.getReason() != null) {
            problemDetail.setDetail(statusException.getReason());
        }
        if (problemDetail.getInstance() == null && request instanceof ServletWebRequest servletWebRequest) {
            HttpServletRequest servletRequest = servletWebRequest.getRequest();
            problemDetail.setInstance(URI.create(servletRequest.getRequestURI()));
        }
        if (problemDetail.getTitle() == null) {
            problemDetail.setTitle(HttpStatus.valueOf(statusCode.value()).getReasonPhrase());
        }
        // 父类传入的 headers 可能是只读的（如 ResponseStatusException.getHeaders()），写入前转为可写副本
        HttpHeaders responseHeaders = HttpHeaders.copyOf(headers);
        if (request instanceof ServletWebRequest servletWebRequest
                && servletWebRequest.getRequest().getRequestURI().startsWith("/api/auth/")) {
            responseHeaders.setCacheControl("no-store");
            responseHeaders.setPragma("no-cache");
        }
        if (statusCode.value() == HttpStatus.UNAUTHORIZED.value()) {
            responseHeaders.set(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
        }
        return ResponseEntity.status(statusCode)
                .headers(responseHeaders)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problemDetail);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Object> handleUnexpected(Exception ex, WebRequest request) {
        if (request instanceof ServletWebRequest servletWebRequest
                && servletWebRequest.getRequest().getRequestURI().startsWith("/api/auth/")) {
            log.warn("认证请求内部失败，异常类型={}", ex.getClass().getSimpleName());
            ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE,
                    "认证服务暂不可用，请稍后重试");
            problem.setProperty("code", "AUTH_TEMPORARY_FAILURE");
            return handleExceptionInternal(ex, problem, new HttpHeaders(),
                    HttpStatus.SERVICE_UNAVAILABLE, request);
        }
        log.error("未处理的服务器异常", ex);
        return handleExceptionInternal(ex, null, new HttpHeaders(), HttpStatus.INTERNAL_SERVER_ERROR, request);
    }
}
