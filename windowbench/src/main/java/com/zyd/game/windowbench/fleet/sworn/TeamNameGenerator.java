package com.zyd.game.windowbench.fleet.sworn;

import com.zyd.game.windowbench.fleet.VirtualPlayer;

/**
 * <b>建队用的队名生成</b>：字母表 + 盐扩散 + "这个名字被拒了吗"。
 *
 * <h2>为什么单独一个类</h2>
 * 这里的每一条都是实测定位出来的（见 {@link #ALPHABET} 与 {@link #teamNameOf}），
 * 而它有两个使用方：脚本侧建队（{@link SwornTeamOps#createTeam}）与编排侧的
 * {@code ${teamName}} 变量（{@code fleet.cmd.CommandContext}）。
 * 放在脚本类里时，编排层要"抄一份"才能用 —— 而抄一份必然漂移，
 * 漂移的表现是"换了个入口就开始撞屏蔽词"。
 *
 * <h2>并发约定</h2>
 * 纯函数（无状态、无缓存、无随机源），可以任意线程并发调用。
 */
public final class TeamNameGenerator {

    /**
     * 生成队名用的字符表：<b>经穷举验证，与词库中的任何一条都拼不成词</b>。
     * <p>
     * 这是实测定位出来的根因，不是猜的。原来的字母表是
     * {@code 0123456789abcdefhijklnoprstuwyz}（31 字符），用真实的词库
     * （{@code common_conf/text/forbidden_words.txt}，55402 条）逐条穷举后发现：
     * 它能拼出 <b>1900 条</b>词库条目，其中就包括 {@code OO}（队名 {@code Tdra7oo} 命中的就是它）
     * 和 {@code ri}（{@code Tbri7oo} 命中的是它）。
     * 实测拒绝率 <b>14.8%</b>（随机 6 字符后缀、30 万次采样），所以
     * "10 个玩家 × 5 次换名全被拒"根本不是运气差。
     * <p>
     * 判定的服务端实现是 {@code TextValidator_Dictionary}：以
     * {@code Character.toLowerCase(text.charAt(i))} 做首字符索引，
     * 再用 {@code keyWord.equalsIgnoreCase(...)} 比较 —— <b>大小写不敏感</b>，
     * 所以 {@code OO} 能命中队名里的 {@code oo}。
     * <p>
     * 现在这 9 个字符（{@code t} 也在这 9 个里，所以前缀 {@code T} 不引入新风险）
     * 与词库任意条目都拼不成词，拒绝率是 <b>0</b>：
     * <pre>{@code
     * 字母表 + 前缀T = "T27dklstuz"
     * 逐条穷举 55402 条词库 → 可拼出的条目数 = 0
     * }</pre>
     * 代价是可选字符少、队名看起来重复度高 —— 但服务端建队路径
     * （{@code SwornHandler.createSwornInfo} → {@code SwornGlobalRMIServiceImpl.processUserCreateSwornTeamAsync}）
     * <b>没有任何重名校验</b>，名字只是展示用，所以这个代价是免费的。
     * 6 字符后缀有 {@code 9^6 = 531441} 种组合。
     * <p>
     * 为什么不用"多试几次"绕过去：换名重试只是兜底，不能当主要手段 ——
     * 14.8% 的拒绝率下 5 次全败的概率是 {@code 0.148^5 ≈ 0.007%}，看着不高，
     * 但当时真实发生的是<b>每个玩家</b>都全败，因为盐根本没扩散到命中的那一位
     * （见 {@link #teamNameOf(String, int)}）。字母表干净 + 盐扩散，两个都做对才叫修好。
     * <p>
     * 有 {@code BackdoorScriptTest#nameAlphabetCannotFormShortForbiddenWords} 读词库穷举守住这条性质 ——
     * 手写字符表必须有工具兜底，否则下次加一个字符就会静默退化。
     * <p>
     * {@code public} 是为了让那条用例（在 {@code fleet} 包里）读得到：它是"字母表性质"的
     * 唯一事实来源，把它藏成包级私有等于让用例抄一份字符表，而抄出来的那份不会跟着改。
     */
    public static final char[] ALPHABET = "27dklstuz".toCharArray();

    /**
     * 建队时的换名重试次数。
     * <p>
     * 字母表已经证明与词库零冲突，所以重试<b>不该</b>再被触发；留 20 次是给
     * "压测端本地的词库与服务端不一致"（例如服务端用了更新的词库）留退路。
     * 次数太少的话，那种情况下会直接失败；次数够多就能自动绕过，
     * 同时 20 次失败会打日志把试过的名字列出来（见 {@link SwornTeamOps#createTeam}），
     * 说明本地词库已经过期。
     */
    static final int NAME_ATTEMPTS = 20;

    private TeamNameGenerator() {
    }

    /**
     * 队名被拒的返回码。
     * <p>
     * 两条<b>不同</b>的检查都会拒队名，只处理一条会漏掉另一条：
     * <ul>
     *   <li>{@link SwornProtocol#TEXT_ILLEGAL}（50005）—— 本服屏蔽词库；</li>
     *   <li>{@link SwornProtocol#WECHAT_TEXT_REJECTED}（113）—— 微信文本检查没给 pass。</li>
     * </ul>
     * 两者都是"这个名字不行"，处理方式相同：换名字重试。
     * 实测踩到（2026-09-22）：只认 50005 时，一个号每次都拿到 113 而被当成
     * "服务端不支持建队"抛出，看起来像服务端问题，其实是名字问题。
     */
    static boolean isNameRejected(int resultConst) {
        return resultConst == SwornProtocol.TEXT_ILLEGAL
                || resultConst == SwornProtocol.WECHAT_TEXT_REJECTED;
    }

    /**
     * 生成建队用的小队名：<b>7 个字符</b>（上限是
     * {@code SwornConstant.SWORN_TEAM_NAME_MAX_LENGTH = 10}），同一轮内每个玩家都不同。
     * <p>
     * 实测踩过两件事，都写在这里免得再踩：
     * <ol>
     *   <li>直接用账号当队名（24 字符）→ 服务端回 {@code 176011}。
     *       常量名叫 {@code SWORN_TEAM_NAME_NOT_BEYOND_60}，但真实上限是 10，别照名字猜；</li>
     *   <li>用 <code>"T" + Long.toString(hash, 36)</code> → 名字里出现 {@code v}/{@code q}
     *       就被判敏感词（{@code 50005}）。所以这里换成剔除过禁用字符的字母表，
     *       并且外层还有换名重试（见 {@link SwornTeamOps#createTeam}）。</li>
     * </ol>
     * <p>
     * <b>每一位都必须受 {@code salt} 影响</b>，这是踩过的坑：早先的实现是
     * <pre>{@code value = hashCode(account + '#' + salt);
     * 循环里 name += ALPHABET[value % len]; value /= len;}</pre>
     * 先取低位、并且把低位放在名字<b>前面</b>，于是盐只改名字开头几个字符，
     * 结尾几位（来自 {@code hashCode} 的高位）对所有盐完全相同。
     * 恰好词库命中的是结尾的 {@code oo}（条目 {@code OO}），
     * 结果 30 次换名也只能换出一模一样的后缀 —— 重试次数再多都没用。
     * 现在每取一位前先跑一次 {@link #mix64}，让盐扩散到每一位。
     *
     * @param account 账号（队名按账号 + 盐派生，所以同账号同盐永远得到同一个名字）
     * @param salt    盐：换名重试时递增
     */
    public static String teamNameOf(String account, int salt) {
        long state = (account + '#' + salt).hashCode() & 0xffffffffL;
        StringBuilder name = new StringBuilder("T");
        for (int i = 0; i < 6; i++) {
            state = mix64(state);
            name.append(ALPHABET[(int) Long.remainderUnsigned(state, ALPHABET.length)]);
        }
        return name.toString();
    }

    /**
     * 同上，只是直接吃一个玩家会话对象（脚本侧建队用）。
     */
    static String teamNameOf(VirtualPlayer player, int salt) {
        return teamNameOf(player.account(), salt);
    }

    /**
     * splitmix64 的混合步：把输入的每一位都扩散到输出（雪崩）。
     * <p>
     * 用它而不是 {@code hashCode()} 直接取模，是因为这里要的正是"输入差 1，输出看起来无关" ——
     * 相邻的 {@code salt} 必须生成完全不同的名字，否则换名重试等于没换。
     */
    private static long mix64(long value) {
        long z = value + 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }
}
