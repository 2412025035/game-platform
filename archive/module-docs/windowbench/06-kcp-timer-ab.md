# KCP 定时器 A/B：按需调度 vs 每 10ms 全量扫描

> **历史归档（2026-12-27）**：KCP 定时器模式开关（`-Dcom.zyd.game.engine.kcp.timerMode`）与 `full-scan` 分支已删除；本文仅保留当时的 A/B 方法、读法与结论，下方命令不可按原文复跑。
>
> 适用：回答 backlog 第 12 条剩下的那个问题 —— "把 KCP 推进从全量扫描改成按需调度，
> 有没有让**延迟**变差"。
>
> 一句话：**同一份代码、同一台机器、只切一个系统属性**，交替跑两臂。
> 脚本（历史）：`windowbench/bench/kcp-timer-ab.sh`。

## 一、两臂分别是什么

| 臂 | `-Dcom.zyd.game.engine.kcp.timerMode=` | 行为 |
|---|---|---|
| **A（改造前）** | `full-scan` | 每 `kcp.interval`（默认 10 ms）对**所有**会话调一次 `tick`，空闲的也扫 |
| **B（现在）** | `scheduled`（不写就是它） | `KcpTicker` 按需挂任务：没待办就不挂；有 todo 时在 `now + interval` 醒；另有 1 s 安全网做死链检测 |

这个开关**只为对比而存在**（与 `com.zyd.game.engine.transport.impl` 同一个理由：
不然量到的是"机器/时段差异"而不是"改动效果"）。取值非法**启动期失败**，
不允许拼错后静默跑成默认路径 —— 那会让"两轮数字一样"变成查不出的怪事。

## 二、怎么跑

### Linux（目标环境）

```bash
cd game-platform/windowbench/bench
chmod +x kcp-timer-ab.sh
./kcp-timer-ab.sh                          # 2000 连接 / 每臂 2 轮 / 每轮 30s
./kcp-timer-ab.sh --conns=10000 --rounds=3 --seconds=60   # 想更接近"1 万空闲连接"
./kcp-timer-ab.sh --skip-build             # 已 mvn install 过，跳过构建
./kcp-timer-ab.sh --dry-run                # 只看会执行什么
```

脚本做的事（全部可手工复现，见第四节）：

1. `mvn -pl engine,engine-api install -DskipTests`
2. `mvn -pl windowbench test-compile`
3. `mvn dependency:build-classpath` 生成 `target/cp-test.txt`
4. 交替跑 **A B A B …**（每轮单独一个 log）
5. 结果落在 `game-platform/windowbench/results/<时间戳>-kcp-timer-ab/`

### Windows（做参考值也可以）

脚本是 bash 的；Windows 上直接用 PowerShell 跑同样的命令即可（`--dry-run` 会打印完整命令行）：

```powershell
$env:JAVA_HOME='C:\Users\dell\.jdks\ms-25.0.4.1'
$env:Path="$env:JAVA_HOME\bin;$env:Path"
cd G:\c5001D_JDK21\game-platform
mvn -B -pl engine,engine-api install -DskipTests
mvn -B -pl windowbench test-compile
mvn -B -pl windowbench org.apache.maven.plugins:maven-dependency-plugin:3.7.0:build-classpath `
  "-Dmdep.outputFile=target\cp-test.txt"
$cp = "target\test-classes;target\classes;" + (Get-Content target\cp-test.txt)
# A 臂
java -Dcom.zyd.game.engine.kcp.timerMode=full-scan -cp $cp `
  com.zyd.game.windowbench.tools.RunOwnEngineBaseline --transport=kcp --mode=pingpong `
  --conns=2000 --duration=30 --warmup=5 --repeat=1
# B 臂（把上面那行改成 scheduled，其余完全一致）
```

## 三、怎么读（**这一节比怎么跑重要**）

### 能得出的结论

- **相对结论**：B 臂的 p99 是否显著高于 A 臂。判据是"两臂重复之间的极差"——
  `--repeat`/`--rounds` 跑出来的同一臂波动有多大，小于它就别当差异。
- 若 B 的 p99 与 A 持平或更低、吞吐持平或更高 → 按需调度**没有牺牲延迟**。

### 得不出（别外推）的结论

- **绝对数值**（"p99 = 3 ms"）：同机压测，压测端与被测端抢同一批核，数值不可用于容量规划；
- **跨机器比较**：CPU 型号、是否超线程、内核网络栈都变；
- **"空闲连接"的 CPU**：见下面第四节的限制。

### 三条最容易读错的

1. **别拿两臂的 `p50` 当结论**：全量扫描在空闲时也要醒，它对 p50 的影响可能很小，
   差异只在尾部和 CPU。
2. **`--warmup` 必须留**：JIT 没热时 p99 反映的是编译停顿，不是调度方式。
3. **笔记本要插电**：省电模式降频会让同一份代码测出两个数（这比代码差异大得多）。

## 四、这个脚本覆盖不到什么（必须知道）

**"1 万空闲连接的 CPU 占用"测不到**，因为 `RunOwnEngineBaseline` 的 `pingpong`/`lane`
都在持续发请求（`broadcast` 是服务端推），**没有"只连接不发送"的模式**。
空闲场景的 CPU 已用**受控元件级测量**覆盖（同 `compression-cost` 那套做法，
日志 `platform-results/2026-12-07_engine-backlog-12-15/kcp-scan-cost2.log`）：

| 项 | 结果 |
|---|---|
| 一次全量 `pendingOutput + check`（1 万连接） | 中位 **2.02 ms**（最差 4.89 ms） |
| 旧设计（100 次/秒） | ≈ **202 ms CPU/秒 = 单核 20%**（最差 49%） |
| 新设计（1 次/秒安全网） | ≈ **2.0 ms/秒 = 单核 0.2%**（最差 0.5%） |

前提：只算扫描本身（真实 tick 还要 flush + 写出口，生产只高不低）、单线程合成测量、
最差值含 GC 抖动、1 万**空闲**连接不可外推到"1 万条都在跑业务"。

所以两条判据的分工是：
- **CPU（空闲场景）** → 元件级测量（已有，可复现）；
- **延迟（有流量场景）** → 本脚本的 A/B。

## 五、判据清单（照这个填表就能给结论）

| 项 | A（full-scan） | B（scheduled） | 差异是否显著 |
|---|---|---|---|
| p50 RTT（µs） | | | 与"同臂重复极差"比 |
| **p99 RTT（µs）** | | | **主判据** |
| p999 RTT（µs） | | | 看长尾 |
| 吞吐（往返/秒） | | | 与 p99 一起看 |
| 进程 CPU 时间（s） | | | 同机压测下仍可比 |

**填表的顺序**：先看同臂两轮的极差（这就是分辨率），再判断两臂差异有没有超过它。

## 五·二、实测（2026-12-10，Windows 10 + WSL2，200 连接）

**结论先说**：两臂**无可分辨的延迟/吞吐差异**（`errors=0` 每轮），也就是
**按需调度没有让延迟变差** —— 这正是 backlog 12 缺的那一半判据。

环境（必须一起引用）：

| 项 | 值 |
|---|---|
| 机器 | Windows 10 build **19045**，WSL2 3.0.5.0 |
| WSL 网络 | **NAT（无法开镜像模式）** —— `networkingMode=mirrored` 需要 Windows 11 22H2+，实测回落 NAT |
| JDK | 25.0.5.1（WSL 内） |
| 负载 | `--transport=kcp --mode=pingpong --conns=200 --duration=20 --warmup=5 --timeout=10000 --claim-timeout-ms=20000` |
| 规模说明 | 200 而不是 2000：**2000 在 WSL 上失败率 71–86%**（认领 `EXPIRED` + 建连耗 3.2s），数据不可用 |

数据（每轮一个 `windows.tsv` 行；`repeat=1`，共 4 轮交替）：

| 臂 | 轮 | 往返数 | 吞吐（往返/秒） | p50 | p90 | p99 | max | errors |
|---|---|---|---|---|---|---|---|---|
| A `full-scan` | 1 | 448 292 | **22 414.6** | 3 839 | 34 815 | 86 015 | 2 779 916 | **0** |
| B `scheduled` | 1 | 463 697 | **23 184.9** | 3 839 | 34 815 | 86 015 | 8 141 356 | **0** |
| A `full-scan` | 2 | 445 363 | **22 268.2** | 3 839 | 34 815 | 86 015 | 1 613 422 | **0** |
| B `scheduled` | 2 | 433 905 | **21 695.3** | 3 967 | 34 815 | 86 015 | 6 367 323 | **0** |

（单位：吞吐=次往返/秒；p50/p90/p99/max=微秒）

**怎么读（这是这份数据的全部价值）**：

1. **吞吐差异 0.4%，小于同臂两轮之间的极差**（A 极差 146，B 极差 1 490）→ 判为无差异。
   `repeat=1` 只能给"极差"当分辨率下限，所以 0.4% 不能算"B 更快"。
2. **p50 差 128 µs（3%）**，同样在噪声内。
3. **p90 / p99 四轮完全相同**（34 815 / 86 015 µs）—— 这不是"巧合"，是这个指标在当前配置下
   **被量化到 KCP tick 的离散档位**（≈3.5× 与 8.6× 的 `kcp.interval=10ms`）。
   所以**它分辨不出两臂的细微差异**，只能用来确认"没有数量级的劣化"。
4. **`max` 上 B 两轮偏高（6.3–8.1 s vs 1.6–2.8 s）**，但 `n=2` 的极值统计不稳定，
   而且这个量级更可能来自 WSL 的调度/GC 抖动 —— **不作为结论**，只登记为"待观察"。
5. **`errors=0`** 是这份数据可用的前提；一旦失败率上去（如 2000 连接那次），两臂的差异
   完全被"认领超时 + 重传"淹没。

**这份数据证明不了什么**（必须写清）：

- **证明不了"按需调度更省 CPU"**：200 连接下，旧设计每 10 ms 扫 200 个会话 ≈ 4 ms/秒 ≈ **0.4% 单核**，
  与噪声同级。CPU 的优势必须靠元件级测量（1 万空闲连接：旧 ≈单核 20% → 新 ≈0.2%）。
- **绝对数值不可外推**：NAT 模式 + WSL 虚拟化 + Windows 内核，与 Linux 生产环境不是同一个网络栈。
  要绝对数值得在真 Linux 上跑，且**关闭镜像模式以外的干扰**。
- **p99 的分辨率不足**：要看到 p99 的差异，要么提高负载（更大连接数/更高帧率）让它在有意义的
  区间被量化，要么用更细的直方图（当前 baseline 只输出 p50/p90/p99/max）。

**复现**：

```bash
# WSL（本机 Win10 → NAT，只能给相对趋势）
cd game-platform/windowbench/bench
./kcp-timer-ab.sh --skip-build --repo=/mnt/g/apache-maven-3.9.9/repository \
  --conns=200 --rounds=2 --seconds=20 --warmup=5 \
  --timeout=10000 --claim-timeout-ms=20000
```

留底：`platform-results/2026-12-10_kcp-timer-ab/20261210-143905-kcp-timer-ab/`
（4 轮的 `windows.tsv` / `meta.txt` / `conclusion.txt` + 完整控制台日志）。

**如果换到 Windows 11 / 真 Linux**：把 `networkingMode=mirrored` 打开（Win11），
或直接在 Linux 上跑；届时可以上 2000–10000 连接并给出可外推的数值。

> **2026-12-27 收口（P2 D7）**：A/B 结论已定，`full-scan` 分支与 `KCP_TIMER_MODE` 开关已删除。
> 本文件与 `windowbench/bench/kcp-timer-ab.sh` 保留为**历史实验记录与脚本**，当前代码不再支持
> `-Dcom.zyd.game.engine.kcp.timerMode=full-scan`；如需复现对照组，需从 git 历史检出改造前版本。
## 六、实现位置（改之前先读）

| 位置（历史） | 作用 |
|---|---|
| `engine/.../config/SystemPropertyKeys.java` 的 `KCP_TIMER_MODE`（已删） | 开关名与取值语义（含"非法值启动期失败"的理由） |
| `engine/.../transport/kcp/KcpNettyEngine.java` 的 `fullScanMode()` / `afterBind` | 两个分支的实现；`full-scan` 分支就是改造前的行为 |
| `engine/.../transport/kcp/KcpTicker.java` | 按需调度的实现（`computeNextDueMs` / `delta` 是纯函数，见 `KcpTickerTest`） |


