# 构建 CNKD NEXT 服务端

当前源码为宿主 1.1.25 候选版，插件 API 为 1.3.0。公开包 2.3.2 的宿主为 1.1.24，历史来源保留在 [SOURCE-ORIGIN](SOURCE-ORIGIN.json)。本次变化见[候选版说明](docs/RELEASE-1.1.25-CN.md)。

## 无引擎回归

准备 JDK 17 和 PowerShell 7，设置 `JAVA_HOME` 或将 `java`、`javac` 放在 PATH 中。从仓库根目录执行以下命令。

```sh
pwsh -File ./server/tools/verify-engine-free.ps1
```

脚本编译插件 API、工具、共享版本代码、ASM 框架及部分宿主源码，运行 JUnit 回归。测试包含带调试信息和不带调试信息的多出口读档样例、原生判负分支的模拟匹配、迟到回调、战报和生存计数。检查还覆盖游戏队列分批执行、进房和空房停表的竞态、命令表并发提交和回滚、房间状态诊断、插件命令取消及一次性任务清理。模拟方法结构不匹配的用例会输出一次原生判负回退提示，请结合最终测试计数判断结果。第一次运行会从 Maven Central 下载依赖并校验 [SHA-256 清单](tools/engine-free-dependencies.csv)。依赖默认缓存到 `server/build/check-dependencies`，可以用 `-CacheDirectory` 指定其他目录。缓存完整后可加 `-Offline`。测试报告写入 `server/build/engine-free/<运行编号>/results/`。

战报回归使用 `tools/statistics-fixtures` 中的模拟游戏模块，覆盖原生采样阻塞、满队列、关服回调迟到、终局值异常和采集器重新打开。这些模拟类位于 Gradle 源码目录之外，只供无引擎测试脚本使用。

[GitHub Actions](../.github/workflows/engine-free.yml) 在 Ubuntu 上执行同一脚本。它不编译整个宿主，无法验证引擎加载、实际联网或最终发行包。

需要验证进程间调用开销时，可参阅 [Rust 可行性评估与复现实验](tools/rust-probe/README.md)。实验使用合成输入并独立编译，正常构建和开服无需安装 Rust。

## 完整构建与引擎测试

使用 JDK 17。在本地补齐有权使用的编译依赖，放到 `Server-Core/libs/`。宿主编译需要对应版本的 `game-lib.jar` 和 `slick.jar`，引擎相关测试另用 `wasm.jar`。游戏资源及引擎字节码由开发者从获授权的同版本环境提供。需要直接开服时可从 GitHub Release 下载完整包。

~~~sh
cd server
sh ./gradlew :Server-Plugin-API:jar :Plugin-Tool:jar :Server-All:jar
sh ./gradlew :ASM-Framework:test :Server-Core:test :Plugin-Tool:test
~~~

Windows 将 `sh ./gradlew` 改为 `.\gradlew.bat`。首次构建需要 Gradle 与依赖仓库可达。构建结果分别位于 `Server-Plugin-API/build/libs`、`Plugin-Tool/build/libs`、`Server-All/build/libs`。

冷启动问题受类加载顺序影响。使用上述完整依赖，在单独的测试进程中执行 `sh ./gradlew :Server-Core:test --tests '*ThreadsInitializationTest' --rerun-tasks`，再运行全套测试。另用 `*LatencyHeartbeatConcurrencyTest` 验证 Quartz 并发注册、空房重载与周期回调。控制台与插件的宿主回归包括 `CommandHandlerRegistrationTest`、`TabCompleterTest`、`RuntimeConfigReloadTest` 和 `V2PluginContextCommandTest`。

运行核心完整测试前，将授权运行环境里的 `data/gameData/GameModularReusableClass.bin` 放到源码目录下的 `runtime-data/data/gameData/GameModularReusableClass.bin`。两项 Headless 类加载测试需要该文件。

要用自己构建的 JAR 联机验证，先准备已备份的隔离实例及配套运行资源，停服后替换 JAR，保留实例配置和插件锁，再按 [部署指南](../docs/DEPLOYMENT-GUIDE-CN.md) 验证。产物 Manifest 会记录源码修订和构建时间。
