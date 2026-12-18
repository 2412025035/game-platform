package com.zyd.game.loginserver;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 网关配置（{@code login.*}）。
 *
 * <p><b>缺配置的表现必须是启动失败并指名是哪一项</b>，而不是静默降级：
 * 没有 Redis 就签不出会话，没有区服目录就选不了服。
 *
 * @param session 会话凭证
 * @param redis   会话 Redis（与游戏服共享同一实例，节点名 {@code session}）
 * @param zones   区服目录（兜底：配置化的只读目录；配了 {@code resource} 时以资源库为准）
 * @param account 内部契约对端（账号/用户解析）
 * @param resource 资源库（区服目录的真实来源；为空时退回 {@code zones}）
 */
@ConfigurationProperties(prefix = "login")
public record LoginProperties(Session session, Redis redis, List<Zone> zones, Account account,
                              Resource resource, RateLimit rateLimit, Channel channel, IpRisk ipRisk) {

    public LoginProperties {
        zones = zones == null ? List.of() : List.copyOf(zones);
        rateLimit = rateLimit == null ? RateLimit.disabled() : rateLimit;
        channel = channel == null ? Channel.none() : channel;
        ipRisk = ipRisk == null ? IpRisk.disabled() : ipRisk;
    }

    /**
     * 资源库连接（只读：{@code zoneconfig} / {@code zoneunit} / {@code nodeconfig}）。
     *
     * <p><b>为什么网关直连资源库读目录</b>：目录是公共只读配置，不属于任何「状态所有者」；
     * 账号/用户库才必须经 {@code server-rpc}（见 docs/plans/todo/login-gateway-plan.md §6）。
     *
     * @param url      JDBC URL（MySQL 需带 {@code permitMysqlScheme=true}）
     * @param user     数据库账号
     * @param password 数据库口令（不进日志）
     * @param driver   JDBC 驱动类名
     * @param refreshMs 目录缓存刷新间隔（毫秒）
     */
    public record Resource(String url, String user, String password, String driver, long refreshMs) {
    }

    /**
     * @param ttlSeconds 会话有效期（秒）；与游戏服的 24 小时一致
     */
    public record Session(int ttlSeconds) {
    }

    /**
     * @param name 节点别名，必须是 {@code session}（与游戏服同一节点）
     * @param host Redis 地址
     * @param port Redis 端口
     */
    public record Redis(String name, String host, int port, int maxTotal, int maxIdle, long maxWaitMillis,
                        int connectionTimeoutMs, int soTimeoutMs) {
    }

    /**
     * 一个可登录的区服。
     *
     * @param zoneId     逻辑区服 id
     * @param zoneUnitId 合服单元 id（写进位置值）
     * @param name       展示名
     * @param hostPort   对外地址 {@code host:port}
     * @param open       是否开放（false = 维护/未开，列表里展示但不可选）
     * @param peer       该单元 owner 的内部互调地址；{@code null}/空 = 沿用默认 account peer。
     *                   资源库目录会用 {@code nodeconfig.PeerHostPort} 显式填充。
     */
    public record Zone(int zoneId, int zoneUnitId, String name, String hostPort, boolean open, String peer) {
    }

    /**
     * @param peer    游戏服地址 {@code host:port}
     * @param token   互调口令（对端配了 userCall.token 时必须一致）
     * @param deadlineMs 单次调用超时
     */
    public record Account(String peer, String token, long deadlineMs) {
    }

    /**
     * 按客户端地址的令牌桶限流。
     *
     * <p><b>为什么默认关闭</b>：单实例部署时它是可选的；多实例 / 公网入口时必须打开。
     * 关闭时行为与之前完全一致（不做任何计数），打开时超限回 429。
     *
     * @param enabled      是否启用
     * @param permitsPerSecond 每秒补充的令牌数（桶容量同为该值，即允许的瞬时突发）
     * @param maxClients   跟踪的客户端地址上限（超过后淘汰最久未用的，防止被伪造地址撑爆内存）
     * @param trustForwardedFor 是否信任 {@code X-Forwarded-For}。
     *        <b>只在网关位于受信反向代理之后时</b>才可打开：否则客户端可以随意伪造来源地址，
     *        限流与审计都会记错人
     * @param sharedWindowSeconds 跨实例共享计数的窗口（秒）；{@code 0} = 不启用共享计数
     * @param sharedSoftLimit 共享计数的软阈值（超过要求人机校验）
     * @param sharedHardLimit 共享计数的硬阈值（超过直接拒绝）
     */
    public record RateLimit(boolean enabled, double permitsPerSecond, int maxClients, boolean trustForwardedFor,
                            int sharedWindowSeconds, long sharedSoftLimit, long sharedHardLimit) {

        /**
         * 兼容旧配置：不带共享计数。
         */
        public RateLimit(boolean enabled, double permitsPerSecond, int maxClients, boolean trustForwardedFor) {
            this(enabled, permitsPerSecond, maxClients, trustForwardedFor, 0, 0, 0);
        }

        public RateLimit {
            if (enabled && permitsPerSecond <= 0) {
                throw new IllegalArgumentException("login.rateLimit.permitsPerSecond 必须为正：" + permitsPerSecond);
            }
            if (maxClients <= 0) {
                maxClients = 10_000;
            }
            if (sharedWindowSeconds < 0) {
                throw new IllegalArgumentException(
                        "login.rateLimit.sharedWindowSeconds 不能为负：" + sharedWindowSeconds);
            }
            if (sharedSoftLimit < 0 || sharedHardLimit < sharedSoftLimit) {
                throw new IllegalArgumentException("login.rateLimit 共享阈值非法（要求 0 <= soft <= hard）：soft="
                        + sharedSoftLimit + " hard=" + sharedHardLimit);
            }
        }

        /** 是否启用跨实例共享计数（需要同时打开限流与正窗口）。 */
        public boolean sharedEnabled() {
            return enabled && sharedWindowSeconds > 0;
        }

        /** 关闭限流。 */
        public static RateLimit disabled() {
            return new RateLimit(false, 0, 10_000, false);
        }
    }

    /**
     * IP 号段风险（登录入口）。
     *
     * <p><b>为什么不直接拒绝</b>：IP 是共享的（网吧、公司出口、运营商 NAT、加速器），
     * 命中数据中心/代理段最多要求一次人机校验，绝不单独封禁。
     *
     * @param enabled     是否启用
     * @param rangesFile  号段文件路径（每行 {@code CIDR[,类别[,标签]]}，类别为
     *                    {@code DATACENTER} / {@code PROXY} / {@code RESERVED}）；空 = 只用内置保留段
     * @param levels      类别 → 档位名 的覆盖（如 {@code DATACENTER: L4_CHALLENGE}）；空 = 用默认策略
     */
    public record IpRisk(boolean enabled, String rangesFile, Map<String, String> levels) {

        public IpRisk {
            rangesFile = rangesFile == null ? "" : rangesFile.trim();
            levels = levels == null ? Map.of() : Map.copyOf(levels);
        }

        /** 关闭。 */
        public static IpRisk disabled() {
            return new IpRisk(false, "", Map.of());
        }
    }

    /** 可登录区服（保持配置顺序）。 */
    public List<Zone> openZones() {
        List<Zone> result = new ArrayList<>();
        for (Zone zone : zones) {
            if (zone.open()) {
                result.add(zone);
            }
        }
        return result;
    }

    /**
     * 渠道 OAuth 校验配置。
     *
     * <p><b>为什么按平台分组而不是一个全局地址</b>：不同渠道的验签接口、字段名、
     * 成功码都不一样（登录服有 {@code _CKT} 与 {@code _SDK} 两套）。
     *
     * <p><b>为什么没有默认地址</b>：默认地址会让漏配的部署把玩家 token 发到错误的地方，
     * 而错误的表现可能是「登录都失败了」也可能是「登进了另一个环境」。
     *
     * @param platforms 平台标识 → 校验端点；未列出的平台一律拒绝（fail-closed）
     */
    public record Channel(Map<String, Endpoint> platforms) {

        public Channel {
            platforms = platforms == null ? Map.of() : Map.copyOf(platforms);
        }

        /** 未配置任何渠道（校验器会拒绝所有请求）。 */
        public static Channel none() {
            return new Channel(Map.of());
        }
    }

    /**
     * 一个渠道的校验端点。
     *
     * <p><b>请求格式</b>：{@code POST url}，JSON 体 {@code {"token": "..."}}。
     * <b>应答格式</b>：{@code {"code": 1, "data": {"channelID": 0, "thirdAccount": "..."}}}；
     * {@code code != 1}、缺字段、超时、非 2xx 一律视为校验失败。
     *
     * <p>字段名与成功码是<b>部署契约</b>：换渠道就换配置，不改代码。
     *
     * @param url            验签地址（必须是 http/https）
     * @param connectTimeoutMs 连接超时
     * @param readTimeoutMs  读超时
     * @param channelIdField 应答里渠道 id 的字段名（默认 {@code channelID}）
     * @param thirdAccountField 应答里第三方账号的字段名（默认 {@code thirdAccount}）
     */
    public record Endpoint(String url, int connectTimeoutMs, int readTimeoutMs,
                           String channelIdField, String thirdAccountField) {

        public Endpoint {
            channelIdField = channelIdField == null || channelIdField.isBlank() ? "channelID" : channelIdField;
            thirdAccountField = thirdAccountField == null || thirdAccountField.isBlank()
                    ? "thirdAccount" : thirdAccountField;
            connectTimeoutMs = connectTimeoutMs <= 0 ? 2_000 : connectTimeoutMs;
            readTimeoutMs = readTimeoutMs <= 0 ? 5_000 : readTimeoutMs;
        }
    }
}
