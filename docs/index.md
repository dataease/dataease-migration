# DataEase 运维中心使用手册

## 从这里开始

| 你要做什么 | 操作顺序 |
| --- | --- |
| 首次使用 | [部署与初始化](installation.md) → [认识运维概览](quick-start.md) |
| 服务器还没装 DataEase | [添加服务器](instances.md) → [准备软件包](packages.md) → [安装 DataEase](install-dataease.md) |
| 已有 DataEase | [接入已有实例](instances.md) → [创建整体备份](backups.md) |
| 同一台服务器再装一套，保留原实例 | [同机另装与使用独立 dectl](install-dataease.md) |
| 将 V2 的业务迁入 V3 | [同机新建 V3 或迁入已有 V3](migration.md) |
| 在同一大版本内更新 | [离线升级与回退](upgrade.md) |
| 原机还原、换机或演练 | [还原与异机重建](restore.md) |

## 日常维护

- [安装插件](plugins.md) · 从软件包库选择目标实例。
- [健康检查与巡检](health.md) · 筛选异常、导出报告或设置定时巡检。
- [管理自动任务](automation.md) · 暂停或恢复同步、定时报告和告警。
- [任务进度与平台日志](tasks.md) · 找到正在执行的步骤和失败原因。
- [故障排查](troubleshooting.md) · 按报错选择下一步。
- [常见问题](faq.md) · 登录、端口、数据卷与版本选择。

> 运维中心按目标的 Compose 配置启动服务。安装、迁移、升级或还原前，请先用安全组、防火墙或负载均衡限制业务流量，保留运维中心的连接。核对业务后再放行。
