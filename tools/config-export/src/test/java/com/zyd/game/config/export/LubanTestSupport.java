package com.zyd.game.config.export;

import org.junit.Assume;

import java.nio.file.Path;

/**
 * Luban 相关用例的统一前置：Luban 是外部工具（不随仓库提交），默认按仓内本地配置
 * {@code tools/config-export/luban.properties} 定位（{@code LUBAN_EXE / LUBAN_HOME}
 * 仍优先）；三处都没有配置时显式跳过。一旦有配置，就复用生产同一个
 * {@link LubanExportMain#resolveLuban(Path)} 定位（含路径不存在时的明确报错）。
 */
final class LubanTestSupport {

    private LubanTestSupport() {
    }

    static Path lubanOrSkip() {
        boolean configured = configured("LUBAN_EXE") || configured("LUBAN_HOME")
                || LubanExportMain.findLubanConfigFile() != null;
        Assume.assumeTrue("未配置 LUBAN_EXE / LUBAN_HOME，且找不到 "
                + LubanExportMain.LOCAL_CONFIG_RELATIVE + "，跳过依赖外部 Luban 的用例", configured);
        return LubanExportMain.resolveLuban(null);
    }

    private static boolean configured(String name) {
        String value = System.getenv(name);
        return value != null && !value.isBlank();
    }
}
