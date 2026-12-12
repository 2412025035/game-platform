package com.zyd.game.gameserver.peer;

import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;

import com.zyd.game.gameserver.config.RuntimeSettings;

/**
 * <b>游戏服作为互调服务端的配置</b>：只决定监听端口。
 *
 * <p><b>定位</b>：内部实现，由 {@link PeerService#startIfConfigured} 使用；单独成类是为了让
 * 「键名 / 默认值 / 校验」能被用例直接钉住 —— 这几项配错的表现是「对端调过来一律 UNAVAILABLE」，
 * 而本进程日志里只有一行「已启动」，看不出端口配错了。
 *
 * <p><b>默认关闭</b>：{@link #CONFIG_PATH_PROPERTY} 未设置 = 不监听（只打一行 INFO）。
 * 与仓库「加密能力默认关闭」同一条：升级一次部署不该因为少配一个键就起不来。
 *
 * <p><b>为什么 {@code listenPort} 没有默认值</b>：给一个默认端口等于让两个进程可能抢同一个端口，
 * 或者更糟 —— 接到本该发给别的进程的调用。端口必须由部署方显式给（`0` 只用于用例与本地调试：
 * 由系统分配，`READY`/启动日志报实际端口）。
 *
 * <p><b>为什么没有 {@code bindHost}</b>：传输底座（{@code RpcServer}）目前只能按端口绑全网卡
 * （{@code NettyServerBuilder.forPort}）。加一个「看起来能限制来源」的键而实际不生效，
 * 比没有这个键更危险 —— 要限制来源请用防火墙或 gRPC 拦截器。
 *
 * <p><b>并发</b>：不可变记录，可跨线程共享。
 */
public record PeerServiceConfig(int listenPort) {

    /**
     * 配置文件的系统属性名。
     *
     * <p><b>为什么公开</b>：部署方要按这个名字设 {@code -D}，部署文档要按它写；
     * 写成包内可见会逼出第二份字符串字面量，而漂移的表现是「设了没生效」。
     */
    public static final String CONFIG_PATH_PROPERTY = "com.zyd.game.peer.serviceConfigPath";

    static final String KEY_LISTEN_PORT = "listenPort";

    /**
     * 业务 XML 里的同名开关（{@code msConfig.xml} 的 {@code <KeyValueBatch>}）。
     *
     * <p>只补「{@code -D} 未设」的情况：显式属性永远优先，部署方行为不变。
     */
    static final String XML_KEY_LISTEN_PORT = "PeerServiceListenPort";

    /**
     * 未配置端口时监听的端口。
     *
     * <p>与 {@code TCPSeverPort}（60201）错开，避免单机多进程时抢同一个端口；
     * 多开或生产部署用 XML / {@code -D} 显式指定。
     */
    public static final int DEFAULT_LISTEN_PORT = 60210;

    static final Set<String> KNOWN_KEYS = new LinkedHashSet<>(List.of(KEY_LISTEN_PORT));

    public PeerServiceConfig {
        if (listenPort < 0 || listenPort > 65535) {
            throw new IllegalArgumentException("listenPort 越界（0..65535，0 = 系统分配）：" + listenPort);
        }
    }

    /**
     * 按系统属性读配置；{@code -D} 未设时回落到业务 XML 的 {@code PeerServiceListenPort}。
     *
     * @return 未配置时返回 {@link Optional#empty()}；配置了但读不出 / 不合法时<b>抛</b>
     * @throws IllegalArgumentException 配置非法（消息里带来源与全部问题）
     * @throws UncheckedIOException     文件读不了
     */
    public static Optional<PeerServiceConfig> loadConfigured() {
        String path = System.getProperty(CONFIG_PATH_PROPERTY);
        if (path == null || path.isBlank()) {
            Properties fromXml = RuntimeSettings.fromXml(KEY_LISTEN_PORT, XML_KEY_LISTEN_PORT);
            if (fromXml.isEmpty()) {
                // 默认启用：没配端口就用默认端口，而不是「不监听」。多开进程时用 XML 或 -D 改。
                return Optional.of(new PeerServiceConfig(DEFAULT_LISTEN_PORT));
            }
            return Optional.of(parse(fromXml, "业务 XML（" + XML_KEY_LISTEN_PORT + "）"));
        }
        Path file = Path.of(path);
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(reader);
        } catch (IOException e) {
            throw new UncheckedIOException("读不了互调服务端配置 " + file.toAbsolutePath().normalize()
                    + "（来自 -D" + CONFIG_PATH_PROPERTY + "=" + path + "）", e);
        }
        return Optional.of(parse(properties, file));
    }

    /**
     * 解析并校验：一次报出<b>全部</b>问题。
     *
     * @param properties 已读入的配置
     * @param source     配置文件路径（只用于报错定位；不读它）
     * @return 校验通过的配置
     * @throws IllegalArgumentException 有任何缺键或非法值
     */
    public static PeerServiceConfig parse(Properties properties, Path source) {
        return parse(properties, source.toAbsolutePath().normalize().toString());
    }

    /** 同上，{@code source} 只用于报错定位（可以是文件路径，也可以是「业务 XML（Key）」）。 */
    private static PeerServiceConfig parse(Properties properties, String source) {
        Objects.requireNonNull(properties, "properties");
        Objects.requireNonNull(source, "source");

        List<String> problems = new ArrayList<>();
        for (String key : properties.stringPropertyNames()) {
            if (!KNOWN_KEYS.contains(key)) {
                problems.add("不认识的键「" + key + "」（拼错了？已知键：" + String.join(" / ", KNOWN_KEYS) + "）");
            }
        }

        String value = properties.getProperty(KEY_LISTEN_PORT);
        Integer listenPort = null;
        if (value == null || value.isBlank()) {
            problems.add("缺少必填键「" + KEY_LISTEN_PORT + "」（对端要按这个端口调进来；0 = 系统分配，只用于用例与本地调试）");
        } else {
            try {
                listenPort = Integer.valueOf(value.trim());
                if (listenPort < 0 || listenPort > 65535) {
                    problems.add("「" + KEY_LISTEN_PORT + "」越界（0..65535）：" + listenPort);
                }
            } catch (NumberFormatException e) {
                problems.add("「" + KEY_LISTEN_PORT + "」=「" + value + "」不是整数");
            }
        }

        if (!problems.isEmpty()) {
            StringBuilder text = new StringBuilder("互调服务端配置有 ").append(problems.size())
                    .append(" 处问题（来源：").append(source).append("）：");
            for (String problem : problems) {
                text.append(System.lineSeparator()).append("  - ").append(problem);
            }
            throw new IllegalArgumentException(text.toString());
        }
        return new PeerServiceConfig(listenPort);
    }
}
