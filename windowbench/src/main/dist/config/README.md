# config/ —— 放使用者自备的配置，发行包里默认是空的

这个目录里**故意没有预置任何文件**，因为唯一会用到的那份配置带数据库凭据。

## msWorkspaceConfig.xml

只有 `--zone=auto`（自动解析 zoneId）需要它。工具按下面的顺序找：

1. `-Dwindowbench.workspace.config=<文件>`（最明确，推荐写死在你的调用脚本里）；
2. `<发行根>/config/msWorkspaceConfig.xml`（也就是本目录）；
3. 从当前工作目录逐级向上找 `server/业务服的 src/main/config/msWorkspaceConfig.xml`。

**为什么不随包发出**：它里面有 `Resource_URL` / `Resource_User` / `Resource_Password`
（密码是密文，但解密方式就在同一个仓库里）。把带凭据的文件打进发行包，等于让每个拿到包的人
都拿到这套凭据 —— 这是有意的取舍，不是漏了。

需要 `--zone=auto` 时，自己从服务器机器上把这份文件拷进本目录即可：

```bash
scp <服务器>:<服务器根>/server/业务服的 src/main/config/msWorkspaceConfig.xml ./config/
```

## 不需要它也能跑

`--host` / `--port` / `--zone` 三个参数直接给值时，完全不读这份文件：

```bash
./windowbench.sh fleet --script=idle --players=10 --duration=20 \
    --host=10.0.0.5 --port=9100 --zone=1
```

`zoneId` 不确定时可以先不填（连接能建立、但登录会被拒），
看服务端返回的 `zoneId` 提示后再补上 —— 报告里的"失败原因"会带上服务端返回码。
