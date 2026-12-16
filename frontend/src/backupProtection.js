export const date = (value) =>
  value ? new Date(value).toLocaleString("zh-CN", { hour12: false }) : "—";

export function canRebuildFromBackup(backup) {
  return backup?.status === "已校验" && backup.scope === "整体备份" && backup.dbType === "MySQL"
    && (!backup.restoreMode || backup.restoreMode === "original-enterprise" && backup.consistent === "pause");
}

export const backupInstanceId = (backup) => backup?.currentInstanceId ?? backup?.instanceId;

// Coverage describes the saved, verified recovery point; it does not infer off-site safety.
export function backupProtection(instance, backups) {
  if (instance.status === "未安装") return { protected: false, label: "—" };
  const verified = backups.filter(
    (backup) => backupInstanceId(backup) === instance.id && backup.status === "已校验",
  );
  const version = (value) => String(value || "").replace(/^v/i, "");
  const deployment = verified.filter((backup) => backup.currentInstanceDeployment !== false);
  const current = deployment.filter((backup) => !backup.beforeMigration);
  if (!current.length && deployment.length)
    return { protected: false, label: "迁移后暂无备份", detail: "请创建整体备份" };
  const compatible = current.filter(
    (backup) =>
      version(backup.version) === version(instance.version) &&
      backup.dbType === instance.dbType &&
      backup.arch === instance.arch,
  );
  const restorable = compatible.filter((backup) => backup.restoreMode !== "manual");
  const complete = restorable.find(
    (backup) => backup.scope === "整体备份" && backup.consistent === "pause",
  );
  if (complete)
    return { protected: true, label: "已校验整体备份", backup: complete };
  const whole = restorable.find((backup) => backup.scope === "整体备份");
  if (whole)
    return {
      protected: false,
      label:
        whole.consistent === "online"
          ? "仅在线整体备份"
          : "整体备份一致性待核对",
      backup: whole,
    };
  if (restorable.length)
    return {
      protected: false,
      label: restorable.every((backup) => backup.scope === "资源备份")
        ? "仅资源备份"
        : restorable.every((backup) => backup.scope === "数据备份")
          ? "仅数据备份"
          : "仅分项备份",
      backup: restorable[0],
    };
  if (compatible.length)
    return { protected: false, label: "仅有可导出归档", backup: compatible[0] };
  if (current.length) {
    const otherVersion = current.every((backup) => backup.version && version(backup.version) !== version(instance.version));
    return {
      protected: false,
      label: otherVersion ? "当前版本暂无备份" : "暂无匹配的备份",
      detail: otherVersion ? `最近备份版本 ${current[0].version}`
        : "请核对版本、数据库和架构",
    };
  }
  if (verified.length)
    return {
      protected: false,
      label: "当前部署暂无备份",
      detail: `另有 ${verified.length} 份历史备份`,
    };
  return { protected: false, label: "暂无已校验备份" };
}
