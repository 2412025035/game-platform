package com.zyd.game.gameserver.peer;

import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.contract.PeerBindings;
import com.zyd.game.rpc.peer.contract.PeerMethodCodec;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * <b>本进程能回答哪些互调操作</b>：业务模块在这里登记，{@link PeerService} 启动时把它们交给
 * {@code PeerCallServer}。
 *
 * <p><b>为什么是静态登记处</b>：操作表要在<b>引擎初始化时</b>一次性交给 gRPC 服务（服务定义不可变），
 * 而登记方是各业务模块（它们在别的包里、由各自的生命周期驱动），没有构造期可传的引用
 * —— 与 {@code CrossServerRuntime} / {@code UserHandler.instance} 同一套路。
 *
 * <p><b>为什么启动之后就不许再登记（{@link #sealed()}）</b>：服务定义在启动时已经固定，
 * 之后再 {@link #register} <b>不会</b>生效 —— 而调用方看到的是 {@code UNSUPPORTED}，
 * 与「根本没写这个操作」长得一模一样。所以宁可让登记抛 {@link IllegalStateException}：
 * 这条约束在 javadoc 里说不清，就用异常说。要加操作就重启进程（与「换固定版本要重启跨服进程」同一取舍）。
 *
 * <p><b>为什么同名操作要拒绝</b>：两个模块用同一个名字时，谁生效取决于登记顺序 ——
 * 症状是「A 模块的调用偶尔进了 B 模块的处理器」，两边都不报错。宁可启动期炸。
 *
 * <p><b>为什么 {@value #OPERATION_INFO} 是保留名</b>：它是排障用的「本进程到底注册了什么」，
 * 被业务覆盖之后这个命令会开始撒谎 —— 那比没有它更糟。
 *
 * <p><b>并发</b>：{@link ConcurrentHashMap} + {@link AtomicBoolean}，无锁（本模块禁用 {@code synchronized}）。
 * {@link #snapshot()} 返回不可变副本，{@link PeerService} 与用例拿到的都是快照。
 */
public final class PeerOperations {

    /** 保留操作：返回本进程实际生效的操作表与监听端口。 */
    public static final String OPERATION_INFO = "peer.info";

    private static final Map<String, PeerCallHandler> HANDLERS = new ConcurrentHashMap<>();

    private static final AtomicBoolean SEALED = new AtomicBoolean();

    private PeerOperations() {
    }

    /**
     * 登记一个操作。
     *
     * @param operation 操作名（对端调用时用的键）
     * @param handler   处理器；会被不同会话的 lane 并发调用，实现必须线程安全
     * @throws IllegalArgumentException 名字为空或用了保留名
     * @throws IllegalStateException    服务已经启动（登记不会生效），或这个名字已经登记过
     */
    public static void register(String operation, PeerCallHandler handler) {
        Objects.requireNonNull(handler, "handler");
        if (operation == null || operation.isBlank()) {
            throw new IllegalArgumentException("操作名不能为空：对端就是按这个名字找处理器的");
        }
        if (OPERATION_INFO.equals(operation)) {
            throw new IllegalArgumentException("操作名「" + OPERATION_INFO + "」是保留的诊断操作"
                    + "（返回本进程实际生效的操作表）；覆盖它会让排障命令开始撒谎");
        }
        if (SEALED.get()) {
            throw new IllegalStateException("互调服务已经启动，操作表已固定：「" + operation + "」不会再被分发"
                    + "（对端会收到 UNSUPPORTED，与「没写这个操作」无法区分）。要加操作请重启进程");
        }
        PeerCallHandler previous = HANDLERS.putIfAbsent(operation, handler);
        if (previous != null) {
            throw new IllegalStateException("操作「" + operation + "」已经登记过（另一个模块用了同名操作）："
                    + "两个实现只会有一个生效，而生效的是哪个取决于登记顺序");
        }
    }

    /**
     * <b>按契约登记</b>：一个接口方法一个操作（操作名 = {@code @PeerContract} 的前缀 + 方法名）。
     *
     * <p>这是推荐的登记方式 —— 契约用 Java 接口定义（{@code server-rpc} 的
     * {@code com.zyd.game.rpc.peer.contract}），服务端只写实现类，不写分发代码。
     *
     * <p><b>为什么先整体校验再登记</b>：{@link #register} 是逐个生效的，契约里若有一个名字与已有操作冲突，
     * 前几个已经登记上了 —— 而服务启动之后<b>撤不回来</b>（操作表已固定）。所以这里先检查全部名字，
     * 有冲突就一个都不登记（要么全上，要么全不上）。
     *
     * @param contract       契约接口（必须标 {@code @PeerContract}）
     * @param implementation 本地实现
     * @param codecs         方法名 → 编解码（必须与契约方法完全一致）
     * @throws IllegalArgumentException 契约不合法、codec 缺失或多出、实现类型不匹配
     * @throws IllegalStateException    服务已启动，或有操作名与已登记 / 保留名冲突
     */
    public static <T> void registerContract(Class<T> contract, T implementation,
                                            Map<String, PeerMethodCodec> codecs) {
        Map<String, PeerCallHandler> handlers = PeerBindings.bind(contract, implementation, codecs);
        if (SEALED.get()) {
            throw new IllegalStateException("互调服务已经启动，操作表已固定：契约 " + contract.getName()
                    + " 的操作不会再被分发。要加操作请重启进程");
        }
        for (String operation : handlers.keySet()) {
            if (OPERATION_INFO.equals(operation)) {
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
     * <b>整表登记</b>：一次登记一组已经绑定的处理器（操作名 → 处理器），全部成功或一个都不登记。
     *
     * <p>给「绑定之后还要再包一层」的操作用：例如先 {@code PeerBindings.bind} 出处理器表、
     * 再用 {@link TokenGuard#guard} 套上口令校验，这时已经拿不到契约接口，没法走 {@link #registerContract}，
     * 但「要么全上、要么全不上」的保证不能因此丢掉 —— 逐个调用 {@link #register} 时，
     * 契约里只要有一个名字冲突，前面的就已经登记上了，而且服务启动之后撤不回来。
     *
     * <p>检查规则与 {@link #registerContract} 相同：服务已启动、保留名、与已登记的操作重名，都整组拒绝。
     *
     * @param handlers 操作名 → 处理器；键不能为空，值不能为 {@code null}
     * @throws IllegalArgumentException 操作名为空或用了保留名
     * @throws IllegalStateException    服务已经启动，或有操作名与已登记的操作重名
     */
    public static void registerAll(Map<String, PeerCallHandler> handlers) {
        Objects.requireNonNull(handlers, "handlers");
        if (SEALED.get()) {
            throw new IllegalStateException("互调服务已经启动，操作表已固定：这一组 " + handlers.size()
                    + " 个操作不会再被分发。要加操作请重启进程");
        }
        for (Map.Entry<String, PeerCallHandler> entry : handlers.entrySet()) {
            String operation = entry.getKey();
            PeerCallHandler handler = entry.getValue();
            Objects.requireNonNull(handler, "处理器不能为空：" + operation);
            if (operation == null || operation.isBlank()) {
                throw new IllegalArgumentException("操作名不能为空：对端就是按这个名字找处理器的");
            }
            if (OPERATION_INFO.equals(operation)) {
                throw new IllegalArgumentException("操作名「" + OPERATION_INFO + "」是保留的诊断操作"
                        + "（返回本进程实际生效的操作表）；覆盖它会让排障命令开始撒谎");
            }
            if (HANDLERS.containsKey(operation)) {
                throw new IllegalStateException("操作「" + operation + "」已经登记过（另一个模块用了同名操作）："
                        + "两个实现只会有一个生效，而生效的是哪个取决于登记顺序");
            }
        }
        HANDLERS.putAll(handlers);
    }

    /**
     * 注销一个操作（用例清理用；服务运行期间不允许，理由同 {@link #register}）。
     *
     * @return {@code true} = 确实移除了
     */
    public static boolean unregister(String operation) {
        if (operation == null || SEALED.get()) {
            return false;
        }
        return HANDLERS.remove(operation) != null;
    }

    /** 当前登记的操作（不可变快照；不含 {@link #OPERATION_INFO}）。 */
    public static Map<String, PeerCallHandler> snapshot() {
        return Map.copyOf(HANDLERS);
    }

    /** 服务是否已经启动（启动后操作表固定）。 */
    public static boolean sealed() {
        return SEALED.get();
    }

    /** 由 {@link PeerService} 在启动成功后调用。 */
    static void seal() {
        SEALED.set(true);
    }

    /** 由 {@link PeerService} 在关闭后调用（允许重启后重新登记）。 */
    static void unseal() {
        SEALED.set(false);
    }
}
