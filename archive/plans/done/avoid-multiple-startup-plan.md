# AvoidMultipleStartup 职责拆分实施计划

## 调研结论

- `GameServerEngine.start()` 已在 `mainLock` 下通过 `StartAttemptGate` 保证**同一引擎实例只能尝试启动一次**；`StartAttemptGateTest` 已覆盖重复启动与失败后不可重试。
- `TransportManager` 校验同一配置内的重复端点端口；各 `AbstractTransportEngine` 在真正 `bind()` 时报告端口冲突，并生成包含端点、地址和排查命令的异常。`BindFailureMessageTest` 等已覆盖。
- `AvoidMultipleStartup` 目前实际承担两件事：对工作区 `.engine.lock` 加排他文件锁；写入 `pid.txt` 与配置中的首个端口到 `port.txt`。其中工作区互斥与引擎对象、监听端口均无必然关系。
- 全仓没有脚本读取 `.engine.lock`；`pid.txt` / `port.txt` 只有写入点，未发现仓内读取方。

## 改动文件与模块

- `engine/src/main/java/com/zyd/game/engine/core/AvoidMultipleStartup.java`：删除文件，由语义准确的新命令替代。
- `engine/src/main/java/com/zyd/game/engine/core/RuntimeStatusFileCommand.java`：新增；保留 GUARD 阶段、延迟取值器、自动创建工作区目录及写入 `pid.txt` / `port.txt`，不再获取或持有文件锁。
- `engine/src/main/java/com/zyd/game/engine/GameServerEngine.java`：装配新命令。
- `engine/src/test/java/com/zyd/game/engine/core/AvoidMultipleStartupTest.java`：替换为 `RuntimeStatusFileCommandTest`，保留两个端口取值用例，并验证状态文件写入及同目录命令不再互相排斥。
- `engine-api/src/main/java/com/zyd/game/engine/api/core/LifecycleStage.java`、`engine/src/main/java/com/zyd/game/engine/core/package-info.java`：更新 GUARD 与 core 包职责说明。
- `docs/reference/user-guide.md`、`archive/module-docs/mainserver/runtime-closure.md`、`archive/module-docs/mainserver/engine-migration-step2.md`：修正“工作区防重复启动”“端口占用在 GUARD 阶段探测”等过时说明。

不改 `StartAttemptGate`、传输层 bind 逻辑、`EngineConfig.statusPortForStatusFile()`，也不处理 `behaviorLog` 或其他批次改动。

## 实施步骤

1. 新增 `RuntimeStatusFileCommand`，只负责工作区目录与状态文件；写文件失败时保留清晰的启动期异常。
2. 更新组合根并删除旧锁类及其文件锁相关 import、字段和释放逻辑。
3. 替换测试：不再断言第二个同工作区命令失败；改为断言两个命令均可执行、状态文件包含当前 PID/配置端口，并保留 transportEngines 优先与 tcpServerPort 回退两条用例。
4. 更新相关当前架构/用户文档，明确：
   - 进程内重复 start 由 `StartAttemptGate` 负责；
   - 跨进程端口独占由实际 bind 负责；
   - 工作区不再互斥；同目录运行多个实例时，固定名称的 `pid.txt` / `port.txt` 是“最后写入者”的运行状态，不是实例注册表。
5. 使用本机 JDK 25 执行聚焦测试与编译，再按外部依赖情况运行生产入口探针。

## 验证

```powershell
$env:JAVA_HOME = 'C:\Users\Zyd\.jdks\openjdk-25.0.2'
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
mvn -o -pl engine -am test "-Dtest=StartAttemptGateTest,CommandSingleUseTest,RuntimeStatusFileCommandTest,BindFailureMessageTest,TransportEngineSelectionTest,PackageStructureTest" "-Dsurefire.failIfNoSpecifiedTests=false"
mvn -o -pl mainserver -am test "-Dtest=ServerLauncherEngineConfigTest,EngineLifecycleBridgeTest" "-Dsurefire.failIfNoSpecifiedTests=false"
mvn -o -pl ops-toolkit -am test-compile -DskipTests
```

- 检查全仓不再有 `.engine.lock` 或旧类的生产代码引用（历史交接记录除外）。
- 若本机 MySQL/Redis 与测试配置可用，运行 `ServerLauncherProbe` 并确认 `LAUNCHER_OK`；若外部依赖不可用，记录阻塞原因，不伪造端到端结果。

## 风险与处理

- **同目录多实例会覆盖状态文件**：本轮按交接单保留固定文件名，不把它升级为实例注册表；在类注释和用户文档中明确“最后写入者”语义。
- **移除锁后，端口冲突会延后到 TRANSPORT 阶段暴露**：这是真实 bind 的正确归属；现有异常已包含端点、端口和排查命令，不重新引入 TOCTOU 探测。
- **重命名公共类可能影响仓外直接使用者**：该类是引擎启动命令而非业务 API，仓内调用点已全部更新；不保留一个名称仍叫 AvoidMultipleStartup 的空壳，避免继续传播错误语义。
- **工作区目录创建行为**：旧锁实现实际上已会创建目录，新命令保留该行为，避免无关回归。
