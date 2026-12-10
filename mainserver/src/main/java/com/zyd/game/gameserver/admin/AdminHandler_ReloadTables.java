package com.zyd.game.gameserver.admin;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import com.zyd.game.config.runtime.ConfigTableException;
import com.zyd.game.config.runtime.SnapshotPublisher;
import com.zyd.game.engine.api.session.AdminRequestEvent;
import com.zyd.game.engine.handler.admin.AdminResultCode;
import com.zyd.game.gameserver.config.tables.ConfigTablesRuntime;

/**
 * {@code reload_tables}：<b>把一份生成好的配置表快照换进来</b>（运行期热更，不重启）。
 *
 * <h2>为什么是「换一份快照」而不是「改某个值」</h2>
 * 内容表之间有外键与跨表规则（同一物品类型的 id 不重叠等）。逐键改值必然出现
 * 「改了一半、引用已经指向不存在的行」的中间状态，而校验只在导入时做一次。
 * 换快照则是：整份校验 → 整份换掉；失败时旧快照一动不动。
 *
 * <h2>用法</h2>
 * <pre>
 * reload_tables &lt;目录或 zip&gt;            只换内存里的快照（重启后回到磁盘上的那一份）
 * reload_tables &lt;目录或 zip&gt; persist    换内存 + 落盘到 -Dcom.zyd.game.configDir（重启也生效）
 * reload_tables check &lt;目录或 zip&gt;      只校验，不换
 * </pre>
 *
 * <h2>为什么 persist 要显式指定</h2>
 * 落盘会让「重启之后跑的是哪一份」变化。有些场景（比如只是临时验证一份新配置、
 * 或者文件由发布系统统一推送）不希望游戏服进程去改自己的配置目录，所以默认不动磁盘。
 *
 * <h2>落盘顺序：先校验 → 再落盘 → 最后换内存</h2>
 * 顺序反了会出现：内存里已经是新的、磁盘上还是旧的 —— 这次热更看起来成功，重启却回退了。
 * 先落盘再换内存，最坏情况是「磁盘新、内存旧」，重启即恢复一致，这是更安全的一侧。
 *
 * <h2>并发</h2>
 * 管理命令在会话 lane 上执行（同一会话串行）；即便两个会话同时触发，装载器内部也是
 * 「校验完再原子替换」，最坏结果是后到的那份生效，不会出现半份配置。
 * persist 的目录替换用「移动旧目录 → 移动新目录 → 删旧目录」，失败会回滚。
 */
class AdminHandler_ReloadTables extends AdminHandler {

    /** 命令字（线上契约，不要改）。 */
    static final String COMMAND = "reload_tables";

    /** 参数：落盘到配置目录（不加则只换内存）。 */
    static final String ARG_PERSIST = "persist";

    /** 参数：只校验，不换。 */
    static final String ARG_CHECK = "check";

    private static final String USAGE = "用法：reload_tables <目录或 zip> [persist] | "
            + "reload_tables check <目录或 zip>。本进程配置目录：";

    AdminHandler_ReloadTables(String description) {
        super(description);
    }

    @Override
    public void handleEvent(AdminRequestEvent event) {
        String[] args = event.cmdArgs;
        if (args == null || args.length == 0) {
            sendAdminResponse(AdminResultCode.EXECUTE_FAIL, USAGE + liveDirText(), event.session);
            return;
        }
        boolean persist = false;
        boolean checkOnly = false;
        String pathArg = null;
        for (String raw : args) {
            if (raw == null) {
                continue;
            }
            String arg = raw.trim();
            if (arg.isEmpty()) {
                continue;
            }
            if (ARG_PERSIST.equalsIgnoreCase(arg)) {
                persist = true;
            } else if (ARG_CHECK.equalsIgnoreCase(arg)) {
                checkOnly = true;
            } else if (pathArg == null) {
                pathArg = arg;
            } else {
                sendAdminResponse(AdminResultCode.EXECUTE_FAIL,
                        "多余的参数「" + arg + "」。" + USAGE + liveDirText(), event.session);
                return;
            }
        }
        if (pathArg == null) {
            sendAdminResponse(AdminResultCode.EXECUTE_FAIL, USAGE + liveDirText(), event.session);
            return;
        }
        if (checkOnly && persist) {
            sendAdminResponse(AdminResultCode.EXECUTE_FAIL,
                    "check 与 persist 不能同时用：check 只校验，不落盘、不生效", event.session);
            return;
        }

        Path source;
        try {
            source = Path.of(pathArg).toAbsolutePath().normalize();
        } catch (InvalidPathException e) {
            sendAdminResponse(AdminResultCode.EXECUTE_FAIL,
                    "路径不合法：" + pathArg, event.session);
            return;
        }

        Path extracted = null;
        try {
            Path dir = source;
            if (Files.isRegularFile(source) && isZip(source)) {
                extracted = Files.createTempDirectory("reload-tables-");
                unzip(source, extracted);
                dir = extracted;
            } else if (!Files.isDirectory(source)) {
                sendAdminResponse(AdminResultCode.EXECUTE_FAIL,
                        "既不是目录也不是 zip：" + source, event.session);
                return;
            }

            if (checkOnly) {
                sendAdminResponse(AdminResultCode.SUCCESS,
                        "校验通过（未生效）：" + ConfigTablesRuntime.check(dir), event.session);
                return;
            }

            if (persist) {
                Path live = ConfigTablesRuntime.liveDir();
                if (live == null) {
                    sendAdminResponse(AdminResultCode.EXECUTE_FAIL,
                            "加了 persist，但本进程没有配置 -D"
                                    + com.zyd.game.gameserver.config.tables.ConfigTablesInitial.CONFIG_DIR_PROPERTY
                                    + "，不知道往哪落盘", event.session);
                    return;
                }
                // 先校验：落盘前确认这份产物真的能装，避免把一份坏产物写到配置目录里
                // （那样下一次重启会直接起不来）。
                ConfigTablesRuntime.check(dir);
                SnapshotPublisher.publish(dir, live);
                String summary = ConfigTablesRuntime.reload(live);
                sendAdminResponse(AdminResultCode.SUCCESS,
                        "已落盘并生效：" + summary + "（目录 " + live + "）", event.session);
                return;
            }

            sendAdminResponse(AdminResultCode.SUCCESS,
                    "已生效（未落盘，重启会回到磁盘上的那一份）：" + ConfigTablesRuntime.reload(dir),
                    event.session);
        } catch (RuntimeException | IOException e) {
            sendAdminResponse(AdminResultCode.EXECUTE_FAIL,
                    "换快照失败，已保留旧配置：" + e.getMessage(), event.session);
        } finally {
            if (extracted != null) {
                SnapshotPublisher.deleteRecursively(extracted);
            }
        }
    }

    private static String liveDirText() {
        Path live = ConfigTablesRuntime.liveDir();
        return live == null ? "（未配置）" : live.toString();
    }

    private static boolean isZip(Path path) {
        String name = path.getFileName().toString().toLowerCase();
        return name.endsWith(".zip");
    }

    /**
     * 解压到目标目录，拒绝越界条目（zip slip）。
     *
     * <p>没有这条检查时，一个 {@code ../../startup.bat} 的条目会把文件写到配置目录之外 ——
     * 而命令是「管理员」发起的，看起来一切正常。
     */
    static void unzip(Path zip, Path target) throws IOException {
        Path root = target.toAbsolutePath().normalize();
        try (InputStream fileIn = Files.newInputStream(zip);
             ZipInputStream in = new ZipInputStream(fileIn)) {
            ZipEntry entry;
            while ((entry = in.getNextEntry()) != null) {
                Path resolved = root.resolve(entry.getName()).normalize();
                if (!resolved.startsWith(root)) {
                    throw new IOException("zip 里有越界路径（不允许写到目标目录之外）：" + entry.getName());
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(resolved);
                } else {
                    Path parent = resolved.getParent();
                    if (parent != null) {
                        Files.createDirectories(parent);
                    }
                    Files.copy(in, resolved, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    /**
     * 把一份产物整体写到配置目录。
     *
     * <p><b>实现已上移到 {@link SnapshotPublisher}</b>：config-studio 的「发布到开发环境」
     * 要做同一件事（staging + 替换 + 回滚）。各写一份必然漂移，而漂移的表现是
     * 「某条路径失败时会丢配置」。
     */
    static void persistSnapshot(Path source, Path live) throws IOException {
        SnapshotPublisher.publish(source, live);
    }
}
