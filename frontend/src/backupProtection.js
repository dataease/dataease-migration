import { rehearsalTarget, VENDOR_ENTERPRISE_ADAPTER } from "./instanceEnvironment.js";

export const date = (value) =>
  value ? new Date(value).toLocaleString("zh-CN", { hour12: false }) : "—";

// A catalogue entry may be created long after the snapshot, especially on import.
export function backupTime(backup) {
  const time = backup?.recoveryPoint ||
    (backup?.restoreMode === "manual" && !backup.importedAt ? backup.createdAt : null);
  return typeof time === "string" && Number.isFinite(Date.parse(time)) ? date(time) : "未记录";
}

export const ambiguousRecoveryHint = "同一故障部署匹配到多个实例。请核对主机、安装目录和数据库，移除重复登记后再还原。";

// Only the server can bind a failure to one deployment across registrations.
export function currentProtection(state, taskId, target, backup) {
  if (!target?.recoveryRequired || target.ambiguousRecovery || !taskId || target.recoveryTaskId !== taskId
      || target.portReturnTaskId || target.requiresComponentRollback
      || backup?.recoveryCopy || backup?.interruptedCopy || unknownBackupOrigin(backup)
      || backup?.status !== "已校验" || backup.restoreMode === "manual"
      || backup.scope !== "整体备份" || backup.instanceId !== target.id) return false;
  const task = state.tasks.find((item) => item.id === taskId);
  if (task?.protectionReleased || target.requiresPortReturn || task?.requiresPortReturn || (task?.portReturnPending && !task.portReturned)) return false;
  return task?.state === "failed" && !task.ambiguousRecovery && !task.upgradeRecovered && !task.v2ComponentUpgrade && !task.resumeOnly
    && !!task.dataChanged && task.currentTarget !== false && ["upgrade", "migrate", "restore", "plugin"].includes(task.kind)
    && task.targetId === target.id && task.targetBackupId === backup.id;
}

export function stopTargetHint(task, backups = []) {
  if (task.kind === "install")
    return "请先核对本次安装的容器和目录。如需重试，请卸载本次部署后重新安装。";
  const id = task.targetBackupId;
  const protection = id && backups.find(item => item.id === id && item.instanceId === task.targetId);
  if (task.faultCopyBeforeRestore || protection?.recoveryCopy || protection?.interruptedCopy)
    return "请使用首次故障前已校验的整体备份恢复。";
  const inherited = task.inheritedProtectionTaskId || task.protectionTaskId;
  if (task.kind === "restore" && !inherited && (!id || id === task.backupId)) {
    const input = task.backupId ? `输入备份 ${task.backupId}` : "输入备份";
    return `请保留本次重建的${input}。如需重试，请核对并卸载本次部署，再用原备份在空服务器上重建。`;
  }
  if (protection && !protection.importedAt && protection.scope === "整体备份"
      && (!protection.taskId || protection.taskId === (inherited || task.id)))
    return `目标保护备份 ${id} 将保留。` + (protection.status === "已校验"
      ? "请在任务详情核对恢复条件。" : "请在备份记录中核对文件并重新校验。");
  return "请核对目标状态和可用的恢复点。";
}

export function canRebuildFromBackup(backup) {
  return backup?.status === "已校验" && !backup.rebuildIssue && backup.scope === "整体备份" && backup.dbType === "MySQL"
    && (!backup.restoreMode || backup.restoreMode === "original-enterprise" && backup.consistent === "pause");
}

export const backupInstanceId = (backup) => backup?.currentInstanceId ?? backup?.instanceId;

// Source affiliation is independent of both file verification and available restore destinations.
export function backupOrigin(backup, instances) {
  if (backup.importedAt) return { group: "导入备份", detail: "导入于 " + date(backup.importedAt) };
  const current = instances.find((item) => item.id === backupInstanceId(backup));
  if (backup.currentInstanceDeployment && current && current.status !== "未安装") {
    return { group: "当前部署", detail: current.id !== backup.instanceId
      ? "原部署已重新接入，现为 " + current.name : current.name };
  }
  const detail = !current ? "当前未关联原实例"
    : current.status === "未安装" ? "来源服务器当前未安装 DataEase" : "当前安装与原部署不匹配";
  return { group: "历史部署", detail };
}

export const unknownBackupOrigin = (backup) =>
  Boolean(backup?.importedAt && !backup.originRecorded && !backup.recoveryCopy && !backup.interruptedCopy);

export const backupCopyLabel = (backup) =>
  backup.interruptedCopy ? "中断后补登记" : backup.recoveryCopy ? "故障期间副本"
    : unknownBackupOrigin(backup) ? "来源状态未确认" : "";

// Only a linked protection point belongs in the protection filter.
export function backupPurpose(backup, task = backup.producingTask) {
  if (!task || backup.importedAt || backupCopyLabel(backup)) return "";
  if (task.kind === "migrate" && task.sourceBackupId === backup.id) return "迁移源端保护";
  if (task.targetResourceBackupId === backup.id) return "还原前资源保护";
  if (task.targetBackupId !== backup.id) return "";
  return { migrate: "迁移目标保护", upgrade: "升级前保护", restore: "还原前保护", plugin: "插件安装前保护" }[task.kind] || "";
}

// Keep the stored status stable for older records and distinguish it from a different restore target.
export const backupStatusLabel = (status) => status === "版本不一致" ? "备份内版本冲突" : status;

export const sameVersion = (a, b) => Boolean(a && b) &&
  String(a).replace(/^v/i, "") === String(b).replace(/^v/i, "");

// When the selector has no valid installed target, keep the reason visible.
export function restoreConflict(backup, instances) {
  return instances.find(item => item.status !== "未安装" && (backup.restoreConflicts?.[item.id]
    || item.ambiguousRecovery && (item.id === backupInstanceId(backup) || backup.sourceHostIds?.includes(item.id))));
}

export function restoreMismatch(backup, item, purpose) {
  if (item.ambiguousRecovery) return ambiguousRecoveryHint;
  if (item.requiresPortReturn || item.portReturnTaskId) return "请先在原迁移任务交还 V2 业务端口";
  if (item.gatewayRestoreBlocked) return "网关回退尚未核验。请核对原升级任务，或在其他空机重建";
  if (item.requiresComponentRollback) return "请从原升级任务继续回退";
  const conflict = backup?.restoreConflicts?.[item.id];
  if (conflict) return conflict;
  const rehearsal = rehearsalMismatch(backup, item, purpose);
  if (rehearsal) return rehearsal;
  if (item.recoveryRequired || item.recoveryTaskId) {
    if (backup?.recoveryCopy || backup?.interruptedCopy) return "请选择首次故障前的整体备份";
    if (unknownBackupOrigin(backup)) return "导入备份来源状态未确认，请选择来源明确的整体备份";
    if (backup?.scope !== "整体备份" || backup.status !== "已校验") return "该实例仍待恢复，请选择故障前已校验的整体备份";
  }
  const enterprise = backup?.restoreMode === "original-enterprise";
  if (enterprise && (item.id !== backupInstanceId(backup) || backup.currentInstanceDeployment === false)) {
    if (!canRebuildFromBackup(backup)) return "仅暂停写入的整体备份可覆盖其他实例";
    if (matchesBackupSource(backup, item) || item.id === backup.instanceId) return "请选其他服务器上的独立实例";
    if (item.dbMode !== "builtin") return "目标需要内置 MySQL";
  }
  if (enterprise !== (item.deploymentAdapter === VENDOR_ENTERPRISE_ADAPTER)
      || item.deploymentAdapter === "dataease-enterprise-compose-v1")
    return "备份与目标的部署方式不匹配";
  if (!sameVersion(item.version, backup?.version))
    return item.version && backup?.version ? `当前 ${item.version}，需 ${backup.version}` : "无法核对版本";
  if (item.dbType !== backup.dbType) return "数据库类型不匹配";
  return item.arch === backup.arch ? "" : "架构不匹配";
}

export function matchingRestorePackage(backup, item) {
  return sameVersion(item.version, backup.version) && item.arch === backup.arch
    && (backup.restoreMode === "original-enterprise") === (item.edition === "enterprise");
}

export function supportsRestore(backup, item) {
  return item.purposes?.includes("restore") || (backup.restoreMode !== "original-enterprise" && !item.purposes?.length);
}

export function readyToRebuild(backup, item) {
  return item.status === "已校验" && item.installSupported !== false
    && (!item.dbTypes?.length || item.dbTypes.includes("MySQL")) && supportsRestore(backup, item);
}

// These are candidate destinations. The server checks the selected deployment again before any write.
export function restoreOptions(backup, instances, packages) {
  if (backup.status !== "已校验") return { label: "暂不可还原", available: false };
  if (backup.restoreMode === "manual") return { label: "仅供导出", available: false };
  const matches = instances.filter(item => item.status !== "未安装" && !restoreMismatch(backup, item));
  const original = matches.find(item => item.id === backupInstanceId(backup) && backup.currentInstanceDeployment !== false);
  const existing = original ? "原部署还原" : matches.length ? "已有实例还原" : "";
  const source = instances.find(item => item.id === backupInstanceId(backup));
  let existingDetail = "当前无匹配实例";
  if (original) existingDetail = original.name;
  else if (matches.length) existingDetail = `${matches.length} 个匹配实例`;
  else {
    const conflict = restoreConflict(backup, instances);
    if (conflict) existingDetail = `${conflict.name} · ${restoreMismatch(backup, conflict)}`;
    else if (source && (source.status === "未安装" || backup.currentInstanceDeployment === false)) existingDetail = "原部署已卸载或更换";
    else if (source?.version && !sameVersion(source.version, backup.version))
      existingDetail = `${source.name} 当前为 ${source.version}，不能直接还原 ${backup.version} 备份`;
    else if (source) existingDetail = restoreMismatch(backup, source);
  }
  const rebuild = canRebuildFromBackup(backup);
  const media = rebuild && packages.some(item => matchingRestorePackage(backup, item) && readyToRebuild(backup, item));
  const rebuildLabel = "空机重建";
  return {
    available: Boolean(existing || rebuild),
    label: existing && rebuild
      ? (media ? (original ? "原部署 / 空机" : "已有实例 / 空机") : existing)
      : existing || (rebuild ? (media ? rebuildLabel : "重建需补包") : "无匹配目标"),
    existing: existingDetail,
    rebuild: rebuild ? (media ? `${rebuildLabel} · 已有 ${backup.version} 离线包` : `需上传 ${backup.version} · ${backup.arch} 离线包`)
      : backup.rebuildIssue || (backup.scope === "整体备份" ? "此备份不支持重建" : "仅整体备份支持重建"),
  };
}

function matchesBackupSource(backup, instance) {
  const source = backup?.instanceSnapshot;
  if (!backup || !instance) return false;
  if (instance.id && Array.isArray(backup.sourceHostIds)) return backup.sourceHostIds.includes(instance.id);
  return Boolean((source?.hostIdentity && source.hostIdentity === instance.hostIdentity)
    || (source?.host && source.host.toLowerCase() === instance.host?.trim().toLowerCase()));
}

export function rehearsalMismatch(backup, item, purpose = rehearsalTarget(backup?.instanceSnapshot) ? "rehearsal" : "disaster") {
  if (item?.requiresBusinessRecovery) return "请从首次失败任务还原目标保护备份";
  if (purpose !== "rehearsal" && !rehearsalTarget(item)) return "";
  if (!rehearsalTarget(item) && (item?.recoveryRequired || item?.recoveryTaskId))
    return "该业务实例仍待恢复，请先恢复业务或选择其他演练服务器";
  const original = item?.id && item.id === backupInstanceId(backup);
  if (original && backup.currentInstanceDeployment && item.status !== "未安装"
      && rehearsalTarget(item) && rehearsalTarget(backup.instanceSnapshot)) return "";
  return original || matchesBackupSource(backup, item) ? "恢复演练请使用另一台独立服务器" : "";
}

// Coverage describes the saved, verified recovery point; it does not infer off-site safety.
export function backupProtection(instance, backups) {
  if (instance.status === "未安装") return { protected: false, label: "—" };
  if (instance.recoveryRequired) return { protected: false, label: "待恢复", detail: "请查看失败任务" };
  const verified = backups.filter(
    (backup) => !backupCopyLabel(backup) && backupInstanceId(backup) === instance.id && backup.status === "已校验",
  );
  const deployment = verified.filter((backup) => backup.currentInstanceDeployment !== false);
  // A resources-only drill changes the purpose without changing the database or deployment.
  const samePurpose = deployment.filter((backup) =>
    rehearsalTarget(backup.instanceSnapshot) === rehearsalTarget(instance));
  if (!samePurpose.length && deployment.length)
    return { protected: false, label: rehearsalTarget(instance) ? "演练后暂无备份" : "暂无业务备份", detail: "请创建整体备份" };
  const current = samePurpose.filter((backup) => !backup.restoreResourceCopy && !backup.beforeRestore
    && (!backup.beforeMigration || backup.restoredProtection));
  if (!current.length && samePurpose.some((backup) => backup.beforeRestore))
    return { protected: false, label: "还原后暂无备份", detail: "请创建整体备份" };
  if (!current.length && samePurpose.some((backup) => backup.beforeMigration))
    return { protected: false, label: "迁移后暂无备份", detail: "请创建整体备份" };
  if (!current.length && samePurpose.length)
    return { protected: false, label: "仅有恢复前副本", detail: "请创建整体备份" };
  const compatible = current.filter(
    (backup) =>
      sameVersion(backup.version, instance.version) &&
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
    const otherVersion = current.every((backup) => backup.version && !sameVersion(backup.version, instance.version));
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
