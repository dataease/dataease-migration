# 镜像构建与发布

## 发布正式版本

1. 在 `dev` 核对待发布提交。确认公开检查通过，核对本次提交的回归和实机验收结果，保留测试记录。重点检查同机和跨机迁移、保护备份还原、失败回退、自动任务保护、SSH 卸载，覆盖正常执行、中断恢复和重复操作。
2. 打开 [Actions → build-and-push](https://github.com/dataease/dataease-migration/actions/workflows/build-and-push.yml)，点击 **Run workflow**，选择 `dev` 分支。工作流更新后请新建运行，[重跑旧任务会继续使用原提交](https://docs.github.com/en/actions/how-tos/manage-workflow-runs/re-run-workflows-and-jobs)。
3. 按下表填写参数。确认当前 `dev` 仍是已验收的提交，再勾选发布确认并运行。无需提交验收 JSON 或配置私有回归环境。

| 参数 | 正式发布时如何填写 |
| --- | --- |
| `dockerImageTag` | `v` 加 `pom.xml` 中的项目版本，如 `v1.2`。默认值 `dev` 只推送开发镜像。 |
| `releaseConfirmed` | 默认不勾选。发布人核对本次提交的验收结果后勾选。 |
| `architecture` | 保留 `linux/amd64,linux/arm64`。 |
| `dockerImageTagWithLatest` | 默认仅推送指定版本。需要同时更新主版本标签和 `latest` 时才勾选，如 `v1` 和 `latest`。 |
| `registry` | 保留 `aliyun-registry`。 |

工作流先检查版本、分支、架构和人工确认，再验证两份 Compose、前端构建、Maven 公开测试、JAR 和发行 ZIP。正式镜像只构建一次。推送前重新校验归档、两种架构和镜像摘要，每推送一个标签就比对 Skopeo 返回的摘要。在运行摘要中核对提交、发布人、已推送的标签和摘要。

若某个标签推送失败，前面的标签可能已经更新。先核对仓库和运行摘要。候选归档保留 7 天，在同一次运行中重试失败的推送任务可复用归档。

## 只验证或推送开发版本

- **只构建，不推送**。运行 [Operations regression](https://github.com/dataease/dataease-migration/actions/workflows/operations-checks.yml)。勾选 `candidate` 可生成双架构候选归档。正式发布会重新构建，以正式运行的摘要为准。
- **开发或预发布镜像**。运行 `build-and-push`，使用 `dev` 或与项目版本匹配的预发布标签，如 `v1.2-rc.1`。可选单架构，无需发布确认，不能更新主版本标签和 `latest`。

## 维护者配置

推送使用仓库密钥 `ALIYUN_REGISTRY_HOST`、`ALIYUN_REGISTRY_USERNAME` 和 `ALIYUN_REGISTRY_PASSWORD`。登录 GitHub CLI 后，可在仓库根目录运行 `python3 docker/release_preflight.py`，只检查仓库级密钥名称，不登录镜像仓库。

### 可选的独立恢复回归

[Operations recovery](https://github.com/dataease/dataease-migration/actions/workflows/operations-recovery.yml) 仅在选择 `dev` 手动运行时使用私有测试。它不推送镜像，PR 和发布工作流均不依赖它。

1. 在 `operations-regression` 环境仅允许 `dev` 分支。设置变量 `OPERATIONS_QA_REPOSITORY`（组织/私有仓库）、`OPERATIONS_QA_REVISION`（已审核的 40 位提交号）和只读密钥 `OPERATIONS_QA_READ`。
2. 在该私有提交的 `src/test/java/com/dataease/migration/operations/` 下提供 `app/OperationsRecoveryIT.java`、`exec/AutomationReadbackIT.java` 和 `app/ReleaseRecoveryIT.java`。用例需能在独立运行器上准备所需测试环境。
3. 运行 `python3 docker/release_preflight.py --recovery` 核对配置和文件，再手动执行工作流。核对摘要中的提交号和通过数量。选择其他分支会跳过任务，不能算回归通过。
