package com.zyd.game.sql.console;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonSyntaxException;
import com.google.gson.reflect.TypeToken;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

/**
 * <b>连接配置的本地存储</b>：一个 JSON 文件（默认 {@code ~/.zyd-sql-console/profiles.json}）。
 *
 * <h2>口令落盘规则</h2>
 * 每条配置各自决定：{@code rememberPassword=true} 才把口令写进文件，否则写空串 ——
 * 但内存里的副本仍带着口令，本次进程内可以直接连。判据是「文件里搜不到不该记的口令」，
 * 见 {@code ProfileStoreTest}。
 *
 * <h2>空口令的含义</h2>
 * 保存时口令留空 = <b>保持原口令不变</b>。页面永远不回显已存口令，若把空串当成「改成空口令」，
 * 改一次连接名就会把口令冲掉，而且下一次连接才暴露。
 *
 * <h2>并发</h2>
 * 所有公开方法在同一把 {@link ReentrantLock} 下读写（HTTP 层是多线程的）；
 * 返回给调用方的一律是 {@link ConnectionProfile#copy()} 副本，外部改不到存储里的对象。
 */
public final class ProfileStore {

    private static final Type LIST_TYPE = new TypeToken<List<ConnectionProfile>>() {
    }.getType();

    private final Path file;
    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();
    private final ReentrantLock lock = new ReentrantLock();
    private final List<ConnectionProfile> profiles = new ArrayList<ConnectionProfile>();
    private boolean loaded;

    /**
     * @param file 配置文件路径；目录不存在时在第一次写入时创建
     */
    public ProfileStore(Path file) {
        this.file = file.toAbsolutePath().normalize();
    }

    /** 配置文件位置（启动日志与排障用）。 */
    public Path file() {
        return file;
    }

    /** 全部配置（副本，口令已按各自规则保留在内存副本里）。 */
    public List<ConnectionProfile> all() {
        lock.lock();
        try {
            loadIfNeeded();
            List<ConnectionProfile> copies = new ArrayList<ConnectionProfile>(profiles.size());
            for (ConnectionProfile profile : profiles) {
                copies.add(profile.copy());
            }
            return copies;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 按 id 取一条（副本）。
     *
     * @throws IllegalArgumentException 没有这个 id
     */
    public ConnectionProfile find(String id) {
        lock.lock();
        try {
            loadIfNeeded();
            for (ConnectionProfile profile : profiles) {
                if (profile.getId().equals(id)) {
                    return profile.copy();
                }
            }
            throw new IllegalArgumentException("没有这个连接配置：" + id);
        } finally {
            lock.unlock();
        }
    }

    /**
     * 新增或更新。{@code id} 为空 = 新增；口令为空 = 保持原口令（新增时就是空口令）。
     *
     * @return 保存后的副本（含当前口令）
     */
    public ConnectionProfile save(ConnectionProfile incoming) {
        if (incoming == null) {
            throw new IllegalArgumentException("连接配置为空");
        }
        String url = trim(incoming.getUrl());
        if (url.isEmpty()) {
            throw new IllegalArgumentException("连接 URL 不能为空（例：jdbc:mariadb://127.0.0.1:3306/platform_item）");
        }
        lock.lock();
        try {
            loadIfNeeded();
            ConnectionProfile target = null;
            String id = trim(incoming.getId());
            if (!id.isEmpty()) {
                for (ConnectionProfile profile : profiles) {
                    if (profile.getId().equals(id)) {
                        target = profile;
                        break;
                    }
                }
                if (target == null) {
                    throw new IllegalArgumentException("要更新的连接配置不存在：" + id);
                }
            }
            if (target == null) {
                target = new ConnectionProfile();
                target.setId(nextId());
                profiles.add(target);
            }
            String name = trim(incoming.getName());
            target.setName(name.isEmpty() ? defaultName(url) : name);
            target.setUrl(url);
            target.setUser(trim(incoming.getUser()));
            String password = incoming.getPassword() == null ? "" : incoming.getPassword();
            if (!password.isEmpty()) {
                target.setPassword(password);
            }
            target.setDriverClass(trim(incoming.getDriverClass()));
            target.setRememberPassword(incoming.isRememberPassword());
            persist();
            return target.copy();
        } finally {
            lock.unlock();
        }
    }

    /** 删除一条；不存在时静默返回（页面可能重复点）。 */
    public void delete(String id) {
        lock.lock();
        try {
            loadIfNeeded();
            profiles.removeIf(profile -> profile.getId().equals(id));
            persist();
        } finally {
            lock.unlock();
        }
    }

    // ------------------------------------------------------------------ 内部

    private void loadIfNeeded() {
        if (loaded) {
            return;
        }
        loaded = true;
        if (!Files.exists(file)) {
            return;
        }
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            if (text.isBlank()) {
                return;
            }
            List<ConnectionProfile> parsed = gson.fromJson(text, LIST_TYPE);
            if (parsed != null) {
                for (ConnectionProfile profile : parsed) {
                    if (profile != null) {
                        profiles.add(profile);
                    }
                }
            }
        } catch (JsonSyntaxException e) {
            throw new IllegalStateException("连接配置文件不是合法 JSON：" + file + "：" + e.getMessage(), e);
        } catch (IOException e) {
            throw new UncheckedIOException("读不了连接配置文件：" + file, e);
        }
    }

    private void persist() {
        List<ConnectionProfile> toWrite = new ArrayList<ConnectionProfile>(profiles.size());
        for (ConnectionProfile profile : profiles) {
            toWrite.add(profile.isRememberPassword() ? profile.copy() : profile.copyWithoutPassword());
        }
        try {
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(file, gson.toJson(toWrite, LIST_TYPE), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("写不了连接配置文件：" + file, e);
        }
    }

    private String nextId() {
        int max = 0;
        for (ConnectionProfile profile : profiles) {
            String id = profile.getId();
            if (id != null && id.startsWith("p")) {
                try {
                    max = Math.max(max, Integer.parseInt(id.substring(1)));
                } catch (NumberFormatException ignored) {
                    // 非本工具生成的 id：跳过，不参与编号
                }
            }
        }
        return "p" + (max + 1);
    }

    /** 没填名字时用 {@code host:port/db} 当名字，比「连接 1」好认。 */
    private static String defaultName(String url) {
        int at = url.indexOf("//");
        String rest = at >= 0 ? url.substring(at + 2) : url;
        int slash = rest.indexOf('?');
        if (slash >= 0) {
            rest = rest.substring(0, slash);
        }
        return rest.isEmpty() ? url : rest;
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }
}
