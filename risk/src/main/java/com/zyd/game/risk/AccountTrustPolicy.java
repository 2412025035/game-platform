package com.zyd.game.risk;

/**
 * <b>账号信任策略（纯计算）</b>：把几个事实换算成 {@link TrustTier}。
 *
 * <h2>为什么要实名 + 连续登录 + 设备账号数三件事同时满足</h2>
 * 单看任何一项都太便宜：实名可以买，连续登录可以挂机，设备账号数可以被伪造。
 * 三项叠加时，批量刷号的成本被显著抬高（每个号都要实名、都要养、都不能挤在一台设备上）。
 *
 * <h2>为什么设备账号数超限只降为「基础」而不是打标</h2>
 * 网吧、家庭共享会让一台设备上有很多正常账号。所以这里只决定「能不能立刻享受可信待遇」，
 * 不做任何处置判定；真正的处置交给评分（{@link RiskScoringRules}）。
 *
 * <h2>为什么不可信一侧永远是保守的</h2>
 * 任何一项缺失（未实名、天数不够、设备数未知）都回到 {@link TrustTier#BASIC}，
 * 而不是「未知就放行」。
 *
 * <p><b>并发</b>：不可变，可跨线程共享。
 */
public final class AccountTrustPolicy {

    private final int minConsecutiveDays;
    private final long maxAccountsPerDevice;

    /**
     * @param minConsecutiveDays  升到可信所需的最少连续登录天数（必须为正）
     * @param maxAccountsPerDevice 同一设备上允许的账号数上限（超过则不可信；必须为正）
     */
    public AccountTrustPolicy(int minConsecutiveDays, long maxAccountsPerDevice) {
        if (minConsecutiveDays <= 0) {
            throw new IllegalArgumentException("minConsecutiveDays 必须为正：" + minConsecutiveDays);
        }
        if (maxAccountsPerDevice <= 0) {
            throw new IllegalArgumentException("maxAccountsPerDevice 必须为正：" + maxAccountsPerDevice);
        }
        this.minConsecutiveDays = minConsecutiveDays;
        this.maxAccountsPerDevice = maxAccountsPerDevice;
    }

    /** 默认策略：连续 3 天、单设备最多 3 个账号。 */
    public static AccountTrustPolicy defaults() {
        return new AccountTrustPolicy(3, 3);
    }

    /**
     * 评估。
     *
     * @param realName       是否有有效实名
     * @param consecutiveDays 连续登录天数（含今天）
     * @param accountsOnDevice 该设备上累计关联的账号数；{@code 0} = 未知（视为不满足）
     * @return 档位
     */
    public TrustTier evaluate(boolean realName, int consecutiveDays, long accountsOnDevice) {
        if (!realName) {
            return TrustTier.BASIC;
        }
        if (consecutiveDays < minConsecutiveDays) {
            return TrustTier.BASIC;
        }
        if (accountsOnDevice <= 0 || accountsOnDevice > maxAccountsPerDevice) {
            return TrustTier.BASIC;
        }
        return TrustTier.TRUSTED;
    }

    /** 连续登录天数门槛。 */
    public int minConsecutiveDays() {
        return minConsecutiveDays;
    }

    /** 单设备账号数上限。 */
    public long maxAccountsPerDevice() {
        return maxAccountsPerDevice;
    }
}
