package cn.flying.filter.handler;

import cn.flying.common.constant.ErrorPayload;
import cn.flying.common.constant.Result;
import cn.flying.common.constant.ResultEnum;
import cn.flying.common.exception.GeneralException;
import cn.flying.common.exception.RetryableException;
import cn.flying.common.util.Const;
import cn.flying.common.util.ErrorPayloadFactory;
import cn.flying.common.util.SensitiveDataMasker;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.validation.BindException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.context.request.async.AsyncRequestTimeoutException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentConversionNotSupportedException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

import java.io.IOException;
import java.util.stream.Collectors;

/**
 * 全局异常处理器 - 异常分类处理策略
 *
 * <p>异常层级：
 * <ul>
 *   <li>GeneralException → 业务异常（可预期）→ 200 OK（保持统一 Result.code 表达错误）</li>
 *   <li>RetryableException → 可重试异常（暂时性故障）→ 503 SERVICE_UNAVAILABLE</li>
 *   <li>Exception → 系统异常（不可预期）→ 500 INTERNAL_SERVER_ERROR</li>
 * </ul>
 */
@RestControllerAdvice(basePackages = "cn.flying.controller")
@ResponseBody
@Slf4j
public class GlobalExceptionHandler {

    private static final String MDC_OTEL_TRACE_ID = "trace_id";
    private static final String ZERO_OTEL_TRACE_ID = "00000000000000000000000000000000";

    /**
     * 处理缺失必填请求参数（如 @RequestParam 缺失）。
     *
     * @param ex 缺失参数异常
     * @return 400 BAD_REQUEST 的统一错误响应
     */
    @ExceptionHandler(MissingServletRequestParameterException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Result<?> handleMissingServletRequestParameterException(MissingServletRequestParameterException ex) {
        String traceId = currentTraceId();
        String detail = "缺少参数: " + ex.getParameterName();
        log.warn("参数缺失(MissingServletRequestParameterException): detail={}, traceId={}", detail, traceId);
        return Result.error(ResultEnum.PARAM_NOT_COMPLETE, withTrace(detail));
    }

    /** Returns a protocol error for a missing required header without exposing values or exception details. */
    @ExceptionHandler(MissingRequestHeaderException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Result<?> handleMissingRequestHeaderException(MissingRequestHeaderException ex) {
        String headerName = ex.getHeaderName();
        String safeHeaderName = headerName != null && headerName.matches("[A-Za-z0-9_-]{1,128}")
                ? headerName : "unknown";
        String detail = "缺少请求头: " + safeHeaderName;
        log.warn("请求头缺失(MissingRequestHeaderException): detail={}, traceId={}", detail, currentTraceId());
        return Result.error(ResultEnum.PARAM_NOT_COMPLETE, withTrace(detail));
    }

    /**
     * 处理 Multipart 请求中缺失分片参数（如缺少 file part）。
     *
     * @param ex 缺失分片异常
     * @return 400 BAD_REQUEST 的统一错误响应
     */
    @ExceptionHandler(MissingServletRequestPartException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Result<?> handleMissingServletRequestPartException(MissingServletRequestPartException ex) {
        String traceId = currentTraceId();
        String detail = "缺少分片参数: " + ex.getRequestPartName();
        log.warn("参数缺失(MissingServletRequestPartException): detail={}, traceId={}", detail, traceId);
        return Result.error(ResultEnum.PARAM_NOT_COMPLETE, withTrace(detail));
    }

    /**
     * 处理非 multipart/form-data 的分片上传请求（如 Content-Type 不正确导致的 MultipartException）。
     *
     * @param ex multipart 解析异常
     * @return 400 BAD_REQUEST 的统一错误响应
     */
    @ExceptionHandler(MultipartException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Result<?> handleMultipartException(MultipartException ex) {
        String traceId = currentTraceId();
        String detail = "请求必须是 multipart/form-data";
        log.warn("请求格式错误(MultipartException): detail={}, error={}, traceId={}", detail, ex.getMessage(), traceId);
        return Result.error(ResultEnum.PARAM_NOT_COMPLETE, withTrace(detail));
    }

    /**
     * 处理路径参数/请求参数类型不匹配异常（如 chunkNumber=not-a-number）。
     *
     * @param ex 参数类型不匹配异常
     * @return 400 BAD_REQUEST 的统一错误响应
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Result<?> handleMethodArgumentTypeMismatchException(MethodArgumentTypeMismatchException ex) {
        String traceId = currentTraceId();
        String detail = formatTypeMismatchDetail(ex.getName(), ex.getRequiredType(), ex.getValue());
        log.warn("参数类型不匹配(MethodArgumentTypeMismatchException): detail={}, traceId={}",
                SensitiveDataMasker.maskSensitiveFields(detail), traceId);
        return Result.error(ResultEnum.PARAM_IS_INVALID, withTrace(detail));
    }

    /**
     * 处理参数无法转换为目标类型的异常（如类型转换器不支持）。
     *
     * @param ex 参数转换不支持异常
     * @return 400 BAD_REQUEST 的统一错误响应
     */
    @ExceptionHandler(MethodArgumentConversionNotSupportedException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Result<?> handleMethodArgumentConversionNotSupportedException(
            MethodArgumentConversionNotSupportedException ex) {
        String traceId = currentTraceId();
        String detail = formatTypeMismatchDetail(ex.getName(), ex.getRequiredType(), ex.getValue());
        log.warn("参数转换失败(MethodArgumentConversionNotSupportedException): detail={}, traceId={}",
                SensitiveDataMasker.maskSensitiveFields(detail), traceId);
        return Result.error(ResultEnum.PARAM_IS_INVALID, withTrace(detail));
    }

    /**
     * 处理 @Valid @RequestBody 校验失败（JSON Body 参数校验）。
     *
     * @param ex 校验异常
     * @return 400 BAD_REQUEST 的统一错误响应
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Result<?> handleMethodArgumentNotValidException(MethodArgumentNotValidException ex) {
        String traceId = currentTraceId();
        String detail = ex.getBindingResult().getFieldErrors().stream()
                .map(err -> err.getField() + ": " + err.getDefaultMessage())
                .collect(Collectors.joining("; "));

        log.warn("参数校验失败(MethodArgumentNotValidException): detail={}, traceId={}", detail, traceId);
        return Result.error(ResultEnum.PARAM_IS_INVALID, withTrace(detail.isEmpty() ? "参数无效" : detail));
    }

    /**
     * 处理权限不足（如方法级鉴权抛出的 AccessDeniedException）。
     *
     * @param ex 权限异常
     * @return 403 FORBIDDEN 的统一错误响应
     */
    @ExceptionHandler(AccessDeniedException.class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    public Result<?> handleAccessDeniedException(AccessDeniedException ex) {
        String traceId = currentTraceId();
        String detail = ex.getMessage() != null ? ex.getMessage() : "权限不足";
        log.warn("权限不足(AccessDeniedException): detail={}, traceId={}", detail, traceId);
        return Result.error(ResultEnum.PERMISSION_UNAUTHORIZED, withTrace(detail));
    }

    /**
     * 处理表单/Query 参数绑定校验失败（如 @Valid + @ModelAttribute）。
     *
     * @param ex 绑定异常
     * @return 400 BAD_REQUEST 的统一错误响应
     */
    @ExceptionHandler(BindException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Result<?> handleBindException(BindException ex) {
        String traceId = currentTraceId();
        String detail = ex.getBindingResult().getFieldErrors().stream()
                .map(err -> err.getField() + ": " + err.getDefaultMessage())
                .collect(Collectors.joining("; "));

        log.warn("参数绑定失败(BindException): detail={}, traceId={}", detail, traceId);
        return Result.error(ResultEnum.PARAM_IS_INVALID, withTrace(detail.isEmpty() ? "参数无效" : detail));
    }

    /**
     * 处理方法参数级校验失败（如 @RequestParam/@PathVariable 上的 @NotBlank/@Size 等）。
     *
     * @param ex 约束违反异常
     * @return 400 BAD_REQUEST 的统一错误响应
     */
    @ExceptionHandler(ConstraintViolationException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Result<?> handleConstraintViolationException(ConstraintViolationException ex) {
        String traceId = currentTraceId();
        String detail = ex.getConstraintViolations().stream()
                .map(this::formatConstraintViolation)
                .collect(Collectors.joining("; "));

        log.warn("参数校验失败(ConstraintViolationException): detail={}, traceId={}", detail, traceId);
        return Result.error(ResultEnum.PARAM_IS_INVALID, withTrace(detail.isEmpty() ? "参数无效" : detail));
    }

    /**
     * 处理业务异常（可预期的错误，如参数验证失败、业务规则违反）。
     *
     * <p>约定：HTTP 状态保持 200，通过 {@link Result#code} 表达业务错误码；</p>
     * <p>当 {@link GeneralException} 携带 data 时，需要将其透传到响应 payload.detail，避免丢失错误上下文。</p>
     */
    @ExceptionHandler(GeneralException.class)
    public ResponseEntity<Result<?>> handleBusinessException(GeneralException ex) {
        String traceId = currentTraceId();
        log.warn("业务异常: message={}, traceId={}", SensitiveDataMasker.maskSensitiveFields(ex.getMessage()), traceId);

        String message = ex.getMessage();
        if ((message == null || message.isEmpty()) && ex.getData() != null) {
            message = String.valueOf(ex.getData());
        }
        if ((message == null || message.isEmpty()) && ex.getResultEnum() != null) {
            message = ex.getResultEnum().getMessage();
        }
        if (message == null || message.isEmpty()) {
            message = "请求失败";
        }

        int code;
        if (ex.getResultEnum() != null) {
            code = ex.getResultEnum().getCode();
        } else if (ex.getCode() != 0) {
            code = ex.getCode();
        } else {
            code = ResultEnum.PARAM_IS_INVALID.getCode();
        }

        Object detail = ex.getData() != null ? ex.getData() : message;
        ErrorPayload payload = withTrace(detail);
        Result<?> result = new Result<>(code, message, payload);

        // 约定：业务异常保持 HTTP 200，通过 Result.code 表达具体错误
        return ResponseEntity.ok(result);
    }

    /**
     * 处理可重试异常（暂时性故障，如服务不可用、网络超时）
     * 返回 503 并建议重试时间
     */
    @ExceptionHandler(RetryableException.class)
    public ResponseEntity<Result<?>> handleRetryableException(RetryableException ex) {
        String traceId = currentTraceId();
        log.warn("可重试异常: message={}, suggestedRetryAfter={}s, traceId={}",
                SensitiveDataMasker.maskSensitiveFields(ex.getMessage()), ex.getSuggestedRetryAfterSeconds(), traceId);

        ErrorPayload payload = retryableWithTrace(ex.getData(), ex.getSuggestedRetryAfterSeconds());

        Result<?> result;
        if (ex.getResultEnum() != null) {
            result = Result.error(ex.getResultEnum(), payload);
        } else {
            result = new Result<>(ResultEnum.SERVICE_UNAVAILABLE.getCode(),
                    ex.getMessage() != null ? ex.getMessage() : "服务暂时不可用，请稍后重试",
                    payload);
        }

        HttpHeaders headers = new HttpHeaders();
        headers.add("Retry-After", String.valueOf(ex.getSuggestedRetryAfterSeconds()));

        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .headers(headers)
                .body(result);
    }

    /**
     * 处理异步请求超时（常见于 SSE 长连接）。
     *
     * <p>对于 SSE(text/event-stream) 请求，超时/断开属于正常现象，避免返回 JSON 以免触发转换器报错。</p>
     *
     * @param ex      异步超时异常
     * @param request HTTP 请求
     * @return 对 SSE 请求返回空响应体；其他请求返回 503
     */
    @ExceptionHandler(AsyncRequestTimeoutException.class)
    public ResponseEntity<Void> handleAsyncRequestTimeoutException(
            AsyncRequestTimeoutException ex, HttpServletRequest request) {
        String contentType = request.getHeader("Accept");
        String uri = request.getRequestURI();
        String maskedUri = SensitiveDataMasker.maskSensitivePathSegments(uri);

        if (uri.contains("/sse/") || (contentType != null && contentType.contains("text/event-stream"))) {
            log.debug("SSE 请求超时/断开: uri={}, error={}", maskedUri, ex.getMessage());
            return ResponseEntity.ok().build();
        }

        log.warn("异步请求超时: uri={}, error={}", maskedUri, ex.getMessage());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
    }

    /**
     * 处理 IO 异常（如 SSE 连接断开）
     * SSE 连接断开是正常行为，只记录 debug 日志，不返回响应体
     */
    @ExceptionHandler(IOException.class)
    public ResponseEntity<Void> handleIOException(IOException ex, HttpServletRequest request) {
        String contentType = request.getHeader("Accept");
        String uri = request.getRequestURI();
        String maskedUri = SensitiveDataMasker.maskSensitivePathSegments(uri);

        // SSE 连接断开是正常行为，只记录 debug 日志
        if (uri.contains("/sse/") || (contentType != null && contentType.contains("text/event-stream"))) {
            log.debug("SSE 连接断开: uri={}, error={}", maskedUri, SensitiveDataMasker.maskSensitiveFields(ex.getMessage()));
            return ResponseEntity.ok().build();
        }

        // 其他 IO 异常记录 warn 日志
        log.warn("IO 异常: uri={}, error={}", maskedUri, SensitiveDataMasker.maskSensitiveFields(ex.getMessage()));
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
    }

    /**
     * 处理系统异常（不可预期的错误）
     */
    @ExceptionHandler(Exception.class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    public Result<?> handleSystemException(Exception ex) {
        String traceId = currentTraceId();
        // 同时输出根因类型与掩码消息：MyBatis/JDBC 等包装异常的 message 常为空，
        // 只有根因能定位问题，且这两项不含业务数据。
        Throwable root = rootCauseOf(ex);
        log.error("系统异常: traceId={}, rootCause={}, rootMessage={}",
                traceId, root.getClass().getName(), SensitiveDataMasker.maskSensitiveFields(root.getMessage()),
                SensitiveDataMasker.maskThrowable(ex));

        ErrorPayload payload = withTrace("服务器内部错误，请联系管理员");
        return Result.error(ResultEnum.FAIL, payload);
    }

    /**
     * 返回异常链最内层的根因。
     *
     * @param throwable 原始异常
     * @return 根因异常（无 cause 时返回自身）
     */
    private static Throwable rootCauseOf(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null && current.getCause() != current) {
            Throwable cause = current.getCause();
            // 防御环状 cause 链
            if (cause == throwable) {
                break;
            }
            current = cause;
        }
        return current;
    }

    /**
     * 将 ConstraintViolation 格式化为可读文本。
     *
     * @param violation 单个约束违反
     * @return 格式化后的文本（包含路径与提示）
     */
    private String formatConstraintViolation(ConstraintViolation<?> violation) {
        String path = violation.getPropertyPath() != null ? violation.getPropertyPath().toString() : "";
        String message = violation.getMessage() != null ? violation.getMessage() : "";
        if (path.isEmpty()) {
            return message.isEmpty() ? "参数无效" : message;
        }
        return message.isEmpty() ? path : (path + ": " + message);
    }

    /**
     * 组装参数类型不匹配错误详情。
     *
     * @param name         参数名
     * @param requiredType 期望类型
     * @param value        实际值
     * @return 可读错误详情文本
     */
    private String formatTypeMismatchDetail(String name, Class<?> requiredType, Object value) {
        String fieldName = (name == null || name.isBlank()) ? "unknown" : name;
        String expectedType = requiredType == null ? "unknown" : requiredType.getSimpleName();
        String actualValue = value == null ? "null" : String.valueOf(value);
        return "参数类型不匹配: " + fieldName + "，期望类型=" + expectedType + "，实际值=" + actualValue;
    }

    /**
     * 组装普通错误响应载荷，统一包含 traceId 与 detail 字段。
     *
     * @param detail 错误细节
     * @return 统一错误载荷
     */
    private ErrorPayload withTrace(Object detail) {
        return ErrorPayloadFactory.of(currentTraceId(), detail);
    }

    /**
     * 组装可重试错误响应载荷，统一补充 retryable 与 retryAfterSeconds 字段。
     *
     * @param detail            错误细节
     * @param retryAfterSeconds 建议重试间隔（秒）
     * @return 统一错误载荷
     */
    private ErrorPayload retryableWithTrace(Object detail, int retryAfterSeconds) {
        return ErrorPayloadFactory.retryable(currentTraceId(), detail, retryAfterSeconds);
    }

    private String currentTraceId() {
        String traceId = MDC.get(Const.TRACE_ID);
        if (traceId != null && !traceId.isEmpty()) {
            return traceId;
        }
        String otelTraceId = MDC.get(MDC_OTEL_TRACE_ID);
        if (otelTraceId == null || otelTraceId.isBlank() || ZERO_OTEL_TRACE_ID.equals(otelTraceId)) {
            return null;
        }
        return otelTraceId;
    }
}
