# DataEase 运维中心

管理 DataEase 实例的安装、升级、备份、还原和巡检，支持将 V2 迁入已有 V3，或在同一台服务器上新建 V3 后迁入。

[使用手册](docs/index.md) · [安装与同机另装](docs/install-dataease.md) · [V2 迁移到 V3](docs/migration.md) · [升级与回退](docs/upgrade.md) · [备份](docs/backups.md) · [还原](docs/restore.md) · [故障排查](docs/troubleshooting.md)

## Docker 部署

Linux 服务器推荐使用 **Docker Compose**。按管理范围选一份配置，保存为部署目录下的 `docker-compose.yml`。已验证 Compose v2.40.3，旧版 Python `docker-compose` v1 不适用。

| 管理范围 | 配置文件 | 运行方式 |
| --- | --- | --- |
| 本机和远程服务器 | [默认配置](docker-compose.yml) | 单容器，内置本机执行组件，本机无需 SSH，远程使用 SSH |
| 仅远程服务器 | [纯远程配置](docker-compose.remote.yml) | 单容器，仅运行 Java 服务，通过 SSH 管理，不挂载宿主机 Docker 套接字和安装目录 |

Compose 默认监听 `0.0.0.0:8080`。**公网部署请先限制管理端口的访问来源，并通过 HTTPS 反向代理访问。** 在部署目录启动服务。

```bash
docker compose config --images
docker compose up -d
```

第一条命令显示实际使用的镜像。若启动时提示 `manifest unknown`，请核对镜像地址和标签。目标版本尚未发布时，可[从源码构建](#从源码运行)。升级已有环境前，请先[确认新镜像可用并备份数据卷](docs/installation.md)。

默认访问地址为 `http://服务器IP:8080`。两份配置的服务名均为 `migration`，默认容器名为 `dataease-migration`。首次远程访问时，在运维中心服务器的**任意目录**执行以下命令，将一次性初始化码填回页面，设置 `admin` 密码（8–256 个字符）。

```bash
docker exec dataease-migration setup-code
```

已有数据卷沿用原账号密码。自定义容器名、HTTPS 代理、数据卷和升级步骤见[部署与初始化](docs/installation.md)。更新时请保留原项目名和数据卷，勿执行 `docker compose down -v`。

## 开始使用

- **新服务器**。默认配置已纳管本机。远程机器先[添加服务器](docs/instances.md)，再[上传或下载离线包](docs/packages.md)，选择安装版本。
- **已有 DataEase**。接入实例，核对服务和数据库，创建[整体备份](docs/backups.md)。支持[离线升级](docs/upgrade.md)、[异机重建](docs/restore.md)、[插件安装](docs/plugins.md)和[定时巡检](docs/health.md)。
- **V2 迁移到 V3**。源版本需为 V2.10.26 或以上的 V2，自动迁移适用于受支持的单机 Docker Compose + MySQL 部署。平台核验两端保护备份后覆盖目标。切换业务前核对授权、权限和数据，按需[恢复自动任务](docs/automation.md)。

在运维中心右上角或操作向导中点击**离线帮助**，可搜索当前版本手册。文档和截图随应用发布，阅读时无需访问 GitHub。

![DataEase 运维中心登录后的运维概览](images/operations-overview.png)

## 仅使用 Docker 管理远程服务器

无需 Compose 时可用以下命令。请确认容器名和端口空闲，此示例使用独立数据卷。

```bash
docker run -d --name dataease-migration \
  -p 8080:8080 \
  -e OPERATIONS_LOCAL_HOST=false \
  -e OPERATIONS_ADMIN_PASSWORD \
  -e OPERATIONS_ALLOWED_ORIGINS \
  -e OPERATIONS_DOWNLOAD_PRIVATE_ORIGINS \
  -v dataease-migration-data:/opt/apps/data/operations \
  registry.cn-qingdao.aliyuncs.com/dataease/dataease-migration:v1.2
```

应用启动和调度保护默认等待 240 秒。大库或启动较慢时，可设置 `OPERATIONS_STARTUP_TIMEOUT_SECONDS=600`（30 至 3600 秒），然后重新创建运维中心容器。

## 从源码运行

首次部署可在 Linux 源码根目录构建并启动本地镜像。更新已有部署时，请用新标签构建镜像，再回到原部署目录按[更新步骤](docs/installation.md)操作，保留旧镜像供回退。

```bash
docker build -t dataease-migration:local .
export OPERATIONS_IMAGE=dataease-migration:local
docker compose up -d --pull never migration
```

若要在新终端继续使用本地镜像，请在部署目录的 `.env` 中设置 `OPERATIONS_IMAGE=dataease-migration:local`。

直接运行 JAR 需要 JDK 17 或以上。自行构建还需要 Maven、Node.js 22.12 或以上和 npm。

```bash
mvn -B -ntp clean package
java -jar target/dataease-migration-1.2.jar
```

在包含 `plugins/` 的目录运行 JAR，或用 `MIGRATION_PLUGINS_DIRECTORY` 指定插件目录。Docker 和 JAR 均通过内置 JDBC 驱动迁移 MySQL。

手册源文件在 [docs/](docs/index.md)。修改 Markdown 或截图后，前端构建会自动生成 `/help.html`，Maven 发行 ZIP 同时保留 Markdown 和原图。

维护者更新版本时，修改 `pom.xml` 的项目版本，再执行 `python3 docker/version.py --sync` 同步镜像、Compose 和文档。去掉 `--sync` 可仅检查一致性。

发布正式镜像时，在 [build-and-push](https://github.com/dataease/dataease-migration/actions/workflows/build-and-push.yml) 选择 `dev` 分支、`v<版本>` 标签和 AMD64、ARM64 双架构。核对回归和实机验收结果后勾选 `releaseConfirmed`。独立恢复回归可按需运行，详见[镜像发布说明](https://github.com/dataease/dataease-migration/blob/dev/.github/RELEASE.md)。
