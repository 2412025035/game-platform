package com.zyd.game.windowbench;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 定位「本模块目录」的<b>单一实现</b>：IDE 入口、场景工具、启动器与用例共用。
 *
 * <h2>为什么需要它（2026-10-26 补）</h2>
 * <p>
 * 定位逻辑原来在 4 处各写一份，判据都是<b>目录名等于 {@code 原版压测工具}</b> —— 那是原版的
 * 目录名。本副本的目录叫 {@code windowbench}，于是这 4 处全部退化成「返回当前目录」：
 * 从模块目录启动时碰巧正确，从仓库根或 IDE 默认工作目录启动时就把产物写到了别处
 * （{@code tools/RunFleetAgainstStub} 曾因此把结果写进别人的模块目录）。
 * <p>
 * 现在判据换成<b>源码标记</b> {@code src/main/java/com/zyd/game/windowbench}：它跟着包名走，
 * 不跟着目录名走，所以重命名模块目录也不会失效。
 *
 * <h2>查找顺序</h2>
 * <ol>
 *   <li>从当前工作目录向上，逐层看「本层」「本层的 {@value #MODULE_DIR_NAME} 子目录」
 *       「本层的 {@value #AGGREGATOR_DIR_NAME}/{@value #MODULE_DIR_NAME}」；</li>
 *   <li>都没有就返回当前工作目录 —— 调用方据此在「模块根」下写文件时不会崩，
 *       但要自己判断这是否符合预期（发行包里没有源码树，这条就是正常路径）。</li>
 * </ol>
 * <p>
 * 第三条不是多余：IDE 默认工作目录常常是<b>仓库根</b>（实测 {@code <repo>}），
 * 而模块在 {@code game-platform/windowbench}，只向上找永远找不到。
 *
 * <h2>并发约定</h2>
 * <p>
 * 无状态工具类，纯读文件系统，可被任意线程并发调用。
 */
public final class ModuleLocator {

    /** 模块目录名（只在「按名字兜底」时用到；正常路径靠源码标记）。 */
    public static final String MODULE_DIR_NAME = "windowbench";

    /** 聚合工程的目录名：模块在 {@code game-platform/windowbench}，而 IDE 的默认工作目录常是仓库根。 */
    public static final String AGGREGATOR_DIR_NAME = "game-platform";

    /** 源码标记：它的存在就说明「这个目录是本模块」。跟着包名走，不跟目录名走。 */
    private static final String SOURCE_MARKER = "src/main/java/com/zyd/game/windowbench";

    private ModuleLocator() {
    }

    /**
     * 是否像一个模块目录（含本模块的源码标记）。
     */
    public static boolean isModuleDir(Path dir) {
        return dir != null && Files.isDirectory(dir.resolve(SOURCE_MARKER));
    }

    /**
     * 定位本模块目录；找不到返回当前工作目录（见类注释的查找顺序）。
     */
    public static Path locate() {
        Path current = Path.of("").toAbsolutePath();
        for (Path cursor = current; cursor != null; cursor = cursor.getParent()) {
            if (isModuleDir(cursor)) {
                return cursor;
            }
            Path child = cursor.resolve(MODULE_DIR_NAME);
            if (isModuleDir(child)) {
                return child;
            }
            Path underAggregator = cursor.resolve(AGGREGATOR_DIR_NAME).resolve(MODULE_DIR_NAME);
            if (isModuleDir(underAggregator)) {
                return underAggregator;
            }
        }
        return current;
    }
}
