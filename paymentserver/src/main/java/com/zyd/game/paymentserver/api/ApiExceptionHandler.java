package com.zyd.game.paymentserver.api;

import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

/**
 * 统一错误体：稳定 reason + 可展示消息，不回显请求内容或内部异常。
 *
 * <p>回调接口的应答格式由渠道决定（见 {@link PayCallbackController}），
 * 本类只服务运维/内部接口（health 由 actuator 提供，不经过这里）。
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, String>> handleStatus(ResponseStatusException error) {
        HttpStatus status = HttpStatus.resolve(error.getStatusCode().value());
        String reason = error.getReason() == null || error.getReason().isBlank()
                ? (status == null ? "REQUEST_REJECTED" : status.name()) : error.getReason();
        return ResponseEntity.status(error.getStatusCode()).body(Map.of(
                "reason", reason,
                "message", safeMessage(status),
                "code", status == null ? "REQUEST_REJECTED" : status.name()));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, String>> handleUnreadable(HttpMessageNotReadableException error) {
        return ResponseEntity.badRequest().body(Map.of("reason", "INVALID_REQUEST",
                "message", "请求 JSON 非法、字段未知或类型错误", "code", "BAD_REQUEST"));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, String>> handleUnexpected(Exception error) {
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of("reason", "INTERNAL_ERROR",
                "message", "服务内部错误", "code", "INTERNAL_SERVER_ERROR"));
    }

    private static String safeMessage(HttpStatus status) {
        if (status == null) {
            return "请求被拒绝";
        }
        return switch (status) {
            case UNAUTHORIZED -> "身份凭证无效或已过期";
            case TOO_MANY_REQUESTS -> "请求过于频繁，请稍后再试";
            case BAD_REQUEST -> "请求不合法";
            default -> "请求未完成";
        };
    }
}
