package com.zyd.game.gameserver.user.addiction;

import com.zyd.game.gameserver.config.ConfigCaches;
import com.zyd.game.gameserver.scheduler.Schedule;
import com.zyd.game.gameserver.scheduler.SimpleScheduler;
import com.zyd.game.gameserver.user.User;
import com.zyd.game.gameserver.user.UserData;
import com.zyd.game.gameserver.user.idcard.IdCardUtil;
import com.zyd.game.misc.consts.AddictionConst;
import com.zyd.game.misc.consts.CommonConfigKeys;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Date;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * <b>防沉迷的周期作业</b>：{@code @Schedule(period = AddictionConst.CHECK_PERIOD_S)} 触发，
 * 遍历「在监控名单里的用户」逐个判定并踢人。{@code instance} 是全局单例，
 * 起停在 {@code UserModuleLifecycle}（{@code init()} / {@code destroy()}）。
 *
 * <p><b>当前判定口径只有一条</b>：防沉迷时间段 + 剩余可玩时长（见 {@link #scheduled()} 第一个循环）。
 * 原实现里还有「按累计在线时长判定 + 未实名用户实名后换 checker」的第二个循环，已被移除，
 * 不要凭记忆加回来（原因与恢复条件写在 {@code scheduled()} 的注释里）。
 *
 * <p><b>并发</b>：监控名单是 {@code ConcurrentHashMap}，调度线程读、登录/注销线程写
 * （{@link #addPreventAddictionUser} / {@link #remPreventAddictionUser}）。
 * <b>不要</b>换成普通 {@code HashMap} —— 登录高峰与周期作业同时发生时会出现
 * 「遍历抛 ConcurrentModificationException」，而它是偶发的。
 *
 * <p><b>边界</b>：默认<b>关闭</b>（见 {@link #isEnableAddictionManager()}），关着时不登记、不踢人；
 * 本类不自己关会话，踢人走 {@code UserAddictionKickOutType}（内部再经
 * {@code UserHandler#sessionCloser()} 这个迁移期端口）。
 */
@Schedule(period = AddictionConst.CHECK_PERIOD_S)
public class UserAddictionKickOutScheduler extends SimpleScheduler {

    public static final UserAddictionKickOutScheduler instance = new UserAddictionKickOutScheduler();

    private final Map<Long, UserAddictionChecker> userAddictionCheckerMap = new ConcurrentHashMap<>();

    @Override
    protected void scheduled() {
        if (!isEnableAddictionManager()) {
            return;
        }
        // 检查防沉迷时间段
        Date date = new Date();
        for (UserAddictionChecker checker : userAddictionCheckerMap.values()) {
            long userId = checker.userData.getUserId();
            if (!checker.userData.needPreventAddiction()) {
                continue;
            }
            if (IdCardUtil.isAdult(date, checker.userData.getIdCard())) {
                continue;
            }
            long remainPlayTimeMs = checker.getRemainPlayTimeMs();
            if (remainPlayTimeMs <= 0) {
                UserAddictionKickOutType.IN_ADDICTION_TIME.kickOut(userId);
            }
        }

        // 第二个循环（「按在线时长判定 + 未认证用户认证后换 checker」）已被移除，不要凭记忆加回来。
        // 原实现会在同一轮里做三件事：① 对 HadAuth / 身份号非法的用户 checkOnlineTime()；
        // ② 把「已成年」的用户从监控表里摘掉；③ 把 UnAuth 的 checker 换成 HadAuth 再 checkOnlineTime()。
        // 移除后当前的判定口径只有上面这一段：**按防沉迷时间段 + 剩余可玩时长**，不按累计在线时长。
        // 所以 UserAddictionChecker#checkOnlineTime() 现在只在 addPreventAddictionUser / remPreventAddictionUser
        // 两个入口被调用（登录时记一次、注销时结算一次），不再是「每轮调度都推进」。
        // 要做「按在线时长踢人」，先把这段恢复成真实代码并补一条用例 —— 否则它会像现在这样
        // 看起来存在、实际不生效（该功能整体默认关闭，见 isEnableAddictionManager()）。
    }

    public void addPreventAddictionUser(User user) {
        if (!isEnableAddictionManager()) {
            return;
        }
        UserData userData = UserData.getUserData(user);
        if (!IdCardUtil.isIdCardRight(userData.getIdCard())) {
            UserAddictionKickOutType.IN_ADDICTION_TIME.kickOut(user.getId(), 0);
            return;
        }
        UserAddictionChecker checker =new UserAddictionChecker.HadAuthUserAddictionChecker(user);
        checker.checkOnlineTime();
        userAddictionCheckerMap.put(user.getId(), checker);
    }

    public void remPreventAddictionUser(long userId) {
        UserAddictionChecker checker = userAddictionCheckerMap.remove(userId);
        if (checker != null) {
            checker.recordOnlineTimeMs();
        }
    }

    /**
     * 防沉迷的<b>踢人闸门</b>：<b>入口保留、暂不实现</b>（2026-11-10 用户拍板）。
     *
     * <p>它读公共配置 {@code EnableAddictionManager}（缺省 {@code false}）；关着时
     * {@link #scheduled()} 与 {@link #addPreventAddictionUser} 直接返回 —— 不登记、不踢人。
     * 也就是说「防沉迷踢人」这条管线是通的（有调度、有登记表、有踢人动作），但默认不启用。
     *
     * <p><b>注意还有一把独立开关</b>：{@code UserService#isEnableAntiAddiction()}（硬编码 {@code false}）
     * 控制「收入 / 伤害是否受限」。两把只开一把的后果是「会踢人但不限制」或反之，
     * 而两条日志都不报错 —— 实现这个功能时先统一成一把。
     */
    public boolean isEnableAddictionManager() {
        return ConfigCaches.common().getValueAsBoolean(CommonConfigKeys.ENABLE_ADDICTION_MANAGER.getKey(), false);
    }

    private long getNow2AddictionTimeS() {
        LocalDateTime nowTime = LocalDateTime.now();
        int nowH = nowTime.getHour();
        if (nowH >= AddictionConst.START_ADDICTION_HOUR || nowH < AddictionConst.END_ADDICTION_HOUR) {
            return 0L;
        }
        LocalDateTime startAddictionTime = nowTime.toLocalDate().atTime(AddictionConst.START_ADDICTION_HOUR, 0);
        return Duration.between(nowTime, startAddictionTime).toSeconds();
    }

}
