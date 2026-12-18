package com.zyd.game.risk;

/**
 * <b>IP 号段</b>：一个 CIDR 块，附带它代表的风险类别。
 *
 * <h2>为什么用 CIDR 而不是「起止地址」</h2>
 * 号段来源（RIR 分配表、云厂商公布段、代理库）几乎都是 CIDR 写法；
 * 直接保存前缀长度，解析与比对都只有一次移位与掩码。
 *
 * <h2>为什么类别是枚举而不是分数</h2>
 * 分数是评分规则的事（会随版本变化），本类只回答「这段是什么」。
 * 同一个地址可能同时命中多段，由 {@link IpRanges} 取最具体的那一段。
 *
 * @param network 网络地址（无符号 32 位，主机位已清零）
 * @param prefix  前缀长度 0..32
 * @param kind    号段类别
 * @param label   来源标签（如 {@code aws}、{@code tor-exit}），便于排查；可空
 */
public record IpRange(long network, int prefix, IpRangeKind kind, String label) {

    public IpRange {
        if (prefix < 0 || prefix > 32) {
            throw new IllegalArgumentException("前缀长度必须在 0..32：" + prefix);
        }
        if (kind == null) {
            throw new IllegalArgumentException("kind 不能为 null");
        }
        network = network & mask(prefix);
        label = label == null ? "" : label;
    }

    /**
     * 解析 CIDR 文本。
     *
     * @param cidr 形如 {@code 10.0.0.0/8}（可省略 {@code /32}）
     * @param kind 类别
     * @param label 来源标签
     * @return 解析结果
     * @throws IllegalArgumentException 文本非法
     */
    public static IpRange parse(String cidr, IpRangeKind kind, String label) {
        if (cidr == null || cidr.isBlank()) {
            throw new IllegalArgumentException("CIDR 不能为空");
        }
        String text = cidr.trim();
        int slash = text.indexOf('/');
        String addressPart = slash < 0 ? text : text.substring(0, slash);
        int prefix = 32;
        if (slash >= 0) {
            try {
                prefix = Integer.parseInt(text.substring(slash + 1).trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("前缀长度不是整数：" + cidr, e);
            }
        }
        Long network = IpAddress.parseIpv4(addressPart);
        if (network == null) {
            throw new IllegalArgumentException("不是合法的 IPv4 地址：" + cidr);
        }
        return new IpRange(network, prefix, kind, label);
    }

    /** 该地址是否落在本段内。 */
    public boolean contains(long address) {
        return (address & mask(prefix)) == network;
    }

    /** 该地址是否落在本段内（先解析，解析失败即不命中）。 */
    public boolean contains(String literal) {
        Long address = IpAddress.parseIpv4(literal);
        return address != null && contains(address);
    }

    /** 主机位数（越大越具体）。 */
    public int hostBits() {
        return 32 - prefix;
    }

    private static long mask(int prefix) {
        return prefix == 0 ? 0L : (0xFFFFFFFFL << (32 - prefix)) & 0xFFFFFFFFL;
    }
}
