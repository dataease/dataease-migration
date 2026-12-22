# DataEase 运维中心

管理 DataEase 实例的安装、升级、备份、还原和巡检，支持将 V2 迁入已有 V3，或在同一台服务器上新建 V3 后迁入。

## Docker 部署

Linux 服务器推荐使用 **Docker Compose**。按管理范围选一份配置，保存为部署目录下的 `docker-compose.yml`。已验证 Compose v2.40.3，旧版 Python `docker-compose` v1 不适用。

| 管理范围 | 配置文件 | 运行方式 |
| --- | --- | --- |
| 本机和远程服务器 | [默认配置](docker-compose.yml) | 单容器，内置本机执行组件，本机无需 SSH，远程使用 SSH |
| 仅远程服务器 | [纯远程配置](docker-compose.remote.yml) | 单容器，仅运行 Java 服务，通过 SSH 管理，不挂载宿主机 Docker 套接字和安装目录 |

Compose 默认监听 `0.0.0.0:8080`。**公网部署请先限制管理端口的访问来源，并通过 HTTPS 反向代理访问。** 在部署目录启动服务。

```bash
docker compose up -d
```

默认访问地址为 `http://服务器IP:8080`。首次远程访问时，展开「如何获取初始化码？」，复制页面上的取码命令，用有 Docker 权限的账号在运维中心服务器的**任意目录**执行。将输出的一次性初始化码填回页面，设置 `admin` 密码（8–256 个字符）。

Compose 和单独运行的 Docker 容器都可用以下命令列出容器名及对应的取码命令。若有多个运维中心，只执行目标容器名右侧的命令。

```bash
docker ps --filter label=io.dataease.migration --format '{{.Names}}  docker exec {{.ID}} setup-code'
```

- 直连 [localhost](http://localhost:8080) 且服务端识别为本机时可直接设置密码。端口转发或代理场景下，按页面提示取码。初始化成功后码立即失效，初始化前若重启或重建容器，请刷新页面并重新取码。
- 首次启动前已设置 `OPERATIONS_ADMIN_PASSWORD` 时，直接使用该密码登录。已有数据卷沿用原密码。

默认配置会自动纳管本机。已安装 DataEase 时，在「实例管理」点击「接入已有实例」或本机行的「接入」，选择或输入安装目录，默认是 `/opt/dataease2.0` 和 `/opt/dataease3.0`。

**后续 Compose 命令都在运维中心原部署目录执行**。自定义过项目名、配置文件或环境文件时，沿用原来的 `-p`、`-f`、`--env-file` 参数，以免启动另一套服务。

- 本机自定义目录，在该目录的 `.env` 中设置 `OPERATIONS_LOCAL_V2_DIR=/data/dataease2.0` 或对应的 `OPERATIONS_LOCAL_V3_DIR`，替换为真实安装路径。两者不能重叠。通过 SSH 接入可直接输入远程路径。
- 从可信内网仓库下载，在同一文件中设置 `OPERATIONS_DOWNLOAD_PRIVATE_ORIGINS=https://repo.example.com:8443`。替换为实际协议、主机和端口，不含路径、凭据或查询串。多个来源用英文逗号分隔。默认不允许内网下载，也可直接上传文件。
- 在「软件包管理 → 下载任务 → 下载设置」调整同时下载数（1–8，默认 4）和离线包同时校验数（1–4，默认 2）。保存后立即生效，重启保留。插件包单独逐个校验。可用 `OPERATIONS_DOWNLOAD_CONCURRENCY` 和 `OPERATIONS_VERIFY_CONCURRENCY` 设置部署默认值。
- 服务重启后自动继续中断的下载和校验。下载源不支持续传时重新下载，手动暂停的任务保持暂停。记录超过 200 条时优先清理最早的已完成和已取消记录，保留软件包和未完成任务。
- 修改配置后，等运维任务结束，执行 `docker compose up -d migration`，刷新页面。查看日志用 `docker compose logs --tail 100 migration`。

**从双容器升级或切换模式**时，等运维任务结束，用原配置执行 `docker compose down`，不要加 `-v`。在原目录替换配置，保持项目名不变，执行 `docker compose pull` 和 `docker compose up -d`。首次启动自动调整旧运维数据卷的文件归属，保留账号、备份和软件包。纯远程模式保留本机记录与计划，切回默认配置后恢复显示和执行。

仅管理远程服务器时，也可在新环境中单独运行 Docker。下例使用独立数据卷，容器名和端口需空闲。

```bash
docker run -d --name dataease-migration \
  -p 8080:8080 \
  -e OPERATIONS_LOCAL_HOST=false \
  -e OPERATIONS_ADMIN_PASSWORD \
  -e OPERATIONS_ALLOWED_ORIGINS \
  -e OPERATIONS_DOWNLOAD_PRIVATE_ORIGINS \
  -v dataease-migration-data:/opt/apps/data/operations \
  registry.cn-qingdao.aliyuncs.com/dataease/dataease-migration:v1.1
```

- 在 Compose 的 `.env` 中设置 `OPERATIONS_HOST_ADDRESS=127.0.0.1` 可限制为本机访问，也可指定服务器内网 IP。用 `OPERATIONS_HOST_PORT` 修改端口。
- 使用 HTTPS 反向代理时保留原始 Host，传递 `X-Forwarded-For`，将 `OPERATIONS_ALLOWED_ORIGINS` 设为实际访问来源，例如 `https://ops.example.com`。
- SQLite、加密凭据、备份和软件包保存在 Docker 数据卷中。Compose 使用 `operations-data` 卷，`docker compose down` 保留数据，`down -v` 会删除数据卷。
- 默认配置中，`migration` 使用宿主机网络。Go 主进程管理 Java 服务，并通过容器内的 Unix 套接字处理本机请求。只有主进程可直接访问宿主机 Docker 套接字和管理全局 `dectl`。
- Java 使用专用 UID/GID `61537`。请为它保留该编号。本机安装目录权限不足时，执行组件通过 Linux POSIX ACL 授权，保留原文件属主。宿主机需支持相应权限，请仅使用可信镜像。
- 系统没有可用的机器标识或硬件 UUID 时，首次登记会自动保存专用主机标识。请保留宿主机的 `/opt/dataease-operations` 目录，不要复制到其他服务器。

## 主要功能

- **实例管理**。「添加服务器」登记空服务器，「接入已有实例」纳管已部署的 DataEase。同机迁移完成后，默认显示 V3，可从详情查看原 V2。卸载全部实例后保留一条服务器登记，可重新安装或还原。
  服务启动时按原厂或目标实例的 Compose 配置发布端口。安装、迁移、升级和还原前，请先用安全组、防火墙或负载均衡限制业务流量，并保留运维中心的连接。恢复演练请使用网络受限的独立环境。
  V2、V3 使用原厂离线包全新安装时也可选外部 MySQL 8.x。请提前准备独立的 utf8mb4 空库，授权运维中心和目标应用连接。卸载实例会保留外部库。
- **离线升级**。保留当前版和目标版的离线包。平台先检查磁盘空间并做整体备份。企业版 V3.2.1 升至 V3.3.1 时同步升级 APISIX、应用、同步执行器和 JDBC 驱动。切换失败且确认操作已结束后，平台自动回退并核验。
  若任务显示「状态待确认」，先核对并结束本任务遗留的进程和 SQL，确认应用已停止，再到任务详情点击「核查执行状态」。核查不会续跑升级。若提示目标已变更，使用该任务的「还原目标保护备份」。
- **备份与还原**。支持定时备份。备份详情分别显示文件校验、可用还原方式、实际还原和演练记录。企业版异机重建需要停写后的整体备份、匹配的离线包和另一台空服务器。标记为「版本不一致」的备份不能还原，请改用升级前的保护备份。外部业务数据库需单独备份。
- **软件包管理**。查看数据盘可用空间、离线包、插件包和下载临时文件的占用。点击「清理空间」选择未引用的包，确认后删除原包和解压文件。展开「保留的文件」查看占用原因。
- **运维概览**。查看运维中心运行状态、数据盘和内存使用量，点击近一小时错误数查看日志。容器有内存限额时显示容器内存，否则显示 JVM 堆内存。
- **健康检查与任务**。检查应用、数据库和磁盘，在任务中心查看各阶段的进度、日志和结果。
- **平台运行日志**。在管理员菜单实时查看后台控制台，按级别、来源、任务或诊断编号查找，展开异常堆栈。底部可临时调整平台业务日志级别（TRACE 至 ERROR），重启后恢复配置。日志脱敏后随 SQLite 数据卷保留 14 天，最多 20,000 条控制台日志和 10,000 条关键事件。启动失败时用 `docker compose logs --tail 100 migration` 查看容器输出。
- **软件包管理**。上传离线包、通过直链下载软件包，或从应用市场获取插件。插件校验入库后，点击「安装到实例」选择目标，也可从实例详情点击「安装插件」。

![DataEase 运维中心登录后的运维概览](images/operations-overview.png)

## V2 迁移到 V3

迁移源要求 **V2.10.26 及以上的 V2**。自动迁移适用于受支持的单机 Docker Compose + MySQL 部署。

1. 选择 V2 和目标 V3。同机新建 V3 需使用内置 MySQL 的企业版 V2、匹配架构的 V3 企业版离线包，以及独立目录、数据库和业务端口。
2. 确认迁移目标。平台会校验两端保护备份，再覆盖目标数据库和迁移范围内的资源。
3. V3 按目标 Compose 配置启动，平台自动核验应用、数据库和调度状态。核验失败时可在任务详情查看原因，处理后点击「重新核验」。
4. 登录 V3 核对用户权限、仪表板和数据源。企业版还需确认 V3 授权。同步、定时报告和告警保持暂停，可在「管理自动任务」中按需恢复。恢复演练期间不能恢复自动任务。

同机新建或复用运维中心为该 V2 创建的 V3 时，迁移完成后全局 `dectl` 自动指向 V3。可用 `dectl version` 确认。跨服务器迁移保留源机命令。

## 从源码运行

在 Linux 源码根目录构建并启动本地镜像。在同一终端继续执行 Compose 命令，长期使用请将 `OPERATIONS_IMAGE=dataease-migration:local` 写入该项目的 `.env`。

```bash
docker build -t dataease-migration:local .
export OPERATIONS_IMAGE=dataease-migration:local
docker compose up -d --pull never migration
```

直接运行 JAR 需要 JDK 17 或以上。自行构建还需要 Maven、Node.js 22.12 或以上和 npm。

```bash
mvn -B -ntp clean package
java -jar target/dataease-migration-1.1.jar
```

首次远程访问 JAR 时，另开终端，进入启动 JAR 时的工作目录，执行 `cat data/operations/setup-code`。自定义了 `OPERATIONS_DATA_DIRECTORY` 时读取该目录下的 `setup-code`。也可在首次启动前预设 `OPERATIONS_ADMIN_PASSWORD`。

Maven 发行 ZIP 同时包含 JAR 和迁移插件。运行 JAR 时以包含 `plugins/` 的目录为工作目录，或用 `MIGRATION_PLUGINS_DIRECTORY` 指定插件目录。Docker 和 JAR 均通过内置 JDBC 驱动迁移 MySQL。
