package com.zyd.game.loginserver.ip;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.zyd.game.risk.IpRange;
import com.zyd.game.risk.IpRangeKind;
import com.zyd.game.risk.IpRanges;
import com.zyd.game.risk.IpRisk;
import com.zyd.game.risk.IpRiskPolicy;
import com.zyd.game.risk.RiskLevel;

/**
 * <b>登录网关的 IP 风险入口</b>：加载号段表，把一个客户端地址换算成 {@link IpRisk}。
 *
 * <h2>为什么在登录网关上</h2>
 * 这是「未认证请求」唯一的入口，也是批量注册最先打到的地方。它只提高验证等级
 * （挑战），绝不单独封禁；真正的判定在风控服务。
 *
 * <h2>号段表从哪来</h2>
 * 启动期从文本文件读一次（每行 {@code CIDR[,类别[,标签]]}），之后不可变、查询无锁。
 * 内置的保留段（内网 / 回环 / 组播）总是生效，不需要部署方维护。
 *
 * <h2>fail-open</h2>
 * 文件缺失、某行非法、地址解析失败：都只记日志并当作「没有信息」（普通公网），
 * 绝不让登录失败。风控是附加保护。
 *
 * <p><b>并发</b>：构造后只读，可跨线程共享。
 */
public final class IpRiskService {

    /** 内置保留段：公网请求里出现它们说明配置错误或伪造。 */
    private static final List<IpRange> RESERVED = List.of(
            IpRange.parse("0.0.0.0/8", IpRangeKind.RESERVED, "this-network"),
            IpRange.parse("10.0.0.0/8", IpRangeKind.RESERVED, "private"),
            IpRange.parse("100.64.0.0/10", IpRangeKind.RESERVED, "cgnat"),
            IpRange.parse("127.0.0.0/8", IpRangeKind.RESERVED, "loopback"),
            IpRange.parse("169.254.0.0/16", IpRangeKind.RESERVED, "link-local"),
            IpRange.parse("172.16.0.0/12", IpRangeKind.RESERVED, "private"),
            IpRange.parse("192.168.0.0/16", IpRangeKind.RESERVED, "private"),
            IpRange.parse("224.0.0.0/4", IpRangeKind.RESERVED, "multicast"),
            IpRange.parse("240.0.0.0/4", IpRangeKind.RESERVED, "reserved"));

    private final boolean enabled;
    private final IpRanges ranges;
    private final IpRiskPolicy policy;

    /**
     * @param enabled 是否启用；关闭时 {@link #evaluate(String)} 恒为放行
     * @param ranges  号段表
     * @param policy  类别 → 档位
     */
    public IpRiskService(boolean enabled, IpRanges ranges, IpRiskPolicy policy) {
        this.enabled = enabled;
        this.ranges = ranges == null ? IpRanges.EMPTY : ranges;
        this.policy = policy == null ? IpRiskPolicy.DEFAULT : policy;
    }

    /**
     * 装配入口：内置保留段 + 文件号段 + 策略覆盖。
     *
     * @param enabled    是否启用
     * @param rangesFile 号段文件；空 = 只用内置保留段
     * @param levelOverrides 类别名 → 档位名（覆盖默认策略）
     * @param warn       WARN 出口（文件缺失、行非法）
     */
    public static IpRiskService load(boolean enabled, String rangesFile,
                                     Map<String, String> levelOverrides,
                                     java.util.function.Consumer<String> warn) {
        List<IpRange> all = new ArrayList<>(RESERVED);
        if (rangesFile != null && !rangesFile.isBlank()) {
            all.addAll(readRanges(Path.of(rangesFile.trim()), warn));
        } else {
            warn.accept("未配置 login.ipRisk.rangesFile：只使用内置保留段，数据中心/代理不会被识别");
        }
        Map<IpRangeKind, RiskLevel> levels = new java.util.EnumMap<>(IpRangeKind.class);
        if (levelOverrides != null) {
            levelOverrides.forEach((kind, level) -> {
                try {
                    levels.put(IpRangeKind.valueOf(kind.trim().toUpperCase()),
                            RiskLevel.valueOf(level.trim().toUpperCase()));
                } catch (RuntimeException e) {
                    warn.accept("忽略非法的 IP 风险档位覆盖：" + kind + "=" + level);
                }
            });
        }
        IpRiskPolicy policy = levels.isEmpty() ? IpRiskPolicy.DEFAULT : mergedPolicy(levels);
        return new IpRiskService(enabled, new IpRanges(all), policy);
    }

    /** 覆盖项叠在默认策略上：没写的类别保留默认值。 */
    private static IpRiskPolicy mergedPolicy(Map<IpRangeKind, RiskLevel> overrides) {
        Map<IpRangeKind, RiskLevel> merged = new java.util.EnumMap<>(IpRangeKind.class);
        for (IpRangeKind kind : IpRangeKind.values()) {
            merged.put(kind, IpRiskPolicy.DEFAULT.levelOf(kind));
        }
        merged.putAll(overrides);
        return new IpRiskPolicy(merged);
    }

    private static List<IpRange> readRanges(Path file, java.util.function.Consumer<String> warn) {
        List<IpRange> ranges = new ArrayList<>();
        if (!Files.isRegularFile(file)) {
            warn.accept("IP 号段文件不存在，按空表处理：" + file.toAbsolutePath().normalize());
            return ranges;
        }
        int lineNo = 0;
        try {
            for (String raw : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                lineNo++;
                String line = raw.trim();
                int comment = line.indexOf('#');
                if (comment >= 0) {
                    line = line.substring(0, comment).trim();
                }
                if (line.isEmpty()) {
                    continue;
                }
                String[] parts = line.split(",", -1);
                try {
                    IpRangeKind kind = parts.length > 1 && !parts[1].isBlank()
                            ? IpRangeKind.valueOf(parts[1].trim().toUpperCase())
                            : IpRangeKind.DATACENTER;
                    String label = parts.length > 2 ? parts[2].trim() : "";
                    ranges.add(IpRange.parse(parts[0], kind, label));
                } catch (RuntimeException e) {
                    warn.accept("忽略非法的 IP 号段行 " + lineNo + "：" + raw);
                }
            }
        } catch (IOException e) {
            warn.accept("读取 IP 号段文件失败（按已读部分处理）：" + file + "：" + e.getMessage());
        }
        return ranges;
    }

    /**
     * 评估一个客户端地址。
     *
     * @param client 客户端地址（可能为 {@code unknown}）
     * @return 结论；未启用时为 {@link IpRisk#clean()}
     */
    public IpRisk evaluate(String client) {
        if (!enabled) {
            return IpRisk.clean();
        }
        try {
            return policy.evaluate(ranges, client);
        } catch (RuntimeException e) {
            return IpRisk.clean();
        }
    }

    /** 是否启用。 */
    public boolean enabled() {
        return enabled;
    }

    /** 已加载的号段数（运维排查用）。 */
    public int rangeCount() {
        return ranges.size();
    }
}
