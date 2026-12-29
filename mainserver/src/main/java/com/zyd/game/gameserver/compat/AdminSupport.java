package com.zyd.game.gameserver.compat;

import com.zyd.game.engine.api.session.Session;

/**
 * 管理通道（GM / admin）向引擎要的两件事：<b>回包</b>与<b>运行信息里的那几个计数</b>。
 *
 * <p><b>为什么合成一个端口而不是两个</b>：两者都只被 {@code admin} 包用，都只在「启动期装一次」，
 * 而且装的是<b>同一个引擎</b>。拆成两个端口会得到两套「外部/自有」实现、两个安装点、
 * 两处「装漏了会怎样」的说明 —— 收益只有「职责更单一」这一点，代价是四份重复的样板。
 * 判断依据是<b>变化方向是否一致</b>：换引擎时这两件事必然同时换，所以放一起。
 *
 * <p><b>为什么回包要单独一个方法而不是复用 {@code PbResponseSender}</b>：管理回包是
 * {@code AdminResponse}（帧里没有 cmd 前缀、载荷是 {@code [4 字节结果码][4 字节前缀描述]}），
 * 与扩展 PB 响应不是同一种帧。混用一个端口会让「按 cmd 查下行类型」那段逻辑出现在管理通道上。
 *
 * <p><b>取不到的计数返回 {@code -1} / {@code "n/a"}，不返回 0</b>：0 是一个合法读数
 * （「当前没有新会话」），用它表示「这个引擎没有这项统计」会让人把「没测」读成「测得 0」。
 * 外部引擎那份 {@code getNewSessionCount()} 恰恰就是<b>硬编码 0</b>（反编译核对），
 * 所以自有引擎这边宁可显式说「没有」。
 *
 * <p><b>退出条件</b>：只保留自有实现后，本接口可以合并进 {@code admin} 包。
 *
 * <p><b>并发</b>：实现必须线程安全 —— 管理命令在会话 lane 上执行，多个管理会话可以并行。
 */
public interface AdminSupport {

    /**
     * 「还没装」的哨兵：组合根安装之前被调用就抛。
     *
     * <p><b>为什么要有它</b>：端口没有默认实现，但字段不能是 {@code null}（会在业务里变成一条
     * 没有上下文的 NPE）。留一个能跑的默认实现更糟 —— 那会把「组合根漏装端口」变成
     * 「命令静默不生效」，运维看到的是「命令发了、没回包」，而日志里没有一条说「端口没装」。
     *
     * <p>声明在这里而不是 {@code AdminHandler} 里，是为了让用例能在<b>不碰全局状态</b>的前提下
     * 断言它的行为（{@code AdminHandler} 的字段一旦被别的用例装过，同 JVM 里就回不去了）。
     */
    AdminSupport NOT_INSTALLED = new AdminSupport() {

        @Override
        public void sendResponse(int resultCode, String description, Session target) {
            throw notInstalled("sendResponse");
        }

        @Override
        public int newSessionCount() {
            throw notInstalled("newSessionCount");
        }

        @Override
        public int registeredSessionCount() {
            throw notInstalled("registeredSessionCount");
        }

        @Override
        public int closeSessionCount() {
            throw notInstalled("closeSessionCount");
        }

        @Override
        public long usedDirectMemory() {
            throw notInstalled("usedDirectMemory");
        }

        @Override
        public long maxDirectMemory() {
            throw notInstalled("maxDirectMemory");
        }

        @Override
        public String jobWorkersLoad() {
            throw notInstalled("jobWorkersLoad");
        }

        @Override
        public WorkerAdjustOutcome adjustRequestWorkerCount(int size) {
            throw notInstalled("adjustRequestWorkerCount");
        }

        static IllegalStateException notInstalled(String method) {
            return new IllegalStateException("<AdminSupport> 管理通道端口尚未安装（" + method
                    + "）：组合根必须在启动期调 installAdminSupport(...)（见 EngineAdminExtension）");
        }
    };

    /**
     * 给发起命令的会话回一条管理应答。
     *
     * @param resultCode  结果码（{@code AdminResultCode} 里的常量，两套引擎取值相同，是线上契约）
     * @param description 描述文本（GM 工具直接显示）
     * @param target      目标会话（发起命令的那条）；引擎按「编号 + 注册时间」匹配，匹配不上时<b>静默丢弃</b>
     */
    void sendResponse(int resultCode, String description, Session target);

    /** 新建会话数；取不到返回 {@code -1}。 */
    int newSessionCount();

    /** 当前已注册（在线）会话数；取不到返回 {@code -1}。 */
    int registeredSessionCount();

    /** 待关闭（已排队关闭、尚未关完）的会话数；取不到返回 {@code -1}。 */
    int closeSessionCount();

    /** Netty 已使用的直接内存字节数；取不到返回 {@code -1}。 */
    long usedDirectMemory();

    /** Netty 可用的直接内存上限字节数；取不到返回 {@code -1}。 */
    long maxDirectMemory();

    /** 任务执行器的 worker 负载摘要；取不到返回 {@code "n/a"}。 */
    String jobWorkersLoad();

    /**
     * 运行时调整请求 worker 数（GM 命令 {@code adjust_request_worker_size}）。
     *
     * <p><b>为什么不用 {@code boolean}</b>：三种结果必须分开 —— 「调整成功」「调整失败（引擎拒绝）」
     * 「这个引擎没有这项能力」。用 {@code boolean} 会把后两种压成一个 {@code false}，
     * 于是运维看到「调整失败」，会去查 worker 池；而真相是自有引擎的 worker 数是<b>启动期配置</b>，
     * 根本没有运行时调整接口（见 {@code archive/module-docs/mainserver/userjob-to-lane.md} 第五节）。
     *
     * <p><b>为什么返回值是枚举而不是外部的 {@code ResultConst}</b>：端口里出现外部类型，
     * 自有实现就得伪造一个 —— 而「没有这项能力」在外部的 {@code ResultConst} 里没有对应取值。
     *
     * @param size 目标 worker 数
     */
    WorkerAdjustOutcome adjustRequestWorkerCount(int size);

    /** {@link #adjustRequestWorkerCount(int)} 的三种结果。 */
    enum WorkerAdjustOutcome {
        /** 已生效。 */
        SUCCESS,
        /** 引擎有这个能力，但这次调整被拒绝（参数越界、池已关闭等）。 */
        FAILED,
        /** 当前引擎没有运行时调整能力（自有引擎：worker 数是启动期配置）。 */
        UNSUPPORTED
    }
}
