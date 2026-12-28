# CNKD NEXT 服务端源码

**简体中文** · [English (US)](README.en-US.md) · [English (UK)](README.en-GB.md) · [Français](README.fr.md) · [Русский](README.ru.md)

CNKD NEXT 基于 RW-HPS，主要维护铁锈战争 Headless `start` 单房间模式。这里是开发入口。服主可以从[下载页](https://github.com/YiChex/CNKD-NEXT-RW-HPS/releases/latest)获取完整包，按照[部署指南](../docs/DEPLOYMENT-GUIDE-CN.md)准备独立实例。

| 版本 | 宿主 | 插件 API | 用途 |
| --- | --- | --- | --- |
| [公开包 2.3.2](../docs/RELEASE-VERSIONS-CN.md) | 1.1.24 | 1.3.0 | 核对现网部署、附件和回滚基线 |
| [当前候选源码](docs/RELEASE-1.1.25-CN.md) | 1.1.25 | 1.3.0 | 验证更新提示、版本判断、战报和延迟统计 |

## 开发与验证

使用 JDK 17。从本目录执行 `pwsh -File ./tools/verify-engine-free.ps1`，无需游戏引擎即可验证工具与核心策略。完整宿主需要匹配的引擎文件，准备方法、构建命令和验收步骤见[构建指南](BUILDING-CN.md)。

| 路径 | 维护范围 |
| --- | --- |
| [Server-Core](Server-Core/) | 房间生命周期、网络、战报和插件运行时 |
| [ASM-Framework](ASM-Framework/) 与 [TimeTaskQuartz](TimeTaskQuartz/) | 引擎适配和定时任务 |
| [Server-Plugin-API](Server-Plugin-API/) 与 [Plugin-Tool](Plugin-Tool/) | 第三方插件接口、归档检查、版本矩阵和批准锁 |
| [shared/plugin-version](shared/plugin-version/) | 工具和宿主共同使用的版本解析规则 |
| [Server-All](Server-All/) 与 [runtime-data](runtime-data/) | 打包脚本、默认模板和随包资料 |

## 使用与维护

- **部署**　[安装后设置](runtime-data/CNKD-NEXT-AFTER-INSTALL-USER-SETUP-CN.md) · [单房间用户手册](docs/CNKD-NEXT-USER-GUIDE-CN.md) · [升级与回退](../docs/DEPLOYMENT-GUIDE-CN.md#8-升级流程)
- **运维**　[配置参考](../docs/CONFIGURATION-REFERENCE-CN.md) · [控制台与游戏指令](../docs/COMMAND-REFERENCE-CN.md) · [面板与监控](../docs/API-OPERATIONS-CN.md)
- **扩展**　[插件目录](../docs/PLUGINS-CN.md) · [插件开发](../docs/PLUGIN-DEVELOPMENT-GUIDE-CN.md) · [SDK 文档](docs/plugin-sdk/README-CN.md) · [最小示例](https://github.com/YiChex/cnkd-next-plugin-examples)

标准包预装 EIRS。战报需要单独部署采集插件和分析服务，称号插件需要具备 `player-presentation` 的宿主。部署前请同时核对 API 版本和宿主能力。

## 贡献与许可

[项目首页](../README.md) · [参与维护](../CONTRIBUTING.md) · [上游 RW-HPS](https://github.com/RW-HPS/RW-HPS)

服务端源码沿用 [GNU AGPL v3](LICENSE)。请保留 Dr.（deng-rui）和上游贡献者署名、版权与许可声明。修改、分发或通过网络提供修改版本时，请遵守相应的源码提供条款。第三方依赖和游戏资源各按原有许可分发。感谢 RW-HPS 的持续积累，以及 Rusted Warfare 社区、服主和 CNKD 用户的部署与测试反馈。

请合法合规使用项目及发行包。生产配置需结合硬件、地图、模组和实际人数验证。
