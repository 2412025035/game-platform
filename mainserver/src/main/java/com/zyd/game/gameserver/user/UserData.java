package com.zyd.game.gameserver.user;

import com.zyd.game.gameserver.config.ConfigCaches;
import com.zyd.game.gameserver.constant.UserPropKey;
import com.zyd.game.gameserver.db.runtime.ResultSetConvertor;
import com.zyd.game.gameserver.user.idcard.IdCardUtil;
import com.zyd.game.gameserver.user.mark.UserMarkHandler;
import com.zyd.game.misc.consts.CommonConfigKeys;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Date;
import java.util.stream.Collectors;

public class UserData {

    static final UserData getUserDataMaybeNull(User user) {
        return user.getUserPropMaybeNull(UserPropKey.USER_DATA);
    }

    public static final UserData getUserData(User user) {
        return user.getUserPropNotNull(UserPropKey.USER_DATA, _user -> {
            return UserDAO.selectUserData(UserDAO.userDataCatalog(), _user.getId());
        });
    }

    static final UserData removeUserData(User user) {
        return user.deleteUserProp(UserPropKey.USER_DATA);
    }

    private long userId;
    private Date registerTime;
    private long accountId;
    private String packageId;
    private int loginType;
    private int channelId;
    private String thirdAccount;
    private int zoneId;
    private Date latestLoginTime;
    private Date latestLogoutTime;
    private String latestDeviceInfo;
    private int addictionSeconds;
    private boolean isAssistAccount;
    transient private long loginTimeMS;
    private volatile String idCard;

    private String clientVersion;
    private String os;
    private String wechatAppId;
    private String wechatOpenId;
    private String wechatUnionId;
    private String WechatReferrerInfo;
    private String sdkUserId;

    public UserData(long userId, Date registerTime, long accountId, String thirdAccount, String packageId, int loginType, int channelId, int zoneId, Date latestLoginTime, Date latestLogoutTime,
                    String latestDeviceInfo, int addictionSeconds, boolean isAdult, boolean isAssistAccount, String idCard, String sdkUserId) {
        this.userId = userId;
        this.registerTime = registerTime;
        this.packageId = packageId;
        this.loginType = loginType;
        this.channelId = channelId;
        this.thirdAccount = thirdAccount;
        this.accountId = accountId;
        this.zoneId = zoneId;
        this.latestLoginTime = latestLoginTime;
        this.latestLogoutTime = latestLogoutTime;
        this.latestDeviceInfo = latestDeviceInfo;
        this.addictionSeconds = addictionSeconds;
        // 构造参数 isAdult 不落字段：本类的 isAdult() 改为按 idCard 现算（见 isAdult()）。
        // 参数保留是为了不动 builder 的取值顺序与 UserDAO 的列清单，删它要连着改 SQL。
        this.isAssistAccount = isAssistAccount;
        this.idCard = idCard;
        this.sdkUserId = sdkUserId;
    }

    public static final ResultSetConvertor<UserData> builder = new ResultSetConvertor<UserData>() {
        @Override
        public UserData convert(ResultSet rs) throws SQLException {
            long userId = rs.getLong("UserId");
            Date registerTime = rs.getTimestamp("RegisterTime");
            long accoundId = rs.getLong("AccountId");
            String packageId = rs.getString("PackageId");
            int loginType = rs.getInt("LoginType");
            int channelId = rs.getInt("ChannelId");
            String thirdAccount = rs.getString("ThirdAccount");
            int zoneId = rs.getInt("ZoneId");
            Date latestLoginTime = rs.getTimestamp("LatestLoginTime");
            Date latestLogoutTime = rs.getTimestamp("LatestLogoutTime");
            String latestDeviceInfo = rs.getString("LatestDeviceInfo");
            int addictionSeconds = rs.getInt("AddictionSeconds");
            boolean isAdult = rs.getInt("IsAdult") == 1;
            boolean isAssistAccount = rs.getInt("IsAssistAccount") == 1;
            String idCard = rs.getString("IdCard");
            String sdkUserId = rs.getString("SdkUserId");
            return new UserData(userId, registerTime, accoundId, thirdAccount, packageId, loginType, channelId, zoneId, latestLoginTime, latestLogoutTime, latestDeviceInfo, addictionSeconds, isAdult, isAssistAccount, idCard, sdkUserId);
        }
    };

    public long getUserId() {
        return userId;
    }

    public Date getRegisterTime() {
        return registerTime;
    }

    public long getAccountId() {
        return accountId;
    }

    public String getPackageId() {
        return packageId;
    }

    public int getLoginType() {
        return loginType;
    }

    public int getChannelId() {
        return channelId;
    }

    public String getThirdAccount() {
        return thirdAccount;
    }

    public void setUserId(long userId) {
        this.userId = userId;
    }

    public void setRegisterTime(Date registerTime) {
        this.registerTime = registerTime;
    }

    public int getZoneId() {
        return this.zoneId;
    }

    public Date getLatestLoginTime() {
        return latestLoginTime == null ? registerTime : latestLoginTime;
    }

    /** 数据库原始最近登录时间；从未登录时为 null。角色目录不能把注册时间误当登录时间。 */
    public Date getRawLatestLoginTime() {
        return latestLoginTime;
    }

    public Date getLatestLogoutTime() {
        return latestLogoutTime == null ? getLatestLoginTime() : latestLogoutTime;
    }

    public String getLatestDeviceInfo() {
        return latestDeviceInfo;
    }

    /**
     * 是否成年：<b>按 {@code idCard} 现算</b>，不读库里那一列。
     *
     * <p>库里 {@code isAdult} 是<b>写入时刻</b>的快照 —— 用户过了 18 岁生日后它还是旧值，
     * 而本方法每次都重新判定。所以「库里那一列说未成年、这里说成年」是正常现象，不是数据不一致；
     * 排查防沉迷问题时<b>不要</b>拿库里的值当判据，看 {@code idCard}。
     *
     * <p>改动前置条件：想改回读库里的值，先确认那一列有谁在维护（本模块只读不写），
     * 否则会得到一个永远不更新的「是否成年」。
     */
    public boolean isAdult() {
        return IdCardUtil.isAdult(new Date(), idCard);
    }

    public boolean isAssistAccount() {
        return isAssistAccount;
    }

    public int getAddictionSeconds() {
        int onlineSeconds = (int) Math.max(0, (System.currentTimeMillis() - loginTimeMS) / 1000L);
        return addictionSeconds + onlineSeconds;
    }

    void setIdCard(String idCard) {
        this.idCard = idCard;
    }

    public String getIdCard() {
        return idCard;
    }

    public String getWechatAppId() {
        return wechatAppId;
    }

    public String getWechatOpenId() {
        return wechatOpenId;
    }

    public String getWechatUnionId() {
        return wechatUnionId;
    }

    public String getWechatReferrerInfo() {
        return WechatReferrerInfo;
    }

    public void updateOnUserLogin(User user, long loginTimeMS, String deviceInfo, String clientVersion, String os) {
        Date oldLatestLogoutTime = this.getLatestLogoutTime();
        this.latestLoginTime = new Date(loginTimeMS);
        this.loginTimeMS = loginTimeMS;
        this.latestDeviceInfo = deviceInfo;
        this.clientVersion = clientVersion;
        this.os = os;
        if (oldLatestLogoutTime.getTime() <= loginTimeMS - UserConst.LOGOUT_TIME_TO_CLEAR_ADDCITION_MS) {
            this.addictionSeconds = 0;
        }
        if(UserMarkHandler.INSTANCE.needUpdateUserMark(userId)){
            this.isAssistAccount = UserMarkHandler.INSTANCE.isAssistAccount(user);
        }
        UserDAO.updateUserData(UserDAO.userDataCatalog(), userId, getLatestLoginTime(), getLatestLogoutTime(), deviceInfo, getAddictionSeconds(), isAssistAccount);
        AccountDAO.updateAccountData(AccountDAO.router(), accountId, getLatestLoginTime(), getLatestLogoutTime());
        updateIdCard();
        Account account = AccountDAO.selectAccount(AccountDAO.router(), accountId);
        if (account != null) {
            this.wechatAppId = account.getWechatAppId();
            this.wechatOpenId = account.getWechatOpenId();
            this.wechatUnionId = account.getWechatUnionId();
            this.WechatReferrerInfo = account.getWechatReferrerInfo();
        }
    }

    private void updateIdCard() {
        if (IdCardUtil.isIdCardRight(idCard)) {
            return;
        }
        idCard = AccountDAO.selectIdCard(AccountDAO.router(), accountId);
        if (IdCardUtil.isIdCardRight(idCard)) {
            UserDAO.updateUserDate(UserDAO.userDataCatalog(), userId, idCard);
        }
    }

    public void updateOnUserLogout(long logoutTimeMS) {
        this.latestLogoutTime = new Date(logoutTimeMS);
        UserDAO.updateUserData(UserDAO.userDataCatalog(), userId, getLatestLoginTime(), getLatestLogoutTime(), getLatestDeviceInfo(), getAddictionSeconds(), isAssistAccount);
        AccountDAO.updateAccountData(AccountDAO.router(), accountId, getLatestLoginTime(), getLatestLogoutTime());
    }

    public boolean isFirstLogin() {
        return latestLogoutTime == null;
    }

    public boolean needPreventAddiction() {
        String needPreventAddictionPackageIds = ConfigCaches.common().getValueAsString(CommonConfigKeys.NEED_PREVENT_ADDICTION_PACKAGE_IDS.getKey());
        return Arrays.stream(needPreventAddictionPackageIds.split("#")).collect(Collectors.toSet()).contains(this.packageId);
    }

    public String getClientVersion() {
        return clientVersion;
    }

    public String getOs() {
        return os;
    }

    public String getSdkUserId() {
        return sdkUserId;
    }
}
