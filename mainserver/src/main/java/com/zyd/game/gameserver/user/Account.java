package com.zyd.game.gameserver.user;

import com.zyd.game.gameserver.db.runtime.ResultSetConvertor;

import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * 渠道账号：{@code accountId} 与渠道三元组（包 / 登录方式 / 渠道）及第三方账号标识的对应关系。
 *
 * <p>只读值对象；{@code builder} 负责把结果集的一行转成本类实例。
 */
public class Account {

    private final long accountId;
    private final String packageId;
    private final int loginType;
    private final int channelId;
    private final String thirdAccount;
    private final String thirdUserName;
    private final String wechatAppId;
    private final String wechatOpenId;
    private final String wechatUnionId;
    private final String wechatReferrerInfo;

    public Account(long accountId, String packageId, int loginType, int channelId, String thirdAccount, String thirdUserName, String wechatAppId, String wechatOpenId, String wechatUnionId, String wechatReferrerInfo) {
        this.accountId = accountId;
        this.packageId = packageId;
        this.loginType = loginType;
        this.channelId = channelId;
        this.thirdAccount = thirdAccount;
        this.thirdUserName = thirdUserName;
        this.wechatAppId = wechatAppId;
        this.wechatOpenId = wechatOpenId;
        this.wechatUnionId = wechatUnionId;
        this.wechatReferrerInfo = wechatReferrerInfo;
    }

    public static final ResultSetConvertor<Account> builder = new ResultSetConvertor<Account>() {
        @Override
        public Account convert(ResultSet rs) throws SQLException {
            long accountId = rs.getLong("AccountId");
            String packageId = rs.getString("PackageId");
            int loginType = rs.getInt("LoginType");
            int channelId = rs.getInt("ChannelId");
            String thirdAccount = rs.getString("ThirdAccount");
            String thirdUserName = rs.getString("ThirdUserName");
            String wechatAppId = rs.getString("WechatAppId");
            String wechatOpenId = rs.getString("WechatOpenId");
            String wechatUnionId = rs.getString("WechatUnionId");
            String wechatReferrerInfo = rs.getString("WechatReferrerInfo");
            return new Account(accountId, packageId, loginType, channelId, thirdAccount, thirdUserName, wechatAppId, wechatOpenId, wechatUnionId, wechatReferrerInfo);
        }
    };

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
    public String getThirdUserName() {
        return thirdUserName;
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
        return wechatReferrerInfo;
    }
}
