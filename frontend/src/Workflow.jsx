import React, { useEffect, useState } from "react";
import {
  WizardFrame,
  Field,
  Check,
  Notice,
  Select,
  TimeSelect,
  Button,
  CredentialFields,
  sshAddressHint,
  sshCredentials,
  clearConnectionSecrets,
  sshIssue,
  validPort,
  DatabaseFields,
  Endpoint,
  Facts,
  SubmissionProgress,
  backupLocation,
} from "./components";
import { post } from "./api";
import { useTaskSubmission } from "./useTaskSubmission";
import { InstanceAdminDialog, UploadDialog } from "./Dialogs";
import {
  ambiguousRecoveryHint, backupInstanceId, backupStatusLabel, backupTime, unknownBackupOrigin, canRebuildFromBackup, currentProtection, date, rehearsalMismatch,
  matchingRestorePackage, readyToRebuild, restoreConflict, restoreMismatch as mismatchForBackup, sameVersion,
  supportsRestore as packageSupportsRestore,
} from "./backupProtection";
import { INSTANCE_ENVIRONMENTS, VENDOR_ENTERPRISE_ADAPTER, applicationServices, instanceEnvironment, rehearsalTarget } from "./instanceEnvironment";
const names = {
  migrate: "V2 → V3 迁移",
  backup: "创建备份",
  restore: "还原备份",
  install: "安装 DataEase",
  upgrade: "离线升级",
  check: "健康检查",
  plugin: "安装插件",
};
export const workflowHelp = {
  install: "install-dataease", upgrade: "upgrade", migrate: "migration",
  backup: "backups", restore: "restore", check: "health", plugin: "plugins",
};
const builtinAdapter = "dataease-compose-v1";
const isV2 = (version) => /^v?2\./i.test(version || "");
const isV3Target = (version) => version === "dev-v3" || /^v?3\.\d+\.\d+$/i.test(version || "");
const versionParts = (value) => /^v?[23]\.\d{1,8}\.\d{1,8}$/i.test(value || "")
  ? value.replace(/^v/i, "").split(".").map(Number) : null;
const compareVersions = (first, second) => {
  const a = versionParts(first), b = versionParts(second);
  if (!a || !b) return null;
  return a[0] - b[0] || a[1] - b[1] || a[2] - b[2];
};
function pluginVersionIssue(plugin, instance) {
  if (!plugin) return "";
  const required = versionParts(plugin.requireVersion);
  const actual = versionParts(instance.version);
  if (!actual) return "请在连接设置中重新识别 DataEase 版本";
  if (!required) return "插件未声明支持的 DataEase 版本";
  if (required[0] !== actual[0]) return '此插件仅支持 DataEase V' + required[0];
  return compareVersions(instance.version, plugin.requireVersion) < 0
    ? '需要 DataEase ' + plugin.requireVersion + ' 或更高版本' : "";
}
function pluginTargetIssue(instance) {
  if (instance.archivedByMigrationTo) return "已迁移，请选择迁入的实例";
  if (instance.status === "已停止") return "请先在实例管理中启动实例";
  return instance.operationLimits?.deployment || instance.operationLimits?.backup || "";
}
// A successful deployment is a hint for the wizard. The server independently
// verifies the selected artifact and locks its snapshot into the precheck.
function deploymentDigest(tasks, source) {
  const release = tasks.find((task) =>
    task.targetId === source.id && task.currentTarget && !task.upgradeRecovered && task.packageSnapshot &&
    ["install", "upgrade", "migrate", "restore"].includes(task.kind) &&
    (task.state === "succeeded" || task.dataChanged));
  const pkg = release?.packageSnapshot;
  return release?.state === "succeeded" && pkg.version === source.version &&
    pkg.arch === source.arch && pkg.edition === "enterprise" && /^[0-9a-f]{64}$/.test(pkg.sha256)
    ? pkg.sha256 : "";
}

const installDefaults = (media) => ({
  path: isV2(media?.version) ? "/opt/dataease2.0" : "/opt/dataease3.0",
  dbName: media?.edition === "enterprise" ? media.defaultDatabaseName || "dataease"
    : isV2(media?.version) ? "dataease_v2" : "dataease_v3",
  port: media?.edition === "enterprise" ? media.defaultServicePort || 9080 : 8100,
});
const migrationDefaults = (source, mode) => {
  const environment = instanceEnvironment(source);
  return {
    environment: INSTANCE_ENVIRONMENTS.includes(environment) ? environment : "测试",
    // An existing deployment supplies its own business port during inspection.
    port: mode === "same-host" ? (Number(source?.port) === 19080 ? 19081 : 19080) : undefined,
  };
};
export default function Workflow({
  flow,
  state,
  taskByInstance,
  onClose,
  onComplete,
  onManageConnection,
  onRefresh,
  onOpenTask,
  onManageEnvironment,
}) {
  const { kind, instance } = flow;
  const currentBackup = flow.backup && state.backups.find(item => item.id === flow.backup.id);
  const backup = currentBackup || flow.backup;
  const drillBackup = kind === "restore" && rehearsalTarget(backup?.instanceSnapshot);
  const [chosenPurpose, setPurpose] = useState(flow.purpose || "disaster");
  const purpose = drillBackup ? "rehearsal" : chosenPurpose;
  const emptyHost = (item) => item?.status === "未安装";
  const fixedTarget = state.instances.find((item) => item.id === flow.targetId);
  const additionalInstall = kind === "install" && !!flow.additionalInstall;
  const installPort = (port) => additionalInstall && Number(port) === Number(fixedTarget?.port)
    ? (Number(port) === 19080 ? 19081 : 19080) : port;
  const originalEnterprise = backup?.restoreMode === "original-enterprise";
  const allowsEmptyRestore = canRebuildFromBackup(backup);
  const emptyHostMismatch = (item, mode = purpose) => item.requiresLocalAdoption ? "本机已有 DataEase，请先接入已有实例"
    : item.needsHostConnection ? "请先在实例管理中连接宿主机"
    : backup?.arch !== item.arch ? "服务器架构与备份不匹配"
    : rehearsalMismatch(backup, item, mode);
  const vendorWholeBackup = (item, selectedScope) =>
    item?.deploymentAdapter === VENDOR_ENTERPRISE_ADAPTER && selectedScope === "整体备份";
  const vacantHosts = state.instances.filter(emptyHost);
  const hasVacantRestoreTarget = vacantHosts.some((item) => !emptyHostMismatch(item));
  const migrationEdition = (item) => item?.deploymentAdapter === VENDOR_ENTERPRISE_ADAPTER ? "enterprise" : "community";
  const migrationEditionName = (item) => migrationEdition(item) === "enterprise" ? "企业版" : "社区版";
  const migrationPackages = (source) => {
    if (kind !== "migrate" || flow.targetId || flow.targetMode || flow.protectionTaskId
        || !source || source.operationLimits?.sameHost || !isV2(source.version) || !versionParts(source.version)
        || compareVersions(source.version, "v2.10.26") < 0 || source.dbType !== "MySQL"
        || source.dbMode === "external"
        || (!rehearsalTarget(source) && state.instances.some((item) => !emptyHost(item) && isV3Target(item.version) && !rehearsalTarget(item)))) return [];
    return state.packages.filter((item) => isV3Target(item.version) && item.edition === migrationEdition(source)
      && item.adapter === builtinAdapter && item.status === "已校验" && item.installSupported !== false
      && item.arch === source.arch && (!item.purposes || item.purposes.includes("install")));
  };
  const initialMigrationPackages = migrationPackages(instance);
  const initialPackage = state.packages.find((item) => item.id === flow.packageId);
  const defaults = installDefaults(initialPackage);
  const restorePackages = kind === "restore" && allowsEmptyRestore
    ? state.packages.filter((item) => matchingRestorePackage(backup, item))
    : [];
  const restoreMismatch = (item) => mismatchForBackup(backup, item, purpose);
  const originalDeployment = kind === "restore" && backup?.currentInstanceDeployment !== false
    && state.instances.find((item) => !emptyHost(item) && item.id === backupInstanceId(backup));
  const originalIssue = originalDeployment ? restoreMismatch(originalDeployment) : "未找到原部署";
  const originalTarget = originalIssue ? undefined : originalDeployment;
  const hasRestoreTarget =
    kind === "restore" &&
    state.instances.some((item) => !emptyHost(item) && !restoreMismatch(item));
  const protectionTask = flow.protectionTaskId && state.tasks.find(item => item.id === flow.protectionTaskId);
  const protectionPackageId = flow.protectionTaskId ? protectionTask?.rollbackPackageId || flow.packageId : "";
  const communityRollback = protectionTask?.kind === "upgrade" && !originalEnterprise && !protectionPackageId;
  const usableRestorePackages = restorePackages.filter((item) =>
    (!communityRollback || item.edition === "community") && readyToRebuild(backup, item));
  const upgradePackageId = protectionTask?.rollbackUpgradePackageId;
  const upgradeMedia = upgradePackageId && state.packages.find(item => item.id === upgradePackageId);
  const [step, setStep] = useState(0),
    [sourceId, setSourceId] = useState(instance?.id || ""),
    [sourceRevision, setSourceRevision] = useState(instance?.revision ?? 0),
    [targetId, setTargetId] = useState(flow.targetId || (flow.purpose === "rehearsal" ? "" : originalTarget?.id || "")),
    [targetMode, setTargetMode] = useState(
      initialMigrationPackages.length || (kind === "migrate" && rehearsalTarget(instance)) ? "same-host" : flow.protectionTaskId ? "managed" : flow.targetMode || (emptyHost(fixedTarget) ? "vacant" :
        kind === "restore" && !flow.targetId && (!hasRestoreTarget || flow.purpose === "rehearsal") && allowsEmptyRestore
          ? hasVacantRestoreTarget ? "vacant" : "manual"
          : "managed"),
    ),
    [rollbackId, setRollbackId] = useState(""),
    [packageId, setPackageId] = useState(protectionPackageId || flow.packageId || (initialMigrationPackages.length === 1 ? initialMigrationPackages[0].id : "") || (usableRestorePackages.length === 1 ? usableRestorePackages[0].id : "")),
    [scope, setScope] = useState("整体备份"),
    [copySyncTaskLogs, setCopyLogs] = useState(false),
    [takeOverPort, setTakeOverPort] = useState(false),
    [consistent, setConsistent] = useState("pause"),
    [scheduled, setScheduled] = useState(!!flow.scheduled),
    [time, setTime] = useState("02:00"),
    [retention, setRetention] = useState(7),
    [confirm, setConfirm] = useState(""),
    [hostBootChecked, setHostBootChecked] = useState(false),
    [busy, setBusy] = useState(false),
    [verifying, setVerifying] = useState(false),
    [error, setError] = useState(""),
    [upload, setUpload] = useState(false),
    [adminSource, setAdminSource] = useState(null);
  const existingMigration = kind === "migrate" && targetMode === "managed";
  const v3Targets = kind === "migrate" ? state.instances.filter((item) => !emptyHost(item) && isV3Target(item.version)) : [];
  const [config, setConfig] = useState({
    name: "",
    environment: "测试",
    host: "",
    connection: "ssh",
    path: kind === "restore" ? installDefaults(backup).path : defaults.path,
    port: kind === "install" ? installPort(defaults.port) : originalEnterprise ? 9080 : 8100,
    ...(kind === "migrate" && migrationDefaults(instance, targetMode)),
    version: "",
    arch: backup?.arch || initialPackage?.arch || "x86_64",
    dbType: backup?.dbType || "MySQL",
    dbMode: kind === "install" && initialPackage?.adapter === builtinAdapter ? "builtin" : "",
    dbHost: "",
    dbPort: 3306,
    dbName: backup?.instanceSnapshot?.dbName || defaults.dbName,
    dbUser: "dataease",
    destination: "platform",
    nameBackup: "",
    backupPath: "",
    apiPrefix: "/de2api",
  });
  const [credentials, setCredentials] = useState({
    sshUser: "root",
    sshPort: 22,
    sshAuth: "password",
    sshPassword: "",
    privateKey: "",
    passphrase: "",
    hostKey: "",
    dbPassword: "",
    dataeaseAdminPassword: "",
  });
  const { progress, submit, reset } = useTaskSubmission();
  const invalidate = () => {
    reset();
    setConfirm("");
    setHostBootChecked(false);
    setError("");
  };
  const change = (setter, value) => {
    setter(value);
    invalidate();
  };
  const update = (value) => {
    if (config.connection !== value.connection) {
      setCredentials(clearConnectionSecrets);
      setConfig({ ...value, dbPassword: "" });
    } else setConfig(value);
    invalidate();
  };
  const source = state.instances.find((item) => item.id === sourceId);
  const target = state.instances.find((item) => item.id === targetId);
  const drillSource = kind === "migrate" && rehearsalTarget(source);
  const sameHostMigration = kind === "migrate" && targetMode === "same-host";
  const limits = source?.operationLimits || {};
  const metadataOnly = kind === "backup" && scope === "数据备份" && source?.dbType === "MySQL" && !!limits.backup;
  const limitation = metadataOnly
    ? "在线导出元数据库，不停止应用。独立引擎需另行备份，导出文件不能用于自动还原。"
    : kind === "backup" && scope !== "资源备份" ? limits.backup
    : kind === "upgrade" ? limits.upgrade || limits.deployment || limits.backup
    : kind === "plugin" && source ? pluginTargetIssue(source)
    : kind === "migrate" ? limits.migration || (sameHostMigration && limits.sameHost) || limits.deployment || limits.backup
      || (existingMigration && (target?.operationLimits?.deployment || target?.operationLimits?.backup))
    : "";
  const reuseSameHostTarget = kind === "migrate" && existingMigration
    && target?.deploymentAdapter === VENDOR_ENTERPRISE_ADAPTER
    && source?.hostIdentity && source.hostIdentity === target.hostIdentity
    && source.composeProject && source.composeProject === target.sameHostSourceProject
    && source.path && source.path === target.sameHostSourcePath;
  const migrationTarget = existingMigration ? target : sameHostMigration
    ? { name: source?.name, environment: instanceEnvironment(source), port: config.port }
    : config;
  const targetServer = sameHostMigration ? source : target || (config.host ? config : source);
  const operationTarget = kind === "migrate" ? migrationTarget
    : kind === "upgrade" || kind === "plugin" ? source
    : kind === "restore" && targetMode === "manual" ? config : target;
  const environment = instanceEnvironment(operationTarget);
  const undoDrill = kind === "restore" && !!flow.protectionTaskId && backup?.restoresBusinessPurpose
    && currentProtection(state, flow.protectionTaskId, target, backup);
  const lockedDrill = kind === "restore" && targetMode === "managed" && rehearsalTarget(target) && !undoDrill;
  const restorePurpose = undoDrill ? "recovery" : lockedDrill ? "rehearsal" : purpose;
  const rehearsal = !undoDrill && (drillSource || restorePurpose === "rehearsal" || rehearsalTarget(operationTarget));
  const vacantIntent = kind === "install" || kind === "restore" && targetMode === "vacant";
  const reuseHost = vacantIntent && (additionalInstall ? target?.canInstallAlongside && !target.archivedByMigrationTo : emptyHost(target));
  const freshRestore = kind === "restore" && targetMode !== "managed";
  const partialRestoreNotice = backup?.scope === "数据备份"
    ? "覆盖目标数据库，保留现有资源文件。备份中的账号和密码也会还原。"
    : backup?.scope === "资源备份"
      ? "覆盖资源与插件文件，保留现有数据库。登录仍用目标原密码。"
      : "";
  const fixedRestore = kind === "restore" && targetMode === "managed"
    && (Boolean(flow.protectionTaskId) || (originalEnterprise && !allowsEmptyRestore));
  const rehearsalBlock = kind === "restore" && fixedTarget && rehearsalMismatch(backup, fixedTarget, "rehearsal");
  const conflict = kind === "restore" && !hasRestoreTarget && !flow.protectionTaskId && restoreConflict(backup, state.instances);
  const protectionBusy = flow.protectionTaskId && !busy && taskByInstance.get(targetId);
  let targetError = "";
  if (kind === "restore" && (!currentBackup || backup.status !== "已校验" || backup.restoreMode === "manual")) {
    targetError = "备份已移除或不再可用，请返回备份记录重新核对。";
  } else if (kind === "restore" && targetMode === "manual" && step > 0) {
    targetError = rehearsalMismatch(backup, config, purpose);
  } else if (targetId && vacantIntent && (kind === "install" || step > 0 || flow.targetId)) {
    if (!reuseHost) targetError = additionalInstall ? "原实例状态已变化，请重新选择服务器。" : "目标服务器已安装 DataEase 或已被移除，请重新选择未安装 DataEase 的服务器。";
    else if (target.needsHostConnection) targetError = "请先在实例管理中连接宿主机。";
    else if (kind === "restore") targetError = emptyHostMismatch(target);
  } else if (targetId && kind === "restore" && targetMode === "managed" && (step > 0 || flow.targetId || fixedRestore)) {
    targetError = !target || emptyHost(target) ? "目标实例已卸载或已被移除，请重新选择恢复目标。"
      : target.ambiguousRecovery ? ambiguousRecoveryHint
      : protectionBusy ? "目标实例已有未结束的任务，暂不能重复还原。"
      : flow.protectionTaskId && !busy && !currentProtection(state, flow.protectionTaskId, target, backup)
        ? "当前恢复点或目标状态已变化，请从最新任务重新核对。"
      : undoDrill ? "" : flow.protectionTaskId ? rehearsalMismatch(backup, target, restorePurpose) : restoreMismatch(target);
  }
  if (drillSource && !sameHostMigration) {
    targetError = "演练 V2 只能在同机新建演练 V3。";
  } else if (existingMigration && rehearsalTarget(target)) {
    targetError = "该 V3 仅用于恢复演练。请选择其他业务实例作为迁移目标。";
  } else if (kind === "migrate" && step > 0) {
    if (!source || !isV2(source.version) || source.archivedByMigrationTo)
      targetError = "V2 源实例已变化，请返回上一步重新选择。";
    else if (existingMigration && (!isV3Target(target?.version) || emptyHost(target)))
      targetError = "V3 目标实例已变化，请返回上一步重新选择。";
  }
  if (sameHostMigration && source && (!source.name?.trim() || !INSTANCE_ENVIRONMENTS.includes(environment)))
    targetError = "请先在 V2 实例详情的「维护环境组成」中补全实例名称和环境标识。";
  useEffect(() => {
    invalidate();
  }, [source?.id, source?.revision, target?.id, target?.revision, environment, rehearsal, targetMode]);
  useEffect(() => {
    if (targetMode === "manual" || !["migrate", "restore"].includes(kind)) return;
    setCredentials(clearConnectionSecrets);
    setConfig((previous) => previous.dbPassword ? { ...previous, dbPassword: "" } : previous);
  }, [targetMode, kind]);
  useEffect(() => {
    if (kind !== "plugin") return;
    setCredentials((previous) => ({ ...previous, dataeaseAdminPassword: "" }));
    setConfig((previous) => ({ ...previous, apiPrefix: "/de2api" }));
  }, [kind, source?.id, source?.deploymentId, source?.revision]);
  // A failed rollback may already have restored the image before updating the registration.
  const needsProtectionPackage = flow.protectionTaskId && !communityRollback && target && !sameVersion(backup?.version, target.version);
  const usesPackage = kind !== "restore" || freshRestore || Boolean(protectionPackageId || needsProtectionPackage || communityRollback);
  const media = usesPackage && (kind === "plugin" ? state.plugins : state.packages).find(
    (item) => item.id === packageId,
  );
  if (kind === "plugin" && step > 0) {
    if (!source || emptyHost(source)) targetError = "目标实例已变化，请返回第一步重新选择。";
    else if (!media || media.status !== "已校验" || media.installSupported === false)
      targetError = "插件包已变化，请返回第一步选择已校验的插件包。";
    else targetError = limitation || pluginVersionIssue(media, source);
  }
  const needsRollback = kind === "upgrade" && source?.deploymentAdapter === VENDOR_ENTERPRISE_ADAPTER;
  const isRollbackPackage = (item) => needsRollback && item.edition === "enterprise"
    && item.version === source.version && item.arch === source.arch;
  const rollbackPackages = state.packages.filter(isRollbackPackage);
  const verifiedRollbacks = rollbackPackages.filter((item) => item.status === "已校验");
  const deployedSha = needsRollback ? deploymentDigest(state.tasks, source) : "";
  const matchingRelease = deployedSha ? verifiedRollbacks.find((p) => p.sha256 === deployedSha) : undefined;
  const requireSelection = verifiedRollbacks.length > 1 || (verifiedRollbacks.length === 1 &&
    (Boolean(deployedSha && !matchingRelease) || Boolean(rollbackId && verifiedRollbacks[0].id !== rollbackId)));
  const rollback = rollbackId ? verifiedRollbacks.find((p) => p.id === rollbackId)
    : requireSelection ? matchingRelease : verifiedRollbacks[0];
  const changesGateway = rollback?.gatewayVersion && media?.gatewayVersion && rollback.gatewayVersion !== media.gatewayVersion;
  const rollbackLabel = (p) => {
    const downloaded = p.importMethod === "download" || (!p.importMethod && state.downloads?.some((d) => d.mediaId === p.id));
    const origin = downloaded ? "在线获取" : p.importMethod === "upload" ? "本地上传" : "历史入库";
    return [
      deployedSha && p.sha256 === deployedSha && "原部署匹配",
      p.fileName || p.name, p.sha256?.slice(0, 12) || p.id, origin, p.uploadedAt && date(p.uploadedAt),
    ].filter(Boolean).join(" · ");
  };
  const rollbackIssue = !needsRollback || rollback ? ""
    : verifiedRollbacks.length
      ? rollbackId ? "所选回退包已不可用，请重新选择。"
        : deployedSha ? "未找到与原部署 SHA-256 一致的离线包。请上传原包，或核实同版介质后选择回退包。"
        : "请按文件名和 SHA-256 前缀选择原部署使用的回退包。"
      : `升级前需准备回退包。请上传当前版本 ${source.version} · ${source.arch} 的企业版完整离线包，升级目标保持不变。`;
  const pendingMedia = media?.kind === "package" && media.status === "待校验" ? media
    : !verifiedRollbacks.length
      && rollbackPackages.find((item) => item.status === "待校验");
  const verifyPendingMedia = async () => {
    if (!pendingMedia || busy) return;
    setBusy(true);
    setVerifying(true);
    setError("");
    try {
      const result = await post(`/packages/${pendingMedia.id}/verify`);
      await onRefresh();
      if (result.status === "已校验") invalidate();
      else setError(result.validationMessage || "离线包未通过校验，请检查软件包。");
    } catch (failure) {
      setError(failure);
    } finally {
      setVerifying(false);
      setBusy(false);
    }
  };
  const mountedTarget = state.containerized && (sameHostMigration || vacantIntent)
    && targetServer?.connection === "local";
  const targetVersion = kind === "restore" ? backup?.version : media?.version;
  const installationPath = mountedTarget
    ? state.localInstallPaths?.[isV2(targetVersion) ? "v2" : "v3"] || config.path
    : config.path;
  const builtinInstall = kind === "install" && config.dbMode === "builtin";
  const externalInstall = kind === "install" && config.dbMode === "external";
  const builtinRestore = freshRestore && media?.adapter === builtinAdapter;
  const selectMedia = (item) => {
    change(setPackageId, item?.id || "");
    if (kind !== "install") {
      if (item?.adapter === builtinAdapter && kind === "restore")
        setConfig((old) => ({ ...old, dbUser: "root" }));
      return;
    }
    const previous = installDefaults(media);
    const next = installDefaults(item);
    setConfig((old) => ({
      ...old,
      path: !old.path || old.path === previous.path ? next.path : old.path,
      dbName: old.dbMode === "external" && item?.adapter === builtinAdapter
        ? old.dbName : !old.dbName || old.dbName === previous.dbName ? next.dbName : old.dbName,
      port: old.port === "" || old.port === installPort(previous.port) ? installPort(next.port) : old.port,
      arch: item?.arch || old.arch,
      dbType: item?.adapter === builtinAdapter || isV2(item?.version) ? "MySQL" :
        item?.dbTypes?.includes(old.dbType) ? old.dbType : item?.dbTypes?.[0] || "MySQL",
      dbMode: item?.adapter === builtinAdapter ? old.dbMode || "builtin" : "",
      ...(old.dbMode === "external" && item?.adapter !== builtinAdapter &&
        { dbHost: "", dbPort: 3306, dbName: next.dbName, dbUser: "dataease", dbPassword: "" }),
    }));
  };
  useEffect(() => {
    // A failed precheck can invalidate this very package. Keep the reason visible.
    if (media?.status === "待校验") setConfirm("");
    else invalidate();
  }, [media?.id, media?.revision, media?.sha256, media?.status]);
  const targetName = kind === "migrate" ? migrationTarget?.name
    : kind === "restore" ? target?.name || config.name
    : kind === "install" ? additionalInstall ? config.name.trim() : target?.name || config.name
    : source?.name;
  const command = () => ({
    kind,
    sourceId: sourceId || undefined,
    targetId: vacantIntent ? undefined : targetId || undefined,
    vacantTargetId: vacantIntent && !additionalInstall ? targetId || undefined : undefined,
    installHostId: additionalInstall ? targetId : undefined,
    ...(kind === "install" && { instanceRevision: target?.revision }),
    ...(kind === "backup" && { instanceRevision: sourceRevision }),
    ...(kind === "migrate" && {
      sourceRevision: source?.revision ?? 0,
      instanceRevision: existingMigration ? target?.revision ?? 0 : undefined,
    }),
    ...(["upgrade", "restore", "plugin"].includes(kind) && {
      instanceRevision: kind === "restore" && targetMode === "manual" ? undefined : operationTarget?.revision ?? 0,
    }),
    backupId: backup?.id,
    rollbackPackageId: needsRollback ? rollback?.id : undefined,
    packageId: usesPackage ? packageId || undefined : undefined,
    protectionTaskId: flow.protectionTaskId,
    scope,
    includeImages: false,
    copySyncTaskLogs,
    takeOverPort: sameHostMigration && takeOverPort,
    restoreToExisting: kind === "restore" && originalEnterprise && !freshRestore
      && !flow.protectionTaskId && Boolean(target && target.id !== backupInstanceId(backup)),
    restorePurpose,
    purpose: restorePurpose,
    consistent: metadataOnly ? "online" : consistent,
    targetMode,
    targetInstanceId: targetId,
    config: sameHostMigration ? { ...migrationTarget, path: installationPath } : {
      ...config,
      path: installationPath,
      dbMode: builtinRestore ? "builtin" : config.dbMode,
      version:
        kind === "install"
          ? media?.version || config.version
          : kind === "restore"
            ? backup?.version
            : config.version,
      dbType: builtinInstall || externalInstall || kind === "install" && isV2(media?.version) ? "MySQL" : config.dbType,
      ...(builtinInstall && { dbHost: undefined, dbPort: undefined, dbUser: undefined }),
      ...(externalInstall && { dbHost: config.dbHost.trim(), dbName: config.dbName.trim(), dbUser: undefined }),
      dbPassword: undefined,
    },
    credentials:
      kind === "plugin"
        ? { dataeaseAdminPassword: credentials.dataeaseAdminPassword }
        : vacantIntent
          ? builtinInstall || builtinRestore ? undefined : {
              dbUser: config.dbUser.trim(),
              dbPassword: config.dbPassword || credentials.dbPassword,
            }
        : (kind === "migrate" || kind === "restore") && targetMode === "manual"
          ? {
              ...(config.connection === "ssh" ? sshCredentials(credentials) : {}),
              dbUser: builtinInstall || builtinRestore ? undefined : config.dbUser,
              dbPassword: builtinInstall || builtinRestore ? undefined : config.dbPassword || credentials.dbPassword,
            }
          : undefined,
    destination: config.destination,
    backupPath: config.backupPath,
    nameBackup: config.nameBackup || `${source?.name || "实例"} · ${scope}`,
  });
  const confirmRequired = [
    "migrate",
    "restore",
    "install",
    "upgrade",
    "plugin",
  ].includes(kind);
  const checkHostBoot = kind === "migrate"
    ? source?.requiresHostBootConfirmation || (existingMigration && target?.requiresHostBootConfirmation)
    : (kind === "upgrade" || (kind === "restore" && targetMode === "managed"))
      && operationTarget?.requiresHostBootConfirmation;
  const confirmationField = confirmRequired && (
    <Field
      label={`输入“${targetName || "目标名称"}”确认目标`}
      value={confirm}
      onChange={(event) => setConfirm(event.target.value)}
      autoComplete="off"
    />
  );
  const scheduleIssue = scheduled && ["backup", "check"].includes(kind) && source?.planUnavailableReason;
  const next = async () => {
    setError("");
    if (scheduleIssue) return setError(scheduleIssue);
    if (targetError) return setError(targetError);
    if (step === 0) {
      if (!["install", "restore"].includes(kind) && !source)
        return setError(kind === "plugin" ? "请选择要安装插件的目标实例。" : "请选择操作实例。");
      if (kind === "migrate" && targetMode === "managed" && !target)
        return setError("请选择已接入的 V3 目标。");
      if (["upgrade", "plugin"].includes(kind)) {
        if (!media) return setError(kind === "plugin" ? "请选择插件包。" : "请选择离线升级包。");
        const reason = mediaUnavailable(media);
        if (reason) return setError(reason);
        if (rollbackIssue) return setError(rollbackIssue);
      }
      if (additionalInstall && reuseHost) {
        if (!targetName || targetName === target.name) return setError("请为新实例填写不同的名称。");
        if (!installationPath.startsWith("/") || installationPath === target.path)
          return setError("请选择独立的安装目录，不能与已有实例共用。");
        if (Number(config.port) === Number(target.port)) return setError("该端口已由原实例使用，请选择其他端口。");
      }
      if (kind === "install" && !reuseHost)
        return setError("请刷新列表，选择未安装 DataEase 的服务器。");
    }
    if (step === 1 || (step === 0 && (fixedRestore || kind === "install"))) {
      if (kind === "plugin") {
        if (!/^(?:\/[A-Za-z0-9_-]+)*\/de2api$/.test(config.apiPrefix))
          return setError("API 前缀应为 /de2api，或包含部署路径，例如 /dataease/de2api。");
        if (!credentials.dataeaseAdminPassword.trim() || credentials.dataeaseAdminPassword.length > 256)
          return setError("请填写目标 DataEase 的 admin 密码（最多 256 个字符）。");
      }
      if (kind === "install" && (!media || mediaUnavailable(media)))
        return setError(media ? mediaUnavailable(media) : "请选择离线安装包。");
      if (kind === "restore" && targetMode === "vacant" && (!reuseHost || !allowsEmptyRestore))
        return setError("请选择与整体备份架构匹配的空服务器。");
      if (sameHostMigration && (!media || mediaUnavailable(media)))
        return setError(media ? mediaUnavailable(media) : `请选择与源服务器架构匹配的 V3 ${migrationEditionName(source)}离线安装包。`);
      const manualTarget = targetMode === "manual" && (kind === "migrate" || freshRestore);
      if (manualTarget && !config.name.trim())
        return setError(kind === "migrate" ? "请填写 V3 实例名称。" : "请填写目标实例名称。");
      if (manualTarget && !config.host.trim()) return setError("请填写目标服务器 IP 或主机名。");
      if ((sameHostMigration || manualTarget) && !installationPath.startsWith("/"))
        return setError("安装目录须以 / 开头，例如 " + (isV2(backup?.version) ? "/opt/dataease2.0" : "/opt/dataease3.0") + "。");
      if ((kind === "install" || sameHostMigration || (freshRestore && media)) &&
          (!validPort(config.port) || String(config.port).startsWith("0")))
        return setError((sameHostMigration ? "V3 业务端口" : "服务端口") + "应为 1 到 65535 之间的整数。");
      if (sameHostMigration && Number(config.port) === Number(source?.port))
        return setError(`端口 ${source.port} 已由 V2 使用，请为 V3 选择其他端口。`);
      const databaseVisible = (kind === "migrate" && manualTarget)
        || (kind === "install" && !builtinInstall) || (freshRestore && media && !builtinRestore);
      if (databaseVisible && !validPort(config.dbPort))
        return setError("数据库端口须为 1 到 65535 之间的整数。");
      if (externalInstall) {
        if (!config.dbHost.trim() || !config.dbName.trim()) return setError("请填写外部 MySQL 地址和已建好的空库名称。");
        if (!config.dbUser.trim() || !config.dbPassword) return setError("请填写外部 MySQL 用户名和密码。");
      }
      if (manualTarget && config.connection === "ssh") {
        const issue = sshIssue(credentials);
        if (issue) return setError(issue);
      }
      if (
        freshRestore &&
        (!media || mediaUnavailable(media))
      )
        return setError(media ? mediaUnavailable(media) : "新服务器恢复需要与备份匹配的离线包。");
      if ((needsProtectionPackage || (communityRollback && packageId)) && (!media || mediaUnavailable(media)))
        return setError("版本回退需要与原保护备份精确版本匹配的离线包。");
      if (
        kind === "migrate" &&
        targetMode === "manual" &&
        !isV3Target(config.version.trim())
      )
        return setError(
          "请填写目标已经安装的 V3 实际版本。本向导不会安装 V3。",
        );
    }
    if (kind === "restore" && (step === 1 || fixedRestore) && targetMode === "managed" && !target)
      return setError("请选择与备份版本、数据库及架构匹配的恢复目标。");
    if (step < steps.length - 1) {
      setStep(step + 1);
      return;
    }
    if (checkHostBoot && !hostBootChecked) return setError("请先核对宿主机的开机启动设置。");
    if (confirmRequired && confirm !== targetName)
      return setError(`请输入“${targetName}”确认目标。`);
    setBusy(true);
    try {
      if (scheduled && ["backup", "check"].includes(kind)) {
        const savedPlan = await post("/plans", {
          ...command(),
          instanceId: sourceId,
          instanceRevision: sourceRevision,
          frequency: "daily",
          time,
          retention,
          enabled: true,
        });
        onComplete(
          null,
          savedPlan?.nextRunAt ? `计划已保存，下次执行时间为 ${savedPlan.nextRunAt.replace("T", " ")}（北京时间）。`
            : "计划已保存。",
        );
        return;
      }
      const result = await submit({
        ...command(),
        confirmTargetName: confirmRequired ? confirm : undefined,
        hostBootChecked: checkHostBoot ? hostBootChecked : undefined,
      });
      if (result?.task) onComplete(result.task);
      else if (usesPackage) await onRefresh();
    } catch (error) {
      setError(error);
    } finally {
      setBusy(false);
    }
  };
  const instanceSelect = (
    id,
    setter,
    label,
    items = state.instances.filter((item) => !emptyHost(item)),
    unavailable = () => "",
  ) => (
    <Field label={label}>
      <Select
        aria-label={label}
        value={id}
        onChange={(event) => change(setter, event.target.value)}
      >
        <option value="">请选择实例</option>
        {items.map((item) => {
          const task = !scheduled && taskByInstance.get(item.id);
          const reason = task ? `${task.status} · 请先处理当前任务` : unavailable(item);
          const drillOnly = kind === "restore" && targetMode === "managed" && rehearsalTarget(item);
          return (
            <option key={item.id} value={item.id} disabled={!!reason}>
              {[item.name, drillOnly && "仅限恢复演练", item.connection === "local" ? "本机管理" : item.host, item.version, item.dbType].filter(Boolean).join(" · ")} ·{" "}
              {item.status}
              {reason ? ` · ${reason}` : ""}
            </option>
          );
        })}
      </Select>
    </Field>
  );
  const mediaUnavailable = (item) => {
    if (item.status === "待校验") return "请在软件包详情点击「校验软件包」";
    if (item.status !== "已校验") return item.status || "未通过校验";
    if (additionalInstall && item.adapter !== builtinAdapter) return "同机另装需要原厂离线包";
    if (item.purposes?.includes("archive")) return "该版本仅可入库，自动部署尚未验证";
    if (item.installSupported === false) return kind === "plugin" ? "请上传含受支持插件描述的原始 JAR" : "不支持自动部署";
    if ((kind === "install" || sameHostMigration) && item.purposes?.length && !item.purposes.includes("install"))
      return "此包不支持新安装";
    if (sameHostMigration && (!isV3Target(item.version) || item.edition !== migrationEdition(source) ||
        item.adapter !== builtinAdapter))
      return "需要 V3 " + migrationEditionName(source) + "完整安装包";
    if (sameHostMigration && source?.arch && item.arch !== source.arch)
      return "架构不匹配";
    if (
      (kind === "install" || freshRestore) &&
      item.dbTypes?.length &&
      !item.dbTypes.includes("MySQL")
    )
      return "当前自动部署仅支持 MySQL";
    if (kind === "upgrade" && (item.version === "dev-v3" || source?.version === "dev-v3"))
      return "dev-v3 是开发版本，不支持普通离线升级";
    if (kind === "restore" && !sameVersion(item.version, backup?.version))
      return `需要 ${backup.version} 离线包`;
    if (kind === "restore" && item.arch !== backup?.arch) return "架构不匹配";
    if (communityRollback && item.edition !== "community") return "需要社区版离线包";
    if (freshRestore && originalEnterprise !== (item.edition === "enterprise"))
      return originalEnterprise ? "需要企业版离线包" : "需要社区版离线包";
    if ((freshRestore || communityRollback) && !packageSupportsRestore(backup, item))
      return "不支持还原部署";
    if (reuseHost && target.arch !== item.arch) return `目标服务器需要 ${target.arch} 架构`;
    if (
      kind === "upgrade" &&
      source &&
      !sameVersion(
        String(item.version).split(".")[0],
        String(source.version).split(".")[0],
      )
    )
      return isV2(source.version) ? "V2 到 V3 请使用版本迁移" : "不能通过升级降至 V2";
    if (kind === "upgrade" && source && item.arch !== source.arch)
      return `当前实例需要 ${source.arch} 架构`;
    if (kind === "upgrade" && source) {
      if (item.adapter === builtinAdapter && !["enterprise", "community"].includes(item.edition))
        return "无法识别社区版或企业版，请核对离线包";
      if ((source.deploymentAdapter === VENDOR_ENTERPRISE_ADAPTER) !== (item.edition === "enterprise"))
        return source.deploymentAdapter === VENDOR_ENTERPRISE_ADAPTER ? "需要企业版离线包" : "需要社区版离线包";
      if (compareVersions(item.version, source.version) <= 0)
        return "须高于当前版本";
      if (item.minimumUpgradeSource && compareVersions(source.version, item.minimumUpgradeSource) < 0)
        return `来源须为 ${item.minimumUpgradeSource} 或更高版本`;
    }
    if (kind === "upgrade" && !item.purposes?.includes("upgrade"))
      return "此包未支持离线升级";
    return kind === "plugin" && source ? pluginVersionIssue(item, source) : "";
  };
  const protectionPackageIssue = !protectionPackageId ? "" : !media
    ? "找不到原升级任务的回退包。请核对软件包库和原任务记录。"
    : mediaUnavailable(media) ? "原回退包不可用，请在软件包管理中重新校验。"
    // The gateway also needs the exact newer package, not a second copy of the backup version.
    : upgradePackageId && (upgradeMedia?.status !== "已校验" || upgradeMedia.arch !== backup?.arch)
      ? "网关回退还需原升级包。请返回升级任务核对并补回。" : "";
  const packageSelect = () => {
    const packages = kind === "plugin" ? state.plugins
      : sameHostMigration ? state.packages.filter((item) => isV3Target(item.version) && item.edition === migrationEdition(source))
      : freshRestore ? restorePackages : state.packages;
    return (
      <>
        <Field label={kind === "plugin" ? "插件包" : "库中离线包"}>
          <Select
            aria-label={kind === "plugin" ? "插件包" : "库中离线包"}
            value={packageId}
            onChange={(event) =>
              selectMedia(packages.find((item) => item.id === event.target.value))
            }
          >
            <option value="">请选择已校验软件包</option>
            {packages.map((item) => (
              <option
                key={item.id}
                value={item.id}
                disabled={!!mediaUnavailable(item)}
              >
                {item.name || item.fileName} · {item.version} ·{" "}
                {item.arch || "插件"} · {mediaUnavailable(item) || item.status}
              </option>
            ))}
          </Select>
        </Field>
        <div className="button-row">
          <Button small icon="upload" onClick={() => setUpload(true)}>
            {kind === "plugin" ? "上传插件包" : "上传离线包"}
          </Button>
          {(!freshRestore || !packages.some((item) => !mediaUnavailable(item))) && <small>
            {packages.some((item) => !mediaUnavailable(item))
              ? "仅可选择兼容且已校验的软件包。"
              : freshRestore ? `请上传 ${backup.version} · ${backup.arch} · ${originalEnterprise ? "企业版" : "社区版"}的完整离线包。`
                : sameHostMigration ? `请上传与源服务器架构（${source?.arch || "待识别"}）匹配的 V3 ${migrationEditionName(source)}完整离线包。`
                : kind === "upgrade" && source ? `请选择高于 ${source.version} 的同一大版本升级包（${source.deploymentAdapter === VENDOR_ENTERPRISE_ADAPTER ? "企业版" : "社区版"} · ${source.arch}）。`
                : kind === "plugin" && source ? `请上传支持 DataEase ${source.version} 的插件包。`
                : "请上传与目标服务器架构匹配的完整离线包。"}
          </small>}
        </div>
        {requireSelection && (
          <Field label={`回退离线包 · ${source.version}`}>
            <Select aria-label="回退离线包" value={rollback?.id || ""} onChange={(e) => change(setRollbackId, e.target.value)}>
              <option value="" disabled>请选择与原部署匹配的回退包</option>
              {verifiedRollbacks.map((item) => <option key={item.id} value={item.id}>{rollbackLabel(item)}</option>)}
            </Select>
          </Field>
        )}
        {needsRollback && (pendingMedia && pendingMedia.id !== packageId ? (
          <div className="button-row">
            <Button small disabled={busy} onClick={verifyPendingMedia}>重新校验 {pendingMedia.version} 回退包</Button>
          </div>
        ) : rollbackIssue ? <Notice tone="amber">{rollbackIssue}</Notice> : null)}
        {media && !freshRestore && (
          <Facts
            rows={[
              ...(media.marketVersion ? [["市场标注版本", media.marketVersion]] : []),
              [kind === "plugin" ? "包内版本" : "版本", media.version],
              ...(kind === "plugin"
                ? [["最低 DataEase 版本", media.requireVersion]]
                : [["架构", media.arch]]),
              ["文件", media.fileName],
              ["SHA-256", media.sha256],
              ...(kind === "plugin" ? [] : [["包内支持的数据库", (media.dbTypes || []).join("、")]]),
              ...(media.adapter === builtinAdapter
                ? [["部署方式", media.edition === "enterprise"
                    ? "企业版单机 Docker Compose"
                    : media.edition === "community" ? "社区版单机 Docker Compose" : "单机 Docker Compose"]]
                : []),
            ]}
          />
        )}
      </>
    );
  };
  const targetFields = () => (
    <>
      <div className="form-grid">
        {kind !== "install" && !reuseHost && (
          <>
            <Field
              label="目标实例名称"
              value={config.name}
              onChange={(event) =>
                update({ ...config, name: event.target.value })
              }
            />
            <Field label="环境标识">
              <Select
                aria-label="目标环境标识"
                value={config.environment}
                onChange={(event) =>
                  update({ ...config, environment: event.target.value })
                }
              >
                {INSTANCE_ENVIRONMENTS.map((item) => (
                  <option key={item}>{item}</option>
                ))}
              </Select>
            </Field>
            <Field
              label="目标服务器"
              readOnly={config.connection === "local"}
              hint={config.connection === "ssh" ? sshAddressHint : undefined}
              value={config.host}
              onChange={(event) =>
                update({
                  ...config,
                  host: event.target.value,
                  dbHost: !config.dbHost || config.dbHost === config.host
                    ? event.target.value : config.dbHost,
                })
              }
            />
            {!state.localManagement || state.remoteOnly || state.containerized || originalEnterprise ? (
              <Field label="连接方式" value="SSH" readOnly />
            ) : (
              <Field label="连接方式">
                <Select
                  aria-label="目标连接方式"
                  value={config.connection}
                  onChange={(event) =>
                    update({
                      ...config,
                      connection: event.target.value,
                      host: event.target.value === "local" ? "127.0.0.1" : "",
                      dbHost: !config.dbHost || config.dbHost === config.host
                        ? event.target.value === "local" ? "127.0.0.1" : "" : config.dbHost,
                    })
                  }
                >
                  <option value="ssh">远程服务器 · SSH</option>
                  <option value="local">运维中心所在服务器</option>
                </Select>
              </Field>
            )}
          </>
        )}
        <Field
          label="安装目录"
          readOnly={mountedTarget}
          value={installationPath}
          onChange={(event) => update({ ...config, path: event.target.value })}
        />
        {kind !== "migrate" && (
          <>
            <Field
              label="服务端口"
              type="number"
              min={1}
              max={65535}
              value={config.port}
              onChange={(event) =>
                update({ ...config, port: event.target.value })
              }
            />
            {reuseHost ? <Field label="服务器架构" value={target.arch} readOnly /> : <Field label="服务器架构">
              <Select
                aria-label="服务器架构"
                value={config.arch}
                onChange={(event) =>
                  update({ ...config, arch: event.target.value })
                }
              >
                <option>x86_64</option>
                <option>ARM64</option>
              </Select>
            </Field>}
          </>
        )}
      </div>
      {additionalInstall && media?.adapter === builtinAdapter && <Field label="数据库部署" value="独立的内置 MySQL" readOnly />}
      {kind === "install" && !additionalInstall && media?.adapter === builtinAdapter && (
        <Field label="数据库部署">
          <Select aria-label="数据库部署" value={config.dbMode}
            onChange={({ target: { value } }) => update({ ...config, dbMode: value, dbType: "MySQL",
              dbHost: "", dbPort: 3306, dbName: value === "builtin" ? installDefaults(media).dbName : "",
              dbUser: "dataease", dbPassword: "" })}>
            <option value="builtin">内置 MySQL</option>
            <option value="external">外部 MySQL</option>
          </Select>
        </Field>
      )}
          {externalInstall && <Notice>请准备独立的 MySQL 8 空库（utf8mb4），确保运维中心和目标服务器都能连接。卸载时保留外部库。</Notice>}
      {freshRestore && !media ? null : builtinInstall || builtinRestore ? (
        <Facts rows={[["数据库名称", config.dbName], ["数据库密码", "由平台生成并保存"],
          ["数据库访问", (reuseHost ? target?.connection : config.connection) === "local" ? "本机容器网络，不发布 3306" : "通过 SSH 访问，宿主机不发布 3306"]]} />
      ) : <DatabaseFields
        fixedType={externalInstall || kind === "install" && isV2(media?.version)}
        supportedTypes={["MySQL"]}
        value={config}
        onChange={update}
        types={
          kind === "install"
            ? media?.dbTypes?.length
              ? media.dbTypes
              : ["MySQL"]
            : [backup?.dbType || "MySQL"]
        }
      />}
      {kind !== "install" && !reuseHost && (
        <CredentialFields
          value={credentials}
          onChange={(value) => change(setCredentials, value)}
          local={config.connection === "local"}
        />
      )}
    </>
  );
  const resolveCheck = (action) => {
    if (action.type === "backup-resources" && kind === "backup") {
      change(setScope, "资源备份");
      setStep(0);
      return;
    }
    const endpoint =
      action.endpoint === "source"
        ? source
        : target ||
          (!["migrate", "restore", "install"].includes(kind) ? source : null);
    if (action.type === "task" && action.taskId)
      return onOpenTask(action.taskId);
    if (action.type === "connection" && endpoint)
      return onManageConnection(endpoint);
    if (action.type === "environment" && endpoint)
      return onManageEnvironment(endpoint);
    // Two-step flows keep every editable field on the first page.
    const lastSettingsStep = Math.max(0, steps.length - 2);
    invalidate();
    const firstPage = (action.type === "target" && kind !== "restore")
      || (action.type === "media" && kind === "plugin");
    setStep(firstPage ? 0 : lastSettingsStep);
    if (action.type === "port") requestAnimationFrame(() => {
      const input = document.querySelector('.wf-content input[aria-label="服务端口"], .wf-content input[aria-label="V3 业务端口"], .wf-content input[aria-label="V3 临时端口"]');
      input?.focus();
      input?.scrollIntoView({ block: "nearest" });
    });
  };
  const scheduleFields = () => (
    <>
      <Check
        checked={scheduled}
        onChange={(value) => change(setScheduled, value)}
      >
        每天定时执行
      </Check>
      {scheduleIssue ? <Notice tone="amber">{scheduleIssue}</Notice> : scheduled && (
        <>
          <div className="form-grid">
            <Field label="每天执行时间（北京时间）">
              <TimeSelect
                label="计划执行时间"
                value={time}
                onChange={(event) => change(setTime, event.target.value)}
              />
            </Field>
            {kind === "backup" && (
              <Field
                label="保留成功备份数"
                type="number"
                min="1"
                max="365"
                value={retention}
                onChange={(event) =>
                  change(setRetention, Number(event.target.value))
                }
              />
            )}
          </div>
          {kind === "backup" ? (
            <p className="wf-help">
              保存后按计划执行。新备份校验通过后，只清理同类旧副本。
            </p>
          ) : (
            <Notice>保存后按计划执行，本次不会立即运行。</Notice>
          )}
        </>
      )}
    </>
  );
  const steps =
    kind === "migrate"
      ? existingMigration ? ["选择 V3 目标", "确认迁移"] : ["选择 V3 目标", "目标配置", "确认迁移"]
      : kind === "backup"
        ? ["备份设置"]
        : kind === "restore"
          ? fixedRestore ? ["备份与目标", "确认还原"] : ["备份与用途", "目标环境", "确认还原"]
          : kind === "install"
            ? ["目标与安装配置", "确认安装"]
            : kind === "check"
              ? ["检查设置"]
              : kind === "plugin" ? ["目标与插件", "登录 DataEase", "确认安装"]
              : kind === "upgrade" ? ["目标与软件包", "确认升级"] : ["目标与软件包", "执行设置", "确认执行"];
  const needsVerification = Boolean(pendingMedia && step === steps.length - 1);
  return (
    <>
      <WizardFrame
        title={additionalInstall ? "同机另装 DataEase" : names[kind]}
        helpTopic={workflowHelp[kind]}
        identity={
          kind === "restore"
            ? `备份：${backup?.name} · ${backup?.version}`
            : sameHostMigration
              ? source ? `${source.name} · ${environment} · ${source.version} → ${media?.version || "V3"}` : "选择 V2 源实例"
            : kind === "migrate"
              ? `${source?.name || "选择 V2 源实例"} → ${target?.name || (targetMode === "manual" ? config.name || "未接入的 V3" : "选择 V3 目标实例")}`
              : kind === "install" && target
                ? [additionalInstall ? targetName || "新实例" : target.name, target.connection === "local" ? "本机" : target.host, media?.version].filter(Boolean).join(" · ")
                : source
                  ? `${source.name} · ${source.host} · ${source.version}`
                  : kind === "plugin" ? media?.name || media?.fileName || "选择目标实例"
                  : target?.name || config.name || (kind === "install" ? "填写目标服务器" : "选择操作环境")
        }
        steps={steps}
        step={step}
        onClose={onClose}
        onBack={() => {
          setStep(step - 1);
          invalidate();
        }}
        onNext={next}
        nextDisabled={!!scheduleIssue || progress?.state === "uncertain" || !!(kind === "upgrade" && limits.upgrade) || needsVerification || Boolean(step === 0 && rollbackIssue) || Boolean(flow.protectionTaskId && protectionPackageIssue)
          || (kind === "restore" && !!targetError) || (kind === "plugin" && Boolean(limitation || targetError))
          || (step === 0 && existingMigration && !v3Targets.some(item => !rehearsalTarget(item)))
          || (step === steps.length - 1 && confirmRequired && (!targetName || confirm !== targetName || !!targetError || (checkHostBoot && !hostBootChecked)))}
        nextLabel={
          step === steps.length - 1
            ? scheduled
              ? "保存计划"
              : progress?.state === "completed" && progress.submission?.passed === false
                ? "重新检查并执行"
                : kind === "migrate"
                  ? sameHostMigration ? "确认同机迁移" : "确认覆盖并迁移"
                  : kind === "check"
                    ? "开始检查"
                    : `确认${{ backup: consistent === "online" && vendorWholeBackup(source, scope) ? "归档" : "备份", restore: "还原", install: "安装", upgrade: "升级", plugin: "安装插件" }[kind]}`
            : undefined
        }
        busy={busy}
        busyLabel={verifying ? "正在重新校验离线包" : progress ? null : scheduled ? "正在保存计划" : "正在确认操作"}
        error={targetError || (step > 0 && !pendingMedia && protectionPackageIssue) || error}
      >
        {protectionBusy && <Button small onClick={() => onOpenTask(protectionBusy.id)}>查看当前任务</Button>}
        {step === 0 && (
          <>
            <h3>{steps[0]}</h3>
            {!["install", "restore"].includes(kind) &&
              instanceSelect(
                sourceId,
                (id) => {
                  setSourceId(id);
                  setSourceRevision(state.instances.find((item) => item.id === id)?.revision ?? 0);
                  setTakeOverPort(false);
                  setRollbackId("");
                  if (kind === "migrate") {
                    const selected = state.instances.find((item) => item.id === id);
                    const packages = migrationPackages(selected);
                    if (rehearsalTarget(selected) || (!sourceId && existingMigration && !targetId && packages.length)) {
                      setTargetMode("same-host");
                      setTargetId("");
                      setPackageId(packages.length === 1 ? packages[0].id : "");
                      setConfig((current) => ({ ...current, ...migrationDefaults(selected, "same-host") }));
                      return;
                    }
                  }
                  if (kind === "migrate" && !existingMigration)
                    setConfig((current) => ({ ...current, ...migrationDefaults(state.instances.find((item) => item.id === id), targetMode) }));
                },
                kind === "migrate" ? "V2 源实例" : kind === "plugin" ? "目标实例" : "操作实例",
                kind === "migrate"
                  ? state.instances.filter((item) =>
                      /^v?2\./.test(item.version) && !item.archivedByMigrationTo,
                    )
                  : state.instances.filter((item) => !emptyHost(item) && (!item.archivedByMigrationTo || item.id === instance?.id)),
                kind === "plugin" ? (item) => pluginTargetIssue(item) || pluginVersionIssue(media, item) : undefined,
              )}
            {kind === "migrate" && (
              <>
                {drillSource ? <Notice>演练 V2 只能在同机新建演练 V3，不能覆盖已有实例。迁移后自动任务保持暂停。</Notice> : (
                <Field label="目标选择方式">
                  <Select
                    aria-label="目标选择方式"
                    value={targetMode}
                    onChange={(event) => {
                      const mode = event.target.value;
                      change(setTargetMode, mode);
                      setTakeOverPort(false);
                      setTargetId("");
                      setPackageId("");
                      setConfig((current) => ({
                        ...current,
                        name: "",
                        path: "/opt/dataease3.0",
                        ...migrationDefaults(source, mode),
                      }));
                    }}
                  >
                    <option value="managed">已接入的 V3 实例</option>
                    <option value="manual">已安装但未接入的 V3</option>
                    <option value="same-host">在 V2 服务器上新建 V3</option>
                  </Select>
                </Field>)}
                {targetMode === "managed" ? (
                  v3Targets.length ? instanceSelect(targetId, setTargetId, "V3 目标实例", v3Targets,
                    item => rehearsalTarget(item) ? "仅限恢复演练" : "")
                    : <Notice>尚未接入 V3。已有 V3 请选「已安装但未接入的 V3」。使用内置 MySQL 的单机 V2 也可选择「在 V2 服务器上新建 V3」。</Notice>
                ) : sameHostMigration ? (
                  !limits.sameHost && <Notice>新 V3 沿用 V2 的名称、环境标识和连接。请准备 V3 {migrationEditionName(source)}离线包和空闲端口。</Notice>
                ) : (
                  <Notice>
                    此目标必须已经安装
                    V3，迁移不会自动安装。配置和连接在下一步填写。
                  </Notice>
                )}
                <Check
                  checked={copySyncTaskLogs}
                  onChange={(value) => change(setCopyLogs, value)}
                >
                  同时迁移数据同步任务的历史日志（可选）
                </Check>
              </>
            )}
            {kind === "check" && (
              <>
                <Notice>
                检查容器、版本、数据库和存储空间。可在健康检查中查看和导出结果。
                </Notice>
                {scheduleFields()}
              </>
            )}
            {kind === "backup" && (
              <>
                {source?.recoveryRequired && <Notice tone="amber">实例待恢复。手动备份将标记为故障期间副本，不替换原备份。计划备份暂缓执行。</Notice>}
                <Field label="备份范围">
                  <Select
                    aria-label="备份范围"
                    value={scope}
                    onChange={(event) => change(setScope, event.target.value)}
                  >
                    <option value="整体备份">整体备份（数据库与资源）</option>
                    <option value="数据备份">{source?.dbType === "MySQL" && limits.backup ? "元数据库（仅导出）" : "数据备份（元数据库与共库引擎）"}</option>
                    <option value="资源备份">资源备份（上传文件、字体、插件等）</option>
                  </Select>
                </Field>
                {!metadataOnly && <Notice>
                  {scope === "整体备份"
                    ? source?.deploymentAdapter === VENDOR_ENTERPRISE_ADAPTER
                      ? consistent === "online"
                        ? "在线归档仅供导出。需要还原或异机重建时，请选择停止应用后备份。"
                        : "停服后备份数据库、资源和网关状态。还原到其他部署时保留目标网关。"
                      : "归档元数据库、共库引擎、资源、插件和部署配置。外部数据源及容器镜像需单独保留。"
                    : scope === "数据备份"
                      ? "备份 DataEase 数据库，不包含外部业务数据库的原始数据。"
                    : "保存资源与插件文件。适合数据库或引擎需要单独备份的实例。"}
                </Notice>}
              </>
            )}
            {["upgrade", "plugin"].includes(kind) && !(kind === "upgrade" && limits.upgrade) && packageSelect()}
            {limitation && (
              <Notice tone="amber">
                {limitation}
                {kind === "backup" && scope !== "数据备份" && <Button small onClick={() => change(setScope, "资源备份")}>改为资源备份</Button>}
                {sameHostMigration && !drillSource && !limits.migration && limits.sameHost && v3Targets.length > 0 && (
                  <Button small onClick={() => { change(setTargetMode, "managed"); setTargetId(""); setPackageId(""); }}>选择已有 V3</Button>
                )}
              </Notice>
            )}
            {kind === "install" && (reuseHost ? (
              <>
                <Endpoint instance={target} label={additionalInstall ? "沿用服务器" : "安装目标"} onManage={onManageConnection} />
                {additionalInstall && <>
                  <Notice>沿用原实例连接，新实例使用独立的目录、端口和内置 MySQL。原实例和全局 dectl 保持不变。</Notice>
                  <Field label="新实例名称" value={config.name} onChange={(event) => update({ ...config, name: event.target.value })} />
                </>}
                {packageSelect()}
                {media && targetFields()}
              </>
            ) : <Notice tone="amber">该实例的安装状态已变化，请返回实例管理刷新。</Notice>)}
            {kind === "restore" && (
              <>
                <Facts
                  rows={[
                    ["备份来源", backup?.instanceName],
                    ["恢复点", backupTime(backup)],
                    ["版本 / 数据库", `${backup?.version} / ${backup?.dbType}`],
                    ["校验", backupStatusLabel(backup?.status)],
                    ["副本位置", backupLocation(backup || {})],
                  ]}
                />
                {drillBackup ? <Notice>备份来自演练实例，仅可用于恢复演练。故障恢复请选择业务实例的备份。</Notice>
                  : lockedDrill && <Notice>当前目标仅用于恢复演练。故障恢复请另选业务实例或空服务器。</Notice>}
                {undoDrill && <Notice>将还原演练前的业务环境。核验通过后恢复业务用途，自动任务保持暂停。</Notice>}
                {!fixedRestore && (!originalEnterprise || allowsEmptyRestore) && (
                  <Field label="恢复用途">
                    <Select
                      aria-label="恢复用途"
                      value={restorePurpose}
                      disabled={drillBackup || lockedDrill}
                      onChange={(event) => {
                        change(setPurpose, event.target.value);
                        if (event.target.value !== "rehearsal" || flow.targetId) return;
                        if (targetMode === "managed" || (target && rehearsalMismatch(backup, target, "rehearsal")))
                          setTargetId("");
                        if (targetMode === "managed" && originalEnterprise)
                          setTargetMode(vacantHosts.some(item => !emptyHostMismatch(item, "rehearsal")) ? "vacant" : "manual");
                      }}
                    >
                      <option value="disaster">故障恢复（含异机）</option>
                      <option value="rehearsal" disabled={!!rehearsalBlock}>
                        {rehearsalBlock ? "恢复演练（需另一台独立服务器）" : "恢复演练"}
                      </option>
                    </Select>
                  </Field>
                )}
              </>
            )}
          </>
        )}
        {((step === 1 && !fixedRestore && !existingMigration && !["upgrade", "install"].includes(kind)) || (step === 0 && fixedRestore) || kind === "backup") && (
          <>
            {step === 1 && <h3>{steps[1]}</h3>}
            {kind === "migrate" && (
              <>
                {sameHostMigration ? (
                  <>
                    <Endpoint instance={source} label="源端与部署主机" onManage={onManageConnection} />
                    <div className="form-grid">
                      <Field label="V3 安装目录" value={installationPath} readOnly={mountedTarget}
                        onChange={(event) => update({ ...config, path: event.target.value })} />
                      <Field label={takeOverPort ? "V3 临时端口" : "V3 业务端口"} type="number" min={1} max={65535} value={config.port}
                        hint={source?.port ? `V2 使用 ${source.port}，请为 V3 指定不同的空闲端口。` : undefined}
                        onChange={(event) => update({ ...config, port: event.target.value })} />
                    </div>
                    {source?.port && !source.businessProxy && (source.businessPorts?.length ?? 1) <= 1 &&
                      <Check checked={takeOverPort} onChange={(value) => change(setTakeOverPort, value)}>
                        数据迁移完成后，V3 接管 V2 端口 {source.port}
                      </Check>}
                    {packageSelect()}
                  </>
                ) : (
                  <>
                    <Endpoint
                      instance={source}
                      label="源端"
                      onManage={onManageConnection}
                    />
                    <Field
                      label="目标已安装版本"
                      value={config.version}
                      onChange={(event) =>
                        update({ ...config, version: event.target.value })
                      }
                      placeholder="例如 v3.3.1 或 3.3.1"
                    />
                    {targetFields()}
                  </>
                )}
                <Notice>
                  {sameHostMigration
                    ? "迁移开始时停止 V2 应用和配套服务，仅保留 MySQL。校验 V2 备份后安装 V3，迁移完成时停止原 MySQL。"
                    : reuseSameHostTarget
                    ? "复用上次同机迁移创建的 V3。停服并校验两端备份后覆盖目标，迁移完成时停止原 V2 的 MySQL，保留原数据。"
                  : "停止两端应用，保留 MySQL。校验两端保护备份后覆盖目标，启动 V3 并自动核验。"}
                </Notice>
              </>
            )}
            {kind === "backup" && (
              <>
                <Field
                  label="备份名称"
                  value={config.nameBackup}
                  onChange={(event) =>
                    update({ ...config, nameBackup: event.target.value })
                  }
                  placeholder={source ? `${source.name} · ${scope}` : "选择操作实例后自动命名"}
                  hint="保存到运维中心备份库，可在备份详情中导出。"
                />
                {!metadataOnly && <>
                <Field label="一致性方式">
                  <Select
                    aria-label="备份一致性"
                    value={consistent}
                    onChange={(event) =>
                      change(setConsistent, event.target.value)
                    }
                  >
                    <option value="pause">停止应用后备份（推荐）</option>
                    <option value="online">
                      {vendorWholeBackup(source, scope) ? "在线归档（仅供导出）" : "在线备份（需核对恢复点一致性）"}
                    </option>
                  </Select>
                </Field>
                <Notice tone={consistent === "pause" ? "blue" : "amber"}>
                  {consistent === "pause"
                    ? `备份前暂停运行中的 ${applicationServices(source)}，结束后恢复原有服务，数据库不停止。${source?.canManageAutomation ? "应用重启后自动任务暂停，需重新授权。" : ""}`
                    : vendorWholeBackup(source, scope)
                      ? "不改变应用状态。归档不含网关状态，不能用于整体还原。"
                      : scope === "整体备份"
                      ? "不改变应用状态。数据库和资源可能来自不同时刻。"
                      : scope === "资源备份" ? "不改变应用状态。归档期间资源文件可能变化。"
                        : "只备份元数据库，不改变应用状态。"}
                </Notice>
                </>}
              </>
            )}
            {kind === "backup" && scheduleFields()}
            {kind === "plugin" && (
              <>
                <Notice tone="amber">仅支持首次安装，需要有效的企业授权。安装前会停服并创建整体备份。已有插件请在目标 DataEase 的插件管理中更新。</Notice>

                <Field
                  label="目标 DataEase 的 admin 密码"
                  type="password"
                  autoComplete="off"
                  hint="仅用于本次安装，请输入所选实例的密码。"
                  value={credentials.dataeaseAdminPassword}
                  onChange={(event) =>
                    change(setCredentials, {
                      ...credentials,
                      dataeaseAdminPassword: event.target.value,
                    })
                  }
                />
                <details>
                  <summary>自定义 API 前缀</summary>
                  <Field label="DataEase API 前缀" value={config.apiPrefix}
                    onChange={(event) => update({ ...config, apiPrefix: event.target.value })} />
                </details>
              </>
            )}
            {kind === "restore" && (
              <>
                {!flow.targetId && !fixedRestore && (
                  <Field label="恢复方式">
                    <Select
                      aria-label="恢复方式"
                      value={targetMode}
                      onChange={(event) => {
                        const mode = event.target.value;
                        change(setTargetId, mode === "managed" && purpose !== "rehearsal" ? originalTarget?.id || "" : "");
                        setTargetMode(mode);
                      }}
                    >
                      <option
                        value="manual"
                        disabled={!allowsEmptyRestore}
                      >
                        {allowsEmptyRestore ? "新服务器（需匹配的离线包）" : "新服务器（需支持异机恢复的整体备份）"}
                      </option>
                      <option value="managed" disabled={!hasRestoreTarget}>
                        已安装的兼容实例{!hasRestoreTarget ? "（暂无匹配实例）" : ""}
                      </option>
                      <option value="vacant" disabled={!allowsEmptyRestore || !hasVacantRestoreTarget}>
                        {rehearsal ? "已添加的独立空服务器" : "已添加的空服务器（含原机重建）"}
                        {!allowsEmptyRestore ? "（需支持异机恢复的整体备份）" : !hasVacantRestoreTarget ? "（暂无匹配的服务器）" : ""}
                      </option>
                    </Select>
                  </Field>
                )}
                {conflict && <Notice tone="amber">{conflict.name} · {restoreMismatch(conflict)}</Notice>}
                {(flow.targetId || fixedRestore) && target ? (
                  <Endpoint
                    instance={target}
                    label="恢复目标"
                    onManage={onManageConnection}
                  />
                ) : targetMode === "vacant" ? (
                  instanceSelect(targetId, setTargetId, "恢复目标服务器", vacantHosts, emptyHostMismatch)
                ) : targetMode === "managed" ? (
                  instanceSelect(
                    targetId,
                    setTargetId,
                    "已有恢复目标",
                    state.instances.filter((item) => !emptyHost(item)),
                    restoreMismatch,
                  )
                ) : null}
                {freshRestore && (targetMode === "manual" || reuseHost) && (
                  <>
                    {packageSelect()}
                    {targetFields()}
                  </>
                )}
                {protectionPackageId ? (
                  <>
                    <Facts rows={[["原任务回退包", media ? rollbackLabel(media) : "未找到"]]} />
                    {pendingMedia ? (
                      <Button small disabled={busy} onClick={verifyPendingMedia}>重新校验回退包</Button>
                    ) : protectionPackageIssue ? <Notice tone="red">{protectionPackageIssue}</Notice> : (
                      <Notice>先核对实际版本。若已切换到新版，将自动使用此包回退至 {backup.version}。</Notice>
                    )}
                  </>
                ) : (needsProtectionPackage || communityRollback) && (
                    <>
                      <Notice>先核对实际版本。若应用已升级，将使用 {backup?.version} 完整离线包回退，再恢复数据与资源。
                        {!needsProtectionPackage && "仍为原版时无需选包。"}</Notice>
                      {packageSelect()}
                    </>
                  )}
                <Notice tone="amber">
                  {unknownBackupOrigin(backup) && "此备份未记录创建时的任务状态，请先核对恢复点。"}
                  {backup?.interruptedCopy && "此副本在任务中断后补登记，请先核对恢复点。"}
                  {backup?.recoveryCopy && "此副本创建于故障期间，数据可能不完整。"}
                  {freshRestore ? originalEnterprise
                    ? `在目标服务器部署 ${backup.version} 企业版，再还原数据库和资源。网关使用新部署的原厂路由，自定义路由和证书需重新配置。`
                    : "在目标服务器部署匹配版本，再还原整体备份中的数据和资源。"
                    : partialRestoreNotice || (originalEnterprise
                        ? target?.id !== backupInstanceId(backup)
                          ? "先保护目标，再覆盖数据库、账号和资源。保留目标网关、端口与连接，按备份恢复管理员密码。"
                          : "覆盖原部署的数据库、资源与网关状态，保留端口、连接与 Compose 配置。"
                        : "覆盖目标数据库、资源与部署配置。")}
                  {!originalEnterprise && backup?.scope !== "整体备份" &&
                    "此备份不能重建完整环境，须选择已有兼容实例。"}
                {lockedDrill ? "当前目标仅用于恢复演练，自动任务保持暂停。故障恢复请更换目标。"
                  : rehearsal && "请使用另一台独立服务器，演练前在网络侧限制访问，自动任务保持暂停。"}
                </Notice>
              </>
            )}
          </>
        )}
        {(step === 2 || (step === 1 && (fixedRestore || existingMigration || ["upgrade", "install"].includes(kind)))) && (
          <>
            <h3>{kind === "migrate" ? "确认迁移" : "核对本次操作"}</h3>
            <Facts
              rows={[
                ...(kind === "migrate" ? [] : [["操作", names[kind]]]),
                ...(kind === "migrate" && !sameHostMigration
                  ? [["V2 源实例", source?.name]]
                  : kind === "restore"
                    ? [["备份来源", backup?.instanceName],
                       ["恢复点", [backup?.scope, backupTime(backup)].filter(Boolean).join(" · ")]]
                    : []),
                [
                  sameHostMigration ? "同机实例" : ["migrate", "restore", "install", "plugin"].includes(kind)
                    ? "目标实例"
                    : "操作实例",
                  targetName,
                ],
                ["目标服务器", targetServer?.connection === "local" ? "运维中心所在服务器" : targetServer?.host],
                ...(kind === "restore" ? [["恢复用途", rehearsal ? "恢复演练" : "故障恢复"]] : []),
                ...(sameHostMigration ? [["V3 安装目录", installationPath]] : []),
                ...(kind === "migrate" ? [["V3 环境", sameHostMigration && takeOverPort ? `${environment} · 临时端口 ${config.port} → 业务端口 ${source?.port}` : migrationTarget?.port
                  ? `${environment} · 业务端口 ${migrationTarget.port}` : `${environment} · 业务端口由目标配置识别`]] : []),
                ...(kind === "upgrade" ? [["当前版本", source?.version]] : []),
                ...(changesGateway
                  ? [["APISIX 网关", `${rollback.gatewayVersion} → ${media.gatewayVersion}`]] : []),
                ...(rollback ? [["回退离线包", rollbackLabel(rollback)]] : []),
                ...(protectionPackageId && media ? [["原任务回退包", rollbackLabel(media)]] : []),
                ...(kind === "plugin" ? [["插件包", [media?.name || media?.fileName, media?.version].filter(Boolean).join(" · ")]] : []),
                [
                  kind === "plugin" ? "DataEase 版本" : "目标版本",
                  kind === "restore"
                    ? backup?.version
                    : kind === "upgrade" || kind === "install" || sameHostMigration
                      ? media?.version
                      : target?.version || config.version || source?.version,
                ],
                ...(kind === "install" ? [
                  ...(additionalInstall ? [["安装目录", installationPath]] : []),
                  ["数据库", externalInstall
                    ? `外部 MySQL · ${config.dbHost.trim()}:${config.dbPort} / ${config.dbName.trim()}`
                    : builtinInstall ? `内置 MySQL · ${config.dbName}` : config.dbType],
                  ["环境与端口", `${environment} · ${config.port}`],
                ] : []),
              ]}
            />
            {kind === "migrate" && (
              <div className="wf-migration-fixed-impact">
                <strong>{sameHostMigration ? "迁入新建 V3" : "必须覆盖目标"}：{targetName}</strong>
                {sameHostMigration
                  ? "迁移期间 V2 仅保留 MySQL 运行。迁移完成时停止原 MySQL，保留 V2 数据，主机上的 dectl 切换至 V3。"
                  : "两端停服并校验保护备份后，重建 V3 数据库并替换目标资源。若写入后失败，可在任务详情还原目标保护备份。"}
                {reuseSameHostTarget && <div>迁移完成时停止原 V2 的 MySQL，保留 V2 数据，主机上的 dectl 指向 V3。</div>}
                <div>
                  迁移后请用 V2 的管理员密码登录 V3。
                  {source?.hasSavedDataEaseAdmin === false && (
                    <>运维中心未保存该密码。
                      {source.canSaveDataEaseAdmin && <button type="button" className="link" disabled={busy}
                        onClick={() => setAdminSource(source)}>验证并保存 V2 密码</button>}
                    </>
                  )}
                </div>
                <div>
                  {(sameHostMigration ? migrationEdition(source) === "enterprise" : target?.deploymentAdapter === VENDOR_ENTERPRISE_ADAPTER) && "请备好 V3 企业授权文件。迁移后若授权失效，普通用户将无法登录。"}
                    {sameHostMigration && takeOverPort
                      ? "迁移完成后切换端口。首次核验失败会尝试恢复 V2。核验中断后，请按任务详情中的可用操作处理。"
                      : "V3 启动时沿用目标端口。"}请提前限制业务流量，自动任务保持暂停。
                </div>
              </div>
            )}
            {additionalInstall && <Notice>若服务器已有全局 dectl，请从它管理的实例发起同机另装。新实例使用自身安装目录下的 bin/dectl。</Notice>}
            {kind === "install" && !additionalInstall && media?.adapter === builtinAdapter && (
              <Notice>使用原厂安装脚本。已有的 Docker 和 Compose 会直接复用，缺少时从离线包安装。首次启动前会暂停自动任务。</Notice>
            )}
            {["upgrade", "restore", "plugin"].includes(kind) && (
              <Notice tone="amber">
                {kind === "upgrade"
                  ? media?.componentUpgradeFrom === source?.version
                    ? "先检查磁盘空间，再停服并创建整体备份。内置 MySQL 和同步执行器将一起升级，升级失败时回退到旧版。"
                    : changesGateway && rollback.gatewayVersion === media.gatewayUpgradeFrom
                      ? isV2(source.version)
                        ? "先停服并整体备份，再升级网关和截图服务。保留网关端口，不再直接发布应用端口 8100。失败时自动回退。"
                        : "先检查磁盘和回退条件，再停服并整体备份。网关随应用升级，失败时自动回退。"
                      : "先检查升级条件与磁盘空间，通过后停服并创建整体保护备份。"
                  : kind === "plugin" ? "安装插件前会停服并创建整体备份。"
                  : flow.protectionTaskId ? "先保存当前资源副本，再用原任务的整体备份覆盖目标。"
                  : partialRestoreNotice ? partialRestoreNotice
                  : originalEnterprise && !freshRestore && target?.id !== backupInstanceId(backup)
                    ? "先创建并校验目标保护备份，再覆盖数据库、账号与业务资源，保留目标网关和连接。"
                    : freshRestore ? "安装后还原数据库和资源。" : "整体还原会覆盖目标数据库和资源。"}
                {kind === "restore" && !partialRestoreNotice && "登录请使用备份时的账号和密码。"}
                {rehearsal ? "请提前限制演练环境的网络访问。" : "启动时沿用目标网络和端口。"}自动任务保持暂停。
              </Notice>
            )}
            {kind === "install" && <Notice>服务启动时按安装配置映射端口。请提前限制网络访问，自动任务保持暂停。</Notice>}
            {checkHostBoot && <Check checked={hostBootChecked} onChange={setHostBootChecked}>
              已核对宿主机的 dataease.service 和启动脚本，确认重启时不会自行拉起已停服的本机实例
            </Check>}
            {confirmationField}
          </>
        )}
        {progress && <SubmissionProgress progress={progress} onAction={resolveCheck} />}
        {needsVerification && (
          <div className="button-row">
            <Button small disabled={busy} onClick={verifyPendingMedia}>
              重新校验 {pendingMedia.version} {pendingMedia.id === packageId ? "离线包" : "回退包"}
            </Button>
          </div>
        )}
      </WizardFrame>
      {adminSource && (
        <InstanceAdminDialog instance={adminSource} save onClose={() => setAdminSource(null)}
          onChanged={() => { invalidate(); void onRefresh().catch(setError); }} />
      )}
      {upload && (
        <UploadDialog
          kind={kind === "plugin" ? "plugin" : "package"}
          onClose={() => setUpload(false)}
          onSaved={async (item) => {
            await onRefresh();
            if (isRollbackPackage(item) && item.status === "已校验") {
              setRollbackId(item.id);
              invalidate();
              setUpload(false);
              return;
            }
            const mismatch = mediaUnavailable(item);
            if (mismatch) {
              setError(item.status === "已校验" ? `软件包已入库，无法用于本次操作：${mismatch}。` : item.validationMessage || mismatch);
              setUpload(false);
              return;
            }
            selectMedia(item);
            setUpload(false);
          }}
        />
      )}
    </>
  );
}
