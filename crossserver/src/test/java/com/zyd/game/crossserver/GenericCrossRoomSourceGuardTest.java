package com.zyd.game.crossserver;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

import org.junit.Test;

/** 跨服通用房间/匹配包不得 import 或出现任何具体游戏标识。 */
public class GenericCrossRoomSourceGuardTest {

    @Test
    public void genericCrossRoomAndMatchPackagesHaveNoGameSpecificTokens() throws IOException {
        List<Path> roots = List.of(
                Path.of("src", "main", "java", "com", "zyd", "game", "crossserver", "room"),
                Path.of("src", "main", "java", "com", "zyd", "game", "crossserver", "match"));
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
