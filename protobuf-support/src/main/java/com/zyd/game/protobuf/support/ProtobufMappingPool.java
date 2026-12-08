package com.zyd.game.protobuf.support;

import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import java.io.File;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * <b>cmd → 消息全限定名</b> 的映射池：解析 {@code proto_mapping.xml}（由协议构建产物生成）。
 *
 * <h2>它解决什么问题</h2>
 * 线上只传一个短 {@code cmd}（例如 {@code 0_A}），不传消息类型。服务端与压测端都要把
 * {@code cmd} 翻译成消息全限定名，再去 {@link ProtobufDescriptorPool} 取描述符。
 * 这张表是<b>唯一</b>的翻译处 —— 翻译错了表现为"消息发出去没人回"，而不是报错。
 *
 * <h2>映射文件的格式</h2>
 * <pre>{@code
 * <Mapping>
 *   <File file="user.proto" package="app.cs.user">
 *     <req  cmd="0_A" message="TestLoginRequest" />
 *     <resp cmd="0_A" message="TestLoginResponse" />
 *     <resp cmd="0_C" message="KickOutNotify" kind="push" />
 *   </File>
 * </Mapping>
 * }</pre>
 * 消息全名 = {@code package + '.' + message}。上下行分成两张表（{@link ProtobufMappingType}），
 * 因为同一个 cmd 的请求与响应通常是<b>两个不同的消息类型</b>，混在一张表里必有一个被覆盖。
 *
 * <h2>推送（{@code kind="push"}）为什么仍进 RESPONSE 表</h2>
 * 服务端主动推送与回包<b>在线上是同一种帧</b>（{@code AbstractCmdPbResponse} 里没有推送标志位，
 * 下行序号恒为 0），发送出口也是同一个（{@code PbResponseSender}）。
 * 所以推送<b>必须</b>留在 {@link ProtobufMappingType#RESPONSE} 表里 —— 拆分会让
 * {@code CmdPbMessageMapping.newResponseFrom}、压测端 {@code PbCodec.decodeResponse} 与已有
 * 映射文件全部失配。{@code kind="push"} 只是<b>元信息</b>：它回答「这条下行是不是服务端主动发起」，
 * 供契约校验、压测过滤与将来的客户端代码生成使用，见 {@link #isPush(String)}。
 *
 * <h2>与描述符池相反的一条行为（踩过）</h2>
 * {@code loadFiles} 是<b>累积</b>的：新条目覆盖同名 cmd，但<b>旧条目保留</b>。
 * 而 {@link ProtobufDescriptorPool#loadFiles} 是整体替换。两者不对称是既成行为 ——
 * 同一进程里加载第二份协议资源时，先加载的描述符会消失、映射却还在，
 * 症状是"cmd 查得到类名、建消息却报 type not exist"。
 *
 * <p>
 * 并发约定：{@code loadFiles} 用显式的 {@link ReentrantLock} 串行化，读路径通过
 * {@code volatile} 换整份 {@link MappingSnapshot} —— 读到的永远是某一次加载的完整结果，
 * 不会出现「新表配旧推送标记」这种半份状态。
 */
public final class ProtobufMappingPool {

    /** 映射的两条轴：上行（请求）与下行（响应）。同一个 cmd 在两条轴上各有一条记录。 */
    public enum ProtobufMappingType {
        /** 上行：客户端 → 服务端。 */
        REQUEST {
            @Override
            void loadMapping(Element root, Map<String, String> cmd2Msg, Set<String> pushCmds) {
                parseElement2Map(root, cmd2Msg, "req", null);
            }
        },
        /** 下行：服务端 → 客户端（回包与服务端主动推送共用这一张表）。 */
        RESPONSE {
            @Override
            void loadMapping(Element root, Map<String, String> cmd2Msg, Set<String> pushCmds) {
                parseElement2Map(root, cmd2Msg, "resp", pushCmds);
            }
        },
        ;

        /**
         * 从映射文件的根节点里读出本方向的所有 {@code cmd → 消息全名}。
         *
         * @param pushCmds 仅 {@link #RESPONSE} 使用：把 {@code kind="push"} 的 cmd 记进来；
         *                 {@link #REQUEST} 传 {@code null}，因为上行不存在「推送」这种语义
         */
        abstract void loadMapping(Element root, Map<String, String> cmd2Msg, Set<String> pushCmds);
    }

    /** 进程级单例：引擎与压测端都通过它访问。 */
    public static final ProtobufMappingPool instance = new ProtobufMappingPool();

    /**
     * 一次加载结果的不可变快照：两张 cmd 表与推送标记<b>一起发布</b>。
     * <p>
     * 为什么不让两张表与推送集合各自用一个 {@code volatile} 字段：那样读路径可能拿到
     * 「新表 + 旧推送集合」的组合（重载进行到一半时），于是 {@code isPush} 与
     * {@code getMsgClsName} 互相矛盾 —— 映射已经指向普通回包、标记还说是推送。
     * 合成一个对象只换一次引用，读到的一定是同一次加载的完整结果。
     */
    private static final class MappingSnapshot {

        private final Map<ProtobufMappingType, Map<String, String>> typeToCmd2Msg;

        private final Set<String> pushCmds;

        private MappingSnapshot(Map<ProtobufMappingType, Map<String, String>> typeToCmd2Msg,
                                Set<String> pushCmds) {
            this.typeToCmd2Msg = typeToCmd2Msg;
            this.pushCmds = pushCmds;
        }

        private static MappingSnapshot empty() {
            Map<ProtobufMappingType, Map<String, String>> typeToCmd2Msg =
                    new EnumMap<>(ProtobufMappingType.class);
            for (ProtobufMappingType type : ProtobufMappingType.values()) {
                typeToCmd2Msg.put(type, Collections.<String, String>emptyMap());
            }
            return new MappingSnapshot(typeToCmd2Msg, Collections.<String>emptySet());
        }
    }

    private volatile MappingSnapshot snapshot = MappingSnapshot.empty();

    /** 串行化 {@link #loadFiles} 的复制-替换写入，读路径无锁读 {@code volatile} 整份快照。 */
    private final ReentrantLock loadLock = new ReentrantLock();

    private ProtobufMappingPool() {
    }

    /**
     * 加载映射文件（累积语义，见类说明）。
     *
     * @param fileNames 可以是<b>目录</b>（递归扫描其中的 {@code .xml}），也可以是具体的 xml 文件
     */
    public void loadFiles(String... fileNames) {
        if (fileNames == null) {
            return;
        }
        loadLock.lock();
        try {
            Map<ProtobufMappingType, Map<String, String>> newTypeToCmd2Msg = new EnumMap<>(ProtobufMappingType.class);
            MappingSnapshot oldSnapshot = this.snapshot;
            for (ProtobufMappingType type : ProtobufMappingType.values()) {
                Map<String, String> cmd2Msg = new HashMap<>();
                Map<String, String> oldCmd2Msg = oldSnapshot.typeToCmd2Msg.get(type);
                if (oldCmd2Msg != null) {
                    cmd2Msg.putAll(oldCmd2Msg);
                }
                newTypeToCmd2Msg.put(type, cmd2Msg);
            }
            Set<String> newPushCmds = new HashSet<>(oldSnapshot.pushCmds);
            for (String fileName : fileNames) {
                ProtoFiles.forEachFile(new File(fileName), file -> loadFile(file, newTypeToCmd2Msg, newPushCmds));
            }
            this.snapshot = new MappingSnapshot(newTypeToCmd2Msg, newPushCmds);
        } finally {
            loadLock.unlock();
        }
    }

    /**
     * 查某个 cmd 在指定方向上的消息全限定名。
     *
     * @param type 上行或下行
     * @param cmd  命令字，<b>大小写敏感</b>（{@code 0_A} 与 {@code 0_a} 是两个不同的键）
     * @return 找不到时返回 {@code null}
     */
    public String getMsgClsName(ProtobufMappingType type, String cmd) {
        Map<String, String> cmd2Msg = snapshot.typeToCmd2Msg.get(type);
        return cmd2Msg == null ? null : cmd2Msg.get(cmd);
    }

    /**
     * 某个下行 cmd 是否被标记为<b>服务端主动推送</b>（映射文件里 {@code <resp kind="push">}）。
     *
     * <p>
     * 判定与 {@link #getMsgClsName(ProtobufMappingType, String)} 同源：同一次加载的同一份快照。
     * 一个 cmd 被后来的普通 {@code <resp>} 覆盖后，这里的返回值会跟着变回 {@code false} ——
     * 覆盖语义只有一份，不存在「映射换了、标记没换」。
     *
     * @param cmd 命令字，<b>大小写敏感</b>（{@code 0_A} 与 {@code 0_a} 是两个不同的键）
     * @return 未加载、未标记或该 cmd 不是下行时返回 {@code false}
     */
    public boolean isPush(String cmd) {
        return cmd != null && snapshot.pushCmds.contains(cmd);
    }

    /**
     * 全部被标记为服务端主动推送的 cmd（只读视图）。
     * <p>
     * 与其它只读视图一致：返回的始终是「当前这一份快照」的集合，热重载换的是整份快照。
     */
    public Set<String> getPushCmds() {
        return Collections.unmodifiableSet(snapshot.pushCmds);
    }

    /**
     * 某个方向上的全部映射（只读视图）。
     * <p>
     * 返回的是不可修改的包装而不是拷贝：调用方拿到的始终反映"当前这一份表"，
     * 而热重载换的是整张表，所以遍历期间不会看到新旧混合的内容。
     */
    public Map<String, String> getCmd2MsgByMappingType(ProtobufMappingType type) {
        Map<String, String> cmd2Msg = snapshot.typeToCmd2Msg.get(type);
        return cmd2Msg == null ? Collections.emptyMap() : Collections.unmodifiableMap(cmd2Msg);
    }

    /**
     * 某个方向上的全部 cmd（只读视图）。压测端用它"把整份协议扫一遍"，
     * 这是"两端字节一致"这个主张唯一的证据来源。
     */
    public Collection<String> getCmdsByMappingType(ProtobufMappingType type) {
        Map<String, String> cmd2Msg = snapshot.typeToCmd2Msg.get(type);
        return cmd2Msg == null ? Collections.emptySet() : Collections.unmodifiableSet(cmd2Msg.keySet());
    }

    private void loadFile(File file, Map<ProtobufMappingType, Map<String, String>> typeToCmd2Msg,
                          Set<String> pushCmds) {
        if (!file.isFile() || !file.getName().endsWith(".xml")) {
            return;
        }
        Element root = ProtoFiles.loadXml(file).getDocumentElement();
        for (ProtobufMappingType type : ProtobufMappingType.values()) {
            Map<String, String> cmd2Msg = typeToCmd2Msg.computeIfAbsent(type, k -> new HashMap<>());
            type.loadMapping(root, cmd2Msg, pushCmds);
        }
    }

    private static void parseElement2Map(Element root, Map<String, String> cmd2Msg, String tagName,
                                         Set<String> pushCmds) {
        NodeList fileNodeList = root.getElementsByTagName("File");
        for (int i = 0; i < fileNodeList.getLength(); i++) {
            Node item = fileNodeList.item(i);
            Element fileElement = (Element) item;
            String packageName = fileElement.getAttribute("package");
            NodeList tagNodeList = fileElement.getElementsByTagName(tagName);
            for (int j = 0; j < tagNodeList.getLength(); j++) {
                Element tagElement = (Element) tagNodeList.item(j);
                String cmd = tagElement.getAttribute("cmd");
                String message = tagElement.getAttribute("message");
                cmd2Msg.put(cmd, packageName + '.' + message);
                if (pushCmds != null) {
                    // 同一个 cmd 后出现的条目覆盖先出现的，推送标记必须跟着走：
                    // 否则映射已指向普通回包、isPush 还说是推送（两份状态互相矛盾）。
                    if ("push".equals(tagElement.getAttribute("kind"))) {
                        pushCmds.add(cmd);
                    } else {
                        pushCmds.remove(cmd);
                    }
                }
            }
        }
    }
}
