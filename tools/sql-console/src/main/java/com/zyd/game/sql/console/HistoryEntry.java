package com.zyd.game.sql.console;

/**
 * <b>一条执行历史</b>：什么时候、对哪个连接、跑了什么 SQL、结果如何。
 *
 * <p>与 {@link ExecutionReport} 的区别：报告是「这次结果的完整内容」（结果集、每列每行），
 * 只在内存里保留最近 20 次；历史是「这次做过什么」（SQL 文本 + 结论摘要），落盘保留最近
 * {@link HistoryStore#MAX_ENTRIES} 条，供关掉页面后回看与重新加载 SQL。
 *
 * <p>SQL 文本超过 {@link #MAX_SQL_CHARS} 字符时截断存储（历史文件是长期文件，
 * 不该被一次粘贴的整份建库脚本撑大）；页面里要复跑请重新打开原脚本。
 *
 * <h2>为什么是可变 POJO</h2>
 * 与 {@link ConnectionProfile} 相同：gson 2.8.9 反序列化 record 不可靠。
 */
public final class HistoryEntry {

    /** 单条历史里最多保存的 SQL 字符数。 */
    public static final int MAX_SQL_CHARS = 20000;

    private long at;
    private String profileId = "";
    private String profileName = "";
    private String database = "";
    private String sql = "";
    private long elapsedMs;
    private boolean ok;
    private String summary = "";
    private String error = "";

    public HistoryEntry() {
    }

    public long getAt() {
        return at;
    }

    public void setAt(long at) {
        this.at = at;
    }

    public String getProfileId() {
        return profileId;
    }

    public void setProfileId(String profileId) {
        this.profileId = profileId;
    }

    public String getProfileName() {
        return profileName;
    }

    public void setProfileName(String profileName) {
        this.profileName = profileName;
    }

    public String getDatabase() {
        return database;
    }

    public void setDatabase(String database) {
        this.database = database;
    }

    public String getSql() {
        return sql;
    }

    public void setSql(String sql) {
        this.sql = sql;
    }

    public long getElapsedMs() {
        return elapsedMs;
    }

    public void setElapsedMs(long elapsedMs) {
        this.elapsedMs = elapsedMs;
    }

    public boolean isOk() {
        return ok;
    }

    public void setOk(boolean ok) {
        this.ok = ok;
    }

    public String getSummary() {
        return summary;
    }

    public void setSummary(String summary) {
        this.summary = summary;
    }

    public String getError() {
        return error;
    }

    public void setError(String error) {
        this.error = error;
    }
}
