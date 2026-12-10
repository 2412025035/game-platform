package com.zyd.game.gameserver.admin;

import com.zyd.game.engine.api.session.AdminRequestEvent;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.engine.handler.admin.AdminResultCode;

/**
 * 管理命令 InitRobot 的占位实现。
 *
 * <p>原实现调用机器人系统的 {@code RobotService} 批量创建机器人（压测/填充在线数用），
 * 那属于玩法系统，没有随基础架构一起迁入。这里保留命令本身而不是删掉它：
 * <ul>
 *   <li>删掉命令，运维手上的脚本会得到「未知命令」，看不出是「没实现」还是「打错了」；</li>
 *   <li>保留并明确回 {@code UNSUPPORTED} 加说明，失败是可见的 —— 符合「配了必须生效、
 *       做不到要报出来」的判据，不会出现「敲了命令、机器人没起来、也没有任何提示」。</li>
 * </ul>
 *
 * <p>接回机器人系统时：把 {@code RobotService} 的两处调用补回来即可，签名不需要变。
 *
 * <p>行为由 {@code AdminHandler_InitRobotTest} 守着：它会真的调 {@link #handleEvent}，
 * 截获应答并断言「只发一次、返回码是 {@code UNSUPPORTED}、说明里写明未实现且指名机器人系统」。
 * 光有 import 守卫（{@code MigrationBoundaryTest}）证明不了命令行为，所以两条都要在。
 */
class AdminHandler_InitRobot extends AdminHandler {

    public AdminHandler_InitRobot(String description) {
        super(description);
    }

    @Override
    public void handleEvent(AdminRequestEvent event) {
        Session session = event.session;
        sendAdminResponse(AdminResultCode.UNSUPPORTED,
                "InitRobot 未实现：机器人系统（属玩法层，未随基础架构迁入）", session);
    }

}