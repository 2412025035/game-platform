package com.zyd.game.misc.consts;

/**
 * <b>公共配置的键名</b>：自有实现（2026-11-12）。
 *
 * <p><b>这些字符串是数据库里的键</b>（表 {@code CommonConfig}，库组 {@code resource}），
 * 不是内部常量：改一个字符，读到的就是「不存在」→ 落到代码里的默认值 →
 * 表现为「配了没生效」，而日志一条都不报。所以值必须与线上既有键名逐字节一致。
 *
 * <p><b>大小写是不统一的，不要「顺手统一」</b>：线上既有键名就是
 * {@code IdCardValidatorURL} / {@code EnableAddictionManager}（首字母大写）与
 * {@code gameId} / {@code defaultEnv}（小驼峰）混用。
 * 按风格统一等于把所有配置改成「读不到」。
 *
 * <p><b>只收录本模块真正用到的 15 个键</b>。新增时必须取线上真实键名（不要按风格猜），
 * 再补进本类。
 *
 * <p><b>并发</b>：{@link CommonConfigKey} 不可变，常量在类初始化时建好，可安全共享。
 */
public final class CommonConfigKeys {

    /**
     * 心跳 / 区服状态写库用内存库组（{@code DbNames.MEMORY}）而不是资源库组（缺省 false）。
     *
     * <p>语义与外部 {@code HeartbeatDbManager} 一致：{@code true} → {@code MEMORY}，
     * 否则 → {@code RESOURCE}。改动它等于改「ZonePlatformState / 区服心跳写到哪个库」，
     * 部署方要同时确认那个库组存在。
     */
    public static final CommonConfigKey ENABLE_MEMORY_DB_KEY = new CommonConfigKey("enableMemoryDb");

    /** 事件监控采样间隔（{@code -1} 表示不采样）。 */
    public static final CommonConfigKey MAIN_SERVER_EVENT_MONITOR_SAMPLE_INTERNAL =
            new CommonConfigKey("mainServerEventMonitorSampleInternal");

    /** 需要做防沉迷的包 id 列表（逗号分隔）。 */
    public static final CommonConfigKey NEED_PREVENT_ADDICTION_PACKAGE_IDS =
            new CommonConfigKey("needPreventAddictionPackageIds");

    /** 身份证校验服务的地址。 */
    public static final CommonConfigKey ID_CARD_VALIDATOR_URL = new CommonConfigKey("IdCardValidatorURL");

    /** 身份证校验服务的 appCode。 */
    public static final CommonConfigKey ID_CARD_VALIDATOR_APP_CODE = new CommonConfigKey("IdCardValidatorAppCode");

    /** 是否启用身份证校验（缺省 true）。 */
    public static final CommonConfigKey USE_ID_CARD_VALIDATOR = new CommonConfigKey("UseIdCardValidator");

    /** 游戏 id（登录回包里带给客户端）。 */
    public static final CommonConfigKey GAME_ID = new CommonConfigKey("gameId");

    /** 默认环境 id（缺省 1）。 */
    public static final CommonConfigKey DEFAULT_ENV_ID = new CommonConfigKey("defaultEnv");

    /** 默认包版本（缺省 {@code 1.0}）。 */
    public static final CommonConfigKey DEFAULT_PACKAGE_VERSION = new CommonConfigKey("defaultPackageVersion");

    /** 是否启用防沉迷踢人（缺省 false）。 */
    public static final CommonConfigKey ENABLE_ADDICTION_MANAGER = new CommonConfigKey("EnableAddictionManager");

    /** 微信客户端版本（登录前置校验用）。 */
    public static final CommonConfigKey WECHAT_CLIENT_VERSION = new CommonConfigKey("wechatClientVersion");

    /** 禁止登录的区服（逗号分隔）。 */
    public static final CommonConfigKey DISABLE_LOGIN_ZONE = new CommonConfigKey("disableLoginZone");

    /** 是否启用登录限流（缺省 false）。 */
    public static final CommonConfigKey ENABLE_LIMIT_LOGIN = new CommonConfigKey("enableLimitLogin");

    /** 登录限流的账号白名单（逗号分隔）。 */
    public static final CommonConfigKey ACCOUNT_ID_WHITE_LIST = new CommonConfigKey("accountIdWhiteList");

    /** 登录限流的 IP 白名单（逗号分隔）。 */
    public static final CommonConfigKey IP_WHITE_LIST = new CommonConfigKey("ipWhiteList");

    private CommonConfigKeys() {
    }

    /**
     * 一个配置键。<b>只包装字符串</b>，不做 trim / 大小写归一 / 前缀拼接 ——
     * 外部实现就是这样，任何"顺手规整"都会让键名与数据库对不上。
     */
    public static final class CommonConfigKey {

        private final String key;

        CommonConfigKey(String key) {
            this.key = key;
        }

        public String getKey() {
            return key;
        }

        @Override
        public String toString() {
            return key;
        }
    }
}
