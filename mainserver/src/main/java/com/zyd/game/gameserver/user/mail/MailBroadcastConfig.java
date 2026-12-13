package com.zyd.game.gameserver.user.mail;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.Properties;

import com.zaxxer.hikari.HikariDataSource;
import com.zyd.game.gameserver.config.tables.ConfigSnapshotSources;
import com.zyd.game.gameserver.config.RuntimeSettings;
import com.zyd.game.gameserver.user.UserDAO;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.jdbc.pool.HikariPools;
import com.zyd.game.misc.mail.broadcast.JdbcMailBroadcastStore;
import com.zyd.game.misc.mail.broadcast.MailBroadcastStore;

/** 全服模板的 platform_gm 只读连接；未显式配置时从 Resource_URL 推导同实例 platform_gm。 */
public final class MailBroadcastConfig implements AutoCloseable {

    public static final String CONFIG_PATH_PROPERTY = "com.zyd.game.mailBroadcastConfigPath";

    private final HikariDataSource dataSource;
    private final MailBroadcastStore store;

    private MailBroadcastConfig(HikariDataSource dataSource, MailBroadcastStore store) {
        this.dataSource = dataSource;
        this.store = store;
    }

    public static Optional<MailBroadcastConfig> loadConfigured() {
        String path = System.getProperty(CONFIG_PATH_PROPERTY);
        String url;
        String user;
        String password;
        String driver = null;
        if (path != null && !path.isBlank()) {
            Path file = Path.of(path.trim());
            if (!Files.isRegularFile(file)) {
                throw new IllegalStateException(CONFIG_PATH_PROPERTY + " 指向的文件不存在：" + file);
            }
            Properties p = new Properties();
            try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                p.load(reader);
            } catch (Exception e) {
                throw new IllegalStateException("读不了广播库配置：" + file, e);
            }
            url = p.getProperty("url");
            user = p.getProperty("user", "");
            password = p.getProperty("password", "");
            driver = p.getProperty("driver");
            if (url == null || url.isBlank()) {
                throw new IllegalStateException("广播库配置缺 url：" + file);
            }
        } else {
            String resourceUrl = RuntimeSettings.xmlValue("Resource_URL").orElse(null);
            url = ConfigSnapshotSources.platformGmUrl(resourceUrl);
            if (url == null) {
                // 没有资源库连接的纯测试/工具环境不启用广播；玩家普通邮件仍可用。
                return Optional.empty();
            }
            user = RuntimeSettings.xmlValue("Resource_User").orElse("");
            password = RuntimeSettings.xmlValue("Resource_Password").orElse("");
        }
        HikariDataSource pool = HikariPools.create(url, user, password, driver, null, "mail-broadcast-read");
        return Optional.of(new MailBroadcastConfig(pool,
                new JdbcMailBroadcastStore(new Jdbc(pool))));
    }

    public MailBroadcastStore store() {
        return store;
    }

    /** 注册时间查询；0 = 无法确定，由广播可见性判为不满足“发送前已有角色”。 */
    public static long registerTimeMs(long userId) {
        var data = UserDAO.selectUserData(UserDAO.userDataCatalog(), userId);
        return data == null || data.getRegisterTime() == null ? 0L : data.getRegisterTime().getTime();
    }

    @Override
    public void close() {
        dataSource.close();
    }
}
