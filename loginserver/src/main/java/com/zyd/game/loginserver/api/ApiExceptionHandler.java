package com.zyd.game.loginserver.api;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

/**
 * 统一错误体：稳定 reason + 可展示消息，不回显请求内容或内部异常。
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    private static String safeMessage(HttpStatus status, String fallback) {
        if (status == null) {
            return "请求被拒绝";
        }
        return switch (status) {
            case UNAUTHORIZED -> "身份凭证无效或已过期";
            case TOO_MANY_REQUESTS -> "请求过于频繁，请稍后再试";
            case SERVICE_UNAVAILABLE -> fallback;
            case CONFLICT -> fallback;
            case BAD_REQUEST -> fallback;
            default -> "请求未完成";
        };
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, String>> handleStatus(ResponseStatusException error) {
        HttpStatus status = HttpStatus.resolve(error.getStatusCode().value());
        String reason = error.getReason() == null || error.getReason().isBlank()
                ? (status == null ? "REQUEST_REJECTED" : status.name()) : error.getReason();
        String code = status == null ? "REQUEST_REJECTED" : status.name();
        // 区服拒绝的 reason 本身是稳定机器码；其余对外消息保持简短、无异常栈。
        String message = switch (reason) {
            case "ZONE_NOT_FOUND", "ZONE_CLOSED", "ZONE_FULL", "ZONE_MIGRATING", "ZONE_DISABLED" -> reason;
            default -> safeMessage(status, reason);
        };
        return ResponseEntity.status(error.getStatusCode()).body(Map.of("reason", reason, "message", message,
                "code", code));
    }

    @ExceptionHandler(com.zyd.game.loginserver.challenge.ChallengeRequiredException.class)
    public ResponseEntity<Map<String, String>> handleChallenge(
            com.zyd.game.loginserver.challenge.ChallengeRequiredException error) {
        com.zyd.game.loginserver.challenge.ChallengeService.Challenge challenge = error.challenge();
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(Map.of(
                "reason", "CHALLENGE_REQUIRED", "message", "需要完成人机校验",
                "code", "TOO_MANY_REQUESTS",
                "challengeToken", challenge.token(),
                "challengePrefix", challenge.prefix(),
                "difficultyBits", Integer.toString(challenge.difficultyBits())));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, String>> handleUnreadable(HttpMessageNotReadableException error) {
        return ResponseEntity.badRequest().body(Map.of("reason", "INVALID_REQUEST",
                "message", "请求 JSON 非法、字段未知或类型错误", "code", "BAD_REQUEST"));
    }

    /**
     * 未匹配到任何接口（含已移除的旧路径 {@code /login/*}）必须是 404，而不是被通用异常兜底成 500。
     *
     * <p>Spring MVC 对未命中的请求可能抛 {@code NoResourceFoundException}（静态资源处理器）或
     * {@code NoHandlerFoundException}；两者都不是「服务内部错误」。
     */
    @ExceptionHandler({org.springframework.web.servlet.resource.NoResourceFoundException.class,
            org.springframework.web.servlet.NoHandlerFoundException.class})
    public ResponseEntity<Map<String, String>> handleNotFound(Exception error) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of(
                "reason", "NOT_FOUND", "message", "接口不存在", "code", "NOT_FOUND"));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, String>> handleUnexpected(Exception error) {
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of("reason", "INTERNAL_ERROR",
                "message", "服务内部错误", "code", "INTERNAL_SERVER_ERROR"));
    }
}
