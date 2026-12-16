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

通过服务器 IP 或域名打开运维中心。首次远程访问时，在服务器部署目录执行以下命令，复制一次性初始化码，在页面设置 `admin` 密码（8–256 个字符）。

```bash
docker compose exec migration setup-code
```

- 本机直连 [localhost](http://localhost:8080) 可直接设置密码。初始化成功后，初始化码立即失效。初始化前重启服务会生成新码。
- 首次启动前已设置 `OPERATIONS_ADMIN_PASSWORD` 时，直接使用该密码登录。已有数据卷沿用原密码。

默认配置会自动纳管本机。已有部署在「实例管理」点「接入」，选择或输入安装目录，默认是 `/opt/dataease2.0` 和 `/opt/dataease3.0`。

本机使用其他目录时，在运维中心的 `.env` 中将 `OPERATIONS_LOCAL_V2_DIR` 或 `OPERATIONS_LOCAL_V3_DIR` 设为实际安装目录（如 `/data/dataease2.0`），再执行 `docker compose up -d` 更新挂载。两个目录应彼此独立。通过 SSH 接入时可直接输入远程目录。

**从双容器升级或切换模式**时，等运维任务结束，用原配置执行 `docker compose down`，不要加 `-v`。在原目录替换配置，保持项目名不变，执行 `docker compose pull` 和 `docker compose up -d`。首次启动自动调整旧运维数据卷的文件归属，保留账号、备份和软件包。纯远程模式保留本机记录与计划，切回默认配置后恢复显示和执行。

仅管理远程服务器时，也可以直接使用 Docker。

```bash
docker run -d --name dataease-migration \
  -p 8080:8080 \
  -e OPERATIONS_LOCAL_HOST=false \
  -e OPERATIONS_ADMIN_PASSWORD \
  -e OPERATIONS_ALLOWED_ORIGINS \
  -v dataease-migration-data:/opt/apps/data/operations \
  registry.cn-qingdao.aliyuncs.com/dataease/dataease-migration:v1.1
```

单独运行的容器启动后，可用 `docker exec dataease-migration setup-code` 获取初始化码。

- 在 Compose 的 `.env` 中设置 `OPERATIONS_HOST_ADDRESS=127.0.0.1` 可限制为本机访问，也可指定服务器内网 IP。用 `OPERATIONS_HOST_PORT` 修改端口。
- 使用 HTTPS 反向代理时保留原始 Host，传递 `X-Forwarded-For`，将 `OPERATIONS_ALLOWED_ORIGINS` 设为实际访问来源，例如 `https://ops.example.com`。
- SQLite、加密凭据、备份和软件包保存在 Docker 数据卷中。Compose 使用 `operations-data` 卷，`docker compose down` 保留数据，`down -v` 会删除数据卷。
- 默认配置中，`migration` 使用宿主机网络。Go 主进程管理 Java 服务，并通过容器内的 Unix 套接字处理本机请求。只有主进程可直接访问宿主机 Docker 套接字和管理全局 `dectl`。用 `docker compose logs migration` 查看两者的日志。
- Java 使用专用 UID/GID `61537`。请为它保留该编号。本机安装目录权限不足时，执行组件通过 Linux POSIX ACL 授权，保留原文件属主。宿主机需支持相应权限，请仅使用可信镜像。
- 系统没有可用的机器标识或硬件 UUID 时，首次登记会自动保存专用主机标识。请保留宿主机的 `/opt/dataease-operations` 目录，不要复制到其他服务器。

## 主要功能

- **实例管理**。「添加服务器」登记空服务器，「接入已有实例」纳管已部署的 DataEase。同机迁移验收后，默认显示 V3，可从详情查看原 V2。卸载全部实例后保留一条服务器登记，可重新安装或还原。
  新安装时可选择核验通过后自动开放（开发、测试默认）或保持隔离（生产、预发布默认）。隔离实例可稍后在实例管理中开放业务访问。
- **备份与还原**。支持数据、资源和整体备份，可定时备份。符合条件的整体备份可用于异机重建，外部业务数据库需单独备份。
- **健康检查与任务**。检查应用、数据库和磁盘，在任务中心查看各阶段的进度、日志和结果。
- **平台运行日志**。预检未通过时可直接打开对应日志。管理员菜单可查看服务启停、接口错误和后台任务异常。日志随 SQLite 数据卷持久化，保留最近 14 天、最多 10,000 条，可按级别或诊断编号查询。
- **软件包管理**。上传离线包、通过直链下载软件包，或从应用市场获取插件。校验入库后可重复使用。

![DataEase 运维中心登录后的运维概览](images/operations-overview.png)

## V2 迁移到 V3

迁移源要求 **V2.10.26 及以上的 V2**。自动迁移适用于受支持的单机 Docker Compose + MySQL 部署。

1. 选择 V2 和目标 V3。同机新建 V3 需使用内置 MySQL 的企业版 V2、匹配架构的 V3 企业版离线包，以及独立目录、数据库和业务端口。
2. 迁移前选择验收后开放访问（开发、测试默认）或保持隔离（生产、预发布默认）。确认目标后，平台预检查并校验两端保护备份，再覆盖目标库和迁移范围内的资源。
3. V3 先隔离核验。企业版需单独核对 V3 授权，V2 授权可能不适用。业务验收后执行所选策略，同步、定时报告和告警保持暂停，开放后可按需恢复。

同机迁移时，验收前保留原 `dectl`。新建或复用运维中心为该 V2 创建的同机 V3，验收通过后全局 `dectl` 自动指向 V3，可用 `dectl version` 确认。跨服务器迁移保留源机命令。

## 从源码运行

只安装 Docker 时，可在源码根目录执行 `docker build -t dataease-migration:v1.1 .`，设置 `OPERATIONS_IMAGE=dataease-migration:v1.1` 后用 Compose 启动。

直接运行 JAR 需要 JDK 17 或以上。自行构建还需要 Maven、Node.js 22.12 或以上和 npm。

```bash
mvn -B -ntp clean package
java -jar target/dataease-migration-1.1.jar
```

首次远程访问 JAR 时，初始化码位于运维数据目录的 `setup-code` 文件中，默认用 `cat data/operations/setup-code` 查看。也可预设 `OPERATIONS_ADMIN_PASSWORD`。

Maven 发行 ZIP 同时包含 JAR 和迁移插件。运行 JAR 时以包含 `plugins/` 的目录为工作目录，或用 `MIGRATION_PLUGINS_DIRECTORY` 指定插件目录。Docker 和 JAR 均通过内置 JDBC 驱动迁移 MySQL。
