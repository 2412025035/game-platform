package com.zyd.game.sql.console;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** {@link ProfileStore} 的落盘与口令规则。 */
public class ProfileStoreTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private Path file;

    @Before
    public void setUp() throws Exception {
        file = folder.getRoot().toPath().resolve("state").resolve("profiles.json");
    }

    private static ConnectionProfile profile(String url, String password, boolean remember) {
        ConnectionProfile profile = new ConnectionProfile();
        profile.setUrl(url);
        profile.setUser("u");
        profile.setPassword(password);
        profile.setRememberPassword(remember);
        return profile;
    }

    @Test
    public void savesAndReloads() {
        ProfileStore store = new ProfileStore(file);
        ConnectionProfile saved = store.save(profile("jdbc:mariadb://h:3306/db", "secret", true));
        assertEquals("p1", saved.getId());
        assertEquals("h:3306/db", saved.getName());

        ProfileStore reloaded = new ProfileStore(file);
        List<ConnectionProfile> all = reloaded.all();
        assertEquals(1, all.size());
        assertEquals("secret", all.get(0).getPassword());
        assertEquals("jdbc:mariadb://h:3306/db", all.get(0).getUrl());
    }

    @Test
    public void passwordNotWrittenWhenNotRemembered() throws Exception {
        ProfileStore store = new ProfileStore(file);
        ConnectionProfile saved = store.save(profile("jdbc:mariadb://h:3306/db", "top-secret", false));

        // 内存里仍能拿到（本次进程可以直接连），文件里不能有。
        assertEquals("top-secret", store.find(saved.getId()).getPassword());
        String text = Files.readString(file, StandardCharsets.UTF_8);
        assertFalse(text, text.contains("top-secret"));
    }

    @Test
    public void emptyPasswordKeepsExisting() {
        ProfileStore store = new ProfileStore(file);
        ConnectionProfile saved = store.save(profile("jdbc:mariadb://h:3306/db", "keep-me", true));

        ConnectionProfile update = new ConnectionProfile();
        update.setId(saved.getId());
        update.setUrl("jdbc:mariadb://h:3306/db2");
        update.setPassword("");
        store.save(update);

        assertEquals("keep-me", store.find(saved.getId()).getPassword());
        assertEquals("jdbc:mariadb://h:3306/db2", store.find(saved.getId()).getUrl());
    }

    @Test
    public void deleteRemovesEntry() {
        ProfileStore store = new ProfileStore(file);
        ConnectionProfile saved = store.save(profile("jdbc:mariadb://h:3306/db", "", true));
        store.delete(saved.getId());
        assertTrue(store.all().isEmpty());
        assertTrue(new ProfileStore(file).all().isEmpty());
    }

    @Test
    public void urlIsRequired() {
        ProfileStore store = new ProfileStore(file);
        try {
            store.save(profile("  ", "", true));
            fail("空 URL 应当被拒绝");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("URL"));
        }
    }

    @Test
    public void unknownIdIsRejected() {
        ProfileStore store = new ProfileStore(file);
        ConnectionProfile update = new ConnectionProfile();
        update.setId("p99");
        update.setUrl("jdbc:mariadb://h:3306/db");
        try {
            store.save(update);
            fail("更新不存在的配置应当报错");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("p99"));
        }
    }
}
