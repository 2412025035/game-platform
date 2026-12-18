package com.zyd.game.risk;

/**
 * <b>IP 字面量解析（纯计算）</b>：把客户端地址解析成可比对的无符号 32 位整数。
 *
 * <h2>为什么只支持 IPv4</h2>
 * 号段库（数据中心 / 代理 / VPN）大量仍然是 IPv4 段；IPv6 的段粒度差异很大，
 * 而且网关拿到的多数是 IPv4 或 IPv4-mapped 形式。支持 IPv4、把 IPv4-mapped 的
 * IPv6 形式（{@code ::ffff:1.2.3.4}）折算过来，已经覆盖绝大多数请求。
 *
 * <h2>解析失败为什么返回空而不是抛异常</h2>
 * 地址来自请求，可能是 {@code unknown}、主机名或畸形串。风控是附加保护：
 * 解析不了就是「没有信息」，由调用方按放行处理，不能因为一个坏地址让登录 500。
 */
public final class IpAddress {

    private IpAddress() {
    }

    /**
     * 解析 IPv4 地址。
     *
     * @param literal 形如 {@code 1.2.3.4}，也接受 {@code ::ffff:1.2.3.4}；可带前导/尾随空白
     * @return 无符号 32 位值（用 {@code long} 承载，0..2^32-1）；无法解析时 {@code null}
     */
    public static Long parseIpv4(String literal) {
        if (literal == null) {
            return null;
        }
        String text = literal.trim();
        int mapped = text.lastIndexOf(':');
        if (mapped >= 0) {
            // 只接受 IPv4-mapped 的 IPv6：前缀 ::ffff:
            String prefix = text.substring(0, mapped + 1);
            if (!"::ffff:".equalsIgnoreCase(prefix)) {
                return null;
            }
            text = text.substring(mapped + 1);
        }
        String[] parts = text.split("\\.", -1);
        if (parts.length != 4) {
            return null;
        }
        long value = 0L;
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3) {
                return null;
            }
            int octet;
            try {
                octet = Integer.parseInt(part);
            } catch (NumberFormatException e) {
                return null;
            }
            if (octet < 0 || octet > 255) {
                return null;
            }
            value = (value << 8) | octet;
        }
        return value;
    }

    /** 可读形式（日志用）；未知值原样返回。 */
    public static String toLiteral(Long value) {
        if (value == null) {
            return "unknown";
        }
        return ((value >>> 24) & 0xFF) + "." + ((value >>> 16) & 0xFF) + "."
                + ((value >>> 8) & 0xFF) + "." + (value & 0xFF);
    }
}
