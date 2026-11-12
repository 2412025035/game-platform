package com.zyd.game.rpc.crossserver;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import com.zyd.game.rpc.peer.contract.PeerMethodCodec;

/**
 * <b>跨服进程能回答哪些操作</b>：业务模块在这里登记，{@link CrossServerProcess} 启动时把它们
 * 连同内置诊断操作一起交给 {@code PeerCallServer}。
 *
 * <p><b>为什么要有它</b>（2026-11-10）：没有登记处时，业务要加一个操作就得改
 * {@link CrossServerProcess} 源码里那张 map —— 那是引擎级入口，不该为了加一个业务操作去动它。
 * mainserver 侧早有对等物（{@code gameserver.peer.PeerOperations}），这里补齐跨服侧。
 *
 * <p><b>怎么接</b>：业务模块自己提供一个 {@code main}，先登记、再转调
 * {@code CrossServerProcess.main(args)}（那是个 public 入口，进程参数 / 退出码都不变）：
 * <pre>{@code
 * public static void main(String[] args) {
 *     CrossServerOperations.registerContract(SettleContract.class, new SettleImpl(), SettleCodec.ALL);
 *     CrossServerProcess.main(args);
 * }
 * }</pre>
 * 之所以要「自己写 main」而不是靠配置文件指类名：登记是<b>编译期就能查</b>的事（契约、codec、实现类型），
 * 用反射按类名加载会把「类名写错」推迟到运行期，且失败信息只有一条 ClassNotFoundException。
 *
 * <p><b>启动之后不许再登记</b>（{@link #sealed()}）：服务定义在启动时已固定，之后再登记
 * <b>不会</b>生效 —— 而调用方看到的是 {@code UNSUPPORTED}，与「根本没写这个操作」一模一样。
 * 所以宁可让登记抛。要加操作就重启进程（与「换钉死版本要重启」同一取舍）。
 *
 * <p><b>同名操作拒绝</b>：谁生效取决于登记顺序，症状是「A 模块的调用偶尔进了 B 模块的处理器」。
 *
 * <p><b>并发</b>：{@link ConcurrentHashMap} + {@link AtomicBoolean}，无锁（本模块禁用 {@code synchronized}）。
 */
public final class CrossServerOperations {

    private static final Map<String, CrossServerHandler> HANDLERS = new ConcurrentHashMap<>();

    private static final AtomicBoolean SEALED = new AtomicBoolean();

    private CrossServerOperations() {
    }

    /**
     * 登记一个操作（字节层：实现自己解负载）。
     *
     * @param operation 操作名（对端调用时用的键）
     * @param handler   处理器；会被不同会话的 lane 并发调用，实现必须线程安全
     * @throws IllegalArgumentException 名字为空，或用了保留的诊断操作名
     * @throws IllegalStateException    服务已启动，或这个名字已经登记过
     */
    public static void register(String operation, CrossServerHandler handler) {
        Objects.requireNonNull(handler, "handler");
        if (operation == null || operation.isBlank()) {
            throw new IllegalArgumentException("操作名不能为空：对端就是按这个名字找处理器的");
        }
        if (CrossServerProcess.OPERATION_INFO.equals(operation)) {
            throw new IllegalArgumentException("操作名「" + operation + "」是保留的诊断操作"
                    + "（返回这次路由的结论）；覆盖它会让排障命令开始撒谎");
        }
        if (SEALED.get()) {
            throw new IllegalStateException("跨服进程已经启动，操作表已固定：「" + operation + "」不会再被分发"
                    + "（对端会收到 UNSUPPORTED，与「没写这个操作」无法区分）。要加操作请重启进程");
        }
        CrossServerHandler previous = HANDLERS.putIfAbsent(operation, handler);
        if (previous != null) {
            throw new IllegalStateException("操作「" + operation + "」已经登记过（另一个模块用了同名操作）："
                    + "两个实现只会有一个生效，而生效的是哪个取决于登记顺序");
        }
    }

    /**
     * <b>按契约登记</b>：一个接口方法一个操作（操作名 = {@code @PeerContract} 的前缀 + 方法名）。
     *
     * <p>这是推荐方式 —— 契约用 Java 接口定义（{@code com.zyd.game.rpc.peer.contract}），
     * 服务端只写实现类，不写分发代码；适配由 {@link CrossServerContracts#adapt} 完成。
     *
     * <p><b>先整体校验再登记</b>：逐个登记时若有一个名字冲突，前几个已经生效而进程启动后撤不回来。
     *
     * @throws IllegalArgumentException 契约不合法、codec 缺失或多出、实现类型不匹配
     * @throws IllegalStateException    服务已启动，或有操作名与已登记 / 保留名冲突
     */
    public static <T> void registerContract(Class<T> contract, T implementation,
                                            Map<String, PeerMethodCodec> codecs) {
        Map<String, CrossServerHandler> handlers = CrossServerContracts.adapt(contract, implementation, codecs);
        if (SEALED.get()) {
            throw new IllegalStateException("跨服进程已经启动，操作表已固定：契约 " + contract.getName()
                    + " 的操作不会再被分发。要加操作请重启进程");
        }
        for (String operation : handlers.keySet()) {
            if (CrossServerProcess.OPERATION_INFO.equals(operation)) {
                throw new IllegalStateException("契约 " + contract.getName() + " 生成了保留操作名「" + operation
                        + "」（前缀 + 方法名撞上了诊断操作）；换一个前缀");
            }
            if (HANDLERS.containsKey(operation)) {
                throw new IllegalStateException("操作「" + operation + "」已经登记过（另一个模块用了同名操作）："
                        + "两个实现只会有一个生效，而生效的是哪个取决于登记顺序");
            }
        }
        HANDLERS.putAll(handlers);
    }

    /**
     * 注销一个操作（用例清理用；进程运行期间不允许，理由同 {@link #register}）。
     *
     * @return {@code true} = 确实移除了
     */
    public static boolean unregister(String operation) {
        if (operation == null || SEALED.get()) {
            return false;
        }
        return HANDLERS.remove(operation) != null;
    }

    /** 当前登记的操作（不可变快照；不含内置诊断操作）。 */
    public static Map<String, CrossServerHandler> snapshot() {
        return Map.copyOf(HANDLERS);
    }

    /** 进程是否已经启动（启动后操作表固定）。 */
    public static boolean sealed() {
        return SEALED.get();
    }

    /** 由 {@link CrossServerProcess} 在端口起来之后调用。 */
    static void seal() {
        SEALED.set(true);
    }

    /** 由 {@link CrossServerProcess} 在关闭之后调用（允许重启后重新登记）。 */
    static void unseal() {
        SEALED.set(false);
    }
}
