package com.zyd.game.misc.consts;

import java.util.concurrent.TimeUnit;

/**
 * <b>防沉迷常量</b>：自有实现，取代借来的
 * {@code com.cokutau.game.pjc5.misc.constant.AddictionConst}（2026-11-11）。
 *
 * <p><b>每个值都必须与借来版逐字节一致</b>，因为它们是线上口径而不是内部约定：
 * <ul>
 *   <li>{@code START_ADDICTION_HOUR} / {@code END_ADDICTION_HOUR}（22 / 8）—— 未成年人禁玩时段，
 *       与政策口径绑定；</li>
 *   <li>{@code CHECK_PERIOD_S}（180 秒）—— 同时也是 {@code UserAddictionKickOutScheduler} 的
 *       {@code @KuSchedule(period=...)}，改它等于改判定粒度；</li>
 *   <li>{@code NAME_ENCRYPT_KEY}（{@code "pjc5"}）—— 身份证姓名的加密密钥，<b>改了就读不出已存的数据</b>。
 *       它不是可以随手轮换的配置项：轮换要先写迁移；</li>
 *   <li>{@code UN_AUTH_USER_MAX_EXPERIENCE_TIME_MS} / {@code FACILITY_EXPR_PERIOD_MS} —— 未实名用户的
 *       体验时长与设备维度的统计周期。</li>
 * </ul>
 *
 * <p>校验方式见 {@code BorrowedConstantParityTest}：反射逐个比对自有类与借来类的
 * {@code public static final} 字段值。借来构件删掉时那个用例一起删。
 *
 * <p><b>注意</b>：本模块的防沉迷功能当前<b>不启用</b>（两道开关都默认关，见
 * {@code UserService#initEnableAntiAddiction()} 与
 * {@code UserAddictionKickOutScheduler#isEnableAddictionManager()}）。常量值与开关无关 ——
 * 开关关着不代表值可以随便填，否则启用那天会按错误口径踢人。
 */
public final class AddictionConst {

    /** 实名姓名允许的最大长度（校验用，超长直接判格式错误）。 */
    public static final int MAX_REAL_NAME_LENGTH = 30;

    /** 身份证校验器结果的本地缓存条数。 */
    public static final int ID_CARD_VALIDATOR_CACHE_SIZE = 1000;

    /** 未实名用户每次登录可体验的时长（1 小时）。 */
    public static final long UN_AUTH_USER_MAX_EXPERIENCE_TIME_MS = TimeUnit.HOURS.toMillis(1L);

    /** 工作日每日可玩时长（90 分钟）。 */
    public static final long DAILY_PLAY_TIME_MS_ON_WORK_DAY = 5_400_000L;

    /** 非工作日每日可玩时长（3 小时）。 */
    public static final long DAILY_PLAY_TIME_MS_NOT_ON_WORK_DAY = 10_800_000L;

    /** 禁玩时段起点（22 点）。 */
    public static final int START_ADDICTION_HOUR = 22;

    /** 禁玩时段终点（次日 8 点）。 */
    public static final int END_ADDICTION_HOUR = 8;

    /** 身份证姓名的加密密钥；<b>与已存数据绑定，不能随手轮换</b>。 */
    public static final String NAME_ENCRYPT_KEY = "pjc5";

    /** 设备维度体验时长的统计周期（15 天）。 */
    public static final long FACILITY_EXPR_PERIOD_MS = TimeUnit.DAYS.toMillis(15L);

    /** 判定周期（秒）；同时也是调度器 {@code @KuSchedule} 的 period。 */
    public static final long CHECK_PERIOD_S = 180L;

    private AddictionConst() {
    }
}
