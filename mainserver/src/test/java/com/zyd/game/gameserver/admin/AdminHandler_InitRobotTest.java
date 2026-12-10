package com.zyd.game.gameserver.admin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import com.zyd.game.engine.handler.admin.AdminResultCode;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.engine.api.session.AdminRequestEvent;

/**
 * {@code InitRobot} 命令的<b>行为</b>用例：保留命令，但明确回 {@code UNSUPPORTED} 并指名缺什么。
 *
 * <h2>为什么需要这条（而不是靠 import 守卫）</h2>
 * {@code MigrationBoundaryTest} 只对源码做「不许 import 业务包」的正则匹配，它证明不了
 * 「敲了命令会发生什么」。而这正是本命令迁移时唯一被改动的行为：原实现会批量创建机器人，
 * 现在什么也不创建。如果返回码悄悄变成 {@code SUCCESS}，运维会以为机器人起来了，
 * 只在压测时发现在线数没涨 —— 那时已经很难定位到这条命令。
 *
 * <p>所以这里真的调 {@code handleEvent}，把应答截获下来断言四件事：
 * 只发一次、返回码是 {@code UNSUPPORTED}、说明里写明「未实现」、并指名机器人系统。
 *
 * <h2>怎么截获应答</h2>
 * 子类覆写 {@code sendAdminResponse}（{@code AdminHandler} 里为了这条用例去掉了 {@code final}）。
 * 会话参数传 {@code null}：本用例只验证「决定回什么」，不碰引擎与网络，也就不需要真会话。
 *
 * <h2>敏感性验证（1:1）</h2>
 * 把 {@code AdminHandler_InitRobot} 里的返回码改成 {@code AdminResultCode.SUCCESS} →
 * {@link #handleEventRepliesUnsupportedWithReason()} 失败并打印实际返回码；改回后重编译即通过。
 * 反向：把 {@code handleEvent} 改成不调用 {@code sendAdminResponse} → {@code calls} 断言失败。
 */
public class AdminHandler_InitRobotTest {

    private static final class CapturingInitRobot extends AdminHandler_InitRobot {
        int calls;
        int resultCode = Integer.MIN_VALUE;
        String description;

        CapturingInitRobot() {
            super("test");
        }

        @Override
        protected void sendAdminResponse(int resultCode, String resultDescription, Session session) {            this.calls++;
            this.resultCode = resultCode;
            this.description = resultDescription;
        }
    }

    @Test
    public void handleEventRepliesUnsupportedWithReason() {
        CapturingInitRobot handler = new CapturingInitRobot();
        handler.handleEvent(new AdminRequestEvent(null, "admin", "InitRobot", new String[0]));

        assertEquals("InitRobot 必须回一次应答（不回等于客户端干等）", 1, handler.calls);
        assertEquals("返回码必须是 UNSUPPORTED，不能是 SUCCESS（否则运维以为机器人起来了）",
                AdminResultCode.UNSUPPORTED, handler.resultCode);
        assertTrue("说明里必须写明「未实现」，否则分不清「没实现」和「打错了」：" + handler.description,
                handler.description != null && handler.description.contains("未实现"));
        assertTrue("说明里必须指名缺的是机器人系统：" + handler.description,
                handler.description != null
                        && (handler.description.contains("Robot") || handler.description.contains("机器人")));
    }
}
