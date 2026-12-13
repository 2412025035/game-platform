package com.zyd.game.gameserver.compat;

import com.zyd.game.engine.api.session.SessionIdentifier;
import com.zyd.game.protobuf.support.Message;

/**
 * 业务回包的<b>发送出口</b>（迁移期端口）：业务只负责拼消息，不关心是哪个引擎在发。
 *
 * <p><b>为什么需要它</b>：登录成功/失败回包与两类踢人通知都要「按 cmd 给某个会话发一条 PB」。
 * engine-api 的 {@code ServerContext#sendCmdPbResponse} 收的是 {@code protobuf-support} 的消息类型，
 * 而这个端口把「发到哪里」与「谁在发」隔开，由 {@link EnginePbResponseSender} 实现。
 *
 * <p><b>为什么参数是 {@code protobuf-support} 的 {@code Message}</b>：消息由业务用
 * {@code MessageUtil.create()} 拼出来，字段名与线上契约一致；引擎再按 cmd 查下行类型。
 * 这样业务拼消息的代码不依赖任何具体引擎。
 *
 * <p><b>为什么名字里没有「login」</b>：同一个动作（按 cmd 给某个会话发一条 PB）被登录回包
 * （{@code 0_0}/{@code 0_1}）与踢人通知（{@code 0_A}/{@code 0_B}）共用。原先叫
 * {@code LoginResponseSender} 是因为只有登录在用；踢人通知也要走它之后，那个名字会误导人
 * 去找「第二个端口」—— 而两套几乎相同的端口必然漂移。
 *
 * <p><b>退出条件</b>：业务直接用 {@code ServerContext#sendCmdPbResponse} 之后，
 * 本接口与实现一起删除。
 *
 * <p><b>并发</b>：实现必须线程安全（登录成功/失败会在不同会话的串行上下文里调用）。
 */
public interface PbResponseSender {

    /**
     * 「还没装」的哨兵：组合根安装之前被调用就抛。
     *
     * <p>留一个能跑的默认实现会把「组合根漏装端口」变成「登录回包发不出去、日志干净」——
     * 那是登录链上最难查的一类现象。
     */
    PbResponseSender NOT_INSTALLED = (cmd, message, target) -> {
        throw new IllegalStateException("<PbResponseSender> 回包出口尚未安装：组合根必须在启动期调 "
                + "setPbResponseSender(...)（由 UserExtension 经 UserRuntime 安装）。cmd=" + cmd + " target=" + target);
    };

    /**
     * 发一条 PB 响应/通知。
     *
     * @param cmd     命令字（{@code 0_0} 测试登录 / {@code 0_1} 正式登录 / {@code 0_A} 踢人通知 / {@code 0_B} 防沉迷踢人通知）
     * @param message 消息体（字段名即线上契约）
     * @param target  目标会话；引擎按「编号 + 注册时间」找会话，找不到时<b>静默丢弃</b>（见
     *                {@code SessionImpl#identifierEquals} 的说明），所以传错身份不会报错、只会没回包
     */
    void send(String cmd, Message message, SessionIdentifier target);
}
