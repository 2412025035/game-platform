package com.zyd.game.gameserver.monitor;

import com.zyd.game.gameserver.config.RuntimeSettings;

import java.util.Optional;

/**
 * <b>Prometheus 指标出口配置</b>：端口 + 绑定地址 + 可选 release_group 标签。
 *
 * <h2>为什么默认关闭</h2>
 * 主服会被探针、压测、多开测试反复拉起。若默认就监听一个固定端口，同一台机器上的
 * 第二个进程会启动失败；而随机端口又让 Prometheus 无法配置 target。所以约定：
 * <b>只有显式配置了端口才启动 HTTP 出口</b>，与 {@code ReloadBroadcastConfig} 同一条
 * 「配了才启用，配了就必须合法」的语义。
 *
 * <h2>优先级</h2>
 * {@code -Dcom.zyd.game.metrics.port} / {@code -Dcom.zyd.game.metrics.bindAddress}
 * 优先；未设时回落到业务 XML（{@code msConfig.xml}）的 {@code MetricsPort} /
 * {@code MetricsBindAddress}。绑定地址默认 {@code 127.0.0.1}：指标没有鉴权，
 * 绑到公网网卡等于把内部运行状态公开。需要跨机抓取时显式改成内网地址，
 * 并由安全组/防火墙限定只有 Prometheus 能访问。
 *
 * <h2>release_group（M3 §4.2）</h2>
 * 可选公共标签，标记该进程组属于哪个发布组（如 {@code default} / {@code canary-a}）。
 * <b>默认空 = 不输出该标签</b>，保持既有 series 不变；配置后进程导出的全部指标（含 JVM 指标）
 * 都带 {@code release_group}。组名白名单与登录/客户端/GM 对齐（{@code [A-Za-z0-9_.-]{1,32}}）。
 * 该值在进程启动时固定，同进程换组需重启（符合「进程组 × 区服单元」隔离边界）。
 *
 * @param port         监听端口；{@code 0} 表示由系统分配（仅测试/临时排查）
 * @param bindAddress  绑定地址，非空白
 * @param releaseGroup 发布组标签；空串 = 不输出。非空时必须匹配 {@code [A-Za-z0-9_.-]{1,32}}
 */
public record MetricsConfig(int port, String bindAddress, String releaseGroup) {

    /** 端口系统属性；部署脚本与使用手册按此名设置。 */
    public static final String PORT_PROPERTY = "com.zyd.game.metrics.port";

    /** 绑定地址系统属性。 */
    public static final String BIND_ADDRESS_PROPERTY = "com.zyd.game.metrics.bindAddress";

    /** release_group 标签系统属性（可选，默认不设置）。 */
    public static final String RELEASE_GROUP_PROPERTY = "com.zyd.game.metrics.releaseGroup";

    /** 业务 XML 里的端口键。 */
    public static final String XML_KEY_PORT = "MetricsPort";

    /** 业务 XML 里的绑定地址键。 */
    public static final String XML_KEY_BIND_ADDRESS = "MetricsBindAddress";

    /** 业务 XML 里的 release_group 键（可选）。 */
    public static final String XML_KEY_RELEASE_GROUP = "MetricsReleaseGroup";

    /** 默认只监听回环地址。 */
    public static final String DEFAULT_BIND_ADDRESS = "127.0.0.1";

    /** 组名白名单，与 loginserver / 客户端 / GM 的组名口径一致。 */
    public static final String RELEASE_GROUP_PATTERN = "[A-Za-z0-9_.-]{1,32}";

    public MetricsConfig {
        if (port < 0 || port > 65_535) {
            throw new IllegalArgumentException("metrics 端口必须在 0–65535 之间：" + port);
        }
        if (bindAddress == null || bindAddress.isBlank()) {
            throw new IllegalArgumentException("metrics 绑定地址不能为空（默认 " + DEFAULT_BIND_ADDRESS + "）");
        }
        bindAddress = bindAddress.trim();
        if (releaseGroup == null) {
            releaseGroup = "";
        } else {
            releaseGroup = releaseGroup.trim();
            if (!releaseGroup.isEmpty() && !releaseGroup.matches(RELEASE_GROUP_PATTERN)) {
                throw new IllegalArgumentException(RELEASE_GROUP_PROPERTY + " / " + XML_KEY_RELEASE_GROUP
                        + " 只允许 [A-Za-z0-9_.-] 且长度 1–32：" + releaseGroup);
            }
        }
    }

    /** 兼容旧调用：不启用进程侧 release_group 标签（由 Prometheus 抓取侧标签提供）。 */
    public MetricsConfig(int port, String bindAddress) {
        this(port, bindAddress, "");
    }

    /**
     * 按「{@code -D} 优先、XML 兜底」读取配置。
     *
     * @return 未配置端口时为空（不启用）；配了但不合法时抛 {@link IllegalArgumentException}
     */
    public static Optional<MetricsConfig> fromSettings() {
        String portText = firstNonBlank(System.getProperty(PORT_PROPERTY),
                RuntimeSettings.xmlValue(XML_KEY_PORT).orElse(null));
        if (portText == null) {
            return Optional.empty();
        }
        int port;
        try {
            port = Integer.parseInt(portText.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(PORT_PROPERTY + " / " + XML_KEY_PORT
                    + " 不是合法整数端口：" + portText, e);
        }
        String bind = firstNonBlank(System.getProperty(BIND_ADDRESS_PROPERTY),
                RuntimeSettings.xmlValue(XML_KEY_BIND_ADDRESS).orElse(null));
        String releaseGroup = firstNonBlank(System.getProperty(RELEASE_GROUP_PROPERTY),
                RuntimeSettings.xmlValue(XML_KEY_RELEASE_GROUP).orElse(null));
        return Optional.of(new MetricsConfig(port, bind == null ? DEFAULT_BIND_ADDRESS : bind,
                releaseGroup == null ? "" : releaseGroup));
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first.trim();
        }
        return second == null || second.isBlank() ? null : second.trim();
    }
}
