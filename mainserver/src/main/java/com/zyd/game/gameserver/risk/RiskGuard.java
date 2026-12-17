package com.zyd.game.gameserver.risk;

import java.util.Set;

import com.zyd.game.engine.api.extension.request.CmdRequestGuard;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.message.cmd.CmdRequest;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.risk.CommandType;
import com.zyd.game.risk.Feature;
import com.zyd.game.risk.RiskLevel;
import com.zyd.game.risk.RiskSignalResult;

/**
 * <b>风控守卫</b>：引擎分发前的实现，把 {@link RiskGate} 接到每条请求上（兜底）。
 *
 * <h2>每次请求只做三件事</h2>
 * <ol>
 *   <li>{@link RiskCommandRegistry#classificationOf} 查一次表（启动期已建好）；</li>
 *   <li>读当前档位与被禁用模块（由函数式端口提供，正常用户是 L0 / 空集）；</li>
 *   <li>{@link RiskGate#allows} + {@link RiskGate#featuresAllowed} 各一次廉价判断。</li>
 * </ol>
 * 全程无锁、无 IO、无反射。
 *
 * <h2>它是兜底，不是主门禁</h2>
 * 模块被禁用时最准确的拦截点在模块入口（能回正确的错误码与提示）；
 * 这里只保证「即使入口漏判，请求也到不了业务」。
 *
 * <h2>fail-open</h2>
 * 未分类、档位取不到、任何异常都放行。风控自身故障不能让玩家不能玩。
 *
 * <h2>拒绝时回包</h2>
 * 守卫只负责判断；回包由 {@link RejectionNotifier} 完成（业务侧才能构造正确的消息与结果码）。
 */
public final class RiskGuard implements CmdRequestGuard {

    /** 按玩家 id 取当前档位；实现必须快速且线程安全。 */
    @FunctionalInterface
    public interface RiskLevelSource {
        RiskLevel levelOf(long userId);
    }

    /** 当前被禁用的模块；实现必须快速且线程安全。 */
    @FunctionalInterface
    public interface DisabledFeatureSource {
        Set<Feature> disabled();

        /** 没有禁用任何模块。 */
        static DisabledFeatureSource none() {
            return Set::of;
        }
    }

    /** 拒绝一条请求时的回包出口。 */
    @FunctionalInterface
    public interface RejectionNotifier {
        void reject(String cmd, Session session, RiskLevel level);
    }

    /**
     * 行为信号的出口（通常是 {@link RiskSignalRecorder} 的适配）。
     *
     * <p>它被声明成端口而不是直接依赖采集器，是为了让守卫的用例不需要装配队列与时钟；
     * 实现必须快速、绝不抛异常（守卫会兜住，但那样就丢了这一条数据）。
     *
     * <p>会话一并传入，是为了让实现能无代价地拿到玩家已加载的数据（如 accountId）；
     * 实现<b>不得</b>在这里触发数据库查询。
     */
    @FunctionalInterface
    public interface SignalListener {
        void onSignal(Session session, long userId, String cmd, CommandType type, RiskLevel level,
                      RiskSignalResult result);

        /** 不采集。 */
        SignalListener NONE = (session, userId, cmd, type, level, result) -> {
        };
    }

    private final RiskCommandRegistry registry;
    private final RiskLevelSource levelSource;
    private final DisabledFeatureSource disabledSource;
    private final RejectionNotifier notifier;
    private final SignalListener signalListener;

    public RiskGuard(RiskCommandRegistry registry, RiskLevelSource levelSource,
                     DisabledFeatureSource disabledSource, RejectionNotifier notifier) {
        this(registry, levelSource, disabledSource, notifier, SignalListener.NONE);
    }

    public RiskGuard(RiskCommandRegistry registry, RiskLevelSource levelSource,
                     DisabledFeatureSource disabledSource, RejectionNotifier notifier,
                     SignalListener signalListener) {
        this.registry = registry;
        this.levelSource = levelSource;
        this.disabledSource = disabledSource == null ? DisabledFeatureSource.none() : disabledSource;
        this.notifier = notifier;
        this.signalListener = signalListener == null ? SignalListener.NONE : signalListener;
    }

    @Override
    public boolean allow(CmdRequest request, Session recipient) {
        String cmd = String.valueOf(request.getCmd());
        long userId = 0L;
        RiskLevel level = RiskLevel.L0_NORMAL;
        CommandType type = null;
        try {
            RiskCommandRegistry.Classification classification = registry.classificationOf(cmd).orElse(null);
            userId = userIdOf(recipient);
            level = userId <= 0 || classification == null ? RiskLevel.L0_NORMAL : levelSource.levelOf(userId);
            if (classification == null) {
                return true;
            }
            type = classification.type();

            boolean allowed = RiskGate.allows(level, type)
                    && RiskGate.featuresAllowed(classification.features(), disabledSource.disabled());
            if (allowed) {
                emit(recipient, userId, cmd, type, level, RiskSignalResult.ALLOWED);
                return true;
            }
            emit(recipient, userId, cmd, type, level, RiskSignalResult.GATE_REJECTED);
            EngineLogger.defaultLog.info("<RiskGuard> reject cmd={} userId={} type={} features={} level={}",
                    cmd, userId, type, classification.features(), level);
            if (notifier != null) {
                notifier.reject(cmd, recipient, level);
            }
            return false;
        } catch (RuntimeException e) {
            // 失败方向是放行：风控自身出错不能阻断玩家。信号照记一条放行，便于发现「守卫一直在抛」。
            emit(recipient, userId, cmd, type, level, RiskSignalResult.ALLOWED);
            EngineLogger.defaultLog.warn("<RiskGuard> guard error, fail open. cmd={}", cmd, e);
            return true;
        }
    }

    /** 采集一条；监听器自身的异常绝不能影响守卫（守卫的返回值决定请求生死）。 */
    private void emit(Session session, long userId, String cmd, CommandType type, RiskLevel level,
                      RiskSignalResult result) {
        if (userId <= 0) {
            return;
        }
        try {
            signalListener.onSignal(session, userId, cmd, type, level, result);
        } catch (RuntimeException ignored) {
            // 埋点失败不影响请求。
        }
    }

    /** 从会话取玩家 id；取不到返回 0（按正常处理）。 */
    private static long userIdOf(Session session) {
        try {
            Object user = session == null ? null : session.getPropValue(com.zyd.game.gameserver.user.User.class);
            return user instanceof com.zyd.game.gameserver.user.User u ? u.getId() : 0L;
        } catch (RuntimeException e) {
            return 0L;
        }
    }

    /** 便捷构造：无回包出口、全部按正常档位、无模块禁用。 */
    public static RiskGuard permissive(RiskCommandRegistry registry) {
        return new RiskGuard(registry, userId -> RiskLevel.L0_NORMAL, DisabledFeatureSource.none(), null);
    }
}
