package com.zyd.game.gameserver.module.room;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

import org.junit.Test;

/** 通用房间/匹配包不得混入具体游戏名、ddz 标识或旧 room.command 透传。 */
public class GenericRoomSourceGuardTest {

    @Test
    public void genericRoomAndMatchPackagesHaveNoGameSpecificTokens() throws IOException {
        List<Path> roots = List.of(
                Path.of("src", "main", "java", "com", "zyd", "game", "gameserver", "module", "room"),
                Path.of("src", "main", "java", "com", "zyd", "game", "gameserver", "module", "match"));
        for (Path root : roots) {
            assertTrue("源码目录不存在: " + root.toAbsolutePath(), Files.isDirectory(root));
            try (var files = Files.walk(root)) {
                for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                    String content = Files.readString(file, StandardCharsets.UTF_8);
                    String lower = content.toLowerCase(Locale.ROOT);
                    assertFalse(file + " 不应出现 doudizhu", lower.contains("doudizhu"));
                    assertFalse(file + " 不应出现 ddz", lower.contains("ddz"));
                    assertFalse(file + " 不应保留旧 room.command", lower.contains("room.command"));
                }
            }
        }
    }
}
