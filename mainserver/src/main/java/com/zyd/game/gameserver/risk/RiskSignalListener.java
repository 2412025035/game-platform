package com.zyd.game.gameserver.risk;

import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import com.zyd.game.engine.api.session.Session;
import com.zyd.game.gameserver.user.User;
import com.zyd.game.risk.CommandType;
import com.zyd.game.risk.RiskLevel;
import com.zyd.game.risk.RiskSignalResult;
import com.zyd.game.risk.WhitelistEntry;
import com.zyd.game.risk.WhitelistTargetType;

/**
 * <b>把守卫的信号端口接到采集器上</b>：补上 accountId、白名单与时钟，然后入队。
 *
 * <h2>为什么 accountId 从这里取</h2>
 * 会话上已加载的玩家数据（{@code UserPropKey.USER_DATA}）里带着账号 id，
 * 读它是内存操作；缺失时传 0，<b>绝不为了补一个字段去查库</b>（见 {@link RiskTargets}）。
 *
 * <h2>白名单为什么仍然采集</h2>
 * 白名单只免限制、不免采集：命中时 {@code force = true}（全采），但结论记为
 * {@link RiskSignalResult#WHITELISTED}。这样压测数据可信，白名单被滥用后也能追溯。
 *
 * <h2>白名单的环境绑定</h2>
 * 与 {@link WhitelistEntry} 一致：只有条目环境等于当前环境才命中。
 * 当前环境由组合根传入（默认 {@code prod}），所以测试服的压测白名单不会在生产生效。
 *
 * <h2>为什么采集器是 Supplier</h2>
 * 守卫装在 {@code UserExtension.init()}，而采集器的装配在另一个扩展里（yaml 顺序在后）。
 * 构造时把实例记下来只会拿到「未安装」的那个空实现；每次调用现取，两个扩展的初始化顺序
 * 就不再是隐性前置条件。
 *
 * <p><b>并发</b>：无状态；采集器自身线程安全。
 */
public final class RiskSignalListener implements RiskGuard.SignalListener {

    private final Supplier<RiskSignalRecorder> recorder;

    private final String environment;

    private final LongSupplier clockMs;

    public RiskSignalListener(Supplier<RiskSignalRecorder> recorder, String environment) {
        this(recorder, environment, System::currentTimeMillis);
    }

    public RiskSignalListener(Supplier<RiskSignalRecorder> recorder, String environment,
                              LongSupplier clockMs) {
        this.recorder = Objects.requireNonNull(recorder, "recorder");
        this.environment = environment == null || environment.isBlank() ? "prod" : environment;
        this.clockMs = clockMs == null ? System::currentTimeMillis : clockMs;
    }

    @Override
    public void onSignal(Session session, long userId, String cmd, CommandType type, RiskLevel level,
                         RiskSignalResult result) {
        RiskSignalRecorder current = recorder.get();
        if (current == null || !current.enabled()) {
            return;
        }
        Map<WhitelistTargetType, String> targets = RiskTargets.of(session, userId);
        boolean whitelisted = whitelisted(targets);
        current.record(userId, RiskTargets.accountIdOf(session), cmd, type, level,
                whitelisted && result == RiskSignalResult.ALLOWED
                        ? RiskSignalResult.WHITELISTED : result,
                whitelisted);
    }

    private boolean whitelisted(Map<WhitelistTargetType, String> targets) {
        try {
            return RiskRuntime.whitelist().hit(targets, environment, clockMs.getAsLong());
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 本次请求是否命中白名单（限频与采集共用同一判据）。 */
    static boolean whitelisted(Session session, long userId, String environment, long nowMillis) {
        try {
            Map<WhitelistTargetType, String> targets = new EnumMap<>(RiskTargets.of(session, userId));
            return RiskRuntime.whitelist().hit(targets, environment, nowMillis);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 已加载的玩家数据里的账号 id（保留给调用点，语义见 {@link RiskTargets#accountIdOf}）。 */
    static long accountIdOf(Session session) {
        return RiskTargets.accountIdOf(session);
    }

    /** 会话上的玩家；没有登录用户时为空。 */
    static User userOf(Session session) {
        try {
            Object user = session == null ? null : session.getPropValue(User.class);
            return user instanceof User u ? u : null;
        } catch (RuntimeException e) {
            return null;
        }
    }
}
