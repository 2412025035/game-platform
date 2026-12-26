package com.zyd.game.engine.api.log;

import org.slf4j.MDC;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 日志链路上下文：把"这条日志属于哪次请求 / 哪个会话"串起来，供日志收集端按字段聚合。
 *
 * <p>
 * <b>定位</b>：与 {@link EngineLogger} 同属本模块最低层（只依赖 slf4j），谁都可以用它。
 * 引擎里一次业务请求会跨 IO 线程、会话 actor 线程、调度线程，关联字段在跨线程处显式传递，
 * 而不是等接收集时再补。因为 actor 虚拟线程不继承线程局部变量（JEP 444），
 * 只能"提交时捕获 → 执行前恢复 → 执行后还原"，即 {@link #wrap(Runnable)}。
 *
 * <p>
 * <b>自己的 ThreadLocal 是真相，MDC 只是镜像</b>：MDC 是否有效由绑定决定
 * （{@code slf4j-simple} 提供 {@code NOPMDCAdapter}，镜像静默无效）；
 * 进程内关联不依赖 MDC，启动期由 {@code LoggingCommand} 用 {@link #isMdcMirrorUsable()} 暴露。
 *
 * <p>
 * <b>契约字段名</b>（{@code LogContextTest} 钉住，改名即破坏收集端 layout）：
 * {@value #TRACE_ID}、{@value #SESSION_KEY}、{@value #MSG_TYPE}。
 *
 * <p>
 * <b>热路径去分配（2026-12-26，P0-2）</b>：当前线程的上下文是 {@link Context} 值对象。
 * 三个契约字段直接是它的 final 字段，<b>没有扩展字段时不分配任何 Map</b>；
 * {@link #openTrace} / {@link #setSession} 只创建 1 个小对象，{@link #wrap} 也只创建 1 个包装 Runnable
 * （快照复用 {@link Context} 的不可变引用）。{@link #put(String, String)} 仍支持任意扩展键，
 * 这时才惰性建立一张不可变扩展表。
 *
 * <p>
 * <b>并发约定</b>：所有方法线程局部，可任意并发调用；{@link Snapshot} 与 {@link Context} 均不可变。
 * {@link #restore(Snapshot)} 必须在 {@code finally} 中调用，避免复用线程串味。
 */
public final class LogContext {

    /**
     * 一次入站消息一个的链路 id（契约字段名）。
     */
    public static final String TRACE_ID = "traceId";
    /**
     * 会话主键（契约字段名）。
     */
    public static final String SESSION_KEY = "sessionKey";
    /**
     * 入站消息类型（契约字段名，协议层 1 字节）。
     */
    public static final String MSG_TYPE = "msgType";
    /**
     * 系统属性开关：关闭后 {@link #openTrace} 返回 {@link #NOOP_SNAPSHOT}、{@link #wrap} 原样返回任务，
     * 热路径零分配、也不写 MDC。默认 {@code true}；仅供压测 / 纯高吞吐部署显式设置，
     * <b>不允许代码内默认关闭</b>（关掉后线上将失去 traceId，排查能力与 MDC 收集同时受影响）。
     */
    public static final String TRACE_ENABLED_PROPERTY = "com.zyd.game.engine.logContext.traceEnabled";
    /**
     * MDC 可用性探针用的键名，探完就删。
     */
    private static final String MDC_PROBE_KEY = "logContextProbe";
    private static final boolean TRACE_ENABLED = Boolean.parseBoolean(System.getProperty(TRACE_ENABLED_PROPERTY, "true"));

    /**
     * 空上下文单例：线程上还没有链路时的初值。
     */
    private static final Context EMPTY = new Context(null, null, null, null);

    /**
     * trace 关闭时的还原令牌单例：还原是空操作。
     */
    private static final Snapshot NOOP_SNAPSHOT = new Snapshot(EMPTY, true);

    /**
     * 当前线程的不可变上下文；用 {@link #EMPTY} 而不是 null 表示"没有链路"。
     */
    private static final ThreadLocal<Context> CURRENT = new ThreadLocal<Context>() {
        @Override
        protected Context initialValue() {
            return EMPTY;
        }
    };

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    /**
     * 本进程的 traceId 前缀（4 位十六进制），避免多进程日志汇总撞号。
     */
    private static final String INSTANCE_TAG = hex4(ThreadLocalRandom.current().nextInt(0x10000));

    private static final AtomicLong TRACE_SEQ = new AtomicLong();
    /**
     * 小整数的字符串缓存（消息类型 0..255、常见会话键范围），避免每次 {@code String.valueOf}。
     */
    private static final String[] SMALL_INTS = new String[256];

    static {
        for (int i = 0; i < SMALL_INTS.length; i++) {
            SMALL_INTS[i] = Integer.toString(i);
        }
    }

    private LogContext() {
    }

    /**
     * 当前是否开启链路字段与 MDC 镜像（由 {@link #TRACE_ENABLED_PROPERTY} 在类加载时确定）。
     */
    public static boolean isTraceEnabled() {
        return TRACE_ENABLED;
    }

    /**
     * 固定 4 位小写十六进制，不用 {@code String.format}。
     */
    private static String hex4(int value) {
        char[] chars = new char[4];
        for (int i = 3; i >= 0; i--) {
            chars[i] = HEX[value & 0xF];
            value >>>= 4;
        }
        return new String(chars);
    }

    /**
     * 固定 8 位小写十六进制，不用 {@code String.format}。
     */
    private static String hex8(long value) {
        char[] chars = new char[8];
        for (int i = 7; i >= 0; i--) {
            chars[i] = HEX[(int) (value & 0xF)];
            value >>>= 4;
        }
        return new String(chars);
    }

    private static String intString(int value) {
        return value >= 0 && value < SMALL_INTS.length ? SMALL_INTS[value] : Integer.toString(value);
    }

    /**
     * 开启一条链路：生成新的 {@link #TRACE_ID}，并写入会话键与消息类型。
     * <p>
     * 在 {@code AbstractInboundHandler#processOneMessage} 调用，必须在 {@code finally} 里
     * {@link #restore(Snapshot)}（IO 线程复用）。
     *
     * @param sessionIdKey 会话主键
     * @param msgType      入站消息类型
     * @return 还原令牌
     */
    public static Snapshot openTrace(int sessionIdKey, int msgType) {
        if (!TRACE_ENABLED) {
            return NOOP_SNAPSHOT;
        }
        String traceId = INSTANCE_TAG + hex8(TRACE_SEQ.incrementAndGet());
        return apply(new Context(traceId, intString(sessionIdKey), intString(msgType), null));
    }

    /**
     * 只设置会话键（保留当前已有的 traceId 等字段），用于空闲检测、延迟关闭等定时器路径。
     *
     * @param sessionIdKey 会话主键
     * @return 还原令牌
     */
    public static Snapshot setSession(int sessionIdKey) {
        if (!TRACE_ENABLED) {
            return NOOP_SNAPSHOT;
        }
        return apply(CURRENT.get().withSession(intString(sessionIdKey)));
    }

    /**
     * 设置一个自定义字段（给扩展层用：{@code userId} / {@code roleId} / 地图号……）。
     *
     * @param key   字段名（不得为 null 或空串）
     * @param value 字段值（不得为 null；要清空请用 {@link #restore(Snapshot)} 还原）
     * @return 还原令牌
     */
    public static Snapshot put(String key, String value) {
        if (key == null || key.isEmpty()) {
            throw new IllegalArgumentException("LogContext 字段名不得为 null 或空串");
        }
        if (value == null) {
            throw new IllegalArgumentException("LogContext 字段值不得为 null（键=" + key + "）");
        }
        if (!TRACE_ENABLED) {
            return NOOP_SNAPSHOT;
        }
        return apply(CURRENT.get().withExtension(key, value));
    }

    /**
     * 读当前线程上的字段值；没有该字段时返回 {@code null}。
     */
    public static String get(String key) {
        return key == null ? null : CURRENT.get().get(key);
    }

    /**
     * 捕获当前线程的上下文快照，给 {@link #wrap} 或自管线程手动捕获/还原用。
     */
    public static Snapshot snapshot() {
        return new Snapshot(CURRENT.get(), false);
    }

    /**
     * 还原到快照状态；必须在 {@code finally} 中调用。
     *
     * @param snapshot 本类返回的令牌，不得为 null
     */
    public static void restore(Snapshot snapshot) {
        if (snapshot.noop) {
            return;
        }
        apply(snapshot.values);
    }

    /**
     * 把当前线程的上下文打包进任务，在异步边界统一传递。
     * 捕获发生在<b>调用本方法的线程</b>上；{@link #TRACE_ENABLED} 关闭时原样返回原 Runnable。
     *
     * @param task 任务体
     * @return 带上下文的任务
     */
    public static Runnable wrap(final Runnable task) {
        if (!TRACE_ENABLED) {
            return task;
        }
        final Context captured = CURRENT.get();
        if (captured.isEmpty()) {
            return task;
        }
        return new Runnable() {
            @Override
            public void run() {
                Snapshot previous = apply(captured);
                try {
                    task.run();
                } finally {
                    restore(previous);
                }
            }
        };
    }

    /**
     * MDC 镜像是否真的可用（一次性探针）。不影响进程内关联。
     */
    public static boolean isMdcMirrorUsable() {
        try {
            MDC.put(MDC_PROBE_KEY, "1");
            return "1".equals(MDC.get(MDC_PROBE_KEY));
        } catch (Throwable t) {
            return false;
        } finally {
            try {
                MDC.remove(MDC_PROBE_KEY);
            } catch (Throwable ignore) {
                // 探针键不是契约字段，清理失败不影响业务
            }
        }
    }

    /**
     * 切换当前线程上下文并增量同步 MDC 镜像；返回切换前的还原令牌。
     */
    private static Snapshot apply(Context next) {
        Context previous = CURRENT.get();
        CURRENT.set(next);
        mirrorToMdc(previous, next);
        return new Snapshot(previous, false);
    }

    /**
     * 按差量同步 MDC：先删上一份有、这一份没有的键，再写这一份的键。
     * 异常刻意吞掉：镜像只是给收集端看的，不能让坏绑定打挂业务。
     */
    private static void mirrorToMdc(Context previous, Context next) {
        try {
            Map<String, String> removed = previous.removedKeys(next);
            if (removed != null) {
                for (String key : removed.keySet()) {
                    MDC.remove(key);
                }
            }
            if (next.traceId != null) {
                MDC.put(TRACE_ID, next.traceId);
            }
            if (next.sessionKey != null) {
                MDC.put(SESSION_KEY, next.sessionKey);
            }
            if (next.msgType != null) {
                MDC.put(MSG_TYPE, next.msgType);
            }
            if (next.extras != null) {
                for (Map.Entry<String, String> entry : next.extras.entrySet()) {
                    MDC.put(entry.getKey(), entry.getValue());
                }
            }
        } catch (Throwable ignore) {
            // 可用性由启动期的 isMdcMirrorUsable() 承担
        }
    }

    /**
     * 不可变上下文值对象：三个契约字段 + 可选的扩展字段表。
     * <p>
     * 常见路径 {@code extras == null}，<b>不建 HashMap、不建 unmodifiableMap</b>；
     * 只有 {@link #put(String, String)} 才惰性生成扩展表。
     */
    private static final class Context {
        final String traceId;
        final String sessionKey;
        final String msgType;
        final Map<String, String> extras;

        Context(String traceId, String sessionKey, String msgType, Map<String, String> extras) {
            this.traceId = traceId;
            this.sessionKey = sessionKey;
            this.msgType = msgType;
            this.extras = extras;
        }

        String get(String key) {
            return switch (key) {
                case TRACE_ID -> traceId;
                case SESSION_KEY -> sessionKey;
                case MSG_TYPE -> msgType;
                default -> extras == null ? null : extras.get(key);
            };
        }

        boolean isEmpty() {
            return traceId == null && sessionKey == null && msgType == null && (extras == null || extras.isEmpty());
        }

        /**
         * 返回上一份有、这一份没有的键；两者都没有扩展表时返回 null（零分配）。
         */
        Map<String, String> removedKeys(Context next) {
            if (extras == null || extras.isEmpty()) {
                return null;
            }
            Map<String, String> removed = null;
            for (String key : extras.keySet()) {
                if (next.get(key) == null) {
                    if (removed == null) {
                        removed = new HashMap<String, String>();
                    }
                    removed.put(key, extras.get(key));
                }
            }
            // 契约键若在本份存在、下一份消失，也需要清 MDC
            if (traceId != null && next.traceId == null) {
                if (removed == null) removed = new HashMap<String, String>();
                removed.put(TRACE_ID, traceId);
            }
            if (sessionKey != null && next.sessionKey == null) {
                if (removed == null) removed = new HashMap<String, String>();
                removed.put(SESSION_KEY, sessionKey);
            }
            if (msgType != null && next.msgType == null) {
                if (removed == null) removed = new HashMap<String, String>();
                removed.put(MSG_TYPE, msgType);
            }
            return removed;
        }

        Context withExtension(String key, String value) {
            Map<String, String> merged = extras == null ? new HashMap<String, String>() : new HashMap<String, String>(extras);
            merged.put(key, value);
            return new Context(traceId, sessionKey, msgType, Collections.unmodifiableMap(merged));
        }

        Context withSession(String key) {
            return new Context(traceId, key, msgType, extras);
        }
    }

    /**
     * 一次调用前的上下文快照，用于还原。不可变、不透明。
     */
    public static final class Snapshot {
        private final Context values;
        private final boolean noop;

        private Snapshot(Context values, boolean noop) {
            this.values = values;
            this.noop = noop;
        }
    }
}
