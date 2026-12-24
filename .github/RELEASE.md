# 正式镜像验收

PR 和开发镜像运行公开的构建及基础测试。手动运行 **Operations regression** 并勾选候选镜像，可演练以下完整流程，全程不推送。正式标签也执行同一套检查。正式构建会产生新的候选镜像，需核对此次构建的摘要。

先在仓库根目录运行 `python3 docker/release_preflight.py`。命令通过已登录的 GitHub CLI 只读检查两个环境、`dev` 分支限制、审核人和私有仓库指定提交下的三个测试文件。缺项或无权限时返回非零状态。只检查密钥名称，密钥能否读取仓库由候选流程验证。验收记录在候选镜像生成后填写。

1. 在 GitHub 的 `operations-regression` 环境配置 `OPERATIONS_QA_REPOSITORY`（组织/私有回归仓库）、`OPERATIONS_QA_REVISION`（已审核的 40 位提交号）和只读密钥 `OPERATIONS_QA_READ`。回归仓库按产品代码的 Java 测试路径独立保存 `OperationsRecoveryIT`、`AutomationReadbackIT` 和 `ReleaseRecoveryIT`。检查报告缺失、跳过、失败或数量不足都会中止流程。
2. 为 `operations-acceptance` 设置必需审核人。两个环境均设置为仅允许 `dev` 分支。下载本次 `candidate-提交号` 产物，按摘要在独立测试环境验收，核对同机迁移、跨机迁移、保护备份还原、失败回退、自动任务保护和 SSH 卸载。保留原始记录。
3. 审核人核对记录后，在 `operations-acceptance` 环境设置变量 `OPERATIONS_ACCEPTANCE` 再批准任务。变量是 JSON 对象，`commit` 为完整产品提交号，`image` 为任务摘要中的 `sha256:…`，`run` 为独立验收编号。`scenarios` 包含 `same_host`、`cross_host`、`restore`、`rollback`、`automation`、`ssh_uninstall`。每项分别记录 `normal`、`interrupt`、`repeat` 三个结果，只有全部为 `passed` 才通过。不得写入主机凭据或原始日志。

正式推送前会再次校验归档和镜像摘要，按原摘要复制同一个双架构镜像。候选产物保留 7 天。缺少记录时可在同一次运行中补齐后重试失败任务，重新构建需重新验收。
