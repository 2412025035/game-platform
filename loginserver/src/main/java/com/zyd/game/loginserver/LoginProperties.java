package com.zyd.game.loginserver;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 网关配置（{@code login.*}）。
 *
 * <p><b>多环境模型</b>：本文件顶层所有字段是<b>共享默认配置</b>；
 * {@code login.environments[]} 声明进程内服务的环境（正整数 {@code id}），
 * 每个环境可按配置块整体覆盖（未写的块继承顶层共享值，显式指向同一资源即复用）。
 * 未配置 {@code environments} 时等价于只有一个环境 {@code 1}，全部使用顶层配置。
 *
 * <p><b>缺配置的表现必须是启动失败并指名是哪一项</b>，而不是静默降级：
 * 没有 Redis 就签不出会话，没有区服目录就选不了服。
 *
 * @param session      会话凭证
 * @param redis        会话 Redis（与游戏服共享同一实例，节点别名 {@code session}）
 * @param zones        区服目录（兜底：配置化的只读目录；配了 {@code resource} 时以资源库为准）
 * @param account      内部契约对端（账号/用户解析）
 * @param resource     资源库（区服目录、包状态与公共配置的真实来源；为空时退回 {@code zones}）
 * @param product      产品短名（信号键前缀 {@code rs:<product>:sig:...}）；空 = {@code default}
 * @param mobile       手机端 / 客户端上报参数
 * @param canary       灰度分流（区服可见性与规则快照分组）；未配置 = 全部走默认组
 * @param packageState 包状态/公共配置刷新参数
 * @param risk         风控准入参数（快照分组）
 * @param environments 多环境声明；空 = 单一环境 {@code 1}
 */
@ConfigurationProperties(prefix = "login")
public record LoginProperties(Session session, Redis redis, List<Zone> zones, Account account,
                              Resource resource, RateLimit rateLimit, Channel channel, IpRisk ipRisk,
                              Challenge challenge, Trust trust, String product, Mobile mobile, Canary canary,
                              PackageState packageState, Risk risk, List<Environment> environments) {

    /**
     * 包状态的缺省刷新周期（毫秒）。
     */
    public static final long DEFAULT_PACKAGE_STATE_REFRESH_MS = 30_000L;

    /**
     * 未配置 {@code CommonConfig.defaultPackageVersion} 时的包版本。
     */
    public static final String DEFAULT_PACKAGE_VERSION = "1.0";

    /**
     * 规范构造器（Spring 绑定用它）。
     */
    @org.springframework.boot.context.properties.bind.ConstructorBinding
    public LoginProperties {
        zones = zones == null ? List.of() : List.copyOf(zones);
        rateLimit = rateLimit == null ? RateLimit.disabled() : rateLimit;
        channel = channel == null ? Channel.none() : channel;
        ipRisk = ipRisk == null ? IpRisk.disabled() : ipRisk;
        challenge = challenge == null ? Challenge.disabled() : challenge;
        trust = trust == null ? Trust.disabled() : trust;
        mobile = mobile == null ? Mobile.DEFAULT : mobile;
        product = product == null || product.isBlank()
                ? com.zyd.game.risk.RiskEntitySignal.DEFAULT_PRODUCT : product.trim();
        canary = canary == null ? Canary.disabled() : canary;
        packageState = packageState == null ? PackageState.DEFAULT : packageState;
        risk = risk == null ? Risk.DEFAULT : risk;
        if (environments == null || environments.isEmpty()) {
            environments = List.of(Environment.inherit(1));
        } else {
            Set<Integer> ids = new HashSet<>();
            for (Environment env : environments) {
                if (env == null) {
                    throw new IllegalArgumentException("login.environments 不允许 null 元素");
                }
                if (!ids.add(env.id())) {
                    throw new IllegalArgumentException("login.environments 的 id 重复：" + env.id());
                }
            }
            environments = List.copyOf(environments);
        }
    }

    /**
     * 某环境的生效配置：未覆盖的块继承顶层共享值，结果不再带 {@code environments}。
     */
    public LoginProperties effectiveFor(Environment env) {
        if (env == null) {
            throw new IllegalArgumentException("env 不能为 null");
        }
        return new LoginProperties(
                env.session() != null ? env.session() : session,
                env.redis() != null ? env.redis() : redis,
                env.zones() != null ? env.zones() : zones,
                env.account() != null ? env.account() : account,
                env.resource() != null ? env.resource() : resource,
                env.rateLimit() != null ? env.rateLimit() : rateLimit,
                env.channel() != null ? env.channel() : channel,
                env.ipRisk() != null ? env.ipRisk() : ipRisk,
                env.challenge() != null ? env.challenge() : challenge,
                env.trust() != null ? env.trust() : trust,
                env.product() != null && !env.product().isBlank() ? env.product() : product,
                env.mobile() != null ? env.mobile() : mobile,
                env.canary() != null ? env.canary() : canary,
                packageState, risk, List.of());
    }

    /**
     * 可登录区服（保持配置顺序）。
     */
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
     * 一个环境对共享配置的覆盖块。
     *
     * <p>每个字段为 {@code null} = 继承顶层共享值；非 {@code null} = 整块使用本环境的值
     * （例如 {@code redis} 写了就必须包含完整连接参数，缺失由启动校验指名）。
     *
     * @param id 环境 id（正整数，路径 {@code /login/{envId}/*} 使用）
     */
    public record Environment(Integer id, Session session, Redis redis, List<Zone> zones, Account account,
                              Resource resource, RateLimit rateLimit, Channel channel, IpRisk ipRisk,
                              Challenge challenge, Trust trust, String product, Mobile mobile, Canary canary) {

        public Environment {
            if (id == null || id <= 0) {
                throw new IllegalArgumentException("login.environments[].id 必须是正整数：" + id);
            }
        }

        /**
         * 全部继承共享配置的环境（用于缺省单一环境 1）。
         */
        public static Environment inherit(int id) {
            return new Environment(id, null, null, null, null, null, null, null, null, null, null,
                    null, null, null);
        }
    }

    /**
     * 包状态/公共配置刷新参数（{@code login.package-state.*}）。
     *
     * @param refreshMs 周期刷新毫秒（默认 30000）
     */
    public record PackageState(long refreshMs) {

        public static final PackageState DEFAULT = new PackageState(DEFAULT_PACKAGE_STATE_REFRESH_MS);

        public PackageState {
            if (refreshMs <= 0) {
                refreshMs = DEFAULT_PACKAGE_STATE_REFRESH_MS;
            }
        }
    }

    /**
     * 风控准入参数（{@code login.risk.*}）。
     *
     * @param snapshotGroup 快照分组（{@code risk:snapshot:{group}}）；空白 = {@code default}
     */
    public record Risk(String snapshotGroup) {

        public static final Risk DEFAULT = new Risk("default");

        public Risk {
            snapshotGroup = snapshotGroup == null || snapshotGroup.isBlank()
                    ? "default" : snapshotGroup.trim();
        }
    }

    /**
     * 灰度分流配置（{@code login.canary.*}）。
     *
     * <p><b>为什么按「账号 + 客户端版本」的稳定哈希分桶</b>：同一账号在同一客户端版本上必须
     * 每次都落进同一组，否则玩家会在两个区服地址之间来回跳（换服 = 换角色）。稳定哈希保证
     * 「改配置之前分组不变」，而改百分比只是移动阈值，天然可回滚。
     *
     * <p><b>区服标签</b>：目录里的区服（静态配置的 {@code tag} 或资源库
     * {@code zoneconfig.Tags}）可写 {@code canary:<组名>}，声明「这个区只对某组可见」。
     * 没有标签的区服对所有组可见，所以未配置灰度时行为与之前完全一致。
     *
     * @param enabled         是否启用分流；关闭时全部落 {@code default}
     * @param groups          灰度组：组名 → 覆盖百分比（0..100）；不在表里的组为 0%
     * @param versionGroups   客户端版本 → 组名（精确匹配）；命中时优先于百分比
     * @param tagPrefix       区服标签前缀（默认 {@code canary:}）
     * @param snapshotGroupOf 组 → 风控快照分组（{@code risk:snapshot:{group}}；缺省 = 组名本身）
     */
    public record Canary(boolean enabled, Map<String, Integer> groups, Map<String, String> versionGroups,
                         String tagPrefix, Map<String, String> snapshotGroupOf) {

        public static final String DEFAULT_TAG_PREFIX = "canary:";

        public Canary {
            groups = groups == null ? Map.of() : Map.copyOf(groups);
            versionGroups = versionGroups == null ? Map.of() : Map.copyOf(versionGroups);
            snapshotGroupOf = snapshotGroupOf == null ? Map.of() : Map.copyOf(snapshotGroupOf);
            tagPrefix = tagPrefix == null || tagPrefix.isBlank() ? DEFAULT_TAG_PREFIX : tagPrefix.trim();
            for (Map.Entry<String, Integer> entry : groups.entrySet()) {
                if (!validGroupName(entry.getKey())) {
                    throw new IllegalArgumentException("login.canary.groups 组名非法（需要 [A-Za-z0-9_.-]{1,32}）："
                            + entry.getKey());
                }
                if (entry.getValue() == null || entry.getValue() < 0 || entry.getValue() > 100) {
                    throw new IllegalArgumentException("login.canary.groups 百分比必须在 0..100：" + entry);
                }
            }
            for (Map.Entry<String, String> entry : versionGroups.entrySet()) {
                if (!validGroupName(entry.getValue())) {
                    throw new IllegalArgumentException("login.canary.versionGroups 组名非法：" + entry);
                }
            }
        }

        /**
         * 关闭灰度（全部落默认组）。
         */
        public static Canary disabled() {
            return new Canary(false, Map.of(), Map.of(), DEFAULT_TAG_PREFIX, Map.of());
        }

        /** 与客户端 groups.ts / GM AssetReleaseStore 的组名口径一致（允许 . 且最长 32）。 */
        private static boolean validGroupName(String name) {
            return name != null && name.matches("[A-Za-z0-9_.-]{1,32}");
        }
    }

    /**
     * 手机端 / 客户端上报参数。
     *
     * <p>手机时钟漂移比桌面大：默认允许 10 分钟的 {@code clientTs} 偏差
     * （桌面口径是 5 分钟）。它只决定「这条上报值不值得分析」，不参与安全决策。
     *
     * @param maxClockSkewMs 客户端时间戳允许的最大偏差（毫秒）
     */
    public record Mobile(long maxClockSkewMs) {

        public static final Mobile DEFAULT = new Mobile(10 * 60_000L);

        public Mobile {
            if (maxClockSkewMs <= 0) {
                maxClockSkewMs = DEFAULT.maxClockSkewMs;
            }
        }
    }

    /**
     * 资源库连接（只读：{@code zoneconfig} / {@code zoneunit} / {@code nodeconfig}）。
     *
     * <p><b>为什么网关直连资源库读目录</b>：目录是公共只读配置，不属于任何「状态所有者」；
     * 账号/用户库才必须经 {@code server-rpc}（见 archive/plans/done/login-gateway-plan.md §6）。
     *
     * @param url       JDBC URL（MySQL 需带 {@code permitMysqlScheme=true}）
     * @param user      数据库账号
     * @param password  数据库口令（不进日志）
     * @param driver    JDBC 驱动类名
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
     * @param name     节点别名，必须是 {@code session}（与游戏服同一节点）
     * @param host     Redis 地址
     * @param port     Redis 端口
     * @param database Redis 逻辑库编号（默认 0）；多环境复用同一 Redis 时必须按环境使用不同编号
     */
    public record Redis(String name, String host, int port, int database, int maxTotal, int maxIdle,
                        long maxWaitMillis, int connectionTimeoutMs, int soTimeoutMs) {

        /**
         * 规范构造器（Spring 绑定用它）。
         */
        @org.springframework.boot.context.properties.bind.ConstructorBinding
        public Redis {
            if (database < 0) {
                throw new IllegalArgumentException("login.redis.database 不能为负：" + database);
            }
        }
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
     * @param tag        灰度标签（资源库来自 {@code zoneconfig.Tags}，静态目录可手写）；
     *                   含 {@code canary:<组>} 表示只对该灰度组可见，空 = 对所有组可见
     */
    public record Zone(int zoneId, int zoneUnitId, String name, String hostPort, boolean open, String peer,
                       String tag) {

        /**
         * 兼容没有标签的调用点：等价于对所有灰度组可见。
         */
        public Zone(int zoneId, int zoneUnitId, String name, String hostPort, boolean open, String peer) {
            this(zoneId, zoneUnitId, name, hostPort, open, peer, "");
        }

        /**
         * 规范构造器（Spring 绑定用它；存在多个构造器时必须显式标注）。
         */
        @org.springframework.boot.context.properties.bind.ConstructorBinding
        public Zone {
            tag = tag == null ? "" : tag.trim();
        }
    }

    /**
     * @param peer       游戏服地址 {@code host:port}
     * @param token      互调口令（对端配了 userCall.token 时必须一致）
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
     * @param enabled             是否启用
     * @param permitsPerSecond    每秒补充的令牌数（桶容量同为该值，即允许的瞬时突发）
     * @param maxClients          跟踪的客户端地址上限（超过后淘汰最久未用的，防止被伪造地址撑爆内存）
     * @param trustForwardedFor   是否信任 {@code X-Forwarded-For}。
     *                            <b>只在网关位于受信反向代理之后时</b>才可打开：否则客户端可以随意伪造来源地址，
     *                            限流与审计都会记错人
     * @param sharedWindowSeconds 跨实例共享计数的窗口（秒）；{@code 0} = 不启用共享计数
     * @param sharedSoftLimit     共享计数的软阈值（超过要求人机校验）
     * @param sharedHardLimit     共享计数的硬阈值（超过直接拒绝）
     */
    public record RateLimit(boolean enabled, double permitsPerSecond, int maxClients, boolean trustForwardedFor,
                            int sharedWindowSeconds, long sharedSoftLimit, long sharedHardLimit) {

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

        /**
         * 关闭限流。
         */
        public static RateLimit disabled() {
            return new RateLimit(false, 0, 10_000, false, 0, 0, 0);
        }

        /**
         * 是否启用跨实例共享计数（需要同时打开限流与正窗口）。
         */
        public boolean sharedEnabled() {
            return enabled && sharedWindowSeconds > 0;
        }
    }

    /**
     * IP 号段风险（登录入口）。
     *
     * <p><b>为什么不直接拒绝</b>：IP 是共享的（网吧、公司出口、运营商 NAT、加速器），
     * 命中数据中心/代理段最多要求一次人机校验，绝不单独封禁。
     *
     * @param enabled    是否启用
     * @param rangesFile 号段文件路径（每行 {@code CIDR[,类别[,标签]]}，类别为
     *                   {@code DATACENTER} / {@code PROXY} / {@code RESERVED}）；空 = 只用内置保留段
     * @param levels     类别 → 档位名 的覆盖（如 {@code DATACENTER: L4_CHALLENGE}）；空 = 用默认策略
     */
    public record IpRisk(boolean enabled, String rangesFile, Map<String, String> levels) {

        public IpRisk {
            rangesFile = rangesFile == null ? "" : rangesFile.trim();
            levels = levels == null ? Map.of() : Map.copyOf(levels);
        }

        /**
         * 关闭。
         */
        public static IpRisk disabled() {
            return new IpRisk(false, "", Map.of());
        }
    }

    /**
     * 人机校验（工作量证明）配置。
     *
     * <p><b>为什么默认关闭</b>：没有客户端实现时开启会让被挑战的玩家卡在登录界面。
     * 只有在客户端已经会解 PoW 的版本上线后才打开。
     *
     * <p><b>难度只升不降</b>：机型档位（{@code low}/{@code mid}/{@code high}）只能把难度
     * 抬到 {@code difficultyBits} 之上，不能低于它。机型提示来自客户端，天然不可信；
     * 允许自选更低难度等于让脚本谎报「我是低端机」。
     *
     * @param enabled              是否启用
     * @param difficultyBits       基准难度（前导零比特；{@link com.zyd.game.risk.ProofOfWork#MAX_DIFFICULTY_BITS} 为上限）
     * @param ttlSeconds           挑战有效期（秒）
     * @param passedTtlSeconds     通过后免挑战的时长（秒）
     * @param powDifficultyByClass 机型档位 → 难度（可空；未列出的档位用基准难度）
     */
    public record Challenge(boolean enabled, int difficultyBits, int ttlSeconds, int passedTtlSeconds,
                            Map<String, Integer> powDifficultyByClass) {

        /**
         * 机型档位的合法名字（与 risk-policy 的 mobile 段一致）。
         */
        public static final List<String> DEVICE_CLASSES = List.of("low", "mid", "high");

        public Challenge {
            if (difficultyBits < 0
                    || difficultyBits > com.zyd.game.risk.ProofOfWork.MAX_DIFFICULTY_BITS) {
                throw new IllegalArgumentException(
                        "login.challenge.difficultyBits 必须在 0.."
                                + com.zyd.game.risk.ProofOfWork.MAX_DIFFICULTY_BITS + "：" + difficultyBits);
            }
            ttlSeconds = ttlSeconds <= 0 ? 300 : ttlSeconds;
            passedTtlSeconds = passedTtlSeconds <= 0 ? 1800 : passedTtlSeconds;
            powDifficultyByClass = powDifficultyByClass == null ? Map.of() : Map.copyOf(powDifficultyByClass);
            for (Map.Entry<String, Integer> entry : powDifficultyByClass.entrySet()) {
                if (!DEVICE_CLASSES.contains(entry.getKey())) {
                    throw new IllegalArgumentException("未知机型档位：" + entry.getKey()
                            + "（允许 " + DEVICE_CLASSES + "）");
                }
                if (entry.getValue() == null || entry.getValue() < 0
                        || entry.getValue() > com.zyd.game.risk.ProofOfWork.MAX_DIFFICULTY_BITS) {
                    throw new IllegalArgumentException("机型难度越界：" + entry);
                }
            }
        }

        /**
         * 兼容旧配置：没有机型档位表。
         */
        public Challenge(boolean enabled, int difficultyBits, int ttlSeconds, int passedTtlSeconds) {
            this(enabled, difficultyBits, ttlSeconds, passedTtlSeconds, Map.of());
        }

        /**
         * 关闭。
         */
        public static Challenge disabled() {
            return new Challenge(false, 0, 300, 1800);
        }

        /**
         * 某机型档位的实际难度：不超过基准难度的档位被抬到基准（只升不降）。
         *
         * @param deviceClass 机型档位提示（可空 / 未知 = 基准难度）
         */
        public int difficultyFor(String deviceClass) {
            Integer hint = deviceClass == null ? null : powDifficultyByClass.get(deviceClass);
            return hint == null ? difficultyBits : Math.max(difficultyBits, hint);
        }
    }

    /**
     * 账号信任分级（基础 / 可信）。
     *
     * <p><b>为什么默认关闭</b>：档位一旦被业务用于领奖/入盟/交易门槛，打开前必须先有对应的
     * 业务侧消费方与降级方案；当前只做登录期评估与返回。
     *
     * @param enabled              是否启用
     * @param minConsecutiveDays   升到可信所需的最少连续登录天数
     * @param maxAccountsPerDevice 同一设备上允许的账号数上限
     */
    public record Trust(boolean enabled, int minConsecutiveDays, long maxAccountsPerDevice) {

        public Trust {
            if (minConsecutiveDays <= 0) {
                minConsecutiveDays = 3;
            }
            if (maxAccountsPerDevice <= 0) {
                maxAccountsPerDevice = 3;
            }
        }

        /**
         * 关闭。
         */
        public static Trust disabled() {
            return new Trust(false, 3, 3);
        }

        /**
         * 对应的纯策略。
         */
        public com.zyd.game.risk.AccountTrustPolicy toPolicy() {
            return new com.zyd.game.risk.AccountTrustPolicy(minConsecutiveDays, maxAccountsPerDevice);
        }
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

        /**
         * 未配置任何渠道（校验器会拒绝所有请求）。
         */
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
     * @param url               验签地址（必须是 http/https）
     * @param connectTimeoutMs  连接超时
     * @param readTimeoutMs     读超时
     * @param channelIdField    应答里渠道 id 的字段名（默认 {@code channelID}）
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
