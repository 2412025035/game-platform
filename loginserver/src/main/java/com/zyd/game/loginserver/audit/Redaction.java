package com.zyd.game.loginserver.audit;

/**
 * 日志脱敏：把可能落进日志的敏感值换成不可逆的短标记。
 *
 * <p><b>为什么需要</b>：登录网关收到渠道 token、会话 token、身份证与姓名。
 * 这些一旦进日志，就随日志文件、备份与采集系统扩散出去（见 archive/plans/done/login-gateway-plan.md §5.4）。
 *
 * <p><b>为什么不用「打码保留前后几位」</b>：保留片段仍然缩小了搜索空间，
 * 且不同字段的拼接方式会让人误以为「已经脱敏」。这里一律只回类型与长度。
 */
public final class Redaction {

    private Redaction() {
    }

    /**
     * 描述一个不透明 token（会话 token、渠道 token、loginTicket/idCardTicket）。
     *
     * @return 例如 {@code token(len=22)}；空值返回 {@code token(empty)}
     */
    public static String token(String value) {
        return describe("token", value);
    }

    /**
     * 描述身份证号。
     *
     * @return 例如 {@code idCard(len=18)}；<b>永不包含任何数字</b>
     */
    public static String idCard(String value) {
        return describe("idCard", value);
    }

    /**
     * 描述姓名。
     *
     * @return 例如 {@code name(len=6)}（按字符数，不按字节）
     */
    public static String name(String value) {
        if (value == null || value.isEmpty()) {
            return "name(empty)";
        }
        return "name(len=" + value.length() + ")";
    }

    private static String describe(String field, String value) {
        if (value == null || value.isEmpty()) {
            return field + "(empty)";
        }
        return field + "(len=" + value.length() + ")";
    }
}
