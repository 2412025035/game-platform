package com.zyd.game.engine.transport.kcp;

import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.HexFormat;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * KCP 数据报的 AEAD 加密层（AES-256-GCM）：<b>默认关闭</b>，配了就必须生效。
 *
 * <h2>为什么加密在"数据报"这一层，而不是"消息"这一层</h2>
 * KCP 的可靠性依赖它自己看到的分段（ACK、重传、窗口都按分段算）。若在消息层加密，
 * KCP 就得先解密才能确认 —— 那等于把"传输层"和"业务层"耦合在一起。所以这里加密的是
 * <b>KCP 组好的每个 UDP 数据报</b>：KCP 完全不知道加密的存在，明文与加密两条路的
 * 可靠性行为完全一致（这也是"两种模式可对比"的前提）。
 *
 * <h2>线上格式（协议契约，改前先看）</h2>
 * <pre>
 * [1 字节版本][4 字节 keyId][12 字节 nonce][密文 ...][16 字节 GCM tag]
 * </pre>
 * <ul>
 *   <li><b>版本</b>：当前 {@link #VERSION}。不匹配直接拒绝（不按当前版本静默解析）。</li>
 *   <li><b>keyId</b>：密钥标识，<b>明文</b>。将来"登录成功后在 TLS 通道上下发会话密钥"时，
 *       服务端要靠它选对密钥 —— 没有它就只能一把钥匙配所有连接。</li>
 *   <li><b>nonce</b>：12 字节，明文（GCM 需要它才能解密）。唯一性由发送方保证，
 *       见 {@link Outbound}。</li>
 *   <li><b>AAD</b>：版本 + keyId + nonce（13 字节）。把明文头绑进认证范围 ——
 *       改 keyId 或 nonce 会让 tag 校验失败，而不是"解出一段乱码"。</li>
 * </ul>
 * <b>为什么 conv 不在明文头里</b>：解密之后 KCP 分段的第一字段就是 conv，服务端先按 keyId
 * 解密、再按 conv 找会话。这样将来换成<b>每会话密钥</b>时格式不用改（keyId 就是"哪把钥匙"）。
 *
 * <h2>Nonce 唯一性（GCM 的红线）</h2>
 * GCM 在<b>同一把钥匙下重复 nonce</b> 会同时泄漏明文异或与认证密钥 —— 这是灾难性的。
 * 所以 {@link Outbound} 用 <b>8 字节随机前缀 + 4 字节递增计数器</b>：
 * <ul>
 *   <li>计数器保证同一会话内不重复（2^32 个数据报；按 1000 包/秒算约 49 天，
 *       耗尽时自动换前缀并归零）；</li>
 *   <li>前缀是每会话一次的 {@link SecureRandom} 值，跨会话撞车的概率可忽略（2^64 空间）。</li>
 * </ul>
 * <b>不要</b>为了省事改成"每个数据报都 {@code SecureRandom}"：那会在热路径上做系统熵读取，
 * 实测代价比 AES-NI 本身还高。
 *
 * <h2>重放</h2>
 * AEAD <b>不</b>提供重放保护。这里不额外做窗口，理由：KCP 自己按 sn 去重/丢旧包，
 * 重放一个旧数据报最多让它再 ACK 一次（无害）。真正的身份与重放边界由认领（128 位一次性
 * token）与将来的会话密钥负责。
 *
 * <h2>并发约定</h2>
 * 不可变（key/keyId 构造后只读）。{@link Cipher} 不是线程安全的，所以用
 * {@link ThreadLocal} 复用；引擎里加密/解密都发生在端点 Channel 的 EventLoop 上，
 * 因此实际只会用到一两个实例。
 */
public final class KcpAead {

    /** 线上格式版本。 */
    public static final byte VERSION = 1;

    /** AES-256 的密钥长度（字节）。 */
    public static final int KEY_BYTES = 32;

    /** GCM nonce 长度（字节）。 */
    public static final int NONCE_BYTES = 12;

    /** GCM tag 长度（字节）。 */
    public static final int TAG_BYTES = 16;

    /** 明文头长度：版本(1) + keyId(4) + nonce(12)。 */
    public static final int HEADER_BYTES = 1 + 4 + NONCE_BYTES;

    /** 每个数据报的固定开销：明文头 + tag。 */
    public static final int OVERHEAD = HEADER_BYTES + TAG_BYTES;

    /** 默认 keyId（只配 PSK 时用它；将来会话密钥会分配不同的值）。 */
    public static final int DEFAULT_KEY_ID = 1;

    private static final String TRANSFORMATION = "AES/GCM/NoPadding";

    private static final ThreadLocal<Cipher> CIPHER = ThreadLocal.withInitial(() -> {
        try {
            return Cipher.getInstance(TRANSFORMATION);
        } catch (GeneralSecurityException e) {
            // JDK 自带 AES/GCM；到不了这里。真到了说明运行环境被裁剪过，必须响亮失败。
            throw new IllegalStateException("当前 JDK 不支持 " + TRANSFORMATION, e);
        }
    });

    private final int keyId;
    private final SecretKeySpec key;
    private final byte[] keyBytes;

    /** 按线程复用解密 nonce 数组（SunJCE 的 GCMParameterSpec 构造时会复制 IV）。 */
    private final ThreadLocal<byte[]> decryptNonce = ThreadLocal.withInitial(() -> new byte[NONCE_BYTES]);

    private KcpAead(int keyId, byte[] keyBytes) {
        this.keyId = keyId;
        this.keyBytes = keyBytes.clone();
        this.key = new SecretKeySpec(this.keyBytes, "AES");
    }

    /**
     * 从配置构造（PSK 形式）。
     *
     * @param keyHex 64 个十六进制字符（32 字节）
     * @param keyId  密钥标识（{@code null} = {@link #DEFAULT_KEY_ID}）
     * @param label  端点标识，只出现在错误消息里
     * @throws IllegalStateException 配置缺失/格式错/长度错：<b>启动期失败</b>，并点名键
     */
    public static KcpAead fromHex(String keyHex, Integer keyId, String label) {
        if (keyHex == null || keyHex.trim().isEmpty()) {
            throw new IllegalStateException("<KcpAead> " + label + " 配了 kcp.aead 块，但没写 key："
                    + "配了加密就必须生效，不会静默退回明文（那等于「以为加密了、其实在传明文」）。"
                    + "请写上 32 字节密钥的 hex（64 个字符），或删掉整个 aead 块改用明文。");
        }
        String trimmed = keyHex.trim();
        byte[] keyBytes;
        try {
            keyBytes = HexFormat.of().parseHex(trimmed);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("<KcpAead> " + label + " 的 kcp.aead.key 不是合法的十六进制"
                    + "（应为 " + (KEY_BYTES * 2) + " 个字符）：请检查是否混入了空格、0x 前缀或非 hex 字符。", e);
        }
        return fromKey(keyBytes, keyId, label);
    }

    /**
     * 从 32 字节原始密钥构造（给“每会话密钥”用：密钥由 PSK + 登录凭证派生，见
     * {@link KcpSessionKeys}）。
     *
     * @throws IllegalStateException 长度不对或 keyId 非正数
     */
    static KcpAead fromKey(byte[] keyBytes, Integer keyId, String label) {
        if (keyBytes == null || keyBytes.length != KEY_BYTES) {
            throw new IllegalStateException("<KcpAead> " + label + " 的密钥长度是 "
                    + (keyBytes == null ? 0 : keyBytes.length) + " 字节，必须是 " + KEY_BYTES
                    + " 字节（AES-256）。");
        }
        int resolvedKeyId = keyId == null ? DEFAULT_KEY_ID : keyId;
        if (resolvedKeyId <= 0) {
            throw new IllegalStateException("<KcpAead> " + label + " 的 keyId=" + resolvedKeyId
                    + " 必须为正数（它是线上明文头的一部分，用来选密钥）。");
        }
        return new KcpAead(resolvedKeyId, keyBytes.clone());
    }

    /**
     * 读出数据报明文头里的 keyId（不解密）。
     * <p>
     * 给入站路径用：先按 keyId 选钥匙、解密，再按明文里的 conv 找会话。
     *
     * @return keyId；数据报不足 5 字节时返回 {@code 0}（调用方应丢弃）
     */
    public static int readKeyId(byte[] datagram, int offset, int length) {
        if (length < 5) {
            return 0;
        }
        return readInt(datagram, offset + 1);
    }

    /**
     * PSK 的原始字节（<b>只给 {@link KcpSessionKeys} 的派生用</b>）。
     * <p>
     * <b>不要</b>把它写进日志、异常或返回值。返回的是副本，调用方可以安全地零填充。
     */
    byte[] pskBytes() {
        return keyBytes.clone();
    }

    /** 密钥标识（线上明文头里的值）。 */
    public int keyId() {
        return keyId;
    }

    /** 每个数据报的固定开销（字节）：明文头 + tag。MTU 预算要用它。 */
    public int overhead() {
        return OVERHEAD;
    }

    /** 建一条连接（一个方向）的出站 nonce 状态。每条会话一个。 */
    public Outbound newOutbound() {
        return new Outbound();
    }

    /**
     * 加密一个 KCP 数据报。
     *
     * @param plaintext KCP 组好的数据报
     * @param offset    起始偏移
     * @param length    长度
     * @param outbound  本连接的 nonce 状态（<b>必须</b>每会话一个）
     * @return 新的密文数据报（{@code length + OVERHEAD} 字节）
     */
    public byte[] encrypt(byte[] plaintext, int offset, int length, Outbound outbound) {
        byte[] nonce = outbound.nextNonce();
        byte[] output = new byte[HEADER_BYTES + length + TAG_BYTES];
        output[0] = VERSION;
        writeInt(output, 1, keyId);
        System.arraycopy(nonce, 0, output, 5, NONCE_BYTES);
        try {
            Cipher cipher = CIPHER.get();
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BYTES * 8, nonce));
            cipher.updateAAD(output, 0, HEADER_BYTES);
            cipher.doFinal(plaintext, offset, length, output, HEADER_BYTES);
        } catch (GeneralSecurityException e) {
            // 加密失败（密钥被裁掉/参数非法）是配置或运行环境问题，不能静默丢包。
            throw new IllegalStateException("<KcpAead> 加密失败（keyId=" + keyId + "）", e);
        }
        return output;
    }

    /**
     * 解密一个数据报。
     *
     * @param datagram 收到的密文数据报
     * @param offset   起始偏移
     * @param length   长度
     * @return 明文（新的 KCP 数据报）
     * @throws AEADBadTagException 认证失败 / 版本不符 / keyId 不符 / 长度不足 ——
     *                             调用方应<b>丢弃这个数据报</b>（不要关会话，理由与裸 UDP 相同）
     */
    public byte[] decrypt(byte[] datagram, int offset, int length) throws AEADBadTagException {
        if (length < OVERHEAD) {
            throw new AEADBadTagException("数据报只有 " + length + " 字节，小于 AEAD 固定开销 "
                    + OVERHEAD + "（不是本端点的密文格式）");
        }
        int version = datagram[offset] & 0xFF;
        if (version != VERSION) {
            throw new AEADBadTagException("AEAD 版本是 " + version + "，本服务端只支持 " + VERSION);
        }
        int receivedKeyId = readInt(datagram, offset + 1);
        if (receivedKeyId != keyId) {
            throw new AEADBadTagException("keyId 是 " + receivedKeyId + "，本端点只持有 " + keyId
                    + "（客户端与引擎的 kcp.aead.keyId 不一致？）");
        }
        byte[] nonce = decryptNonce.get();
        System.arraycopy(datagram, offset + 5, nonce, 0, NONCE_BYTES);
        byte[] plaintext = new byte[length - OVERHEAD];
        try {
            Cipher cipher = CIPHER.get();
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BYTES * 8, nonce));
            cipher.updateAAD(datagram, offset, HEADER_BYTES);
            cipher.doFinal(datagram, offset + HEADER_BYTES, length - HEADER_BYTES, plaintext, 0);
        } catch (AEADBadTagException e) {
            throw e;
        } catch (GeneralSecurityException e) {
            throw new AEADBadTagException("解密失败（keyId=" + keyId + "）：" + e);
        }
        return plaintext;
    }

    /** 不要把密钥写进日志/异常。 */
    @Override
    public String toString() {
        return "KcpAead{keyId=" + keyId + ", key=****}";
    }

    /**
     * 一条连接的出站 nonce 状态：<b>8 字节随机前缀 + 4 字节递增计数器</b>。
     * <p>
     * <b>并发约定</b>：非线程安全，只能由该连接的发送线程（引擎里是 EventLoop）使用。
     */
    public static final class Outbound {

        private final SecureRandom random = new SecureRandom();
        private final byte[] prefix = new byte[8];
        private final byte[] nonce = new byte[NONCE_BYTES];
        private int counter;

        private Outbound() {
        }

        /**
         * 取下一条 nonce（12 字节）。
         * <p>
         * 计数器耗尽（回绕到 0）时换一个随机前缀 —— 这样"同一前缀下的计数器"永远不重复。
         */
        private byte[] nextNonce() {
            if (counter == 0) {
                random.nextBytes(prefix);
            }
            // SunJCE 的 GCMParameterSpec 构造时会复制 IV，所以复用本数组不会让下一个 spec 拿到旧 nonce。
            System.arraycopy(prefix, 0, nonce, 0, 8);
            writeInt(nonce, 8, counter);
            counter++;
            return nonce;
        }
    }

    private static void writeInt(byte[] target, int offset, int value) {
        target[offset] = (byte) (value >>> 24);
        target[offset + 1] = (byte) (value >>> 16);
        target[offset + 2] = (byte) (value >>> 8);
        target[offset + 3] = (byte) value;
    }

    private static int readInt(byte[] source, int offset) {
        return ((source[offset] & 0xFF) << 24) | ((source[offset + 1] & 0xFF) << 16)
                | ((source[offset + 2] & 0xFF) << 8) | (source[offset + 3] & 0xFF);
    }

    /** 仅供用例/诊断：密钥长度的 hex 文本长度（不暴露密钥本身）。 */
    public static int requiredHexChars() {
        return KEY_BYTES * 2;
    }

    static {
        // 防御性断言：HEADER_BYTES 的组成一旦改动，nonce 偏移（5）必须一起改。
        if (HEADER_BYTES != 1 + 4 + NONCE_BYTES || OVERHEAD != HEADER_BYTES + TAG_BYTES) {
            throw new ExceptionInInitializerError("KcpAead 的常量自相矛盾");
        }
    }
}
