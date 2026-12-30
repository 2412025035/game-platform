package com.zyd.game.windowbench.client;

import com.zyd.game.protobuf.support.ProtobufDescriptorPool;
import com.zyd.game.protobuf.support.ProtobufMappingPool;
import com.zyd.game.protobuf.support.ProtobufMappingPool.ProtobufMappingType;
import com.zyd.game.protobuf.support.ProtobufMessage;

import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 业务编码层：cmd ↔ Protobuf 消息类名，以及消息 ↔ 字节。
 * <p>
 * 游戏服的业务载荷是 <b>Protobuf</b>（服务端与 gameclient 都用
 * {@code com.zyd.game.protobuf.support} 这套动态编解码），不是 JSON ——
 * 权威依据是当前仓库 {@code proto/mapping/*.xml} 的 {@code <req>/<resp>} 映射，
 * 它由 {@code protobuf-mapping} 插件从 {@code .proto} 直接生成：
 * <pre>
 * &lt;File file="user/user_messages.proto" package="app.cs.user"&gt;
 *   &lt;req  cmd="0_0" message="TestLoginRequest"  /&gt;
 *   &lt;resp cmd="0_0" message="TestLoginResponse" /&gt;
 * &lt;/File&gt;
 * </pre>
 * <p>
 * 所以"要发什么、收到的是什么"这件事<b>完全从 proto 推导</b>，没有任何手抄的字段名或手写的 JSON
 * 模板 —— 协议一改，这里自动跟着改，压测不会悄悄失真。
 *
 * <h2>为什么用动态消息而不是生成的静态类</h2>
 * 生成类只覆盖被引用的那几个 proto 文件，而且每次改协议都要重新生成；
 * 动态描述符池直接读 {@code .ds} 描述符集合，覆盖<b>全部</b> proto 文件，
 * 压测脚本可以按 cmd 字符串任意取消息，不需要为每条消息写 Java 类。
 *
 * <h2>初始化必须显式且会校验</h2>
 * 描述符池和映射池都是进程级单例，{@code loadFiles} 对不存在的路径<b>静默返回</b> ——
 * 后果是之后每个 cmd 都查不到类名，报出来的错看起来像"cmd 写错了"。所以这里在加载后
 * 立刻校验池子真的填上了内容，把"路径写错"变成一句明确的失败。
 */
public final class PbCodec {

    /**
     * 压测用的登录请求：只需要 account，不依赖登录服签发的 sessionId。
     */
    public static final String CMD_TEST_LOGIN = "0_0";
    /**
     * 正式登录请求：需要登录服签发的 sessionId。
     */
    public static final String CMD_LOGIN = "0_1";

    /**
     * 登录响应里 {@code resultConst} 的成功值。
     */
    public static final int LOGIN_RESULT_SUCCESS = 1;

    private final Path descriptorSetDir;
    private final Path mappingPath;
    private final ThreadLocal<ReusableSink> sinkLocal = new ThreadLocal<>();

    private PbCodec(Path descriptorSetDir, Path mappingPath) {
        this.descriptorSetDir = descriptorSetDir;
        this.mappingPath = mappingPath;
    }

    /**
     * 加载 proto 描述符与 cmd 映射。
     * <p>
     * 等价于 {@code load(descriptorSetDir, mappingPath, CMD_TEST_LOGIN)}：仓库里"用真实产物"
     * 的调用方（业务压测）都至少要能查到测试登录，所以这个入口把自检 cmd 固定成它。
     *
     * @param descriptorSetDir 描述符集合目录（递归读取其中的 {@code .ds} 文件）
     * @param mappingPath      cmd 映射（递归读取其中的 {@code .xml} 文件，通常就是
     *                         {@code proto/mapping/*.xml} 或发行包 {@code proto/}）
     * @throws IllegalStateException 路径不存在、或加载后查不到 {@code 0_0}
     */
    public static PbCodec load(Path descriptorSetDir, Path mappingPath) {
        return load(descriptorSetDir, mappingPath, CMD_TEST_LOGIN);
    }

    /**
     * 加载 proto 描述符与 cmd 映射，并校验<b>指定的</b>那个 cmd 真的查得到。
     * <p>
     * 为什么要这个重载：自检 cmd 不能写死成 {@code 0_0}。自建测试样例（例如
     * {@code tools/RunOwnEngineBaseline} 的泳道负载）用的 cmd 与仓库里真实产物无关，
     * 而两个池都是<b>进程级单例</b> —— 用 {@code 0_0} 去自检会逼着测试样例覆盖真实的
     * {@code 0_0} 映射（那会污染同 JVM 的其它用例），或者逼着测试样例去加载整份真实产物
     * （那基准就不再自包含了）。所以把"用哪个 cmd 自检"交给调用方。
     *
     * @param descriptorSetDir 描述符集合目录（递归读取其中的 {@code .ds} 文件）
     * @param mappingPath      cmd 映射（递归读取其中的 {@code .xml} 文件）
     * @param requiredCmd      加载后必须能查到类名的 cmd（自检；null 表示跳过映射自检）
     * @throws IllegalStateException 路径不存在、或加载后查不到 {@code requiredCmd}
     */
    public static PbCodec load(Path descriptorSetDir, Path mappingPath, String requiredCmd) {
        if (!Files.isDirectory(descriptorSetDir)) {
            throw new IllegalStateException("proto 描述符目录不存在: " + descriptorSetDir
                    + "；仓库内应为 game-platform/proto（含 .ds），或用 -Dwindowbench.proto.descSet=<目录> 指定");
        }
        if (!Files.exists(mappingPath)) {
            throw new IllegalStateException("proto 映射路径不存在: " + mappingPath
                    + "；仓库内应为 game-platform/proto（含 mapping/*.xml），或用 -Dwindowbench.proto.mapping=<路径> 指定");
        }
        ProtobufDescriptorPool.instance.loadFiles(descriptorSetDir.toString());
        ProtobufMappingPool.instance.loadFiles(mappingPath.toString());

        // 校验真的加载上了，而不是被静默忽略
        ProtobufMappingPool pool = ProtobufMappingPool.instance;
        if (requiredCmd != null && pool.getMsgClsName(ProtobufMappingType.REQUEST, requiredCmd) == null) {
            throw new IllegalStateException("proto 映射加载后仍查不到 cmd=" + requiredCmd
                    + "，映射文件可能不是 protobuf-mapping 生成的格式: " + mappingPath);
        }
        PbCodec codec = new PbCodec(descriptorSetDir, mappingPath);
        // 描述符池和映射池是两个独立的池，必须分别确认；只查映射会漏掉"描述符没读到"。
        if (requiredCmd != null) {
            codec.newRequest(requiredCmd);
        }
        return codec;
    }

    /**
     * 用约定路径加载（见 {@link ProtoAssets}）。
     */
    public static PbCodec load() {
        return load(ProtoAssets.descriptorSetDir(), ProtoAssets.mappingXml());
    }

    public Path descriptorSetDir() {
        return descriptorSetDir;
    }

    public Path mappingPath() {
        return mappingPath;
    }

    /**
     * 上行消息类名（例如 {@code app.cs.user.TestLoginRequest}）。
     *
     * @throws IllegalStateException cmd 没有对应的上行消息
     */
    public String requestClass(String cmd) {
        return requireClass(ProtobufMappingType.REQUEST, cmd);
    }

    /**
     * 下行消息类名（例如 {@code app.cs.user.TestLoginResponse}）。
     *
     * @throws IllegalStateException cmd 没有对应的下行消息
     */
    public String responseClass(String cmd) {
        return requireClass(ProtobufMappingType.RESPONSE, cmd);
    }

    private String requireClass(ProtobufMappingType type, String cmd) {
        String clsName = ProtobufMappingPool.instance.getMsgClsName(type, cmd);
        if (clsName == null) {
            throw new IllegalStateException("cmd 没有对应的 " + type + " 消息定义: " + cmd
                    + "；请确认当前仓库 proto/mapping/*.xml 里有这个 cmd（注意大小写，例如 0_A 而不是 0_a）");
        }
        return clsName;
    }

    /**
     * 按 cmd 建一条空的请求消息，供 {@code putString/putInt/...} 填字段。
     */
    public ProtobufMessage newRequest(String cmd) {
        String clsName = requestClass(cmd);
        ProtobufMessage msg = ProtobufMessage.create(clsName);
        if (msg == null) {
            throw new IllegalStateException("无法创建 proto 消息: " + clsName
                    + "（cmd=" + cmd + "）；描述符池里没有这个类型");
        }
        return msg;
    }

    /**
     * 按 cmd 解析一条到达的请求（用于替身服务器与回放）。
     */
    public ProtobufMessage decodeRequest(String cmd, byte[] payload) {
        return ProtobufMessage.create(requestClass(cmd), payload);
    }

    /**
     * 按 cmd 解析一条到达的响应。载荷为空视为空消息（服务端对无字段应答会发 0 字节）。
     */
    public ProtobufMessage decodeResponse(String cmd, byte[] payload) {
        String clsName = responseClass(cmd);
        if (payload == null || payload.length == 0) {
            return ProtobufMessage.create(clsName);
        }
        return ProtobufMessage.create(clsName, payload);
    }

    /**
     * 序列化成字节。这个方法<b>每个请求都跑</b>，所以用线程私有的可复用缓冲区，
     * 而不是每次新建 {@code ByteArrayOutputStream} —— 压测端自身的分配量会直接污染测量结果。
     */
    public byte[] encode(ProtobufMessage msg) {
        ReusableSink sink = sinkLocal.get();
        if (sink == null) {
            sink = new ReusableSink();
            sinkLocal.set(sink);
        }
        sink.reset();
        msg.writeTo(sink);
        return sink.copyBytes();
    }

    /**
     * 线程私有的可复用输出缓冲。压测端有大量虚拟玩家线程，用 ThreadLocal 既避免争用，
     * 也避免给每条消息分配一个新数组。
     */
    private static final class ReusableSink extends ByteArrayOutputStream {
        ReusableSink() {
            super(256);
        }

        /**
         * 取名刻意不叫 {@code toByteArray}：父类已有一个同签名的 public 方法，
         * 覆盖它会把可见性改小（编译不过），而这里要的就是"复制出精确长度"这一个动作。
         */
        byte[] copyBytes() {
            byte[] out = new byte[count];
            System.arraycopy(buf, 0, out, 0, count);
            return out;
        }
    }
}
