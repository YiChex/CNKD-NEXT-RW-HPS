# CNKD NEXT 1.1.25 候选版说明

公开发行 2.3.2 使用宿主 1.1.24。本文描述下一版源码的行为，插件 API 仍为 1.3.0，无需迁移配置字段。正式部署前请核对发行附件中的实际构建信息。

## 对服主的影响

- **更新方式**　1.1.25 的 `tryupdate` 只显示当前宿主和插件 API 版本、升级提醒及下载页。旧版命令可能退出进程。请从 [CNKD NEXT Releases](https://github.com/YiChex/CNKD-NEXT-RW-HPS/releases) 获取完整包，核对摘要后在独立目录验证。
- **插件兼容**　运行时与插件工具改用相同的语义化版本规则。API 1.3.0 满足 `>=1.2.11`，不满足精确约束 `1.2.10` 或 `1.3.0-beta`。升级前用候选工具运行 `matrix` 核对已安装插件，保留原批准锁，对被拒绝的插件逐一确认其实际支持范围。
- **热重载**　切换纯 Start 与其他启动模式需要重启。`reloadconfig` 会列出[需要重启的配置键](../../docs/CONFIGURATION-REFERENCE-CN.md)，保留整批旧运行值。纯 Start 启动和重载使用同一套列表默认值。
- **命令与诊断**　插件注册失败时，其他线程仍可使用之前的命令，独立注册的命令得以保留。控制台补全能处理多余参数，并区分真人与 AI。`startmode diagnose` 中的房间状态与无控制权分析共用一次房间状态采样。
- **战报**　无法取得有效终局快照时，历史帧仍可展示，但 `outcomeConfirmed` 为 false，`winningTeams` 为空。历史序列的 `partial` 和最终胜方的确认状态分别判断。采集插件可在引擎采样期间处理此前的记录。缓冲区压力只标记实际丢帧的对局。旧关服回调不能结束复用同一房间的新对局。这些调整仅影响统计输出。
- **延迟诊断**　清空样本或切换配置时，分位数读取同一批完整样本。此变更修正测量结果，不承诺降低网络延迟。
- **合作生存**　读档成功后才检查同步参数。失败返回和异常退出不会触发读档后的重新绑定。保留任务更新前的修复和原生判负回退。每次完整巡检只遍历一遍单位列表来统计基地，不跨帧复用玩家对象。
- **赛后恢复**　重置已经开始时，即使调用线程不再等待，房间也会保持重置状态，直到实际回调成功或失败。回到战役室时，延迟提交与看门狗共用同一次清理。清理完成后继续两轮大厅刷新和客户端等待。
- **插件回收**　关闭注册句柄或结束一次性任务后，宿主释放对应登记。取消排队中的命令会腾出队列位置。停用插件时取消尚未执行的命令。处理正在运行的命令请参阅[插件开发指南](../../docs/PLUGIN-DEVELOPMENT-GUIDE-CN.md)。
- **冷启动与心跳**　登记退出保存回调时不再提前创建线程池。纯 Start 模式下 Core、Core-Net、Other 队列容量分别为 64、64、96。Core 与 Core-Net 各保留两个工作线程。轻量心跳按[配置](../../docs/CONFIGURATION-REFERENCE-CN.md)中的毫秒数排程。刷新未完成时跳过重叠的一轮，进房会使之前的空房检查失效。
- **游戏线程**　宿主每次最多按入队顺序取 512 个任务，剩余任务留在原队列。此上限只约束宿主单次取任务，单个慢任务仍会占用游戏线程。等待方超时或中断时，只撤销尚未开始的任务。

## 排查同步和回房

| 命令与字段 | 解读与处置 |
| --- | --- |
| `startmode bootcheck` 的 `boot.survival.resync` | `guard_observed` 表示当前引擎加载器有成功返回标记和监听调用。若为 `guard_missing`、`missing_method` 或 `inspection_failed`，暂停升级并检查引擎版本和缓存。 |
| `startmode bootcheck` 的 `boot.survival.verdict` | `transformed` 表示判负分支已匹配，`marker_present` 表示输入类已有标记。若为 `native_fallback`，原生总部判负仍生效，请勿假设仅剩建造者时可以继续。 |
| 上述字段显示 `not_observed` | 当前实例尚未观察到目标类。加载生存地图并完成同步后复查。即使标记存在，仍需实测判负行为。 |
| `startmode diagnose` 的 `gameOver.resetGeneration` 和 `gameOver.resetOperation` | 代次随新重置递增。`WAIT_EXPIRED` 表示游戏线程仍在执行。若长期不变，保留诊断和线程日志，检查游戏线程，避免反复执行 `gameover`。恢复空闲后为 `IDLE`。 |

## 排查队列和心跳

| 命令与字段 | 解读与处置 |
| --- | --- |
| `startmode diagnose` 的 `loop.queue.yields` 和 `loop.queue.maxWaitUs` | 前者是取满一批后仍有积压的累计次数，后者是宿主任务开始前的最长等待微秒数。连续取样并与 `maxDrainUs`、`maxRuntimeUs` 一起核对。峰值自进程启动起累计。 |
| `loop.queue.cancelledBeforeStart` 和 `loop.queue.waitExpiredRunning` | 分别记录执行前撤销和执行中追加等待到期的次数。后者增加时先核对房间状态和日志，避免重复派发操作。 |
| `latency.overlappingTicksSkipped` 和 `latency.teamListRefreshDurationMaxMs` | 若跳过次数持续增加，检查大厅刷新是否耗时超过心跳间隔，再排查游戏线程和调度器。 |

## 排查战报积压

采集插件可通过 [统计接口](../../docs/PLUGIN-DEVELOPMENT-GUIDE-CN.md#战报采集与确认) 查看队列。若 `pending` 持续上涨，先检查持久日志写入和消费确认。若 `rejectedTerminals` 增加，本次有终局未入队，应暂停依赖该记录的自动排名。队列只保存在内存中，关闭采集器前应先持久化已读取的记录。

## 验收与回退

1. 保存旧完整包、配置、玩家数据、地图、模组、插件及批准锁。在隔离目录编译并核对宿主版本、源码修订和插件 API。
2. 执行 `config check` 与 `startmode bootcheck`。验证房主开局、取消倒计时、断线重连、观战、结算与连续回房。
3. 候选源码还包含已合入的 [合作生存同步修复](https://github.com/YiChex/CNKD-NEXT-RW-HPS/pull/4)。用匹配引擎检查全量及快速同步、仅剩建造者、队友仍存活、最后一名真人单位消失等场景。另测普通 3v3 与 5v5。
4. 在大厅修改心跳间隔并执行 `reloadconfig`，测试离房与进房交错、长时间挂机、插件停用及控制台响应。初次部署重点观察 `startmode diagnose` 的排队、超时和线程池回压计数。
5. 启用战报的实例应确认不完整终局不会被自动计入排名。若出现异常判负、重复重置、意外拒载或错误确认胜方，暂停升级并恢复旧整包及对应数据快照。
