package com.zyd.game.gameserver.user.idcard;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;

/**
 * <b>实名核验的 HTTP 实现</b>：把「姓名 + 身份证」发给第三方接口，按返回的 JSON 映射成结果码。
 *
 * <h2>协议（保持与既有服务商一致）</h2>
 * <pre>
 * POST &lt;url&gt;
 * Authorization: APPCODE &lt;appCode&gt;
 * Content-Type: application/x-www-form-urlencoded
 *
 * idcard=&lt;号码&gt;&amp;name=&lt;姓名&gt;
 *
 * 200 {"code":0,"result":{"res":1}}   → ID_CARD_CORRECT      （res=1 一致）
 * 200 {"code":0,"result":{"res":3}}   → NAME_OR_ID_CARD_ERROR（res≠1 不一致，3 表示查无记录）
 * 200 {"code":≠0}                     → ID_CARD_NOT_EXISTS   （号码不存在）
 * </pre>
 * 换服务商时只需要改这个类，{@link IdCardValidator} 与业务侧不动。
 *
 * <h2>为什么不用 JSON 库</h2>
 * 这里只读两个整数（{@code code} 与 {@code result.res}），为此引入一个 JSON 依赖不划算。
 * 代价是：<b>返回结构变了会落到 {@link ValidateResult#UN_DEFINE_THIRD_SERVICE_RESULT}</b>
 * （而不是抛异常），这正是我们要的失败方式 —— 它明确说「看不懂对方的回复」，
 * 而不是伪装成「姓名不一致」。
 *
 * <h2>缓存</h2>
 * 同一对「姓名 + 号码」重复核验很常见（用户重试、多端登录），所以按
 * {@link ValidateResult#needCache} 只缓存「对方给了明确答复」的结果。
 * 缓存是<b>同步的 LRU</b>（{@code LinkedHashMap} 访问序 + 淘汰最老），容量由调用方给。
 *
 * <h2>个人信息红线</h2>
 * 日志里<b>不出现</b>姓名与号码：只记结果码、HTTP 状态、失败原因。
 *
 * <p><b>并发</b>：{@link HttpClient} 本身线程安全；缓存用一把 {@link ReentrantLock} 保护 ——
 * 临界区只有一次 map 读写，但它<b>不能</b>去掉：{@code LinkedHashMap} 的访问序
 * 在 {@code get} 里就会改结构（把命中的条目移到队尾），无锁并发会破坏链表。
 * 本类只有这一处共享状态，所以用一把锁而不是分段锁。
 */
public final class HttpIdCardValidator implements IdCardValidator {

    /** 连接超时。核验发生在登录链路里，不能让用户等太久。 */
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);

    /** 单次请求超时（含等响应）。 */
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(3);

    private static final Pattern CODE = Pattern.compile("\"code\"\\s*:\\s*(-?\\d+)");

    private static final Pattern RES = Pattern.compile("\"res\"\\s*:\\s*(-?\\d+)");

    private final Logger logger;

    private final Supplier<String> urlSupplier;

    private final Supplier<String> appCodeSupplier;

    private final HttpClient http;

    private final Map<String, ValidateResult> cache;

    private final ReentrantLock lock = new ReentrantLock();

    private HttpIdCardValidator(Logger logger, Supplier<String> urlSupplier, Supplier<String> appCodeSupplier,
                                int cacheMaxSize) {
        this.logger = Objects.requireNonNull(logger, "logger");
        this.urlSupplier = Objects.requireNonNull(urlSupplier, "urlSupplier");
        this.appCodeSupplier = Objects.requireNonNull(appCodeSupplier, "appCodeSupplier");
        this.http = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
        this.cache = new LinkedHashMap<String, ValidateResult>(16, 0.75f, true) {
            private static final long serialVersionUID = 1L;

            @Override
            protected boolean removeEldestEntry(Map.Entry<String, ValidateResult> eldest) {
                return size() > Math.max(1, cacheMaxSize);
            }
        };
    }

    /**
     * 建一个带缓存的核验器。
     *
     * @param logger         日志出口
     * @param urlSupplier    服务地址（<b>运行期</b>取值：配置可热更，不能建对象时求值）
     * @param appCodeSupplier appCode（同上）
     * @param cacheMaxSize   缓存条目上限；&le;0 时按 1 处理
     */
    public static HttpIdCardValidator of(Logger logger, Supplier<String> urlSupplier,
                                         Supplier<String> appCodeSupplier, int cacheMaxSize) {
        return new HttpIdCardValidator(logger, urlSupplier, appCodeSupplier, cacheMaxSize);
    }

    @Override
    public ValidateResult validate(String name, String idCard) {
        if (name == null || name.isEmpty() || idCard == null || idCard.isEmpty()) {
            return ValidateResult.PARAM_ERROR;
        }
        if (!IdCardUtil.isIdCardRight(idCard)) {
            return ValidateResult.PARAM_ERROR;
        }
        String cacheKey = name + '\u0000' + idCard;
        ValidateResult cached = getCached(cacheKey);
        if (cached != null) {
            return cached;
        }
        ValidateResult result = post(name, idCard);
        if (ValidateResult.needCache(result)) {
            putCached(cacheKey, result);
        }
        return result;
    }

    private ValidateResult post(String name, String idCard) {
        String url = urlSupplier.get();
        String appCode = appCodeSupplier.get();
        if (url == null || url.isBlank()) {
            // 没配地址不是「校验失败」，是「没配」—— 区分开，否则运维会去查第三方。
            logger.error("<HttpIdCardValidator> 未配置实名核验地址（配置键 IdCardValidatorURL）");
            return ValidateResult.VALIDATOR_INNER_ERROR;
        }
        String form = "idcard=" + URLEncoder.encode(idCard, StandardCharsets.UTF_8)
                + "&name=" + URLEncoder.encode(name, StandardCharsets.UTF_8);
        HttpRequest request;
        try {
            request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(REQUEST_TIMEOUT)
                    .header("Authorization", "APPCODE " + (appCode == null ? "" : appCode))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(form, StandardCharsets.UTF_8))
                    .build();
        } catch (RuntimeException e) {
            logger.error("<HttpIdCardValidator> 实名核验地址不合法：url={}", url, e);
            return ValidateResult.VALIDATOR_INNER_ERROR;
        }
        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.warn("<HttpIdCardValidator> 实名核验被中断");
            return ValidateResult.THIRD_SERVICE_POST_FAIL;
        } catch (Exception e) {
            logger.warn("<HttpIdCardValidator> 实名核验请求失败：url={} 原因={}", url, e.toString());
            return ValidateResult.THIRD_SERVICE_POST_FAIL;
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            logger.warn("<HttpIdCardValidator> 实名核验返回非 2xx：status={}", response.statusCode());
            return ValidateResult.THIRD_SERVICE_POST_FAIL;
        }
        return parse(response.body());
    }

    /**
     * 把响应体映射成结果码。
     *
     * <p>字段缺失 / 不是 JSON 一律 {@link ValidateResult#UN_DEFINE_THIRD_SERVICE_RESULT}：
     * 这条路径必须与「姓名不一致」区分开 —— 前者不该让用户去改资料。
     */
    static ValidateResult parse(String body) {
        if (body == null || body.isEmpty()) {
            return ValidateResult.UN_DEFINE_THIRD_SERVICE_RESULT;
        }
        Matcher codeMatcher = CODE.matcher(body);
        if (!codeMatcher.find()) {
            return ValidateResult.UN_DEFINE_THIRD_SERVICE_RESULT;
        }
        int code = Integer.parseInt(codeMatcher.group(1));
        if (code != 0) {
            return ValidateResult.ID_CARD_NOT_EXISTS;
        }
        Matcher resMatcher = RES.matcher(body);
        if (!resMatcher.find()) {
            return ValidateResult.UN_DEFINE_THIRD_SERVICE_RESULT;
        }
        return Integer.parseInt(resMatcher.group(1)) == 1
                ? ValidateResult.ID_CARD_CORRECT
                : ValidateResult.NAME_OR_ID_CARD_ERROR;
    }

    private ValidateResult getCached(String key) {
        lock.lock();
        try {
            return cache.get(key);
        } finally {
            lock.unlock();
        }
    }

    private void putCached(String key, ValidateResult result) {
        lock.lock();
        try {
            cache.put(key, result);
        } finally {
            lock.unlock();
        }
    }
}
