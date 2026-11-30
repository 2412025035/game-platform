package com.zyd.game.config.export;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

/**
 * <b>记住最近用过的描述符目录</b>（config-studio 的页面下拉框读它）。
 *
 * <p><b>为什么存在</b>：页面的描述符根一旦关掉服务就丢，每次都要重新点目录树 ——
 * 2026-11-30 用户反馈「需要保留多个目录选项，并且保留记忆」。记忆落在<b>用户目录</b>
 * （{@code ~/.config-studio/roots.json}）而不是仓库里：它是个人的使用习惯，
 * 不该进版本库，也不该因为 {@code mvn clean} 或换工作区而消失。
 *
 * <p><b>为什么是服务端文件而不是浏览器 localStorage</b>：换浏览器 / 清缓存就没了；
 * 而服务端本来就知道真实路径（页面浏览目录也走服务端）。代价是多一个文件，
 * 位置可以用 {@code --state=<文件>} 改。
 *
 * <p><b>顺序即语义</b>：列表第 1 项是「上次用的那个」，页面默认选它。
 * {@link #remember(Path)} 把目录移到最前，所以「最近用过的」不需要额外字段。
 *
 * <p><b>并发</b>：HTTP 处理线程是 4 个（{@code ConfigStudioMain.start}），
 * 多个标签页可能同时写。互斥用 {@link ReentrantLock}（本工程禁用 {@code synchronized}），
 * 锁同时保护内存列表与文件写入 —— 只锁内存会让两次并发写把文件写乱。
 *
 * <p><b>失败语义</b>：读失败（文件损坏 / 无权限）按空列表处理并打印一行，
 * 不阻塞启动；<b>写失败必须抛</b>（调用方转成 500），否则用户会以为「记住了」而其实没写进去。
 */
final class RootsStore {

    /** 最多记住多少个：再多下拉框就开始难找，而且这些是「最近用的」，不是全量历史。 */
    private static final int MAX_ROOTS = 10;

    private static final Type STRING_LIST = new TypeToken<List<String>>() {
    }.getType();

    private final Path file;

    private final List<String> roots = new ArrayList<>();

    private final ReentrantLock lock = new ReentrantLock();

    private final Gson gson = new Gson();

    RootsStore(Path file) {
        this.file = file.toAbsolutePath().normalize();
        load();
    }

    /** 默认位置：{@code ~/.config-studio/roots.json}（可用 {@code --state=} 覆盖）。 */
    static Path defaultFile() {
        return Path.of(System.getProperty("user.home"), ".config-studio", "roots.json");
    }

    /** 最近用过的在前。 */
    List<String> roots() {
        lock.lock();
        try {
            return List.copyOf(roots);
        }
        finally {
            lock.unlock();
        }
    }

    /** 上次用的目录；没有记忆时返回 {@code null}（调用方退回启动参数给的那个）。 */
    String first() {
        lock.lock();
        try {
            return roots.isEmpty() ? null : roots.get(0);
        }
        finally {
            lock.unlock();
        }
    }

    /**
     * 记住一个目录：规范化成绝对路径、去重（Windows 路径大小写不敏感）、移到最前、截断到 10 个。
     *
     * @throws IOException 写文件失败 —— 调用方必须让用户看见（不能静默「记住了」）
     */
    void remember(Path root) throws IOException {
        String text = normalize(root);
        lock.lock();
        try {
            roots.removeIf(existing -> samePath(existing, text));
            roots.add(0, text);
            while (roots.size() > MAX_ROOTS) {
                roots.remove(roots.size() - 1);
            }
            save();
        }
        finally {
            lock.unlock();
        }
    }

    /**
     * 忘掉一个目录（页面的「移除」按钮）。
     *
     * <p>不存在时什么都不做，也不写文件 —— 两个标签页同时点「移除」不该报错。
     */
    void forget(Path root) throws IOException {
        String text = normalize(root);
        lock.lock();
        try {
            if (roots.removeIf(existing -> samePath(existing, text))) {
                save();
            }
        }
        finally {
            lock.unlock();
        }
    }

    private static String normalize(Path root) {
        return root.toAbsolutePath().normalize().toString();
    }

    /**
     * Windows 上同一路径可能大小写不同；Linux 上多合并一条（大小写不同但视为同一个）
     * 只会少记一条，不会指错目录 —— 比「同一个目录出现两次」轻。
     */
    private static boolean samePath(String a, String b) {
        return a.equalsIgnoreCase(b);
    }

    private void load() {
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            List<String> loaded = gson.fromJson(text, STRING_LIST);
            if (loaded == null) {
                return;
            }
            for (String item : loaded) {
                if (item == null || item.isBlank()) {
                    continue;
                }
                String value = item.trim();
                if (roots.stream().noneMatch(existing -> samePath(existing, value))) {
                    roots.add(value);
                }
                if (roots.size() >= MAX_ROOTS) {
                    break;
                }
            }
        }
        catch (Exception e) {
            // 记忆坏了不该让工具起不来；但要说出来，否则「为什么没记住」会变成排查问题。
            System.err.println("读取目录记忆失败（按空列表处理）：" + file + " —— " + e.getMessage());
        }
    }

    private void save() throws IOException {
        Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.writeString(file, gson.toJson(roots, STRING_LIST) + "\n", StandardCharsets.UTF_8);
    }
}
