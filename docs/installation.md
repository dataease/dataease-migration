# 部署与初始化

## 1. 选择部署方式

在 Linux 上准备 Docker 和 Compose V2。将选中的配置单独保存为部署目录下的 `docker-compose.yml`，两份配置任选其一。

| 需要管理的服务器 | 仓库中的文件 | 容器如何访问服务器 |
| --- | --- | --- |
| 本机及远程 | `docker-compose.yml` | 使用宿主机网络，挂载 Docker 套接字和安装目录。本机无需 SSH。 |
| 仅远程 | `docker-compose.remote.yml` | 通过 SSH 管理。只挂载运维数据卷，映射管理端口。 |

默认监听 `0.0.0.0:8080`。先限制管理端口的访问来源。公网访问建议使用 HTTPS 反向代理。仅需远程管理时，优先选第二份配置。

## 2. 启动服务

在部署目录执行以下命令，确认 `migration` 服务处于运行状态。

```bash
docker compose config --images
docker compose up -d
docker compose ps
```

若提示 `manifest unknown`，先核对第一条命令输出的镜像地址和标签。目标版本尚未发布时，可在源码根目录执行 `docker build -t dataease-migration:local .`。回到部署目录，在 `.env` 中设置 `OPERATIONS_IMAGE=dataease-migration:local`，再执行 `docker compose up -d --pull never migration`。

浏览器打开 `http://服务器IP:8080`，将服务器 IP 和端口换成实际值。若保留了纯远程配置的原文件名，命令改为 `docker compose -f docker-compose.remote.yml up -d`，后续 Compose 命令也需带上相同的 `-f` 参数。

## 3. 初始化 admin

1. 如果页面要求一次性初始化码，登录运维中心所在服务器，在任意目录执行 `docker exec dataease-migration setup-code`。
2. 将输出填到**一次性初始化码**，设置 8–256 个字符的密码，点击**设置并登录**。
3. 进入运维概览后，根据服务器上是否已经安装 DataEase，选择[添加服务器或接入已有实例](instances.md)。

![远程首次访问时的初始化表单](images/setup.png)

- 容器名有变动时，展开**如何获取初始化码？**，或在部署目录执行 `docker compose exec migration setup-code`。
- 本机直连若未要求初始化码，直接设置密码。初始化前重启过容器，请刷新页面并重新取码。
- 首次启动前已指定 `OPERATIONS_ADMIN_PASSWORD` 时，直接使用该密码登录。已有数据卷沿用原密码，初始化码不能用于重置密码。

## 常用配置

在部署目录的 `.env` 文件中按需设置。修改后，等任务结束，执行 `docker compose up -d migration`。

| 变量 | 用途 |
| --- | --- |
| `OPERATIONS_HOST_ADDRESS` | 默认 `0.0.0.0`。仅本机访问设为 `127.0.0.1`，也可指定内网 IP |
| `OPERATIONS_IMAGE` | 覆盖 Compose 文件中的镜像地址。升级时核对是否仍指向旧版本 |
| `OPERATIONS_HOST_PORT` | 修改运维中心端口，默认 8080 |
| `OPERATIONS_CONTAINER_NAME` | 修改容器名，默认 `dataease-migration` |
| `OPERATIONS_ALLOWED_ORIGINS` | 反向代理的实际访问来源，如 `https://ops.example.com`。代理保留原始 Host 并传递 `X-Forwarded-For` |
| `OPERATIONS_LOCAL_V2_DIR`、`OPERATIONS_LOCAL_V3_DIR` | 本机安装目录，默认 `/opt/dataease2.0`、`/opt/dataease3.0`。已有安装请填写真实路径，两个目录不能重叠 |
| `OPERATIONS_DOWNLOAD_PRIVATE_ORIGINS` | 允许访问的内网[下载源](packages.md) |

默认配置的本机执行组件与 Java 服务在同一容器中。请为 Java 保留 UID/GID `61537`，宿主机文件系统需支持 POSIX ACL。仅使用可信镜像。

## 更新运维中心或切换模式

**先核对监听地址。** 部分旧版仅监听本机。当前两份模板默认监听所有 IPv4 地址。若原来只通过本机或反向代理访问，替换配置前在部署目录的 `.env` 中明确保留原绑定，例如

```dotenv
OPERATIONS_HOST_ADDRESS=127.0.0.1
OPERATIONS_HOST_PORT=8080
```

在**任务中心**等运行中的任务结束。如果 DataEase 升级涉及 MySQL 或 APISIX，且仍待核查、验收或回退，请保留两版离线包和升级前整体备份，先在原运维中心[完成核验或回退](upgrade.md)。

记录原部署目录、项目名、模式、端口和实际数据卷名。操作原部署时，沿用原来的 `-p`、`-f` 和 `--env-file` 参数。保留原镜像供回退，本地构建时请为新镜像使用不同的标签。

1. **停服前先准备好新镜像**。在新配置目录设置好需要的 `OPERATIONS_IMAGE` 覆盖值，执行 `docker compose config --images` 核对目标版本。使用仓库镜像时执行 `docker compose pull migration`。本地构建时执行 `docker image inspect --format '{{.Id}}' "$(docker compose config --images)"` 确认镜像存在。若镜像不可用，保持原服务运行。
2. 用原配置执行 `docker compose stop`，备份整个运维数据卷、Compose 文件和 `.env`。从旧双容器升级或切换模式时，再用原配置执行 `docker compose down`。**不要加 `-v`，它会删除数据卷。**
3. 在原目录替换配置，保留项目名、卷名和本机安装目录。若设置了 `OPERATIONS_IMAGE`，同步更新它。执行 `docker compose config --quiet` 检查语法，再用 `docker compose config --images` 核对镜像与第一步一致。
4. 执行 `docker compose up -d --pull never`。用 `docker compose ps` 核对状态，在服务器用 `ss -lnt` 核对实际监听地址和端口。用原账号登录，核对实例、备份、软件包和计划。
5. 如需回退，停止新服务，保留当前卷副本，再使用原配置、原镜像和升级前的卷备份恢复。不要用旧程序直接写入升级后的数据卷。

纯远程模式会暂停本机计划，切回默认模式后恢复。若实例曾在原位置重装，请检查旧备份和巡检计划，按需[核对目标后启用](backups.md)。

## 直接运行 JAR

使用 JDK 17 或以上，在含 `plugins/` 的发行目录执行 `java -jar dataease-migration-1.2.jar`。如单独存放插件，用 `MIGRATION_PLUGINS_DIRECTORY` 指定目录。Docker 和 JAR 均通过内置 JDBC 驱动迁移 MySQL。

首次远程访问时，在启动 JAR 的工作目录执行 `cat data/operations/setup-code`。若配置了 `OPERATIONS_DATA_DIRECTORY`，读取该目录中的 `setup-code`。
