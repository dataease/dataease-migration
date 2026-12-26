package com.dataease.migration.operations.app;

import java.util.*;

/** Remediation is attached to known checks; it never changes a check result or grants execution. */
final class CheckGuidance {
    private CheckGuidance() {}

    private static String code(Map<String, Object> row) {
        if (row.get("code") instanceof String id && !id.isBlank()) return id;
        String title = String.valueOf(row.get("title"));
        if (title.matches("目标端口 [0-9]+")) return "target-port";
        return switch (title) {
            case "升级磁盘空间" -> "upgrade-space";
            case "原厂部署与回退条件" -> "rollback";
            case "同机迁移条件" -> "same-host";
            case "实例安装状态" -> "not-installed";
            case "恢复介质" -> "restore-media";
            case "插件安装条件", "企业版插件兼容性" -> "plugin";
            case "已有DataEase部署" -> "single-host";
            case "目录权限与可用空间" -> "target-disk";
            case "备份范围" -> "backup-scope";
            case "源 V2 的 Excel 已导入数据" -> "source-excel";
            case "源 V2 同步执行状态" -> "source-sync";
            default -> "";
        };
    }

    // Only log known conditions or capacity numbers. A remote error may include secrets or private paths.
    static String retained(Map<String, Object> row) {
        String id = code(row);
        String detail = String.valueOf(row.get("detail"));
        if (Set.of("target-disk", "upgrade-space").contains(id)) {
            var capacity = java.util.regex.Pattern.compile("需 [0-9]+ MiB，可用 [0-9]+ MiB，还差 [0-9]+ MiB").matcher(detail);
            if (capacity.find()) return capacity.group();
            var legacy = java.util.regex.Pattern.compile("可用 [0-9]{1,9}(?:[.][0-9]{1,3})? GiB，至少需要 [0-9]{1,9} GiB").matcher(detail);
            if (legacy.find()) return legacy.group();
            if (detail.contains("不可写")) return "安装目录不可写或上级目录不存在";
        }
        return switch (id) {
            case "not-installed" -> "尚未安装 DataEase，请先安装或从整体备份还原";
            case "target-port" -> detail.contains("重复") ? "部署端口重复" : "目标端口已被占用";
            case "target-directory" -> "目标目录已有内容";
            case "single-host" -> detail.startsWith("除所选 V2 外") ? "除源 V2 外还存在其他部署" : "已识别现有部署";
            case "target-architecture" -> {
                var arch = java.util.regex.Pattern.compile("服务器架构为 (x86_64|ARM64)，所选架构为 (x86_64|ARM64)\\b").matcher(detail);
                yield arch.find() ? arch.group() : "架构不匹配";
            }
            case "same-host" -> detail.contains("外部数据库") || detail.contains("未识别到内置 MySQL")
                    ? "源端未满足内置 MySQL 条件，请核对数据库部署方式"
                    : detail.contains("未识别为原厂单机企业版") ? "源端未识别为原厂单机企业版" : "请核对源端、安装目录和 V3 原厂包";
            case "backup-scope" -> "无法覆盖所选范围，请先核对引擎、数据库及节点";
            case "rollback" -> "当前部署与回退介质校验未通过";
            default -> "";
        };
    }

    static Map<String, Object> apply(Map<String, Object> row) {
        if (Set.of("passed", "通过", "正常").contains(String.valueOf(row.get("status")))) return row;
        String title = String.valueOf(row.get("title"));
        String id = code(row);
        if (!id.isEmpty()) {
            row = new LinkedHashMap<>(row);
            row.put("code", id);
        }
        if (row.containsKey("remediation")) return row;
        String[] guidance = switch (id) {
            case "target-architecture" -> new String[] {"media", "", "核对架构与离线包", "请核对服务器实际架构，并选择匹配的离线包。"};
            case "target-port" -> new String[] {"port", "", "修改端口", "为当前服务选择未占用的端口，保留已有服务。"};
            case "single-host" -> new String[] {"target", "", "核对目标", "已安装的环境请先接入。安装新环境请选择空服务器。"};
            case "target-directory" -> new String[] {"configure", "", "核对安装路径", "请使用独立的空目录，不要删除原部署。"};
            case "same-host" -> new String[] {"target", "", "核对迁移方式", "核对源端内置 MySQL、独立安装目录和同版本类型的 V3 离线包。外部 MySQL 暂不支持自动迁移。"};
            case "rollback" -> new String[] {"media", "", "核对回退包", "确认当前部署归属及原版本、架构与 SHA-256。无需删除其他文件。"};
            case "restore-media" -> new String[] {"target", "", "核对恢复点", "确认整体备份已校验，版本、架构与目标一致。"};
            case "plugin" -> pluginGuidance(title, String.valueOf(row.get("detail")));
            case "source-sync" -> new String[] {"manual", "", "", "请在 V2 的同步管理中核实任务已结束，再重新检查。"};
            case "source-excel" -> new String[] {"manual", "", "", "请在 V2 预览对应工作表，核实已导入的引擎表和数据。"};
            default -> null;
        };
        if (guidance == null) guidance =
                switch (title) {
                    case "源环境连接", "源环境识别", "源环境安装文件" ->
                            new String[] {
                                "connection", "source", "维护源端连接", "核对源实例的服务器、安装目录及数据库认证，再重新检查。"
                            };
                    case "目标连接", "目标环境识别", "目标环境安装文件", "元数据库连接" ->
                            new String[] {
                                "connection",
                                "target",
                                "维护目标连接",
                                "核对目标服务器和数据库连接。已接入实例可更新保存的认证，未接入目标需返回配置页修改。"
                            };
                    case "源端备份覆盖" ->
                            new String[] {
                                "environment",
                                "source",
                                "检查源端环境组成",
                                "在实例详情核对实际引擎与部署。平台须能从源端保护备份恢复当前环境。"
                            };
                    case "目标保护覆盖" ->
                            new String[] {
                                "environment",
                                "target",
                                "检查目标环境组成",
                                "核对目标数据库、引擎及部署。覆盖目标前需有平台可自动还原的整体保护备份。"
                            };
                    case "离线包入库状态", "离线介质兼容性", "安装与自动任务保护" ->
                            new String[] {
                                "media",
                                "",
                                "重新选择离线包",
                                "请选择与用途、版本和服务器架构匹配且支持自动部署的离线包。"
                            };
                    case "外部 MySQL 连接、权限与空库" -> new String[] {
                        "media", "", "修改数据库连接", "请核对地址和授权，使用专供本实例的 utf8mb4 空库。"
                    };
                    case "离线包与目标配置" ->
                            new String[] {
                                "media", "", "核对离线包与安装配置",
                                "按上面的阻断原因调整离线包或目标配置，再运行预检查。"
                            };
                    case "目标主机检查" -> new String[] {
                        "target", "", "核对目标服务器", "若已在平台外卸载 DataEase，请先核实原实例已移除，再清理旧登记。"
                    };
                    case "迁移兼容性", "恢复点与目标兼容性", "未接入目标去重", "演练目标检查", "原服务器状态" ->
                            new String[] {
                                "target",
                                "",
                                "核对操作目标",
                                "核对目标类型、版本及独立数据库。恢复演练不能覆盖备份来源实例，迁移也不能覆盖源端自身。"
                            };
                    case "目标身份", "新目标运行环境", "目标主机身份" ->
                            new String[] {
                                "configure", "", "修改目标配置", "核对服务器地址、连接方式和安装目录；目标需满足受支持的单机部署条件。"
                            };
                    case "数据库自动任务", "数据库自动任务暂停" ->
                            new String[] {
                                "manual", "", "", "请由数据库管理员停用启用中的 MySQL 事件，并确认任务已经结束，再重新检查。"
                            };
                    case "Excel / CSV 引擎查询" ->
                            new String[] {
                                "manual", "", "", "请查看本阶段日志，核对 V3 数据引擎的数据库连接、读权限和对应数据表，再重新核验。"
                            };
                    case "单机部署与自动任务保护", "自动任务强制暂停", "单机部署结构" ->
                            new String[] {
                                "manual", "", "", "请核对 Compose 服务清单和应用启动日志，确认自动任务保护组件已加载后再核验。"
                            };
                    case "目录权限与可用空间", "磁盘与资源目录" ->
                            new String[] {
                                "manual", "", "", "核对安装目录的读取权限和实际可用空间。清理前确认文件用途，避免删除数据库卷或保护备份。"
                            };
                    case "升级磁盘空间" -> new String[] {"manual", "", "",
                        "按检查结果补足对应磁盘空间。升级与回退都需要保留当前版本镜像。"};
                    default -> null;
                };
        if (guidance != null) {
            Map<String, Object> copy = new LinkedHashMap<>(row);
            copy.put(
                    "remediation",
                    Map.of(
                            "type",
                            guidance[0],
                            "endpoint",
                            guidance[1],
                            "label",
                            guidance[2],
                            "hint",
                            guidance[3]));
            return copy;
        }
        return row;
    }

    private static String[] pluginGuidance(String title, String detail) {
        if ("插件安装条件".equals(title)) {
            if (detail.contains("登录协议"))
                return new String[] {"manual", "", "", "在实例详情的连接设置中重新识别 DataEase 版本。"};
            if (detail.contains("公钥") || detail.contains("API 前缀"))
                return new String[] {"configure", "", "核对 API 前缀", "请确认 API 前缀包含实际部署路径。"};
            if (detail.contains("账号或密码错误") || detail.contains("admin 密码"))
                return new String[] {"configure", "", "核对登录信息", "请使用目标 DataEase 的 admin 密码。"};
            if (detail.contains("登录") || detail.contains("admin 账号")) return null;
            if (detail.contains("授权"))
                return new String[] {"manual", "", "", "在目标 DataEase 更新企业授权后重试。"};
            if (detail.contains("已在目标登记") || detail.contains("该插件已安装") || detail.contains("插件模块已存在"))
                return new String[] {"manual", "", "", "运维中心仅支持首次安装。请在目标 DataEase 的插件管理中更新已有插件。"};
            if (detail.contains("空间") || detail.contains("目录"))
                return new String[] {"manual", "", "", "请检查目标插件目录的权限与可用空间。"};
        }
        return new String[] {"media", "", "核对软件包", "请核对插件声明支持的 DataEase 版本范围。"};
    }
}
