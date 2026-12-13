package com.zyd.game.rpc.usercall;

/**
 * 一次<b>踢人</b>任务的载荷（跨进程）。
 *
 * <p><b>为什么带 {@code requestId}</b>：调用方在超时后可能重发；接收方按它去重
 * （{@link RequestIdDedup}），否则同一个用户会被踢两次、提示两次。重试必须复用同一个 id。
 *
 * <p><b>为什么 {@code prompt} 有长度上限</b>：它是人写的文案，会被原样发给客户端；
 * 不设上限的字段在跨进程边界上就是「一次请求打满对端内存」的入口。
 *
 * @param userId    目标用户（必须为正）
 * @param prompt    踢下线提示（不能为空；超过 {@value #MAX_PROMPT_LENGTH} 个字符拒绝）
 * @param requestId 幂等键（不能为空；超过 {@value #MAX_REQUEST_ID_LENGTH} 个字符拒绝）
 */
public record KickOutRequest(long userId, String prompt, String requestId) {

    /** 提示文案上限（字符）。 */
    public static final int MAX_PROMPT_LENGTH = 200;

    /** 幂等键上限（字符）。UUID 是 36，留足余量。 */
    public static final int MAX_REQUEST_ID_LENGTH = 64;

    public KickOutRequest {
        if (userId <= 0) {
            throw new IllegalArgumentException("userId 必须为正：" + userId);
        }
        if (prompt == null || prompt.isEmpty()) {
            throw new IllegalArgumentException("prompt 不能为空（踢下线提示会原样发给客户端）");
        }
        if (prompt.length() > MAX_PROMPT_LENGTH) {
            throw new IllegalArgumentException("prompt 超长：" + prompt.length() + " > " + MAX_PROMPT_LENGTH);
        }
        if (requestId == null || requestId.isBlank()) {
            throw new IllegalArgumentException("requestId 不能为空（重试去重靠它）");
        }
        if (requestId.length() > MAX_REQUEST_ID_LENGTH) {
            throw new IllegalArgumentException("requestId 超长：" + requestId.length()
                    + " > " + MAX_REQUEST_ID_LENGTH);
        }
    }

    /**
     * 请求内容的指纹：接收方的去重表按 {@code requestId} 判重时同时比对它。
     *
     * <p>同一 {@code requestId} 只有在内容也相同时才算重试（重放第一次的结论）；
     * 同一 {@code requestId} 配了不同的用户或提示，会被明确拒绝而不是被当成重试。
     * 所以<b>不要</b>只按 {@code userId} 生成 {@code requestId} 后又改动其它字段。
     *
     * @return 由全部业务字段拼成的字符串；同一内容必然得到同一指纹
     */
    public String contentFingerprint() {
        return userId + "\n" + prompt;
    }
}
