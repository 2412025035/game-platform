package com.zyd.game.risk;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * <b>工作量证明（纯计算）</b>：服务端给随机前缀与难度，客户端必须找到一个 nonce，
 * 使 {@code SHA-256(prefix + ":" + nonce)} 的前导零比特数不小于难度。
 *
 * <h2>为什么用 PoW 而不是验证码</h2>
 * 验证码要接第三方服务、有费用、有可用性问题，还会挡掉一部分正常玩家；
 * PoW 完全自包含：正常玩家的客户端几毫秒到几百毫秒算完，而脚本要批量刷号时，
 * 每个号的成本被线性放大。它<b>不是</b>身份证明，只是抬高批量成本的一层。
 *
 * <h2>为什么是「前导零比特」而不是「哈希以 N 个 0 开头」</h2>
 * 比特粒度的难度是连续的 2 倍阶梯，按十六进制字符只能 16 倍台阶；
 * 而且按比特统计与难度配置（位数）直接对应，调参不用换算。
 *
 * <h2>为什么校验方只算一次</h2>
 * 校验只需一次哈希；找 nonce 才是贵的。服务端永远不做搜索，只做验证。
 *
 * <p><b>并发</b>：无状态，纯函数；{@link MessageDigest} 每次新建，不共享。
 */
public final class ProofOfWork {

    /** 难度上限：前导零比特超过 40 时，普通设备要算几十秒以上，不该放在登录路径上。 */
    public static final int MAX_DIFFICULTY_BITS = 40;

    /** nonce 长度上限：防止把超长字符串塞进哈希与日志。 */
    public static final int MAX_NONCE_LENGTH = 64;

    private ProofOfWork() {
    }

    /**
     * 校验一个解。
     *
     * @param prefix         服务端下发的随机前缀（非空）
     * @param difficultyBits 要求的前导零比特数（0..{@link #MAX_DIFFICULTY_BITS}）
     * @param nonce          客户端找出的解
     * @return 解有效且满足难度
     */
    public static boolean verify(String prefix, int difficultyBits, String nonce) {
        if (prefix == null || prefix.isEmpty() || nonce == null || nonce.isEmpty()
                || nonce.length() > MAX_NONCE_LENGTH) {
            return false;
        }
        if (difficultyBits <= 0) {
            return true;
        }
        if (difficultyBits > MAX_DIFFICULTY_BITS) {
            return false;
        }
        byte[] digest = digest(prefix + ":" + nonce);
        return leadingZeroBits(digest) >= difficultyBits;
    }

    /**
     * 哈希里前导零的比特数（最多返回 256）。
     *
     * @param digest 摘要
     * @return 从最高位开始连续为 0 的比特数
     */
    public static int leadingZeroBits(byte[] digest) {
        int bits = 0;
        for (byte b : digest) {
            if (b == 0) {
                bits += 8;
                continue;
            }
            return bits + Integer.numberOfLeadingZeros(b & 0xFF) - 24;
        }
        return bits;
    }

    /** SHA-256 摘要。 */
    static byte[] digest(String text) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 是 JDK 必须提供的算法；走到这里说明运行环境被裁剪过。
            throw new IllegalStateException("运行环境缺少 SHA-256", e);
        }
    }
}
