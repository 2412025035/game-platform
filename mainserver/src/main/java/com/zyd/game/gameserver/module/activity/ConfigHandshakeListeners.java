package com.zyd.game.gameserver.module.activity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.extension.request.pb.ListenCmdPbRequest;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.risk.CommandClass;
import com.zyd.game.risk.CommandType;
import com.zyd.game.gameserver.module.activity.config.ActivityConfigCaches;
import com.zyd.game.gameserver.module.activity.config.GameplayConfigCache;
import com.zyd.game.gameserver.util.MessageUtil;
import com.zyd.game.misc.gameplayconfig.GameplayConfigVersion;
import com.zyd.game.protobuf.support.Message;

/**
 * <b>客户端配置握手（cmd {@value #CMD}）</b>：客户端上报本地各族版本，服务端只下发不一致的族。
 *
 * <p><b>它在链路里的位置</b>：热更三步的第 3 步 ——
 * ① 服务端刷新缓存（{@code reload_config} / 跨进程广播）→ ② 让在线玩家退出 →
 * ③ 客户端重连时<b>带上自己缓存的版本</b>，服务端比对后才下发新内容。
 * 前两步已落地（见 {@code AdminHandler_ReloadConfig} 与 {@code PeerReloadOperation}），
 * 这一步的协议定义在
 * {@code game-platform/proto/com/zyd/game/gameserver/module/activity/config_handshake.proto}（自有协议面，不进外部工程）。
 *
 * <h2>比对规则（四条，缺一条就会出现「客户端永远拿不到新内容」）</h2>
 * <ol>
 *   <li>客户端报了、服务端有、<b>版本相同</b> → 放进 {@code consistent}，不下发内容；</li>
 *   <li>客户端报了、服务端有、<b>版本不同</b> → 放进 {@code payloads}（整族当前版本）；</li>
 *   <li>客户端报了、<b>服务端没有这一族</b> → 下发 {@code version=0} 的空内容，让客户端清掉本地缓存。
 *       不这么做的话，服务端删掉一族之后客户端会永远带着一份「服务端已经没有」的配置；</li>
 *   <li>客户端<b>没报</b>、服务端有 → 也下发。这条对应「新加一族」：客户端不知道有这一族，
 *       不主动下发它就永远收不到。</li>
 * </ol>
 *
 * <h2>为什么是整族下发，不是差量</h2>
 * 差量的收益要等一族大到几十 KB 才出现，而现在最大的族只有几十条；而差量会把
 * 「版本 ↔ 内容」的一一对应变成「版本 + 补丁链」，回滚与排障都更难。
 * 要改这条，先看 {@code GameplayConfigDiff}（发布侧已有差异摘要，但那是给运维看的，不是线上格式）。
 *
 * <h2>为什么版本号必须由服务端给、且与内容同源</h2>
 * 客户端按 {@code (族, 版本)} 缓存。若服务端把<b>新内容标成旧版本号</b>，客户端会认为
 * 「我已经是最新的」而<b>永远不再拉</b> —— 服务端日志里一切正常。所以内容与版本号必须来自
 * 同一次读取（{@link GameplayConfigCache#snapshot(String)}）。
 *
 * <h2>失败与未启用</h2>
 * 玩法配置库没配（默认部署）时回 {@code status=disabled}、两个列表都空 —— 客户端据此知道
 * 「这个服没有玩法配置」，而不是「服务端认为我全是最新的」。配置链没起来时回
 * {@code status=notInitialized}，同样不下发。
 *
 * <h2>并发</h2>
 * 监听方法在会话 lane 上按会话串行执行（见 {@code CmdPbRequestListener} 的调用点约定），
 * 同一会话不会并发进入；不同会话可以并发。本类无状态（只持 {@link ServerContext}），
 * 读的是 {@link GameplayConfigCache} 的 {@code volatile} 快照。
 */
@CommandClass(CommandType.READ)
public final class ConfigHandshakeListeners {

    /** 自有 cmd：外部映射里 {@code 90_*} 前缀一条都没有（实测），属于本工程自留段。 */
    public static final String CMD = "90_1_0";

    /** 响应里的状态串：没配玩法配置库（默认部署）。 */
    static final String STATUS_DISABLED = "disabled";

    /** 响应里的状态串：配置链还没初始化。 */
    static final String STATUS_NOT_INITIALIZED = "notInitialized";

    private final ServerContext server;

    public ConfigHandshakeListeners(ServerContext server) {
        this.server = server;
    }

    /**
     * 处理一次握手。
     *
     * @param cmd        帧里的 cmd（引擎已按映射解析，这里只用于回包）
     * @param requestMsg {@code ConfigHandshakeRequest}
     * @param session    发起握手的会话
     */
    @ListenCmdPbRequest(CMD)
    public void handleHandshake(String cmd, Message requestMsg, Session session) {
        Map<String, Long> clientVersions = readClientVersions(requestMsg);
        Message response = MessageUtil.create();

        Optional<GameplayConfigCache> cache;
        String status;
        try {
            cache = ActivityConfigCaches.gameplayConfig();
            // 未配置（默认部署）时 Optional 为空 —— 与「配置链没起来」是两件事，状态串分开写。
            status = cache.isPresent() ? "" : STATUS_DISABLED;
        } catch (IllegalStateException e) {
            cache = Optional.empty();
            status = STATUS_NOT_INITIALIZED;
        }
        if (cache.isEmpty()) {
            response.putString("status", status);
            server.sendCmdPbResponse(cmd, response, Collections.singletonList(session));
            return;
        }
        HandshakeResult result = compare(cache.get(), clientVersions);
        response.putList("consistent", result.consistent());
        response.putList("payloads", result.payloads());
        status = result.summary();
        response.putString("status", status);
        MainLogger.defaultLog.info("<ConfigHandshakeListeners> 配置握手：{}（客户端报了 {} 族）", status,
                clientVersions.size());
        server.sendCmdPbResponse(cmd, response, Collections.singletonList(session));
    }

    /**
     * 四条比对规则的全部实现（<b>纯函数</b>：只读缓存、只建消息，不碰会话与网络）。
     *
     * <p>单独拆出来是为了能用假 store 直接测这四条规则 —— 它们错了的表现都是
     * 「客户端永远拿不到新内容」或「每次都白拉一遍」，而这两种在服务端日志里都正常。
     *
     * @param gameplayConfig 已启用的玩法配置缓存
     * @param clientVersions 客户端上报的「族 → 版本」（可能为空 = 客户端什么都没报）
     */
    static HandshakeResult compare(GameplayConfigCache gameplayConfig, Map<String, Long> clientVersions) {
        Map<String, GameplayConfigVersion> serverVersions = gameplayConfig.versions();
        Set<String> families = new LinkedHashSet<String>(clientVersions.keySet());
        families.addAll(serverVersions.keySet());
        List<Message> consistent = new ArrayList<Message>();
        List<Message> payloads = new ArrayList<Message>();
        for (String family : families) {
            Long clientVersion = clientVersions.get(family);
            Optional<GameplayConfigVersion> current = gameplayConfig.version(family);
            if (current.isEmpty() || !current.get().published()) {
                // 服务端没有这一族（客户端报了）→ version=0 的空内容，让客户端清缓存。
                payloads.add(payload(family, 0L, Map.of()));
                continue;
            }
            if (clientVersion != null && clientVersion.longValue() == current.get().version()) {
                // 一致的族不读库：握手在登录链路上，一致是常态，白读一次库是每连接一次无谓往返。
                consistent.add(versionEntry(family, current.get().version()));
                continue;
            }
            // 需要下发时才读内容，且版本号与内容取自同一次 snapshot（见 GameplayConfigCache#snapshot）。
            Optional<GameplayConfigCache.ContentSnapshot> snapshot = gameplayConfig.snapshot(family);
            if (snapshot.isEmpty()) {
                // 比对与读取之间这一族被删了：按「服务端没有」处理，别下发半份内容。
                payloads.add(payload(family, 0L, Map.of()));
                continue;
            }
            payloads.add(payload(family, snapshot.get().version(), snapshot.get().entries()));
        }
        return new HandshakeResult(consistent, payloads, families.size());
    }

    /** 一次比对的结果：一致的族、要下发的族、参与比对的族数（上下行族的并集）。 */
    record HandshakeResult(List<Message> consistent, List<Message> payloads, int families) {

        String summary() {
            return "families=" + families + " consistent=" + consistent.size()
                    + " payloads=" + payloads.size();
        }
    }

    /** 读上行的 {@code entries}（族 → 客户端版本）；没有这个字段时返回空表。 */
    static Map<String, Long> readClientVersions(Message requestMsg) {
        Map<String, Long> versions = new LinkedHashMap<String, Long>();
        List<Message> entries = requestMsg.getList("entries");
        if (entries == null) {
            return versions;
        }
        for (Message entry : entries) {
            String family = entry.getString("family");
            if (family == null || family.isEmpty()) {
                continue;
            }
            versions.put(family, entry.getLong("version"));
        }
        return versions;
    }

    private static Message versionEntry(String family, long version) {
        Message entry = MessageUtil.create();
        entry.putString("family", family);
        entry.putLong("version", version);
        return entry;
    }

    private static Message payload(String family, long version, Map<String, String> entries) {
        Message message = MessageUtil.create();
        message.putString("family", family);
        message.putLong("version", version);
        List<Message> content = new ArrayList<Message>(entries.size());
        for (Map.Entry<String, String> entry : entries.entrySet()) {
            Message item = MessageUtil.create();
            item.putString("key", entry.getKey());
            item.putString("value", entry.getValue());
            content.add(item);
        }
        message.putList("entries", content);
        return message;
    }
}
