package com.zyd.game.engine.transport.compression;

/**
 * 帧压缩的端点配置（帧压缩 S3，2026-12-09）。
 *
 * <h2>默认关闭，且默认值就是"不压"</h2>
 * {@link #DISABLED} 的 {@code enabled=false}。理由与仓库里所有"加密/压缩类能力"一致：
 * 升级一次部署不该因为"少配一个键"而起不来，也不该在没人要求时改变线上字节。
 *
 * <h2>它是"出站压缩"的开关，入站解压不受它控制</h2>
 * 服务端<b>永远</b>能收压缩帧（S1 已落地，{@code CompressedEnvelope}）。本配置只决定
 * <b>要不要把响应压回去</b>。所以关掉它不会让已经按 103 发请求的客户端失去响应 ——
 * 它们只是收到明文（客户端本来就必须能解析明文，见 {@code docs/reference/user-guide/client.md} §5.5）。
 *
 * <h2>响应永远跟随请求</h2>
 * 只有在"客户端用 103 发过请求"（{@code SessionImpl.peerSupportsCompression()}）时才会压缩响应。
 * 这条规则让"服务端先上线"不会造成连不上：从没发过 103 的客户端拿到的字节与改造前逐字节一致。
 *
 * <p>
 * 并发约定：不可变；由 {@code TransportEndpoint} 持有，读取发生在 IO 线程。
 */
public class CompressionConfig {

    /** 默认关闭（{@code transportEngines[].compression.enabled} 不写即为此值）。 */
    public static final CompressionConfig DISABLED = new CompressionConfig(false, 1, 512, 64 * 1024);

    private boolean enabled;
    /**
     * <b>默认 1，不是 6</b>（2026-12-09 实测改）。Deflater 的 level 在<b>可压缩内容</b>上
     * 提升比例很小，代价却近乎线性（单线程、预热后，ns/op）：
     * <table border="1">
     *   <caption>level 与收益（引擎侧压缩，64 KB 载荷）</caption>
     *   <tr><th>载荷</th><th>level=1</th><th>level=6</th><th>level=9</th></tr>
     *   <tr><td>文本型 64 KB（JSON/配置）</td><td>120x / 0.13 ms</td><td>238x / 0.27 ms</td>
     *       <td>238x / 0.27 ms</td></tr>
     *   <tr><td>protobuf 风格 64 KB</td><td>1.92x / 1.07 ms</td><td>2.07x / 4.61 ms</td>
     *       <td>2.06x / 27.9 ms</td></tr>
     * </table>
     * 也就是说 level 6 在 protobuf 上<b>多花 4.3 倍 CPU 只多换 7% 字节</b>，level 9 更是
     * 多花 26 倍换 0。压缩跑在 EventLoop 上，CPU 是更稀缺的一侧，所以默认取 1；
     * 需要极限压缩率时再按端点调高。
     */
    private int level = 1;
    /**
     * <b>默认 512</b>（2026-12-09 实测改，原为 128）。按"每节省一个字节花多少纳秒"算：
     * <table border="1">
     *   <caption>protobuf 风格载荷的压缩效率</caption>
     *   <tr><th>消息体</th><th>压缩比</th><th>deflate</th><th>ns / 节省字节</th></tr>
     *   <tr><td>124 B</td><td>1.23x</td><td>6.5 µs</td><td>≈ 283</td></tr>
     *   <tr><td>249 B</td><td>1.48x</td><td>10.4 µs</td><td>≈ 282</td></tr>
     *   <tr><td>510 B</td><td>1.58x</td><td>14.2 µs</td><td>≈ 76</td></tr>
     *   <tr><td>4 KB</td><td>1.89x</td><td>220 µs</td><td>≈ 30</td></tr>
     * </table>
     * 低于 512 时"省下的字节"贵到没有意义（且小包本来就更可能是延迟敏感的控制消息）。
     * 文本型载荷在 128 B 就有 1.9x，但传输层看不出载荷类型，所以取保守值。
     */
    private int minBodyBytes = 512;
    private int maxCompressBytes = 64 * 1024;

    /**
     * <b>给 YAML 绑定用</b>（SnakeYAML 按 JavaBean 构造实例，需要无参构造器 + setter）。
     * <p>
     * 不写这一段时各项取字段默认值，也就是 {@link #DISABLED} 的取值 —— 与
     * "整段不写"等价。业务代码请用带参构造器，它会在<b>启动期</b>校验取值。
     */
    public CompressionConfig() {
    }

    /**
     * @param enabled          出站压缩开关
     * @param level            {@code java.util.zip.Deflater} 的 0..9（6 是 CPU/压缩率折中）
     * @param minBodyBytes     消息体小于它就不压（压缩头要多 5 字节，小包压了更大）
     * @param maxCompressBytes 消息体大于它就不压（防一个 2 MB 的响应把 EventLoop 卡住十几毫秒）
     * @throws IllegalArgumentException 取值越界
     */
    public CompressionConfig(boolean enabled, int level, int minBodyBytes, int maxCompressBytes) {
        this.enabled = enabled;
        this.level = level;
        this.minBodyBytes = minBodyBytes;
        this.maxCompressBytes = maxCompressBytes;
        validate();
    }

    public boolean enabled() {
        return enabled;
    }

    /**
     * YAML setter。校验放在 {@link #validate()}，由 {@code TransportManager} 在<b>启动期</b>调用 ——
     * SnakeYAML 绑定期间抛异常只会得到一句 "Cannot create property=compression"，
     * 看不出是哪个键取值非法。
     */
    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int level() {
        return level;
    }

    public void setLevel(int level) {
        this.level = level;
    }

    public int minBodyBytes() {
        return minBodyBytes;
    }

    public void setMinBodyBytes(int minBodyBytes) {
        this.minBodyBytes = minBodyBytes;
    }

    public int maxCompressBytes() {
        return maxCompressBytes;
    }

    public void setMaxCompressBytes(int maxCompressBytes) {
        this.maxCompressBytes = maxCompressBytes;
    }

    /**
     * 取值的合法性校验（<b>纯函数</b>：只读字段，不改状态）。
     *
     * <p>
     * <b>为什么必须在启动期调一次</b>：{@code level=10}、{@code minBodyBytes=-1}、
     * {@code maxCompressBytes=0} 这三种错误如果留到第一条响应才暴露，表现是
     * "偶发取消失败 / EventLoop 卡一下"，而配置看起来完全正常。
     *
     * @throws IllegalArgumentException 取值越界，消息里点名是哪一项与合法区间
     */
    public void validate() {
        if (level < 0 || level > 9) {
            throw new IllegalArgumentException("compression.level 必须在 0..9，实际=" + level
                    + "（0=不压只打包，9=最费 CPU）");
        }
        if (minBodyBytes < 0) {
            throw new IllegalArgumentException("compression.minBodyBytes 不能为负，实际=" + minBodyBytes
                    + "（0 表示只要压完更小就压）");
        }
        if (maxCompressBytes <= 0) {
            throw new IllegalArgumentException("compression.maxCompressBytes 必须为正，实际=" + maxCompressBytes
                    + "（它是 EventLoop 的保护上限，不能关掉）");
        }
    }

    /**
     * 这个字节数的消息体是否在"值得尝试压缩"的区间内。
     * <p>
     * 只判上下界；"压完是否真的更小"由压缩后的实际长度决定（多 5 字节头）。
     */
    public boolean shouldAttempt(int bodyBytes) {
        return enabled && bodyBytes >= minBodyBytes && bodyBytes <= maxCompressBytes;
    }

    @Override
    public String toString() {
        return "CompressionConfig{enabled=" + enabled + ", level=" + level + ", minBodyBytes=" + minBodyBytes
                + ", maxCompressBytes=" + maxCompressBytes + '}';
    }
}
