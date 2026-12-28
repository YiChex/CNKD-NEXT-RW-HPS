# CNKD NEXT 的 Rust 重构可行性

2026-12-28 评估　·　基线 [13b0661](https://github.com/YiChex/CNKD-NEXT-RW-HPS/commit/13b0661414674c7e00c03422edfccf656b44c5ad)　·　单房间纯 Start　·　宿主 1.1.25 候选　·　插件 API 1.3.0

**建议保留 JVM 对游戏状态的最终决定权，先试验 Rust 批量读取已经落盘的战报。** 本次不建议在每条游戏指令上增加进程往返，也不建议立项重写完整模拟引擎。若目标只是降低单房间 CPU、内存或延迟，先在现有进程量出成本并优化数据结构。若目标是让多个房间共用外围服务、隔离故障或独立发布，Rust 进程更值得评估。

本次只加入可独立运行的实验，不修改游戏运行路径。客户端准入、地图、存档、游戏协议、授权与插件加载方式均保持不变。苹果端未实测，排除某种终端也无法消除其他客户端的同步要求。

## 路线选择

| 方案 | 可行性与适用场景 | 主要代价 | 当前决定 |
| --- | --- | --- | --- |
| 继续拆分 Kotlin，保留单 JVM | 高。单房间开服、已有插件、低运维成本 | 仍要维护 ASM 与引擎版本适配 | 作为所有改造的性能和兼容基线 |
| Rust 离线工具或只读进程，JVM 负责游戏 | 高。跨房间战报检查、归档索引、诊断汇总 | 额外资源和分发，文件格式、重放与隐私边界 | 首个候选。只在隔离副本上核对 |
| Rust 管理多实例，JVM 每实例运行现有宿主 | 中高。统一启动监督、健康检查和配置预检 | 多进程资源核算、代次管理、旧插件状态和滚动回退 | 先比较现有运维工具，存在跨实例需求时推进 |
| Rust 处理网络与大厅，独立 JVM 负责模拟 | 中。已有跨语言架构可作参考 | 必须拆清房间权威、玩家身份、重连、背压、消息顺序与插件回调 | 只有剖析证明网络或隔离收益值得时再试 |
| 进程内 JNI 调 Rust | 工程可做。适合已量出的大块纯计算，例如无状态归档计算 | JVM 与原生进程共享故障域，跨平台构建、内存生命周期、调用与复制开销 | 暂无值得承担维护成本的热点 |
| 纯 Rust 复制整套模拟 | 在维持现有客户端、模组、回放和插件兼容的目标下可行性低 | 需要新的模拟实现、授权依据、逐帧一致性与长期多版本维护 | 暂缓。与“移植外围服务”分开立项 |

### 现有代码的真实边界

统计 `Server-Core/src/main/java` 下 Git 跟踪的 Kotlin、Java 源文件，共 **587 个文件、80,985 行**，含注释和空行。按行首 import 统计，27 个文件直接导入游戏包，99 个导入 Headless 相关包或管理器，23 个导入 ASM。这三组去重后为 **118 个文件、30,525 行**。另有 151 个文件导入全局 Data。各组有交叉，字符串类名、反射、间接调用及共享可变对象无法靠 import 计全。不能据此把其余文件都判为可独立移植。

| 范围 | 文件 / 行数 | 哪一层拥有状态 |
| --- | ---: | --- |
| Headless 插件目录 | 75 / 18,756 | [游戏线程任务](https://github.com/YiChex/CNKD-NEXT-RW-HPS/blob/13b0661414674c7e00c03422edfccf656b44c5ad/server/Server-Core/src/main/java/net/rwhps/server/plugin/internal/headless/inject/core/GameFunction.kt#L185-L242)区分未开始与已执行。计时结束不代表操作未发生。游戏对象引用留在原加载器 |
| 核心网络目录 | 77 / 12,697 | [现有 Netty 管线](https://github.com/YiChex/CNKD-NEXT-RW-HPS/blob/13b0661414674c7e00c03422edfccf656b44c5ad/server/Server-Core/src/main/java/net/rwhps/server/net/core/AbstractNet.kt)与[连接生命周期](https://github.com/YiChex/CNKD-NEXT-RW-HPS/blob/13b0661414674c7e00c03422edfccf656b44c5ad/server/Server-Core/src/main/java/net/rwhps/server/net/handler/tcp/ConnectionLifecycleGuard.kt)关联。27 个文件直接导入 Netty。必须连同握手阶段、流量预算、关闭释放与背压一起验证 |
| 游戏目录 | 66 / 6,894 | [ServerRoom](https://github.com/YiChex/CNKD-NEXT-RW-HPS/blob/13b0661414674c7e00c03422edfccf656b44c5ad/server/Server-Core/src/main/java/net/rwhps/server/game/room/ServerRoom.kt#L142-L209)负责开局和回房，重置与延迟提交跟踪代次。房间状态只能有一个写入方 |
| 加载与重定向目录 | 29 / 3,033 | [HeadlessProxyClass](https://github.com/YiChex/CNKD-NEXT-RW-HPS/blob/13b0661414674c7e00c03422edfccf656b44c5ad/server/Server-Core/src/main/java/net/rwhps/server/dependent/HeadlessProxyClass.kt) 注册 ASM 与生存判负转换，[GameMainRedirections](https://github.com/YiChex/CNKD-NEXT-RW-HPS/blob/13b0661414674c7e00c03422edfccf656b44c5ad/server/Server-Core/src/main/java/net/rwhps/server/dependent/redirections/game/GameMainRedirections.kt#L37-L75)连接引擎主循环。Rust 单独启动无法接手 JVM 字节码钩子 |
| 战报目录 | 6 / 610 | [StatisticsBridge](https://github.com/YiChex/CNKD-NEXT-RW-HPS/blob/13b0661414674c7e00c03422edfccf656b44c5ad/server/Server-Core/src/main/java/net/rwhps/server/analytics/StatisticsBridge.kt#L35-L91) 限制单采集者，[终局组装](https://github.com/YiChex/CNKD-NEXT-RW-HPS/blob/13b0661414674c7e00c03422edfccf656b44c5ad/server/Server-Core/src/main/java/net/rwhps/server/analytics/StatisticsFrames.kt#L129-L158)标记最终快照是否可信。批量分析可放在持久化之后 |

仅迁移 TCP 解码也会改变端到端行为。[HeadlessTypeConnect](https://github.com/YiChex/CNKD-NEXT-RW-HPS/blob/13b0661414674c7e00c03422edfccf656b44c5ad/server/Server-Core/src/main/java/net/rwhps/server/plugin/internal/headless/inject/net/HeadlessTypeConnect.kt#L76-L119) 在转交游戏命令前会再次检查回房状态。[GameVersionServer](https://github.com/YiChex/CNKD-NEXT-RW-HPS/blob/13b0661414674c7e00c03422edfccf656b44c5ad/server/Server-Core/src/main/java/net/rwhps/server/plugin/internal/headless/inject/net/GameVersionServer.kt#L487-L554) 还处理快速路径回退、玩家操作与事件。代理层不能抢先确认游戏命令成功，也不能在超时后重发已经进入引擎的操作。

[UpListMain](https://github.com/YiChex/CNKD-NEXT-RW-HPS/blob/13b0661414674c7e00c03422edfccf656b44c5ad/server/Server-Core/src/main/java/net/rwhps/server/plugin/beta/UpListMain.kt) 有 3,527 行，同时承担列表刷新、房间入口、权限与命令。建议先在 JVM 中分开“生成公开快照”和“执行发布”，保留唯一发布者与原有授权检查。试验期只对比快照，不向公网重复发布。V2 插件的 [上下文](https://github.com/YiChex/CNKD-NEXT-RW-HPS/blob/13b0661414674c7e00c03422edfccf656b44c5ad/server/Server-Core/src/main/java/net/rwhps/server/plugin/v2/V2PluginContext.kt) 依赖 JVM 类加载器、能力检查、事件与资源回收。Rust 进程不能直接加载原有 JAR。保留 JVM 适配层能避免强制全体插件迁移。

## 开源项目能证明什么

以下基于固定提交的源码审阅。没有启动第三方游戏服，也没有将外部引擎、素材或协议实现复制进项目。

| 项目与固定版本 | 核查结果与决策依据 |
| --- | --- |
| [RWX 9f5c419](https://github.com/yomi2539/RWX/blob/9f5c4199603e4a5904b786d65c551fce0d8c0bcc/desktop/src/main/kotlin/io/github/rwx/headless/HeadlessDesktopRunner.kt#L32-L71) | 桌面无头入口可加载地图、回放或加入服务器。[HeadlessGameSession](https://github.com/yomi2539/RWX/blob/9f5c4199603e4a5904b786d65c551fce0d8c0bcc/desktop/src/main/kotlin/io/github/rwx/headless/HeadlessGameSession.kt#L44-L105) 默认按 1/60 秒步进，已有游戏引擎时明确要求独立进程。适合作独立的回放与联机对照候选，尚未验证能直接承载 CNKD 的房间、插件和模组 |
| [Avalon 9430987](https://github.com/CoreMatch/Avalon/blob/943098716017f1e71a44f175f9b3012679bee988/internal/game/external/protocol.go#L69-L76) 与 [Avalon-Helper 57febff](https://github.com/CoreMatch/Avalon-Helper/blob/57febff65f63362ffa95bd65cd6a9eed79b7b23b/Helper/src/main/kotlin/io/github/corematch/avalonhelper/helper/HelperMain.kt#L44-L65) | Go 管理网络和房间，JVM 运行模拟。[双方协议](https://github.com/CoreMatch/Avalon/blob/943098716017f1e71a44f175f9b3012679bee988/docs/HELPER-PROTOCOL.md#L1-L22)走子进程标准输入输出，JSON 行携带二进制数据的 Base64 表示。[后端](https://github.com/CoreMatch/Avalon/blob/943098716017f1e71a44f175f9b3012679bee988/internal/game/external/backend.go#L581-L629)按代次丢弃旧应答、包和事件。[Go 端说明](https://github.com/CoreMatch/Avalon/blob/943098716017f1e71a44f175f9b3012679bee988/README.zh-CN.md)和 [JVM 端说明](https://github.com/CoreMatch/Avalon-Helper/blob/57febff65f63362ffa95bd65cd6a9eed79b7b23b/README.zh-CN.md)仍写 v4，实际常量和握手为 v5。应锁定双方版本、测试不兼容握手。传输方式需独立测量 |
| [TServer d535d6d](https://github.com/torpedoke/TServer/blob/d535d6dd20cadf2d9141e333d0feb6d295396524/game-contract/src/main/kotlin/tserver/game/GamePorts.kt) | 通过接口把生命周期、观察、房间控制和锁步命令分开。[命令提交](https://github.com/torpedoke/TServer/blob/d535d6dd20cadf2d9141e333d0feb6d295396524/game-contract/src/main/kotlin/tserver/game/LockstepSubmitter.kt)区分拒绝、收到、排队、结果未知。[1.15 适配器](https://github.com/torpedoke/TServer/blob/d535d6dd20cadf2d9141e333d0feb6d295396524/game-headless/src/main/kotlin/tserver/headless/official115/Official115Adapter.kt#L56-L70)仍使用 JVM。可先在 Kotlin 内采用这种职责划分 |
| [RW-HPS 239a777](https://github.com/RW-HPS/RW-HPS/blob/239a7773a730d72f492b8de1238b43ac1cdc957b/Server-Core/src/main/java/net/rwhps/server/dependent/HeadlessProxyClass.kt) | 上游已通过字节码重定向运行无头游戏。CNKD 还带有自己的房间生命周期和游戏判负处理。只迁移网络无法移除引擎依赖 |
| [RustyServer 468ff64](https://github.com/dixxe/RustyServer/blob/468ff644b28c5ade6451faebf582864960bf048a/README.MD) | [Rust 入口](https://github.com/dixxe/RustyServer/blob/468ff644b28c5ade6451faebf582864960bf048a/src/main.rs)使用 Tokio。项目说明将大厅连接和玩家同步列为待办，仓库没有明确许可证。只能说明 Rust 能搭接收原型，不能据此承诺完整兼容或直接复用其源码 |
| [RW-CPPS 7e2e701](https://github.com/shishanyue/RW-CPPS/blob/7e2e701364e2f71513ccbf29dcef9061448780a3/include/NetServer/code/ServerBridge.h#L135-L143) | C++ 网络接口围绕连接与 Relay 映射。适合比较转发层职责，未据此推断具备纯原生的游戏模拟能力 |
| [CNKD 战报项目 2ef7a65](https://github.com/YiChex/cnkd-match-analytics/blob/2ef7a65237748c1593d57f0ad05624ab35338913/collector-plugin/src/main/java/net/cnkd/analytics/CollectorPlugin.java#L63-L82) | 采集器先提交日志块，再确认宿主队列。[Journal](https://github.com/YiChex/cnkd-match-analytics/blob/2ef7a65237748c1593d57f0ad05624ab35338913/contracts/src/main/java/net/cnkd/analytics/Journal.java) 规定版本、摘要、块大小和记录上限。[AnalysisStore](https://github.com/YiChex/cnkd-match-analytics/blob/2ef7a65237748c1593d57f0ad05624ab35338913/report-service/src/main/java/net/cnkd/analytics/AnalysisStore.java#L42-L65)按流与序号识别重复、冲突和缺口。适合从已完成的日志副本进行只读验证 |

### RWX 与模拟一致性

- [命令队列](https://github.com/yomi2539/RWX/blob/9f5c4199603e4a5904b786d65c551fce0d8c0bcc/core/src/main/java/com/corrodinggames/rts/gameFramework/CommandController.java)按目标 tick 执行联网命令并记入回放。[状态校验](https://github.com/yomi2539/RWX/blob/9f5c4199603e4a5904b786d65c551fce0d8c0bcc/core/src/main/java/com/corrodinggames/rts/gameFramework/network/GameStateChecksum.java#L76-L109)涉及位置的浮点位模式、对象 ID、生命值、路径与资源。[网络实现](https://github.com/yomi2539/RWX/blob/9f5c4199603e4a5904b786d65c551fce0d8c0bcc/core/src/main/java/com/corrodinggames/rts/gameFramework/network/NetworkEngine.java#L251-L272)包含校验间隔和重同步状态。仅能成功加入大厅或打完短局，无法证明长局一致。
- 验证时固定版本、地图、模组、种子和命令顺序。在启动、建造、寻路、AI、断线重连、读档、回房等阶段记录权威 tick、队伍资源、对象计数、状态校验与最终结果。保留首个分歧前后的输入，避免仅比较终局胜方。先确认不同实现的字段定义相同。RWX 自己的校验只能代表其实现，不能推断官方客户端已兼容。
- [RWX 的 JVM 模组策略](https://github.com/yomi2539/RWX/blob/9f5c4199603e4a5904b786d65c551fce0d8c0bcc/core/src/main/kotlin/io/github/rwx/mod/JvmModSimulationPolicy.kt)对回放、普通多人和 P2P 有不同限制。其[构建说明与免责声明](https://github.com/yomi2539/RWX/blob/9f5c4199603e4a5904b786d65c551fce0d8c0bcc/README_zh.md)写明 Java 25、学习研究与禁止商用，[许可文件](https://github.com/yomi2539/RWX/blob/9f5c4199603e4a5904b786d65c551fce0d8c0bcc/LICENSE)是 AGPL v3。代码、继承来源、游戏资源和商用范围须分别澄清。本评估只引用架构。没有将其列为可直接商用或分发的依赖。
- 现项目、RW-HPS、Avalon 两端、RW-CPPS 与 CNKD 战报项目均有 AGPL v3 许可文本，TServer 为 Apache 2.0。复用前分别审查归属、修改说明、对应源码及网络服务义务。进程分离本身不能解决授权问题。游戏引擎和素材仍需独立权利依据。

## 实测一　把一个现成规则移到 Rust 要付出多少成本

[实验提交 9a57dbe](https://github.com/YiChex/CNKD-NEXT-RW-HPS/commit/9a57dbe281f4622a8541ffb05173eeea5996b939) 与[首轮 Ubuntu 运行记录](https://github.com/YiChex/CNKD-NEXT-RW-HPS/actions/runs/52311377300)固定本表数据。对照对象为现有 [StatisticsVerdict](https://github.com/YiChex/CNKD-NEXT-RW-HPS/blob/13b0661414674c7e00c03422edfccf656b44c5ad/server/Server-Core/src/main/java/net/rwhps/server/analytics/StatisticsVerdict.kt) 的终局证据判断。该函数只处理一次终局的小数据，选它是为了量出细粒度进程调用的代价。它没有被证明是性能热点。

[Kotlin 驱动](Probe.kt)直接调用宿主源码，同时以紧凑数组在 JVM 内、独立 JVM 和 [Rust 子进程](worker.rs) 计算同一结果。每轮覆盖相同的 20,480 个合成样例，包括 0–100 个槽位、行数变化、乱序、重复身份、未知身份、缺失状态、时间边界与非自然结局。结果为 10,330 个证据不足、5,006 个证据完整但未判胜、5,144 个确认胜方。四轮均零差异。另有 4 个 Rust 单元测试。重复轮次不增加独立样例数。

下表为 Ubuntu 托管执行器上 JDK 17.0.21.1、rustc 1.100.1、优化编译的结果。每条样例包含 100 人。每格为**整批耗时的 p50 / p99，单位微秒**。每轮使用新 JVM 与常驻子进程，轮换测试顺序，分别求出分位数后再取 4 轮中位数。单条预热 1,500 次、测量 3,000 次，64 条批次预热 400 次、测量 800 次。

| 计算路径 | 1 条 | 64 条 |
| --- | ---: | ---: |
| 现有 Kotlin，Map 输入 | 3.53 / 7.99 | 369.04 / 578.18 |
| 同进程 Kotlin，紧凑数组 | 0.54 / 0.70 | 18.66 / 31.51 |
| 独立 JVM，紧凑数组与管道 | 25.07 / 42.64 | 69.35 / 100.10 |
| 独立 Rust，紧凑数组与管道 | 23.10 / 37.03 | 79.73 / 101.01 |

**单条 Rust 往返 p50 约为现有方法的 6.6 倍。** 64 条时相对原始 Map 路径更快，但同进程 Kotlin 数组最快，独立 JVM 在该批次的中位数也低于 Rust。不能把输入布局和批处理的收益全部记在 Rust 上。单房间每局只有一个终局，不应等待 64 个终局凑批。若日后需要提升吞吐，优先测量跨房间的离线批量工作。

Windows 11 本机使用 JDK 17.0.21.1、rustc 1.101.0 重复同组 4 轮，20,480 组输入也全部一致。单条 p50 为现有 JVM 5.40 微秒、紧凑 JVM 0.45 微秒、独立 JVM 36.90 微秒、独立 Rust 33.00 微秒。独立 Rust 单条 p99 为 186 微秒，现有 JVM 为 26.75 微秒。Windows 与 Ubuntu 的硬件、工具链和运行条件不同，不能将差额归因于操作系统。

时间包含子进程路径的编码、标准输入输出、调度和应答，排除进程启动、预先构造 Map 或紧凑数组、日志读取与数据库写入。紧凑输入预先假定稠密槽位、有限队号和已验证身份。合成样例未覆盖任意字符串、真实断线身份和全部模组。未测整服 CPU、内存、游戏 tick、真实玩家延迟与 JNI。此处的二进制格式只供实验使用，没有生产环境需要的超时和断线恢复机制。

## 实测二　持久化日志能够提供哪些事实

在独立临时目录中联合编译本仓库的 StatisticsFrames、StatisticsBuffer、StatisticsRecord 与战报项目的 [Journal.java](https://github.com/YiChex/cnkd-match-analytics/blob/2ef7a65237748c1593d57f0ad05624ab35338913/contracts/src/main/java/net/cnkd/analytics/Journal.java)。构造四局，每局包含 SESSION、FRAME、TERMINAL，使用既有实现提交、读回、重复提交同一内容再确认。结果为 4 个日志块、12 条记录，重复提交未增加文件，宿主测试队列归零。此项只验证 JVM 侧日志契约。未接通 Rust 文件解析、数据库、完整采集插件或真实引擎。

| 情形 | 读回的存活行数 | partial | outcomeConfirmed | winningTeams |
| --- | ---: | --- | --- | --- |
| 新鲜终局 | 1 | false | true | [0] |
| 最终快照缺失，沿用历史玩家行 | 1 | true | false | [] |
| 历史有缺口，终局完整 | 1 | true | true | [0] |
| 手动重置 | 1 | false | false | [] |

四局存活行数相同，判胜结果却不同。**Rust 读取端应原样保留宿主结论。** 不能从历史玩家行反推最后一帧是否新鲜，不能将 partial 当作判胜开关。实验一的输入有额外的新鲜度标志，不能直接套在日志上。

## 成本与投入上限

先估算可消除的开销。假设在相同负载下，某个外围模块占整套服务 CPU 的 10%，即使将它加速到原来的 4 倍，整套服务理论上也只节省 7.5% 的 CPU 时间，还要减去序列化、进程通信和监督成本。若要求在同样假设下节省 20%，目标模块原本至少要占 26.7%。这些是算例，实际占比需要采样。只要游戏与插件仍在 JVM 内运行，预算中就要同时计入 JVM 堆、堆外内存和 Rust 进程的常驻内存。

建议第一次投入限定为 **5–10 个工程人日**，假定由一位熟悉 Rust 和现有战报契约的工程师执行，已有可合法使用的脱敏日志和隔离环境。分配 1–2 日建立可重复输入，2–4 日实现只读校验与差异报告，2–4 日做重放、故障注入和资源对照。到期只交付继续或停止的证据，不切换生产数据源。缺少真实负载或必须引入第二个权威写入方时，先停止扩张范围。现阶段没有足够证据给整个模拟引擎估工期。

## 分步推进与停止条件

以下为建议验收标准，尚未取得生产数据。

1. **只读验证。** 从已提交的日志块复制到隔离目录，先完成 Rust 文件读取器。使用维护中的 JSON 和摘要库，校验 schema、原始 payload 的 UTF-8 摘要、4 MiB 文件上限和每块 256 条上限。以 streamId 与 sequence 去重，同序号内容不同则隔离并告警，按 matchId 跟踪事件顺序。保留缺口、回退、未确认、过期与重复情形。只输出汇总，不写生产数据库、不删除文件、不作为第二个采集插件、不确认宿主队列。测试输入不包含真实玩家身份。
2. **量出值得迁移的负载。** 同一硬件固定地图、模组、人数、配置和运行时版本，分别测当前 JVM、优化后 JVM、JVM 加 Rust。覆盖空房、10 人、50 人、100 人、AI、生存、断线重连与连续回房。记录整棵进程树的 CPU、峰值 RSS、GC、磁盘吞吐、命令入队到执行的 p99、tick 间隔 p99、重同步、胜方和拒写数。初步门槛为 3 轮可重复，目标总成本至少下降 20%，或有经故障注入证明的隔离收益，核心延迟 p99 回退不超过 5%。单项微基准不能替代该判断。
3. **多实例管理先只观察。** 只在运维需求和第二步数据支持时考虑。单实例继续直接启动 JVM。Rust 只接收版本化、最小化的状态快照。将来开放写操作前，先定义协议版本、能力集合、实例启动标识、房间代次、模拟 epoch、请求 ID、截止时间和结果状态。队列有界，遥测可合并并记缺口，状态写入失败要显式返回。只允许 JVM 在游戏线程最终校验权限与当前代次。对已提交但结果未知的写操作先查询回执，禁止自动重放。
4. **网络与模拟单独决策。** 先在离线输入上比较分帧、顺序、背压和断线清理，再用获授权的隔离环境验证真实客户端、模组、长局回放、重连和回房。至少覆盖进程退出、卡顿、队列占满、乱序、旧回执、版本不匹配、存储写满与升级回退。无法维持身份、命令顺序、逐帧一致性或插件语义时停止切流。没有等价引擎与分发授权前，不替换模拟。

**回退原则。** 只读进程故障时停止它，现有游戏、采集与报告服务继续运行。若未来管理端具备写权限，切回前撤销旧写入方并确认代次。发生双写、错误胜方、命令重复执行、过期回执被接受、权限变化或新增不同步时立即中止试验。已崩溃的模拟进程能否恢复原局需要单独验证，不能视为可无缝切换。

## 复现

在仓库根目录使用 PowerShell 7、JDK 17 和可用的稳定版 rustc。实验使用 Rust 2021 版次、标准库和匿名管道，不需要 Cargo 包，不监听端口。Rust 工具链仅供此实验使用。宿主构建方式不变。

```powershell
./server/tools/verify-engine-free.ps1
./server/tools/rust-probe/verify.ps1 -Rounds 4
```

第一条命令准备并校验 Kotlin 编译依赖，已有缓存可加 `-Offline`。自定义缓存时向两个脚本传入相同的 `-CacheDirectory`。各轮结果保存在 `server/build/rust-probe` 下。第二项日志对照另需独立战报仓库的上述固定文件，未打包进宿主。保留原始 LF 换行，将其路径传给可选检查。

```powershell
./server/tools/rust-probe/verify-journal.ps1 -Repository . -JournalJava ./path/to/Journal.java
```

完整引擎验证需要[构建指南](../../BUILDING-CN.md)列出的授权依赖。
