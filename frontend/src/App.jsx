import React, { useEffect, useMemo, useRef, useState } from "react";
import { Badge, Empty, ManualLink } from "./ui";
import { portReturnLabel } from "./taskLog";
import {
  Button,
  Icon,
  Select,
  TimeSelect,
  Field,
  Check,
  Notice,
  ErrorNotice,
  OpenPlatformLogs, OpenTaskList,
  Modal,
  OperationFooter,
  Facts, OperationLimits,
  CheckResults,
  tone,
  backupLocation,
  Elapsed,
  SubmissionProgress,
  taskActivity,
  taskInProgress,
  taskResult,
  taskResultLabel,
  statusLabel,
} from "./components";
import {
  PageHeading,
  ModuleSummary,
  ListHeading,
  ListFooter,
  TableRegion,
} from "./ModuleLayout";
import {
  Login,
  PasswordDialog,
  ConnectDialog,
  UploadDialog,
  ExportBackupDialog,
  TaskDialog,
  InstanceAdminDialog,
  AutomationDialog,
} from "./Dialogs";
import Workflow, { workflowHelp } from "./Workflow";
import { OnlinePackageDialog, DownloadRows, DownloadSettingsDialog, DownloadDetailDialog, downloadFilters, isDownloadActive } from "./PackageDownloads";
import { CenterBar, usePackageStorage, PackageSummary, CleanupDialog } from "./CenterResources";
import { BackupCleanup, BackupRecords, sizeLabel } from "./BackupManagement";
import MigrationOverview from "./MigrationOverview";
import InstanceTaskProgress from "./InstanceTaskProgress";
import PlatformLogDialog from "./PlatformLogDialog";
import { api, post, put, exportJson } from "./api";
import { useTaskSubmission } from "./useTaskSubmission";
import { INSTANCE_ENVIRONMENTS, VENDOR_ENTERPRISE_ADAPTER, applicationServices, instanceEnvironment, rehearsalTarget } from "./instanceEnvironment";
import { ambiguousRecoveryHint, backupInstanceId, backupOrigin, backupPurpose, backupTime, backupProtection, unknownBackupOrigin, canRebuildFromBackup, date, restoreOptions, stopTargetHint } from "./backupProtection";
const uninstalled = (item) => item?.status === "未安装";
const instanceStatusHint = "显示运维中心上次记录的状态。主机断网或重启后，请运行健康检查。";
function InstanceProtection({ instance, backups }) {
  const { protected: covered, label, backup, detail } = backupProtection(instance, backups);
  return (
    <td>
      <span className={covered ? "protected" : "protection-incomplete"}>{label}</span>
      {backup && <small>{backup.restoreMode === "manual" ? "归档于" : "恢复点"} {backupTime(backup)}</small>}
      {detail && <small>{detail}</small>}
    </td>
  );
}

const removeLabel = (item) => item.localBuiltin ? "解除本机 DataEase 接入"
  : uninstalled(item) ? "移除服务器" : "删除实例";
const taskForInstance = (task, id) => task.instanceId === id || task.targetId === id;
const openTaskStates = new Set(["queued", "running", "pending_acceptance", "checking_acceptance",
  "accepting", "aborting", "reconciliation_required", "reconciling"]);
const finishedTaskStatuses = new Set(["成功", "失败", "已中断", "已取消"]);
function healthExport(item) {
  const rows = item.healthReport?.checks ?? item.healthReport;
  const checked = item.lastCheck && Array.isArray(rows) && rows.length > 0;
  return {
    instanceId: item.id, name: item.name, host: item.host, version: item.version,
    health: checked ? item.health : "未检查",
    checkedAt: checked ? item.lastCheck : null,
    checks: checked ? rows : [],
  };
}

const wholeRecoveryPoint = (backup, instance) => canRebuildFromBackup(backup) && backup.arch === instance.arch;
const menus = [
  ["overview", "运维概览", "overview"],
  ["instances", "实例管理", "server"],
  ["migration", "版本迁移", "migrate"],
  ["backups", "备份与还原", "database"],
  ["health", "健康检查", "shield"],
  ["packages", "软件包管理", "folder"],
  ["tasks", "任务中心", "tasks"],
];
const empty = {
  instances: [],
  packages: [],
  plugins: [],
  backups: [],
  tasks: [],
  plans: [],
  healthPlans: [],
  downloads: [],
};

const operationName = (kind) =>
  ({
    install: "安装实例",
    upgrade: "离线升级",
    migrate: "版本迁移",
    backup: "创建备份",
    restore: "还原备份",
    check: "健康检查",
    plugin: "安装插件",
    service: "服务操作",
    automation: "管理自动任务",
    uninstall: "卸载 DataEase",
  })[kind] || kind;

function InstanceStatus({ instance, currentTask, lastResult, onTask }) {
  const task = currentTask || lastResult;
  const finished = Boolean(task && !currentTask);
  const status = instance.archivedByMigrationTo ? "已迁移" : instance.requiresLocalAdoption ? "待接入" : statusLabel(instance.status) || "未知";
  const running = currentTask && taskInProgress(currentTask);
  const service = task?.kind === "service"
    ? { "启动应用": "启动实例", "停止应用": "停止实例" }[task.stages?.[0]?.title]
    : null;
  const operation = task && (service || task.operationLabel || operationName(task.kind));
  const caption = task && `${operation} · ${running ? taskActivity(task).title : taskResultLabel(task)}`;
  return <>
    <Badge tone={tone(instance.archivedByMigrationTo ? "已停止" : status)}>{status}</Badge>
    <small className={`instance-status-note${task ? " has-task" : ""}`}>
      <span className="instance-status-fallback" aria-hidden={task ? true : undefined}>
        {instance.needsHostConnection ? "待连接宿主机" : instance.connection === "local" ? "本机管理" : "SSH 管理"}
      </span>
      {task && (
        <span className="instance-task-actions">
          <button type="button" className="link instance-task-link" title={caption} onClick={() => onTask(task)}>
            {running && <span className="task-spinner" aria-hidden="true" />}
            <span className="instance-task-caption">{finished ? operation : caption}</span>
            {finished && <span className={`instance-task-outcome ${tone(taskResult(task))}`}> · {taskResultLabel(task)}</span>}
          </button>
        </span>
      )}
    </small>
  </>;
}

export default function App() {
  const accountTrigger = useRef(null);
  const [session, setSession] = useState(null),
    [state, setState] = useState(empty),
    [page, setPage] = useState(
      menus.some((item) => item[0] === location.hash.slice(1))
        ? location.hash.slice(1)
        : "overview",
    ),
    [query, setQuery] = useState(""),
    [filter, setFilter] = useState("全部"),
    [tab, setTab] = useState("备份记录"),
    [mediaTab, setMediaTab] = useState("package"),
    [dialog, setDialog] = useState(null),
    [logReference, setLogReference] = useState(null),
    [flow, setFlow] = useState(null),
    [error, setError] = useState(""),
    [toast, setToast] = useState(""),
    [refreshing, setRefreshing] = useState(false),
    [accountOpen, setAccountOpen] = useState(false);
  const [resourceVersion, setResourceVersion] = useState(0);
  const storage = usePackageStorage(session?.authenticated && page === "packages", state, resourceVersion);
  const usage = useMemo(() => new Map((storage.data?.items || []).map(item => [item.id, item])), [storage.data]);
  const notify = (message) => {
    setToast(message);
    setTimeout(() => setToast(""), 4500);
  };
  const history = page === "tasks" ? "tasks" : page === "backups" && tab === "还原记录" ? "restore" : "";
  const [historyPage, setHistoryPage] = useState(1);
  const pageKey = history ? new URLSearchParams({ history, page: historyPage, query, filter }).toString() : "";
  const focus = dialog?.type === "task" ? dialog.id : dialog?.taskId || "";
  const requestPath = "/state?compact=true" + (pageKey ? "&" + pageKey : "") +
    (focus ? "&focus=" + encodeURIComponent(focus) : "");
  const currentRequest = useRef(requestPath);
  currentRequest.current = requestPath;
  const refreshSequence = useRef(0);
  const appliedRefresh = useRef(0);
  const refresh = async () => {
    const sequence = ++refreshSequence.current;
    const path = currentRequest.current;
    const next = await api(path);
    if (path === currentRequest.current && sequence > appliedRefresh.current) {
      appliedRefresh.current = sequence;
      const params = new URLSearchParams(path.slice(path.indexOf("?") + 1));
      params.delete("compact");
      params.delete("focus");
      setState({ ...empty, ...next, pageKey: params.toString() });
    }
    return next;
  };
  const loadSession = async () => {
    setError("");
    try {
      const value = await api("/session");
      setSession(value);
      if (value.authenticated) await refresh();
    } catch (error) {
      setError(error);
      setSession({ authenticated: false });
    }
  };
  useEffect(() => {
    loadSession();
    const expire = () => {
      appliedRefresh.current = refreshSequence.current;
      setSession({ authenticated: false });
      setState(empty);
      setDialog(null);
      setLogReference(null);
      setFlow(null);
    };
    window.addEventListener("session-expired", expire);
    return () => window.removeEventListener("session-expired", expire);
  }, []);
  useEffect(() => {
    if (!session?.authenticated || !history && !focus) return;
    const timeout = setTimeout(() => refresh().catch(setError), history && query ? 220 : 0);
    return () => clearTimeout(timeout);
  }, [requestPath, session?.authenticated]);
  const activeWork = Boolean(flow?.protectionTaskId) || state.tasks.some(taskInProgress) ||
    state.downloads.some(isDownloadActive);
  useEffect(() => {
    if (!session?.authenticated) return;
    const timer = setInterval(
      () => refresh().catch((error) => setError(error)),
      activeWork ? 2000 : 10000,
    );
    return () => clearInterval(timer);
  }, [session?.authenticated, activeWork]);
  const { taskByInstance, lastResultByInstance } = useMemo(() => {
    const active = new Map(), finished = new Map();
    const deployed = new Set(state.instances.filter((item) => !uninstalled(item)).map((item) => item.id));
    // The state API returns tasks newest first, including tasks associated with two instances.
    for (const task of state.tasks) {
      const open = openTaskStates.has(task.state);
      if (!open && !finishedTaskStatuses.has(task.status)) continue;
      for (const id of [task.instanceId, task.targetId]) {
        if (!id) continue;
        if (open) {
          const current = active.get(id);
          if (!current || (taskInProgress(task) && !taskInProgress(current))) active.set(id, task);
        } else if (!finished.has(id)) {
          const current = id === task.targetId ? task.currentTarget : task.currentSource;
          if (deployed.has(id) && current === false) continue;
          finished.set(id, task);
        }
      }
    }
    return { taskByInstance: active, lastResultByInstance: finished };
  }, [state.instances, state.tasks]);
  const instanceTask = dialog?.type === "instance"
    ? taskByInstance.get(dialog.id)
      || state.tasks.find((task) => task.id === dialog.taskId && taskForInstance(task, dialog.id))
    : null;
  useEffect(() => {
    if (!instanceTask || dialog.taskId === instanceTask.id) return;
    setDialog((current) => current === dialog ? { ...current, taskId: instanceTask.id } : current);
  }, [dialog, instanceTask?.id]);
  useEffect(() => {
    const change = () => {
      const id = location.hash.slice(1);
      if (menus.some((item) => item[0] === id)) {
        setPage(id);
        setHistoryPage(1);
        setQuery("");
        setFilter("全部");
      }
    };
    window.addEventListener("hashchange", change);
    return () => window.removeEventListener("hashchange", change);
  }, []);
  useEffect(() => {
    if (!accountOpen) return;
    const close = (event) => {
      if (!event.target.closest(".account-control")) setAccountOpen(false);
    };
    const key = (event) => {
      if (event.key === "Escape") setAccountOpen(false);
    };
    document.addEventListener("pointerdown", close);
    document.addEventListener("keydown", key);
    return () => {
      document.removeEventListener("pointerdown", close);
      document.removeEventListener("keydown", key);
    };
  }, [accountOpen]);
  const go = (id) => {
    location.hash = id;
    setPage(id);
    setHistoryPage(1);
    setQuery("");
    setFilter("全部");
  };
  const refreshPage = async () => {
    setRefreshing(true);
    setResourceVersion(value => value + 1);
    try { await refresh(); setError(""); }
    catch (failure) { setError(failure); }
    finally { setRefreshing(false); }
  };
  const invoke = async (action) => {
    try {
      setError("");
      await action();
      await refresh();
    } catch (error) {
      setError(error);
    }
  };
  const active = (instance) => taskByInstance.has(instance.id);
  const needsRollback = (item) => item.requiresComponentRollback || item.canResumeV2Rollback;
  const removalBlock = (item) => item.portReturnTaskId ? "请先交还 V2 业务端口"
    : needsRollback(item) ? "请先完成升级回退" : active(item) ? "先处理未完成的任务" : "";
  const showInstance = (id, taskId) => setDialog({ type: "instance", id, taskId });
  const start = (
    kind,
    instance,
    backup,
    targetId,
    packageId,
    protectionTaskId,
    options = {},
  ) => {
    if (!instance && ["backup", "check", "upgrade", "migrate", "plugin"].includes(kind)
        && !deployedInstances.some((item) => kind !== "migrate" || /^v?2\./.test(item.version))) {
      setDialog({ type: "missing-source", kind });
      return;
    }
    setDialog(null);
    setFlow({
      kind,
      instance,
      backup,
      targetId,
      packageId,
      protectionTaskId,
      ...options,
      key: Date.now(),
    });
  };
  const installPlugin = (item) => start("plugin", undefined, undefined, undefined, item.id);
  const complete = (task, message, { returnInstanceId, askToViewTask } = {}) => {
    setFlow(null);
    const showInInstance = returnInstanceId && (!task || taskForInstance(task, returnInstanceId));
    if (task?.id) {
      setState((current) => ({
        ...current,
        tasks: current.tasks.some((item) => item.id === task.id)
          ? current.tasks : [task, ...current.tasks],
      }));
      if (askToViewTask) {
        setDialog({ type: "task-submitted", task });
      } else if (!showInInstance) {
    if (["install", "uninstall", "migrate"].includes(task.kind)) go("tasks");
        setDialog({ type: "task", id: task.id, task });
      }
    }
    if (showInInstance && !askToViewTask) showInstance(returnInstanceId, task?.id);
    refresh().catch((error) => setError(error));
    if (!askToViewTask || !task?.id) notify(message || "任务已提交，可查看实际执行阶段与日志。");
  };
  const saved = async () => {
    setDialog(null);
    await refresh();
    notify("已保存");
  };
  const saveInstanceSettings = async (id) => {
    await refresh();
    showInstance(id);
    notify("已保存");
  };
  const connectionSaved = (updated) => {
    appliedRefresh.current = refreshSequence.current;
    setState((current) => ({
      ...current,
      instances: current.instances.some((item) => item.id === updated.id)
        ? current.instances.map((item) => item.id === updated.id ? { ...item, ...updated } : item)
        : [...current.instances, updated],
    }));
    if (dialog.returnInstanceId || dialog.type === "register-host") showInstance(updated.id);
    else setDialog(null);
    notify(dialog.type === "connection" ? "连接已验证并保存" : dialog.type === "register-host" ? "服务器已添加" : "实例已接入");
    refresh().catch(setError);
  };
  const removeInstance = async (item, name) => {
    await api(`/instances/${encodeURIComponent(item.id)}`, {
      method: "DELETE",
      body: { confirmTargetName: name, instanceRevision: item.revision ?? 0, removalRevision: item.removalRevision },
    });
    appliedRefresh.current = refreshSequence.current;
    setState((current) => ({
      ...current,
      instances: current.instances.filter((instance) => instance.id !== item.id),
      plans: current.plans.filter((plan) => plan.instanceId !== item.id),
      healthPlans: current.healthPlans.filter((plan) => plan.instanceId !== item.id),
      backups: current.backups.map((backup) => backupInstanceId(backup) === item.id
        ? { ...backup, currentInstanceDeployment: false } : backup),
    }));
    setDialog(null);
    notify(item.localBuiltin ? "已解除接入，本机仍保留在列表中" : uninstalled(item) ? "服务器已移除" : "实例已删除");
    refresh().catch(setError);
  };
  const download = (id) => {
    setDialog({ type: "export-backup", id });
  };
  const recheckBackup = async () => {
    if (dialog.verifying) return;
    const pending = { ...dialog, verifying: true, verified: false, verifyError: null };
    setDialog(pending);
    let verifyError;
    try {
      await post(`/backups/${pending.id}/verify`);
    } catch (failure) {
      verifyError = failure;
    }
    // A failed check can also change the stored status and disable restoration.
    try {
      await refresh();
    } catch (failure) {
      verifyError ??= failure;
    }
    setDialog(current => current === pending
      ? { ...pending, verifying: false, verified: !verifyError, verifyError }
      : current);
  };
  const matches = (item) =>
    [
      item.name,
      item.title,
      item.id,
      item.host,
      item.instanceName,
      item.instanceSnapshot?.name,
      item.instanceSnapshot?.host,
      item.targetName,
      item.fileName,
      item.version,
    ]
      .filter(Boolean)
      .join(" ")
      .toLowerCase()
      .includes(query.trim().toLowerCase()) &&
    (filter === "全部" ||
      (page === "health" ? (item.health || "未检查") === filter :
        [page === "tasks" ? taskResult(item) : statusLabel(item.status), item.health, item.scope].includes(filter) ||
        (filter === "执行中" && taskInProgress(item))));
  const toolbar = (label, options = ["全部"], optionLabel = (option) => option, actions = null, variant = "pd-toolbar") => (
    <div className={actions ? "toolbar inner " + variant : "toolbar inner"}>
      <div className="search">
        <Icon name="search" />
        <input
          aria-label={label}
          placeholder={label}
          value={query}
          maxLength={history ? 256 : undefined}
          onChange={(event) => { setHistoryPage(1); setQuery(event.target.value); }}
        />
      </div>
      <Select
        aria-label="列表筛选"
        value={filter}
        onChange={(event) => { setHistoryPage(1); setFilter(event.target.value); }}
      >
        {options.map((option) => (
          <option key={option} value={option}>{optionLabel(option)}</option>
        ))}
      </Select>
      <span className="toolbar-spacer" />
      {actions}
    </div>
  );
  const deploymentByTarget = new Map(state.tasks
    .filter((task) => task.kind === "install" && (taskInProgress(task) || task.status === "待验收"))
    .map((task) => [task.targetId, task]));
  const startFromInstanceRow = (kind, instance) => {
    const options = { askToViewTask: page === "instances" };
    if (kind === "install") start(kind, null, null, instance.id, undefined, undefined, options);
    else start(kind, instance, undefined, undefined, undefined, undefined, options);
  };
  const instanceRows = (rows, compact = false) => (
    <>
      <TableRegion label="服务器与实例">
        <table className="instance-table">
          <thead>
            <tr>
              <th>名称 / 服务器</th>
              <th>版本 / 元数据库</th>
              <th title={instanceStatusHint}>最近状态</th>
              <th>数据保护</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            {rows.map((instance) => (
              <tr key={instance.id}>
                <td>
                  <button
                    className="instance-name-link"
                    onClick={() =>
                      setDialog({ type: "instance", id: instance.id })
                    }
                  >
                    <span className="instance-mark">
                      <Icon name="server" />
                    </span>
                    <span>
                      {instance.name}
                      <small>
                        {instance.connection === "local" ? "运维中心所在服务器" : instance.host}{" "}
                        <span className="env-tag">
                          {rehearsalTarget(instance) ? "演练" : instanceEnvironment(instance)}
                        </span>
                      </small>
                    </span>
                  </button>
                </td>
                <td>
                  {instance.version || "—"}
                  {instance.dbType && <small>
                    {instance.dbType} · {instance.dbName || instance.db}
                  </small>}
                </td>
                <td>
                  <InstanceStatus instance={instance} currentTask={taskByInstance.get(instance.id)}
                    lastResult={lastResultByInstance.get(instance.id)}
                    onTask={(task) => taskInProgress(task) ? showInstance(instance.id, task.id)
                      : setDialog({ type: "task", id: task.id, task })}
                  />
                </td>
                <InstanceProtection instance={instance} backups={state.backups} />
                <td>
                  <div className="table-actions">
                    {instance.needsHostConnection ? (
                      <button className="link" disabled={active(instance)}
                        onClick={() => setDialog({ type: "connection", id: instance.id, returnInstanceId: instance.id })}>
                        连接宿主机
                      </button>
                    ) : instance.requiresLocalAdoption ? (
                      <button className="link" disabled={active(instance)} onClick={() => setDialog({ type: "connect", local: instance })}>
                        接入
                      </button>
                    ) : uninstalled(instance) ? (
                      <button className="link" disabled={active(instance)} onClick={() => startFromInstanceRow("install", instance)}>
                        安装
                      </button>
                    ) : <>
                    <button
                      className="link"
                      disabled={active(instance)}
                      onClick={() => startFromInstanceRow("backup", instance)}
                    >
                      备份
                    </button>
                    <button
                      className="link"
                      disabled={active(instance)}
                      title={active(instance) ? "先处理未完成的任务" : undefined}
                      onClick={() => startFromInstanceRow("check", instance)}
                    >
                      检查
                    </button>
                    </>}
                    <button
                      className="link"
                      onClick={() =>
                        setDialog({ type: "instance", id: instance.id })
                      }
                    >
                      管理
                    </button>
                    {page === "instances" && !(instance.localBuiltin && uninstalled(instance)) && (
                      <button type="button" className="link instance-remove" disabled={Boolean(removalBlock(instance))}
                        aria-label={`${removeLabel(instance)} ${instance.name}`}
                        title={removalBlock(instance) || removeLabel(instance)}
                        onClick={() => setDialog({ type: "delete-instance", item: instance })}>
                        {instance.localBuiltin ? "解除" : uninstalled(instance) ? "移除" : "删除"}
                      </button>
                    )}
                  </div>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
        {!rows.length && <Empty text={!compact && (query.trim() || filter !== "全部") ? "没有匹配的服务器或实例，请调整搜索或筛选条件" : "暂无服务器或实例"} />}
      </TableRegion>
      {!compact && <ListFooter count={rows.length} unit="条记录" />}
    </>
  );
  const taskPage = state.pageKey === pageKey ? state.taskPage : null;
  const taskRows = (rows, compact = false) => (
    <>
      <TableRegion key={compact ? "recent" : pageKey} label="任务记录">
        <table>
          <thead>
            <tr>
              <th>任务名称</th>
              <th>操作实例</th>
              <th>状态</th>
              <th>提交时间</th>
              <th>当前阶段 / 耗时</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            {rows.map((task) => {
              const activity = taskInProgress(task) ? taskActivity(task) : null;
              return (
                <tr key={task.id}>
                  <td>
                    <div className="table-title">
                      <Icon name="tasks" />
                      {task.title || operationName(task.kind)}
                    </div>
                    <small>{task.id}</small>
                  </td>
                  <td>
                    {task.instanceName ||
                      task.instanceSnapshot?.name ||
                      task.targetName}
                    <small>
                      {task.targetName && task.targetName !== task.instanceName
                        ? `目标：${task.targetName}`
                        : task.operationLabel || operationName(task.kind)}
                    </small>
                  </td>
                  <td>
                    <Badge tone={tone(taskResult(task))}>
                      {taskInProgress(task) && <span className="task-spinner" aria-hidden="true" />}
                      {taskResultLabel(task)}
                    </Badge>
                  </td>
                  <td>{date(task.createdAt || task.startedAt)}</td>
                  <td className="task-progress-cell">
                    {activity ? (
                      <>
                        <div>{activity.title}</div>
                        <Elapsed since={activity.since} label={activity.waiting ? "已等待" : "已用"} />
                      </>
                    ) : task.duration || "—"}
                  </td>
                  <td>
                    <button
                      className="link"
                      onClick={() => setDialog({ type: "task", id: task.id })}
                    >
                      {taskInProgress(task) ? task.kind === "install" ? "查看部署进度" : "查看进度" : "查看详情"}
                    </button>
                  </td>
                </tr>
              );
            })}
          </tbody>
        </table>
        {!rows.length && <Empty text={!compact && !taskPage ? error ? "任务读取失败，请刷新" : "正在读取任务…"
          : !compact && (query.trim() || filter !== "全部") ? "没有匹配的任务" : "暂无任务记录"} />}
      </TableRegion>
      {!compact && <ListFooter count={taskPage?.total ?? "—"}>
        {taskPage?.pages > 1 && <span className="task-pages">
          <button className="link" disabled={taskPage.page <= 1}
            onClick={() => setHistoryPage(taskPage.page - 1)}>上一页</button>
          <span aria-live="polite">{taskPage.page} / {taskPage.pages}</span>
          <button className="link" disabled={taskPage.page >= taskPage.pages}
            onClick={() => setHistoryPage(taskPage.page + 1)}>下一页</button>
        </span>}
      </ListFooter>}
    </>
  );
  if (!session)
    return (
      <div className="live-loading">
        <Icon name="refresh" />
        正在连接运维中心…{error && <p>{error.message}</p>}
      </div>
    );
  if (!session.authenticated)
    return (
      <>
        <Login session={session} onLogin={loadSession} />
        {error && (
          <div className="live-login-error">
            {error.message}
            <Button onClick={loadSession}>重试连接</Button>
          </div>
        )}
      </>
    );
  const current = menus.find((item) => item[0] === page) || menus[0];
  const planOwner = (plan) => state.instances.find((item) => item.id === (plan.instanceId || plan.sourceId));
  const planActions = (plan, table = false) => {
    const owner = planOwner(plan);
    const destination = state.instances.find((item) => item.id === owner?.archivedByMigrationTo);
    const plans = plan.kind === "check" ? state.healthPlans : state.plans;
    const copied = destination && plans.some((item) => item.copyFromPlanId === plan.id && item.instanceId === destination.id);
    const action = (title, onClick) => table
      ? <button className="link" onClick={onClick}>{title}</button>
      : <Button small onClick={onClick}>{title}</Button>;
    return <>
      {destination ? copied ? <small>已复制到 V3</small>
        : action("复制到 V3", () => setDialog({ type: "plan", item: plan, destination }))
        : !owner ? <small>{plan.ownerUninstalled ? "原部署已卸载" : "原实例已移除"}</small>
        : uninstalled(owner) ? <small>安装后可启用</small>
        : owner.planUnavailableReason || ["待安装", "恢复准备中"].includes(owner.status)
          ? <small title={owner.planUnavailableReason}>部署完成后可设置</small>
        : <>
          {action(plan.enabled ? "暂停" : "启用", () => !plan.enabled && (needsImageChange(plan) || plan.requiresRebind)
            ? setDialog({ type: "plan", item: plan, owner, enable: true })
            : invoke(() => put(`/plans/${plan.id}`, { enabled: !plan.enabled, instanceRevision: owner?.revision ?? 0 })))}
          {action("修改", () => setDialog({ type: "plan", item: plan, owner }))}
        </>}
      {action("删除", () => setDialog({ type: "delete-plan", item: plan }))}
    </>;
  };
  const currentInstances = state.instances.filter((item) => !item.archivedByMigrationTo);
  const deployedInstances = currentInstances.filter((item) => !uninstalled(item));
  const runningCount = deployedInstances.filter((item) => item.status === "运行中").length;
  const protectedCount = page === "overview"
    ? deployedInstances.filter(item => backupProtection(item, state.backups).protected).length : 0;
  const serverCount = state.serverCount ?? currentInstances.length;
  const instances = page === "instances"
    ? state.instances.filter((item) => filter === "已迁移"
        ? item.archivedByMigrationTo && matches({ ...item, status: "已迁移" })
        : !item.archivedByMigrationTo && matches(item.requiresLocalAdoption ? { ...item, status: "待接入" } : item))
    : deployedInstances.filter(matches);
  const pageIds = new Set(taskPage?.ids);
  const tasks = state.tasks.filter((item) => pageIds.has(item.id));
  const backups = state.backups.filter(matches);
  const media = (
    mediaTab === "package" ? state.packages : state.plugins
  ).filter(matches);
  const confirmationTarget = ["abort", "reconcile"].includes(dialog?.type)
    ? state.instances.find(item => item.id === dialog.item.targetId)?.name || dialog.item.targetName
    : "";
  const selectedInstance =
    dialog?.type === "instance"
      ? state.instances.find((item) => item.id === dialog.id)
      : null;
  const selectedTask =
    dialog?.type === "task"
      ? state.tasks.find((item) => item.id === dialog.id) || dialog.task || { id: dialog.id, title: "任务详情" }
      : null;
  const selectedBackup =
    dialog?.type === "backup"
      ? state.backups.find((item) => item.id === dialog.id)
      : null;
  const selectedOptions = selectedBackup && restoreOptions(selectedBackup, state.instances, state.packages);
  const selectedOrigin = selectedBackup && backupOrigin(selectedBackup, state.instances);
  const producingTask = selectedBackup && !selectedBackup.importedAt &&
    (selectedBackup.producingTask || state.tasks.find((item) => item.id === selectedBackup.taskId));
  const selectedDownload = dialog?.type === "download-detail"
    ? state.downloads.find((item) => item.id === dialog.id) : null;
  const selectedMedia =
    dialog?.type === "media"
      ? [...state.packages, ...state.plugins].find(
          (item) => item.id === dialog.id,
        )
      : null;
  return (
    <OpenTaskList.Provider value={() => { setFlow(null); setDialog(null); go("tasks"); refresh(); }}>
    <OpenPlatformLogs.Provider value={setLogReference}>
      <header className="topbar">
        <div className="brand">
          <img src="/assets/logo.svg" alt="DataEase" />
          <span className="brand-divider" />
          <strong>运维中心</strong>
        </div>
        <div className="top-right">
          <ManualLink topic={page === "overview" ? "index" : page} />
          <div className="account-control">
            <button
              className="account-trigger"
              ref={accountTrigger}
              aria-label="管理员菜单"
              aria-haspopup="menu"
              aria-expanded={accountOpen}
              onClick={() => setAccountOpen(!accountOpen)}
            >
              <span className="avatar">A</span>
              <span>管理员</span>
              <span>⌄</span>
            </button>
            {accountOpen && (
              <div className="account-popover live-account" role="menu">
                <div className="account-identity">
                  <strong>admin</strong>
                  <span>系统管理员</span>
                </div>
                <button
                  role="menuitem"
                  onClick={() => {
                    accountTrigger.current?.focus({ preventScroll: true });
                    setAccountOpen(false);
                    setLogReference("");
                  }}
                >
                  平台运行日志
                </button>
                <button
                  role="menuitem"
                  onClick={() => {
                    setAccountOpen(false);
                    setDialog({ type: "password" });
                  }}
                >
                  修改密码
                </button>
                <button
                  role="menuitem"
                  onClick={async () => {
                    try {
                      await post("/session/logout");
                      setSession({ authenticated: false });
                      setState(empty);
                      setAccountOpen(false);
                      setFlow(null);
                      setDialog(null);
                      setLogReference(null);
                    } catch (error) {
                      setError(error);
                    }
                  }}
                >
                  退出登录
                </button>
              </div>
            )}
          </div>
        </div>
      </header>
      <aside className="sidebar">
        <div className="side-section nav-caption">运维管理</div>
        <nav>
          {menus.map(([id, label, icon]) => (
            <button
              key={id}
              className={`nav-item ${id === page ? "active" : ""}`}
              aria-label={label}
              onClick={() => go(id)}
            >
              <Icon name={icon} />
              <span>{label}</span>
            </button>
          ))}
        </nav>
        <div className="sidebar-separator" />
        <div className="side-section">快捷入口</div>
        <button
          className="nav-item"
          aria-label="快捷创建备份"
          onClick={() => start("backup")}
        >
          <Icon name="download" />
          <span>创建备份</span>
        </button>
      </aside>
      <main className="main">
        <div className="contextbar">
          <div className="breadcrumb">
            运维中心<span>/</span>
            {current[1]}
          </div>
          <div className="context-tools">
            <span className="muted">
              全局管理 · {serverCount} 台服务器 · {deployedInstances.length} 个实例
            </span>
            <button
              className="icon-button"
              aria-label="刷新记录"
              disabled={refreshing}
              onClick={refreshPage}
            >
              <Icon name="refresh" />
            </button>
          </div>
        </div>
        <div className="page-content module-page" data-page={page}>
          {page === "overview" && (
            <>
              <PageHeading
                title="运维概览"
                actions={
                  <Button
                    icon="refresh"
                    disabled={refreshing}
                    onClick={refreshPage}
                  >
                    刷新概览
                  </Button>
                }
              />
              <div className="metrics">
                {[
                  [
                    "纳管服务器",
                    serverCount,
                    `${deployedInstances.length} 个实例 · 上次记录 ${runningCount} 个运行中`,
                  ],
                  [
                    "需要关注",
                    deployedInstances.filter((item) => item.health !== "正常")
                      .length,
                    "异常或尚未检查",
                  ],
                  [
                    "整体备份覆盖",
                    protectedCount,
                    deployedInstances.length > protectedCount
                      ? `${deployedInstances.length - protectedCount} 个实例缺少有效整体备份`
                      : deployedInstances.length ? "当前版本均有已校验备份" : "暂无已部署实例",
                  ],
                  [
                    "进行中的任务",
                    state.tasks.filter((item) =>
                      ["执行中", "待验收", "排队中"].includes(item.status),
                    ).length,
                    "执行中、排队及待处理",
                  ],
                ].map(([label, value, detail]) => (
                  <div className="metric" key={label}>
                    <div>
                      <span>{label}</span>
                      <div className="metric-number">{value}</div>
                      <p>{detail}</p>
                    </div>
                  </div>
                ))}
              </div>
              <CenterBar version={resourceVersion}
                onStorage={() => { setMediaTab("package"); go("packages"); }}
                onLogs={errors => setLogReference(errors ? { level: "ERROR" } : "")} />
              <div className="overview-panels">
                <section className="panel">
                  <div className="panel-heading">
                    <h2>服务器与实例</h2>
                    <button className="link" onClick={() => go("instances")}>
                      全部实例
                    </button>
                  </div>
                  {instanceRows(currentInstances.slice(0, 5), true)}
                </section>
                <section className="quick-actions">
                  {[
                    ["upgrade", "离线升级", "upload"],
                    ["backup", "创建备份", "database"],
                    ["restore", "还原备份", "refresh"],
                    ["check", "健康检查", "shield"],
                  ].map(([kind, label, icon]) => (
                    <button
                      key={kind}
                      onClick={() =>
                        kind === "restore" ? go("backups") : start(kind)
                      }
                    >
                      <Icon name={icon} />
                      <strong>{label}</strong>
                      <Icon name="arrow" size={14} />
                    </button>
                  ))}
                </section>
                <section className="panel">
                  <div className="panel-heading">
                    <h2>最近任务</h2>
                    <button className="link" onClick={() => go("tasks")}>
                      全部任务
                    </button>
                  </div>
                  {taskRows(state.tasks.slice(0, 5), true)}
                </section>
              </div>
            </>
          )}
          {page === "instances" && (
            <>
              <PageHeading
                title="实例管理"
                actions={
                  <>
                    <Button
                      icon="server"
                      onClick={() => setDialog({ type: "connect" })}
                    >
                      接入已有实例
                    </Button>
                    <Button primary icon="add" onClick={() => setDialog({ type: "register-host" })}>
                      添加服务器
                    </Button>
                  </>
                }
              />
              <ModuleSummary
                items={[
                  { label: "纳管服务器", value: serverCount },
                  {
                    label: "运行中（上次记录）",
                    value: runningCount,
                    tone: "green",
                  },
                  {
                    label: "未安装 DataEase",
                    value: currentInstances.filter((item) => uninstalled(item) && !item.requiresLocalAdoption).length,
                  },
                  {
                    label: "待处理",
                    value: currentInstances.filter(
                      (item) => item.status === "待验收",
                    ).length,
                    tone: "amber",
                  },
                ]}
              />
              <section className="panel">
                <ListHeading title={filter === "已迁移" ? "已迁移的源实例" : "服务器与实例"} count={instances.length} />
                {toolbar("搜索名称、IP 或版本", [
                  "全部",
                  "运行中",
                  "已停止",
                  "未安装",
                  ...(currentInstances.some((item) => item.requiresLocalAdoption) ? ["待接入"] : []),
                  "待处理",
                  "未知",
                  "已迁移",
                ])}
                {instanceRows(instances)}
              </section>
            </>
          )}
          {page === "migration" && (
            <MigrationOverview onStart={() => start("migrate")} />
          )}
          {page === "backups" && (
            <>
              <PageHeading
                title="备份与还原"
                actions={
                  <>
                    <Button
                      icon="upload"
                      onClick={() =>
                        setDialog({ type: "upload", kind: "backup" })
                      }
                    >
                      导入备份
                    </Button>
                    <Button primary icon="add" onClick={() => start("backup")}>
                      创建备份
                    </Button>
                  </>
                }
              />
              <ModuleSummary
                items={[
                  { label: "备份总数", value: state.backups.length },
                  {
                    label: "已校验",
                    value: state.backups.filter(
                      (item) => item.status === "已校验",
                    ).length,
                    tone: "green",
                  },
                  {
                    label: "整体备份",
                    value: state.backups.filter(
                      (item) => item.scope === "整体备份",
                    ).length,
                  },
                  {
                    label: "异机保存",
                    value: state.backups.filter((item) => item.status === "已校验" && item.offsite).length,
                  },
                ]}
              />
              <section className="panel">
                <div className="tabs">
                  {["备份记录", "备份计划", "还原记录"].map((item) => (
                    <button
                      key={item}
                      className={item === tab ? "selected" : ""}
                      onClick={() => {
                        setTab(item);
                        setHistoryPage(1);
                        setQuery("");
                        setFilter("全部");
                      }}
                    >
                      {item}
                    </button>
                  ))}
                </div>
                {tab === "备份记录" ? (
                  <BackupRecords state={state} backups={backups} filter={filter} query={query}
                    toolbar={toolbar} onDetails={(id) => setDialog({ type: "backup", id })}
                    onRestore={(backup) => start("restore", null, backup)}
                    onDelete={(items) => setDialog({ type: "cleanup-backups", items })} />
                ) : tab === "还原记录" ? (
                  <>
                    {toolbar("搜索还原任务", [
                      "全部",
                      "执行中",
                      "待处理",
                      "成功",
                      "失败",
                    ])}
                    {taskRows(tasks)}
                  </>
                ) : (
                  <>
                    <div className="toolbar inner">
                      <span className="muted">
                        按北京时间执行
                      </span>
                      <span className="toolbar-spacer" />
                      <Button
                        small
                        onClick={() =>
                          start("backup", null, null, null, null, null, {
                            scheduled: true,
                          })
                        }
                      >
                        新增备份计划
                      </Button>
                    </div>
                    <TableRegion label="备份计划">
                      <table>
                        <thead>
                          <tr>
                            <th>实例</th>
                            <th>备份范围</th>
                            <th>计划</th>
                            <th>状态</th>
                            <th>最近调度</th>
                            <th>操作</th>
                          </tr>
                        </thead>
                        <tbody>
                          {state.plans.map((plan) => (
                            <tr key={plan.id}>
                              <td>
                                <PlanOwner plan={plan} instance={planOwner(plan)} />
                              </td>
                              <td>{plan.scope === "整体备份" && plan.consistent === "online" &&
                                state.instances.find((item) => item.id === (plan.instanceId || plan.sourceId))?.deploymentAdapter === VENDOR_ENTERPRISE_ADAPTER
                                ? "在线归档（仅供导出）" : plan.scope || plan.kind}</td>
                              <td>{planFrequency(plan)} {plan.time}<NextRun plan={plan} /></td>
                              <td>
                                {needsImageChange(plan) && plan.enabled ? <Badge tone="amber">需修改</Badge>
                                  : <Badge tone={plan.enabled ? "green" : "gray"}>
                                      {plan.enabled ? "已启用" : "已暂停"}
                                    </Badge>}
                              </td>
                              <td><PlanRun plan={plan} tasks={state.tasks}
                                onTask={(id) => setDialog({ type: "task", id })} /></td>
                              <td>
                                <div className="table-actions">
                                  {planActions(plan, true)}
                                </div>
                              </td>
                            </tr>
                          ))}
                        </tbody>
                      </table>
                      {!state.plans.length && <Empty text="暂无备份计划" />}
                    </TableRegion>
                    <ListFooter count={state.plans.length} />
                  </>
                )}
              </section>
            </>
          )}
          {page === "health" && (
            <>
              <PageHeading
                title="健康检查"
                actions={
                  <>
                    <Button
                      icon="download"
                      onClick={() =>
                        exportJson(
                          "DataEase-健康报告.json",
                          deployedInstances.map(healthExport),
                        )
                      }
                    >
                      导出汇总报告
                    </Button>
                    <Button
                      icon="clock"
                      onClick={() => setDialog({ type: "health-plans" })}
                    >
                      巡检计划<span aria-hidden="true">（{state.healthPlans.length}）</span>
                    </Button>
                    <Button
                      primary
                      icon="shield"
                      onClick={() => start("check")}
                    >
                      开始检查
                    </Button>
                  </>
                }
              />
              <ModuleSummary
                items={[
                  { label: "全部实例", value: deployedInstances.length },
                  {
                    label: "检查正常",
                    value: deployedInstances.filter(
                      (item) => item.health === "正常",
                    ).length,
                    tone: "green",
                  },
                  {
                    label: "建议关注",
                    value: deployedInstances.filter((item) => item.health === "关注").length,
                    tone: "amber",
                  },
                  {
                    label: "检查异常",
                    value: deployedInstances.filter((item) => item.health === "异常").length,
                    tone: "red",
                  },
                ]}
              />
              <section className="panel">
                <ListHeading
                  title="实例检查记录"
                  count={instances.length}
                />
                {toolbar("搜索检查实例", [
                  "全部",
                  "正常",
                  "关注",
                  "异常",
                  "未检查",
                ])}
                <TableRegion label="实例检查记录">
                  <table>
                    <thead>
                      <tr>
                        <th>实例</th>
                        <th title={instanceStatusHint}>最近状态</th>
                        <th>检查结论</th>
                        <th>最近检查</th>
                        <th>操作</th>
                      </tr>
                    </thead>
                    <tbody>
                      {instances.map((instance) => (
                        <tr key={instance.id}>
                          <td>
                            {instance.name}
                            <small>{instance.host}</small>
                          </td>
                          <td>
                            <Badge tone={tone(instance.status)}>
                              {statusLabel(instance.status)}
                            </Badge>
                          </td>
                          <td>
                            <Badge tone={tone(instance.health || "未检查")}>
                              {instance.health || "未检查"}
                            </Badge>
                          </td>
                          <td>{date(instance.lastCheck)}</td>
                          <td>
                            <div className="table-actions">
                              <button
                                className="link"
                                onClick={() =>
                                  setDialog({ type: "health", item: instance })
                                }
                              >
                                结果
                              </button>
                              <button
                                className="link"
                                disabled={active(instance)}
                                title={active(instance) ? "先处理未完成的任务" : undefined}
                                onClick={() => start("check", instance)}
                              >
                                检查
                              </button>
                            </div>
                          </td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                  {!instances.length && <Empty text="暂无检查实例" />}
                </TableRegion>
                <ListFooter count={instances.length} unit="个实例" />
              </section>
            </>
          )}
          {page === "packages" && (
            <>
              <PageHeading
                title="软件包管理"
                actions={
                  <>
                    <Button icon="download" onClick={() => setDialog({ type: "online-package", kind: mediaTab === "plugin" ? "plugin" : "package" })}>在线获取</Button>
                    <Button primary icon="upload" onClick={() => setDialog({ type: "upload", kind: mediaTab === "plugin" ? "plugin" : "package" })}>
                      {mediaTab === "plugin" ? "上传插件包" : "上传离线包"}
                    </Button>
                  </>
                }
              />
              <PackageSummary sample={storage} state={state} />
              <section className="panel">
                <div className="tabs">
                  {[
                    ["package", "安装 / 升级包"],
                    ["plugin", "插件包"],
                    ["downloads", "下载任务"],
                  ].map(([value, label]) => (
                    <button
                      key={value}
                      className={mediaTab === value ? "selected" : ""}
                      onClick={() => {
                        setMediaTab(value);
                        setQuery("");
                        setFilter("全部");
                      }}
                    >
                      {label}
                    </button>
                  ))}
                </div>
                {mediaTab === "downloads" ? <>
                  {toolbar("搜索文件名或来源", downloadFilters, undefined,
                    <Button icon="settings" title="下载设置" aria-label="下载设置" onClick={() => setDialog({ type: "download-settings" })}><span>下载设置</span></Button>)}
                  <DownloadRows items={state.downloads} query={query} filter={filter} onOpen={(item) => setDialog({ type: "download-detail", id: item.id })} />
                </> : <>
                {toolbar("搜索包名称、版本或编号", [
                  "全部",
                  "已校验",
                  "待校验",
                  "待补充清单",
                  "校验失败",
                ], undefined, <Button icon="trash" title="清理空间" aria-label="清理空间"
                  onClick={() => setDialog({ type: "cleanup" })}><span>清理空间</span></Button>)}
                <TableRegion label={mediaTab === "plugin" ? "插件包" : "安装和升级包"}>
                  <table className="package-library-table">
                    <thead>
                      <tr>
                        <th>软件包</th>
                        <th>{mediaTab === "plugin" ? "包内版本" : "版本 / 架构"}</th>
                        <th>适用范围</th>
                        <th>状态</th>
                        <th>上传时间</th>
                        <th>操作</th>
                      </tr>
                    </thead>
                    <tbody>
                      {media.map((item) => (
                        <tr key={item.id}>
                          <td>
                            <div className="table-title">
                              <Icon name="folder" />
                              {item.name || item.fileName}
                            </div>
                            <small>
                              {item.size || `${item.sizeBytes || 0} B`}
                            </small>
                          </td>
                          <td>
                            {item.version || "待解析"}
                            {mediaTab === "plugin"
                              ? item.marketVersion && <small>市场标注 {item.marketVersion}</small>
                              : <small>{item.arch || "—"}</small>}
                          </td>
                          <td>
                            {mediaTab === "plugin" ? (item.major || "—") : (item.purposes || [])
                              .map(
                                (value) =>
                                  ({
                                    archive: "仅入库（未验证部署）",
                                    install: "安装",
                                    upgrade: "升级",
                                    restore: "恢复",
                                  })[value] || value,
                              )
                              .join(" / ")}
                            <small>{mediaTab === "plugin"
                              ? item.requireVersion && `最低 DataEase ${item.requireVersion}`
                              : (item.dbTypes || []).join("、")}</small>
                          </td>
                          <td>
                            <Badge tone={item.status === "待补充清单" ? "amber" : tone(item.status)}>
                              {item.status}
                            </Badge>
                          </td>
                          <td>{date(item.uploadedAt)}</td>
                          <td>
                            <div className="table-actions">
                              {mediaTab === "plugin" && canInstallPlugin(item) && (
                                <button className="link" onClick={() => installPlugin(item)}>安装到实例</button>
                              )}
                              <button
                                className="link"
                                onClick={() =>
                                  setDialog({ type: "media", id: item.id })
                                }
                              >
                                {mediaTab !== "plugin" || canInstallPlugin(item) ? "详情"
                                  : item.status === "待校验" ? "去校验" : "查看安装条件"}
                              </button>
                              <button
                                className="link"
                                onClick={() => setDialog({ type: "delete-media", item, reason: usage.get(item.id)?.reason })}
                              >
                                {usage.get(item.id)?.reason ? "查看占用" : "移除"}
                              </button>
                            </div>
                          </td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                  {!media.length && <Empty text="暂无软件包" />}
                </TableRegion>
                <ListFooter count={media.length}>
                  {storage.data?.incomplete ? "部分文件无法读取，容量仅统计可读文件" : "占用空间包含原包和解压文件"}
                </ListFooter>
                </>}
              </section>
            </>
          )}
          {page === "tasks" && (
            <>
              <PageHeading title="任务中心" />
              <ModuleSummary
                items={[
                  { label: "全部任务", value: state.taskCounts?.total ?? "—" },
                  { label: "执行中", value: state.taskCounts?.running ?? "—", tone: "green" },
                  { label: "待处理", value: state.taskCounts?.waiting ?? "—", tone: "amber" },
                  { label: "失败 / 待核查", value: state.taskCounts?.failed ?? "—" },
                ]}
              />
              <section className="panel">
                <ListHeading title="任务记录" count={taskPage?.total ?? "—"} />
                {toolbar("搜索任务、编号或实例", [
                  "全部",
                  "执行中",
                  "待处理",
                  "成功",
                  "关注",
                  "失败",
                  "已中断",
                  "状态待确认",
                ])}
                {taskRows(tasks)}
              </section>
            </>
          )}
        </div>
      </main>
      {error && (
        <div className="live-error-bar">
          <ErrorNotice error={error} />
          <button aria-label="关闭错误提示" onClick={() => setError("")}>
            ×
          </button>
        </div>
      )}
      {toast && <div className="toast">{toast}</div>}
      {flow && (
        <Workflow
          key={flow.key}
          flow={flow}
          state={state}
          taskByInstance={taskByInstance}
          onClose={() => {
            setFlow(null);
            if (flow.returnInstanceId) showInstance(flow.returnInstanceId);
          }}
          onComplete={(task, message) => complete(task, message, flow)}
          onRefresh={refresh}
          onOpenTask={(id) => {
            if (flow.protectionTaskId) setFlow(null);
            setDialog({ type: "task", id });
          }}
          onManageEnvironment={(instance) =>
            setDialog({ type: "environment", item: instance })
          }
          onManageConnection={(instance) =>
            setDialog({ type: "connection", id: instance.id })
          }
        />
      )}
      {dialog?.type === "missing-source" && (
        <Modal title={operationName(dialog.kind)} helpTopic={workflowHelp[dialog.kind]} wide={false} onClose={() => setDialog(null)}
          actions={<>
            <Button onClick={() => setDialog(null)}>关闭</Button>
            <Button primary onClick={() => { setDialog(null); go("instances"); }}>前往实例管理</Button>
          </>}>
          <Notice>
            {dialog.kind === "migrate" ? (state.instances.some(item => item.archivedByMigrationTo)
              ? "已迁移的 V2 不能重复选择。可在实例管理中筛选「已迁移」查看原实例。"
              : "暂无可迁移的 V2。请先接入使用 MySQL 的 V2 实例（v2.10.26 及以上）。")
              : "暂无可选的 DataEase 实例。请先接入已有实例，或在空服务器上安装 DataEase。"}
          </Notice>
        </Modal>
      )}
      {dialog?.type === "password" && (
        <PasswordDialog
          onClose={() => setDialog(null)}
          onSaved={() => {
            setDialog(null);
            setLogReference(null);
            setSession({ authenticated: false });
            setState(empty);
            notify("密码已修改，请重新登录。");
          }}
        />
      )}
      {["connect", "connection", "register-host"].includes(dialog?.type) && (
        <ConnectDialog
          registerHost={dialog.type === "register-host"}
          containerized={state.containerized}
          localManagement={state.localManagement}
          remoteOnly={state.remoteOnly}
          localInstallPaths={state.localInstallPaths}
          adoptionPath={state.instances.find((item) => item.localBuiltin)?.adoptionPath}
          localHost={dialog.local}
          instance={
            dialog.type === "connection"
              ? state.instances.find((item) => item.id === dialog.id)
              : null
          }
          onClose={() => dialog.returnInstanceId ? showInstance(dialog.returnInstanceId) : setDialog(null)}
          onSaved={connectionSaved}
        />
      )}
      {dialog?.type === "online-package" && <OnlinePackageDialog defaultKind={dialog.kind} onClose={() => setDialog(null)}
        onUpload={(kind) => setDialog({ type: "upload", kind })}
        onCreated={async (task) => { await refresh(); setMediaTab("downloads"); setQuery(""); setFilter("全部"); setDialog({ type: "download-detail", id: task.id }); }} />}
      {dialog?.type === "download-settings" && <DownloadSettingsDialog onClose={() => setDialog(null)}
        onSaved={() => { setDialog(null); notify("下载设置已生效"); }} />}
      {selectedDownload && <DownloadDetailDialog key={selectedDownload.id} item={selectedDownload} items={state.downloads}
        onOpen={async id => { await refresh(); setDialog({ type: "download-detail", id }); }}
        media={[...state.packages, ...state.plugins].find((item) => item.id === selectedDownload.mediaId)}
        onClose={() => setDialog(null)} onRefresh={refresh} onMedia={(id) => setDialog({ type: "media", id })} />}
      {dialog?.type === "upload" && (
        <UploadDialog
          kind={dialog.kind}
          repair={dialog.repair}
          onClose={() => setDialog(dialog.fromTask || null)}
          onSaved={dialog.fromTask ? () => setDialog(dialog.fromTask) : saved}
        />
      )}
      {dialog?.type === "task-submitted" && (
        <Modal title="任务已提交" wide={false} className="task-submitted-dialog"
          onClose={() => setDialog(null)}
          actions={<>
            <Button onClick={() => setDialog(null)}>留在列表</Button>
            <Button primary onClick={() => setDialog({ type: "task", id: dialog.task.id, task: dialog.task })}>
              查看执行详情
            </Button>
          </>}>
          <p>是否查看「{dialog.task.title || operationName(dialog.task.kind)}」的执行详情？</p>
        </Modal>
      )}
      {selectedTask && (
        <TaskDialog
          key={selectedTask.id}
          task={selectedTask}
          initialStage={dialog.stageIndex}
          state={state}
          activeTargetTask={taskByInstance.get(selectedTask.targetId)}
          onInspect={(type, id) => setDialog({ type, id, fromTask: dialog })}
          onOpenTask={(id) => setDialog({ type: "task", id, originInstanceId: dialog.originInstanceId })}
          onClose={() => dialog.originInstanceId
            ? showInstance(dialog.originInstanceId, selectedTask.id) : setDialog(dialog.fromBackup || null)}
          onRefresh={refresh}
          onRestore={(backup, targetId, protectionTaskId, packageId) =>
            start(
              "restore",
              null,
              backup,
              targetId,
              packageId,
              protectionTaskId,
            )
          }
          onAutomation={(id) => {
            const item = state.instances.find((instance) => instance.id === id);
            if (item) setDialog({ type: "automation", item });
          }}
          onCheckRuntime={(item) => start("check", item)}
          onStartSource={(item) => setDialog({ type: "service", item, action: "start", fromTask: dialog })}
          onAbort={(task, returnPort = false) => setDialog({ type: "abort", item: task, returnPort, originInstanceId: dialog.originInstanceId })}
          onRepairPackage={(id, reason) => setDialog({ type: "upload", kind: "package", fromTask: dialog,
            repair: { id, reason, media: state.packages.find(item => item.id === id) } })}
          onReleaseProtection={(task) => setDialog({ type: "release-protection", item: task, previous: dialog })}
          onReconcile={(task) => setDialog({ type: "reconcile", item: task, originInstanceId: dialog.originInstanceId })}
          onInstanceAdmin={(item, type, acceptanceTaskId) => setDialog({
            type, item, acceptanceTaskId, returnTaskId: selectedTask.id, originInstanceId: dialog.originInstanceId,
          })}
        />
      )}
      {["initial-admin", "save-admin", "reset-admin", "uninstall"].includes(dialog?.type) && (
        <InstanceAdminDialog
          key={`${dialog.type}-${dialog.item.id}`}
          instance={dialog.item}
          stale={!state.instances.some((item) => item.id === dialog.item.id && item.revision === dialog.item.revision)}
          uninstall={dialog.type === "uninstall"}
          reset={dialog.type === "reset-admin"}
          save={dialog.type === "save-admin"}
          acceptanceTaskId={dialog.acceptanceTaskId}
          onClose={() => dialog.returnTaskId
            ? setDialog({ type: "task", id: dialog.returnTaskId, originInstanceId: dialog.originInstanceId })
            : showInstance(dialog.item.id)}
          onQueued={(task) => complete(task, undefined, { returnInstanceId: dialog.item.id })}
          onChanged={() => { void refresh().catch(() => {}); }}
        />
      )}
      {dialog?.type === "automation" && (
        <AutomationDialog instance={dialog.item} onClose={() => dialog.returnInstanceId
          ? showInstance(dialog.returnInstanceId) : setDialog(null)}
          onQueued={(task) => complete(task, undefined, dialog)} />
      )}
      {selectedInstance && (() => {
        const item = selectedInstance;
        const { id } = item;
        const vacant = uninstalled(item);
        const archives = state.tasks.filter((task) => task.canCleanArchive
          && (task.targetId === id || task.archiveInstanceIds?.includes(id)));
        const serviceAction = item.status === "已停止" ? "start" : item.status === "运行中" ? "stop" : null;
        const migratedSource = state.instances.find((source) => source.archivedByMigrationTo === id);
        const locked = active(item);
        const handback = Boolean(item.portReturnTaskId);
        const checkingResult = item.recoveryRequired && ["reconciliation_required", "reconciling"].includes(instanceTask?.state);
        const acceptingRestore = instanceTask?.kind === "restore" && instanceTask.state === "pending_acceptance"
          && instanceTask.targetId === id && instanceTask.currentTarget !== false;
        const removalReason = removalBlock(item);
        const executing = instanceTask && taskInProgress(instanceTask);
        const options = { returnInstanceId: id };
        const close = () => setDialog(null);
        const edit = (type, extra = {}) => setDialog({ type, id, item, ...options, ...extra });
        const engine = { shared: "与元数据库共库", external: "独立数据引擎" };
        const rows = vacant ? [
          ["环境标识", instanceEnvironment(item)],
          ["服务器", item.connection === "local" ? "运维中心所在服务器" : item.host],
          ["架构", item.arch],
        ] : [
          ["环境标识", instanceEnvironment(item)],
          ["应用", [item.version, item.arch, "Docker Compose"].filter(Boolean).join(" · ")],
          ["服务器 / 目录", [item.connection === "local" ? "本机" : item.host, item.path].filter(Boolean).join(" · ")],
          ["元数据库", [item.dbType, [
            [item.dbHost, item.dbPort].filter(Boolean).join(":"), item.dbName,
          ].filter(Boolean).join(" / ")].filter(Boolean).join(" · ")],
          ["数据引擎", engine[item.environmentConfig?.engineMode] || "待核对"],
          ["资源与配置", item.path ? `${item.path}/data` : null],
          ["业务端口", item.port || "未识别"],
          ["保护边界", "不包含外部业务数据库的原始数据"],
        ];
        return (
          <Modal title={item.name} helpTopic="instances" className="instance-detail-dialog" onClose={close}
            footer={<OperationFooter contextActions={!(item.localBuiltin && vacant) &&
              <Button className="button instance-remove" icon="trash" disabled={Boolean(removalReason)}
                title={removalReason || undefined}
                onClick={() => edit("delete-instance")}>{removeLabel(item)}</Button>
            }><Button onClick={close}>关闭</Button></OperationFooter>}>
            <div className="instance-connection-actions">
              <Badge tone={tone(item.status)}>
                {item.requiresLocalAdoption ? "待接入"
                  : ["运行中", "已停止"].includes(item.status) ? `上次记录 · ${statusLabel(item.status)}` : statusLabel(item.status)}
              </Badge>
              <div className="instance-detail-shortcuts">
                {!(item.localBuiltin && vacant) && <Button small primary={item.needsHostConnection} disabled={locked} onClick={() => edit("connection")}>
                  {item.needsHostConnection ? "连接宿主机" : "连接设置"}
                </Button>}
                {item.canViewDataEaseAdmin && <Button small onClick={() => edit("initial-admin")}>查看管理员密码</Button>}
                {!item.canViewDataEaseAdmin && item.canSaveDataEaseAdmin &&
                  <Button small onClick={() => edit("save-admin")}>保存已有密码</Button>}
                {item.canResetDataEaseAdmin && <Button small onClick={() => edit("reset-admin")}>重置管理员密码</Button>}
              </div>
            </div>
            {item.usesMigratedAdmin && item.canSaveDataEaseAdmin && (
              <Notice>请用迁移时的 V2 管理员密码登录 V3。运维中心未保存该密码，可在此验证并保存。</Notice>
            )}
            {item.adminRequiresStart && (
              <p className="wf-help">{item.hasSavedDataEaseAdmin
                ? "管理员密码已保存。启动实例后可验证登录并查看密码。"
                : "运维中心未保存管理员密码。启动实例后可验证并保存已有密码。"}</p>
            )}
            {item.needsComposeRestart && !locked && (
              <Notice tone="amber">旧版部署尚未应用原端口配置。请先限制网络访问，再{!serviceAction ? "重新检测实例状态" : serviceAction === "start" ? "启动实例" : "停止并启动实例"}。</Notice>
            )}
            {rehearsalTarget(item) && <Notice>该实例仅用于恢复演练，不能用于业务恢复或授权自动任务。</Notice>}
            {item.ambiguousRecovery && <Notice tone="amber">{ambiguousRecoveryHint}</Notice>}
            {acceptingRestore && item.recoveryRequired && !item.ambiguousRecovery && !handback && (
              <Notice tone="amber">还原尚待验收。请在当前任务中核对运行状态。
                <button className="link" onClick={() => setDialog({ type: "task", id: instanceTask.id, originInstanceId: id })}>查看当前任务</button>
              </Notice>
            )}
            {checkingResult && (
              <Notice tone="amber">
                {instanceTask.state === "reconciling" ? "正在核查执行状态，请等待核查完成。" : "执行结果待确认。请先在任务详情中核查执行状态。"}
                <button className="link" onClick={() => setDialog({ type: "task", id: instanceTask.id, originInstanceId: id })}>查看当前任务</button>
              </Notice>
            )}
            {!checkingResult && !acceptingRestore && item.recoveryRequired && !item.ambiguousRecovery && !handback && !item.recoveryTaskId && (
              <Notice tone="amber">实例待恢复。请使用故障前已校验的整体备份还原。</Notice>
            )}
            {!checkingResult && (handback || (!acceptingRestore && item.recoveryTaskId)) && (
              <Notice tone="amber">
                {handback ? "请先在原迁移任务交还 V2 业务端口，再变更两端实例。"
                  : item.gatewayRestoreBlocked ? "网关回退尚未核验，重新接入后不能再次覆盖。请核对原任务，或在其他空机重建。"
                  : needsRollback(item) ? "升级回退未完成，暂不能移除或卸载。请查看原任务。"
                    : "上次变更未完成，请查看失败任务中的恢复方式。"}
                <button className="link" onClick={() => setDialog({ type: "task", id: item.portReturnTaskId || item.recoveryTaskId, originInstanceId: id })}>查看失败任务</button>
              </Notice>
            )}
            {item.archivedByMigrationTo && (
              <Notice>同机迁移已完成，原 V2 已停止，原数据保留。</Notice>
            )}
            {migratedSource && (
              <Notice>
                同机迁移已完成，原 V2 已停止，原数据保留。
                <button className="link" onClick={() => showInstance(migratedSource.id)}>查看原 V2</button>
              </Notice>
            )}
            <section className="instance-detail-section">
              <div className="instance-detail-head">
                <h3>{vacant ? "服务器信息" : "环境组成"}</h3>
                <Button small disabled={locked} onClick={() => edit("environment")}>{vacant ? "编辑服务器信息" : "维护环境组成"}</Button>
              </div>
              <Facts className="instance-detail-facts" rows={rows} />
              {!vacant && <OperationLimits instance={item} />}
            </section>
            {item.needsHostConnection ? (
              <Notice>本机已登记。安装或从备份还原前，请先通过 SSH 连接宿主机。</Notice>
            ) : <section className="instance-detail-section">
              <div className="instance-detail-head"><h3>实例操作</h3></div>
              {(!executing || item.archivedByMigrationTo) && <div className="instance-operation-actions">
                {item.requiresLocalAdoption ? <div className="instance-action-row">
                  <Button small primary icon="server" disabled={locked} onClick={() => edit("connect", { local: item })}>接入本机 DataEase</Button>
                </div> : vacant ? <div className="instance-action-row">
                  <Button small primary icon="add" disabled={locked} onClick={() => start("install", null, null, id, undefined, undefined, options)}>
                    安装 DataEase
                  </Button>
                  <Button small icon="database" disabled={locked} onClick={() => edit("host-restore", { backupId: "" })}>从备份还原</Button>
                </div> : <>
                  <div className="instance-action-row" role="group" aria-label="日常操作">
                    <Button small icon="database" disabled={locked}
                      onClick={() => start("backup", item, undefined, undefined, undefined, undefined, options)}>创建备份</Button>
                    <Button small icon="shield" disabled={locked}
                      onClick={() => start("check", item, undefined, undefined, undefined, undefined, options)}>
                      {serviceAction ? "健康检查" : "重新检测"}
                    </Button>
                    {item.canManageAutomation && (
                      <Button small icon="clock" disabled={locked || handback} onClick={() => edit("automation")}>管理自动任务</Button>
                    )}
                  </div>
                  <div className="instance-action-row instance-maintenance-actions" role="group" aria-label="版本与服务">
                    {item.canInstallAlongside && !item.archivedByMigrationTo && (
                      <Button small icon="add" disabled={locked || handback}
                        onClick={() => start("install", null, null, id, undefined, undefined, { ...options, additionalInstall: true })}>同机另装</Button>
                    )}
                    <Button small icon="upgrade" disabled={locked || handback}
                      onClick={() => start("upgrade", item, undefined, undefined, undefined, undefined, options)}>离线升级</Button>
                    {!item.archivedByMigrationTo && (
                      <Button small icon="add" disabled={locked || handback}
                        onClick={() => start("plugin", item, undefined, undefined, undefined, undefined, options)}>安装插件</Button>
                    )}
                    {item.archivedByMigrationTo ? (
                      state.instances.some((instance) => instance.id === item.archivedByMigrationTo) &&
                      <Button small icon="arrow" onClick={() => showInstance(item.archivedByMigrationTo)}>查看迁入的 V3</Button>
                    ) : /^v?2\./.test(item.version) && (
                      <Button small icon="migrate" disabled={locked || handback}
                        onClick={() => start("migrate", item, undefined, undefined, undefined, undefined, options)}>迁移到 V3</Button>
                    )}
                    {serviceAction && (
                      <Button small icon="power" disabled={locked || handback} onClick={() => edit("service", { action: serviceAction })}>
                        {serviceAction === "start" ? "启动实例" : "停止实例"}
                      </Button>
                    )}
                    {[VENDOR_ENTERPRISE_ADAPTER, "dataease-compose-v1"].includes(item.deploymentAdapter) && !item.nativeInstallation && (
                      <Button className="button small instance-uninstall-action" icon="trash"
                        disabled={handback || needsRollback(item) || state.tasks.some((task) => task.kind === "uninstall"
                          && openTaskStates.has(task.state) && taskForInstance(task, id))
                          || (locked && deploymentByTarget.get(id)?.status !== "待验收")}
                        onClick={() => edit("uninstall")}
                      >卸载 DataEase</Button>
                    )}
                  </div>
                </>}
              </div>}
              {archives.length > 0 && <details className="instance-archives">
                <summary>本服务器的卸载归档（{archives.length}）</summary>
                {archives.map((task) => <button className="link" key={task.id}
                  onClick={() => setDialog({ type: "task", id: task.id, originInstanceId: id })}>
                  {task.targetName} · {task.version} · {date(task.endedAt)} · 查看与清理
                </button>)}
              </details>}
              {instanceTask && (
                <InstanceTaskProgress key={instanceTask.id} task={instanceTask} name={instanceTask.title || operationName(instanceTask.kind)}
                  onOpen={(stageIndex) => setDialog({ type: "task", id: instanceTask.id, stageIndex, originInstanceId: id })} />
              )}
            </section>}
          </Modal>
        );
      })()}
      {dialog?.type === "host-restore" && (() => {
        const host = state.instances.find((item) => item.id === dialog.id && uninstalled(item));
        if (!host) return null;
        const eligible = state.backups.filter((backup) => wholeRecoveryPoint(backup, host));
        const backup = eligible.find((item) => item.id === dialog.backupId);
        return (
          <Modal title={`从备份还原 · ${host.name}`} helpTopic="restore"
            onClose={() => setDialog({ type: "instance", id: host.id })}
            actions={<>
              <Button onClick={() => setDialog({ type: "instance", id: host.id })}>返回</Button>
              <Button primary disabled={!backup || active(host)}
                onClick={() => start("restore", null, backup, host.id, undefined, undefined, { returnInstanceId: host.id, targetMode: "vacant" })}>下一步</Button>
            </>}>
            {eligible.length ? (
              <Field label="整体备份">
                <Select aria-label="整体备份" value={dialog.backupId}
                  onChange={(event) => setDialog({ ...dialog, backupId: event.target.value })}>
                  <option value="">请选择已校验整体备份</option>
                  {eligible.map((item) => <option key={item.id} value={item.id}>
                    {item.name} · {item.version} · {backupTime(item)}
                  </option>)}
                </Select>
              </Field>
            ) : <Notice>暂无与此服务器匹配的整体备份。企业版重建需要暂停写入后创建的整体备份。</Notice>}
          </Modal>
        );
      })()}
      {dialog?.type === "cleanup-backups" && <BackupCleanup items={dialog.items} state={state}
        onClose={() => setDialog(null)} onRemoved={({ removed, pending }) => {
          const ids = new Set(dialog.items.map((item) => item.id));
          appliedRefresh.current = ++refreshSequence.current;
          setState((current) => ({ ...current, backups: current.backups.filter((item) => !ids.has(item.id)) }));
          setDialog(null);
          if (pending) setError(`已移除记录，保留了 ${pending} 份待核对文件。请查看平台日志，核对文件是否被替换及数据卷权限。`);
          else notify(`已删除 ${removed} 份备份`);
          void refresh().catch(setError);
        }} />}
      {selectedBackup && (
        <Modal
          title={selectedBackup.name}
          helpTopic="backups"
          onClose={() => setDialog(dialog.fromTask || null)}
          busy={dialog.verifying}
          footer={
            <OperationFooter
              busyLabel={dialog.verifying && "正在校验备份"}
              information={dialog.verified && selectedBackup.status === "已校验" && <span role="status">备份校验通过</span>}
            >
              <Button disabled={dialog.verifying || selectedBackup.status !== "已校验"} onClick={() => download(selectedBackup.id)}>
                导出备份
              </Button>
              <Button disabled={dialog.verifying} onClick={recheckBackup}>
                重新校验
              </Button>
              {selectedOptions.available && <Button
                primary
                disabled={dialog.verifying}
                onClick={() => start("restore", null, selectedBackup)}
              >
                还原备份
              </Button>}
            </OperationFooter>
          }
        >
          <ErrorNotice error={dialog.verifyError} />
          {unknownBackupOrigin(selectedBackup) && <Notice tone="amber">旧备份未记录创建时的任务状态。请核对恢复点，再决定是否还原。</Notice>}
          {selectedBackup.interruptedCopy && <Notice>中断后补登记。文件已重新校验，原任务可能未完成。还原前请核对恢复点。</Notice>}
          {selectedBackup.recoveryCopy && <Notice tone="amber">故障期间副本，数据可能不完整。回退时请使用故障前的保护备份。</Notice>}
          {selectedBackup.cleanupBlocked && <Notice tone="amber">暂不能删除。{selectedBackup.cleanupBlocked}</Notice>}
          {!dialog.verifyError && selectedBackup.status === "版本不一致" && (
            <Notice tone="red">{selectedBackup.releaseIssue || "备份中的应用版本与数据库升级记录不符。请改用升级前校验通过的整体备份。"}</Notice>
          )}
          {!dialog.verifyError && selectedBackup.fileIssue && <Notice tone="amber">{selectedBackup.fileIssue}</Notice>}
          {!dialog.verifyError && !selectedBackup.fileIssue && selectedBackup.status === "待复核" && (
            <Notice>这是还原前保存的历史副本。请点击「重新校验」，核对应用版本与数据库升级记录。</Notice>
          )}
          <Facts
            rows={[
              ["备份编号", selectedBackup.id],
              ["来源实例", [selectedBackup.instanceName, selectedBackup.instanceSnapshot?.host].filter(Boolean).join(" · ") || "未记录"],
              ["备份归属", selectedOrigin.group + " · " + selectedOrigin.detail],
              ...(producingTask ? [["创建任务", <button className="link" onClick={() =>
                setDialog({ type: "task", id: producingTask.id, fromBackup: dialog })}>
                {backupPurpose(selectedBackup, producingTask) || producingTask.title || "查看创建任务"}
              </button>]] : []),
              ["文件大小", sizeLabel([selectedBackup])],
              ["范围", selectedBackup.scope],
              [
                "版本 / 数据库",
                `${selectedBackup.version} / ${selectedBackup.dbType}`,
              ],
              ["校验结果", selectedBackup.status === "版本不一致"
                ? "文件完整，备份内版本冲突" : selectedBackup.status],
              ...(selectedBackup.lastCheckedAt ? [["上次校验时间", date(selectedBackup.lastCheckedAt)]] : []),
              ...(selectedOptions.existing ? [
                ["已有实例还原", selectedOptions.existing],
                ["空机重建", selectedOptions.rebuild],
              ] : []),
              [
                selectedBackup.restoreMode === "manual" ? "归档时间" : "恢复点",
                backupTime(selectedBackup),
              ],
              ["SHA-256", selectedBackup.sha256],
              ["副本位置", backupLocation(selectedBackup)],
              [
                "异机保护",
                selectedBackup.offsite === true
                  ? "运维中心与来源实例在不同主机，存储是否独立需另行确认"
                  : selectedBackup.offsite === false
                    ? "运维中心与来源实例在同一主机"
                    : "主机身份信息不足，请核对备份库与来源实例的位置",
              ],
              ["实际还原", selectedBackup.lastRestoredAt
                ? `${selectedBackup.lastRestoreKind === "rollback" ? "升级回退" : "已还原"} · ${date(selectedBackup.lastRestoredAt)}`
                : "无成功记录"],
              ["恢复演练", selectedBackup.lastDrillAt ? `已通过 · ${date(selectedBackup.lastDrillAt)}` : "无通过记录"],
            ]}
          />
          {selectedBackup.restoreMode === "manual" && (
            <Notice>此备份不支持自动还原，校验通过后可导出。
              {selectedBackup.metadataOnly
                ? "本次仅保存元数据库，独立引擎需另行备份。"
                : selectedBackup.scope === "整体备份" && selectedBackup.consistent === "online"
                ? "如需可还原的恢复点，请在原厂企业版实例上创建整体备份，选择「停止应用后备份」。"
                : "请先核对原部署及网关配置，确认支持自动还原后再创建整体备份。"}
            </Notice>
          )}
          {selectedOptions.existing && !selectedOptions.available && (
            <Notice>{selectedBackup.restoreMode === "original-enterprise"
              ? "请接入创建此备份的原部署，或改用支持异机重建的整体备份。"
              : "请接入版本、架构和数据库类型匹配的实例，或改用整体备份。"}</Notice>
          )}
          <h3>备份覆盖清单</h3>
          <CheckResults
            statusLabels={{ passed: "已包含", blocked: "缺失", warning: "未包含" }}
            checks={(selectedBackup.coverage || []).map((item) => ({
              ...item,
              title: item.name || item.title,
              detail: item.detail || item.location,
              status:
                item.mode === "included" || item.included
                  ? "passed"
                  : item.required
                    ? "blocked"
                    : "warning",
            }))}
          />
        </Modal>
      )}
      {dialog?.type === "export-backup" && (
        <ExportBackupDialog
          backup={state.backups.find((item) => item.id === dialog.id)}
          onClose={() => setDialog({ type: "backup", id: dialog.id })}
          onSaved={() => {
            setDialog(null);
            notify("备份包已生成并开始下载，请将文件和密码分开妥善保管。");
          }}
        />
      )}
      {selectedMedia && (
        <MediaDetail
          item={selectedMedia}
          onUpload={() => setDialog({ type: "upload", kind: selectedMedia.kind })}
          onRefresh={refresh}
          onInstall={() => installPlugin(selectedMedia)}
          onClose={() => setDialog(dialog.fromTask || null)}
          onSaved={saved}
        />
      )}
      {dialog?.type === "health" && (
        <Modal
          title={`检查结果 · ${dialog.item.name}`}
          helpTopic="health"
          onClose={() => setDialog(null)}
          actions={
            <>
              <Button
                disabled={!healthExport(dialog.item).checkedAt}
                onClick={() =>
                  exportJson(
                    `健康检查-${dialog.item.name}.json`,
                    healthExport(dialog.item),
                  )
                }
              >
                导出报告
              </Button>
              <Button primary disabled={active(dialog.item)} onClick={() => start("check", dialog.item)}>
                重新检查
              </Button>
            </>
          }
        >
          <CheckResults
            statusLabels={{ warning: "关注" }}
            checks={
              dialog.item.healthReport?.checks || dialog.item.healthReport || []
            }
          />
          {!(dialog.item.healthReport?.checks || dialog.item.healthReport)
            ?.length && <Empty text="尚无检查结果" />}
        </Modal>
      )}
      {dialog?.type === "health-plans" && (
        <Modal
          title="定时巡检计划"
          helpTopic="health"
          onClose={() => setDialog(null)}
          actions={
            <>
              <Button onClick={() => setDialog(null)}>关闭</Button>
              <Button
                primary
                onClick={() =>
                  start("check", null, null, null, null, null, {
                    scheduled: true,
                  })
                }
              >
                新增巡检计划
              </Button>
            </>
          }
        >
          {state.healthPlans.length ? (
            state.healthPlans.map((plan) => (
              <div className="live-plan-row" key={plan.id}>
                <div>
                  <PlanOwner plan={plan} instance={planOwner(plan)} />
                  <p>
                    {planFrequency(plan)} {plan.time} · {plan.enabled ? "已启用" : "已暂停"}
                  </p>
                  <NextRun plan={plan} />
                  {(plan.lastScheduledFor || plan.lastRunAt || plan.lastError || plan.lastTaskId) &&
                    <PlanRun plan={plan} tasks={state.tasks} onTask={(id) => setDialog({ type: "task", id })} />}
                </div>
                {planActions(plan)}
              </div>
            ))
          ) : (
            <Empty text="暂无巡检计划" />
          )}
        </Modal>
      )}
      {dialog?.type === "environment" && (
        <EnvironmentDialog
          instance={dialog.item}
          onClose={() => dialog.returnInstanceId ? showInstance(dialog.returnInstanceId) : setDialog(null)}
          onSaved={dialog.returnInstanceId ? () => saveInstanceSettings(dialog.returnInstanceId) : saved}
        />
      )}
      {dialog?.type === "plan" && (
        <PlanDialog
          plan={dialog.item}
          owner={dialog.owner}
          enable={dialog.enable}
          destination={dialog.destination}
          onClose={() => setDialog(null)}
          onSaved={saved}
        />
      )}
      {dialog?.type === "service" && (
        <ConfirmDialog
          title={dialog.action === "start" ? "启动实例" : "停止实例"}
          onClose={() => dialog.fromTask ? setDialog(dialog.fromTask) : showInstance(dialog.item.id)}
          command={{ kind: "service", sourceId: dialog.item.id, instanceRevision: dialog.item.revision ?? 0, action: dialog.action }}
          action={(task) => complete(task, undefined, dialog)}
        >
          <Facts
            rows={[
              ["实例", dialog.item.name],
              ["服务器", dialog.item.host],
              ["应用服务", dialog.item.applicationService || "按 Compose 识别"],
            ]}
          />
          <Notice tone="amber">
            {dialog.action === "stop"
              ? `停止 ${applicationServices(dialog.item)}，不改变数据库的运行状态。`
                : dialog.item.needsComposeRestart
                  ? "将按原 Compose 配置恢复网络和端口。请先在网络侧限制访问，自动任务保持暂停。"
                  : dialog.item.migrationDatabaseStopped
                    ? "先启动原实例的内置 MySQL，再启动应用及配套服务。"
                    : `按现有容器配置启动 ${applicationServices(dialog.item)}。`}
          </Notice>
        </ConfirmDialog>
      )}
      {dialog?.type === "reconcile" && (
        <ConfirmDialog
          title={dialog.item.recheckBackupId ? "重新核查端口" : "确认现场核查结果"}
          confirmLabel={dialog.item.canResumeArchive ? "核查并按需归档" : "确认"}
          confirmName={confirmationTarget}
          confirmCheckLabel={dialog.item.requiresHostBootConfirmation
            ? "已确认原任务结束，宿主机的 DataEase 系统服务未启用自启"
            : dialog.item.kind === "automation"
            ? "已确认原自动任务控制请求结束"
            : dialog.item.kind === "uninstall"
            ? "已确认本次卸载和归档进程均已结束"
            : "已确认本任务没有遗留的进程或 SQL 在执行"}
          onClose={() => setDialog({ type: "task", id: dialog.item.id, originInstanceId: dialog.originInstanceId })}
          action={async () => {
            await post(`/tasks/${dialog.item.id}/reconcile`, {
              confirmTargetName: confirmationTarget,
              remoteProcessesStopped: true,
              hostBootDisabled: dialog.item.requiresHostBootConfirmation || undefined,
              recheckBackupId: dialog.item.recheckBackupId,
              resumeArchive: !!dialog.item.canResumeArchive,
            });
            await refresh();
            setDialog({ type: "task", id: dialog.item.id, originInstanceId: dialog.originInstanceId });
          }}
        >
          <Notice tone="amber">
            {dialog.item.recheckBackupId ? dialog.item.portReturnBlocked : `「${dialog.item.interruptedStage || dialog.item.failureStage || dialog.item.currentStage || "任务"}」已中断。`}
            {dialog.item.kind === "automation"
              ? "将读取实际调度状态，不会重新授权或停止应用。"
              : dialog.item.registrationOnly
              ? "部署前检查中断。只核对原登记和已有实例，无需停服。"
              : dialog.item.checkMigrationServices
              ? "将核对 V2、V3 的原部署、端口和服务清单。已恢复原状的服务无需停服。"
              : dialog.item.requiresHostBootConfirmation && !dialog.item.checkMigrationLauncher
              ? "请停止目标应用和配套服务，并在宿主机确认 dataease.service 和启动脚本不会自动启动目标应用。"
              : dialog.item.requiresHostBootConfirmation
              ? "请停止两端应用和配套服务，保持 MySQL 现状。运维中心只能核对容器自启，请在宿主机检查 dataease.service。"
              : dialog.item.checkMigrationLauncher
              ? "请停止两端应用及配套服务，暂停自启，保持 MySQL 现状。将核对两端端口、自启和 dectl 原指向，不会切换版本。"
              : dialog.item.checkReturnedPort || dialog.item.recheckBackupId
              ? "请先停止 V3 应用和配套服务。将核对两端的端口、服务状态和 dectl 指向。无需停止已恢复的 V2。"
              : dialog.item.beforeTargetClaim
              ? dialog.item.sameHostMigration
                ? "请确认 V2 应用已停止、MySQL 仍在运行，且部署进程已结束。将核对 V3 目录和容器。"
                : "请确认部署进程已结束。核实目标目录和容器未被占用后，恢复原登记。"
              : dialog.item.additionalInstall
              ? "请确认本次部署进程已结束、新实例已停止。仅核对原实例身份和状态，无需停止原实例。"
              : dialog.item.sourceOnlyRecovery
              ? "V3 尚未部署。请确认 V2 应用已停止且没有遗留进程或 SQL，保留 MySQL 运行。"
              : dialog.item.onlineBackupInterrupted
              ? "请核对本次备份的后台进程和数据库会话。无需停服，不会改变自动任务状态。"
              : dialog.item.kind === "uninstall"
              ? dialog.item.canResumeArchive
                ? "确认项目容器已移除、目录归属无误后，将继续归档。不会再次卸载或删除归档。"
                : "请检查原主机上的项目容器、安装目录和卸载归档。核查不会继续删除数据。"
              : <>请检查{[...new Set([dialog.item.instanceName, confirmationTarget].filter(Boolean))].join("、") || "相关服务器"}
                的后台进程和数据库会话，确认应用已停止。</>}
            {dialog.item.kind === "upgrade" && !dialog.item.v2ComponentUpgrade && "保留 MySQL 运行。"}
            {dialog.item.resumeOnly
              ? "核查后请从原任务继续回退，仅核验已还原的服务，不会再次覆盖数据。"
              : dialog.item.v2ComponentUpgrade && dialog.item.dataChanged
              ? "保持 MySQL 和数据目录现状。核查通过后，请在原任务继续回退升级。"
              : dialog.item.canResumeArchive || dialog.item.checkReturnedPort || dialog.item.recheckBackupId ? "核查通过后解除任务锁。" :
              dialog.item.targetBackupId && dialog.item.dataChanged
                ? "核查通过后解除任务锁，仍需从任务详情还原保护备份。" : "核查通过后解除任务锁，不会自动续跑。"}
          </Notice>
        </ConfirmDialog>
      )}
      {dialog?.type === "abort" && (
        <ConfirmDialog
          title={dialog.returnPort ? portReturnLabel(dialog.item)
            : dialog.item.canResumeRollback || dialog.item.canResumeV2Rollback ? "继续回退升级"
            : dialog.item.v2ComponentUpgrade || dialog.item.apisixUpgrade ? "回退升级" : "停止目标并结束任务"}
          confirmCheckLabel={dialog.returnPort ? "已停止向 V3 写入，并已处理需要保留的新增数据"
            : dialog.item.requiresRollbackBootConfirmation ? "已核对宿主机的 dataease.service 和启动脚本，确认重启时不会自行拉起已停服的本机实例" : undefined}
          confirmName={confirmationTarget}
          onClose={() => setDialog({ type: "task", id: dialog.item.id, originInstanceId: dialog.originInstanceId })}
          action={async () => {
            await post(`/tasks/${dialog.item.id}/abort`, {
              ...(dialog.returnPort ? { returnPort: true, writesStopped: true } : {}),
              ...(dialog.item.canResumeV2Rollback ? { resumeV2Rollback: true } : {}),
              ...(dialog.item.canResumeRollback ? { resumeRollback: true } : {}),
              ...(dialog.item.requiresRollbackBootConfirmation ? { hostBootChecked: true } : {}),
              confirmTargetName: confirmationTarget,
            });
            await refresh();
            setDialog({ type: "task", id: dialog.item.id, originInstanceId: dialog.originInstanceId });
          }}
        >
          <Notice tone="amber">
            {dialog.returnPort
              ? dialog.item.sourceAlreadyRestored
                ? <>保留 V2 当前服务。复核两端后，{dialog.item.temporaryPortSaved ? "恢复原 dectl 指向" : `将 V3 改回临时端口 ${dialog.item.temporaryPort}，并核对 dectl 指向`}。V3 新增数据不会写回 V2。</>
                : <>{dialog.item.temporaryPortSaved ? `将复核 V3 已停止且使用临时端口 ${dialog.item.temporaryPort}。` : `将停止 V3，恢复临时端口 ${dialog.item.temporaryPort}。`}{dialog.item.restartSource ? "按迁移前清单启动 V2。" : "V2 保持停止，可稍后手动启动。"}V3 新增数据不会写回 V2。</>
              : dialog.item.canReturnPort
                ? "仅停止 V3，V2 保持停止，业务端口仍配置在 V3。如需恢复原入口，请选择交还端口。"
              : dialog.item.resumeOnly
              ? "仅启动并核验已还原的应用和网关，不再覆盖数据库和资源。自动任务保持暂停。"
              : dialog.item.apisixUpgrade
              ? "恢复升级前的 DataEase、APISIX 和整体备份，自动任务保持暂停。"
              : dialog.item.v2ComponentUpgrade
                ? "恢复旧版 DataEase、内置 MySQL 和升级前的整体备份，自动任务保持暂停。"
              : `停止目标 ${confirmationTarget} 并结束任务，不会自动回滚。${stopTargetHint(dialog.item, state.backups)}`}
          </Notice>
        </ConfirmDialog>
      )}
      {dialog?.type === "cleanup" && <CleanupDialog onClose={() => setDialog(null)}
        onRefresh={() => refresh().catch(setError)}
        onDone={count => {
          setDialog(null);
          notify(`已清理 ${count} 个软件包`);
          refresh().catch(setError);
        }} />}
      {dialog?.type === "delete-media" && dialog.reason && <Modal title="软件包占用情况"
        wide={false} onClose={() => setDialog(null)}>
        <Facts rows={[["软件包", dialog.item.fileName], ["保留原因", dialog.reason]]} />
      </Modal>}
      {dialog?.type === "delete-media" && !dialog.reason && (
        <ConfirmDialog
          title="移除库中介质"
          onClose={() => setDialog(null)}
          action={async () => {
            await api(`/packages/${dialog.item.id}`, { method: "DELETE" });
            await saved();
          }}
        >
          <Notice tone="amber">
            移除 {dialog.item.name || dialog.item.fileName}
            。将删除原包和解压文件，保留已安装的实例和备份。
          </Notice>
        </ConfirmDialog>
      )}
      {dialog?.type === "release-protection" && (
        <ConfirmDialog title="放弃回退保护" confirmLabel="放弃保护" requirePassword
          onClose={() => setDialog(dialog.previous)}
          action={async (_, password) => {
            await post(`/tasks/${dialog.item.id}/release-protection`, {
              backupId: dialog.item.protectedBackupId, abandonRecovery: true, password,
            });
            setDialog(null);
            notify("已解除本任务的回退保护，备份仍保留");
            await refresh();
          }}>
          <Notice tone="amber">原部署已不在实例列表。放弃保护后，清理操作可能删除回退所需的备份和软件包。请确认无需回退。</Notice>
          <Facts rows={[["任务", dialog.item.title], ["受保护的备份", dialog.item.protectedBackupId]]} />
        </ConfirmDialog>
      )}
      {dialog?.type === "delete-instance" && (
        <ConfirmDialog
          title={removeLabel(dialog.item)}
          confirmName={dialog.item.name}
          confirmLabel={dialog.item.localBuiltin ? "解除接入" : removeLabel(dialog.item)}
          onClose={() => dialog.returnInstanceId ? showInstance(dialog.returnInstanceId) : setDialog(null)}
          action={(name) => removeInstance(dialog.item, name)}
        >
          <Facts rows={[["名称", dialog.item.name], ["服务器", dialog.item.host]]} />
          <Notice tone="amber">
            {dialog.item.localBuiltin ? "解除本机 DataEase 接入并移除关联计划，本机仍在列表中。"
              : dialog.item.registrationCount > 1 ? `将移除这台服务器的全部 ${dialog.item.registrationCount} 条空登记、保存的连接和关联计划。`
              : uninstalled(dialog.item) ? "移除服务器登记、保存的连接和关联计划。" : "删除运维中心的实例登记、保存的连接和关联计划。"}
            服务器上的 DataEase 与数据保持原状，已有备份和任务日志会保留。
          </Notice>
          {dialog.item.recoveryRequired && <Notice tone="amber">该实例仍待恢复。移除后将无法直接回退，保护备份仍会保留。</Notice>}
          {!dialog.item.localBuiltin && state.tasks.some((task) => task.canCleanArchive &&
            (task.targetId === dialog.item.id || (uninstalled(dialog.item) && task.archiveInstanceIds?.includes(dialog.item.id)))) &&
            <Notice tone="amber">此服务器仍有卸载归档。移除登记后将无法从运维中心清理，建议先在实例详情核对。</Notice>}
          {state.backups.some((backup) => backupInstanceId(backup) === dialog.item.id &&
            backup.currentInstanceDeployment === true && backup.restoreMode === "original-enterprise"
            && !canRebuildFromBackup(backup)) && (
            <Notice tone="amber">与此登记绑定且仅限原部署还原的备份，删除后将转为仅可校验和导出。</Notice>
          )}
        </ConfirmDialog>
      )}
      {dialog?.type === "delete-plan" && (
        <ConfirmDialog
          title="删除计划"
          onClose={() => setDialog(null)}
          action={async () => {
            await api(`/plans/${dialog.item.id}`, { method: "DELETE" });
            await saved();
          }}
        >
          <Notice tone="amber">删除定时计划，保留已有备份与任务记录。</Notice>
        </ConfirmDialog>
      )}
      {logReference !== null && <PlatformLogDialog key={`platform-logs-${logReference}`}
        tasks={state.tasks}
        onOpenTask={!flow && (!dialog || selectedTask) ? id => {
          setLogReference(null);
          if (id !== selectedTask?.id) setDialog({ type: "task", id });
        } : undefined}
        reference={typeof logReference === "string" ? logReference : ""} initialLevel={logReference?.level}
        onClose={() => setLogReference(null)} />}
    </OpenPlatformLogs.Provider>
    </OpenTaskList.Provider>
  );
}
function ConfirmDialog({
  title,
  children,
  onClose,
  action,
  command,
  confirmName,
  confirmCheckLabel,
  requirePassword = false,
  confirmLabel = "确认",
}) {
  const [busy, setBusy] = useState(false),
    [error, setError] = useState(""),
    [password, setPassword] = useState(""),
    [confirmation, setConfirmation] = useState(""),
    [checked, setChecked] = useState(false);
  const { progress, submit } = useTaskSubmission();
  return (
    <Modal
      title={title}
      onClose={onClose}
      busy={busy}
      busyLabel={command && progress ? null : undefined}
      wide={false}
      actions={
        <>
          <Button disabled={busy} onClick={onClose}>
            取消
          </Button>
          <Button
            primary
            disabled={
              busy ||
              progress?.state === "uncertain" ||
              (requirePassword && !password) ||
              (!!confirmName && confirmation !== confirmName) ||
              (!!confirmCheckLabel && !checked)
            }
            onClick={async () => {
              setBusy(true);
              setError("");
              try {
                if (command) {
                  const result = await submit(command);
                  if (result?.task) await action(result.task);
                } else await action(confirmation, password);
              } catch (error) {
                setError(error);
              } finally {
                setBusy(false);
              }
            }}
          >
            {busy ? "正在处理…" : confirmLabel}
          </Button>
        </>
      }
    >
      {children}
      {requirePassword && <Field type="password" label="运维中心 admin 密码" autoComplete="current-password"
        value={password} onChange={(event) => setPassword(event.target.value)} />}
      {confirmName && (
        <Field
          label={`输入“${confirmName}”确认目标`}
          value={confirmation}
          hint={confirmation && !confirmName.startsWith(confirmation) ? "名称不一致，请核对输入。" : ""}
          onChange={(event) => setConfirmation(event.target.value)}
        />
      )}{" "}
      {confirmCheckLabel && (
        <Check checked={checked} onChange={setChecked}>
          {confirmCheckLabel}
        </Check>
      )}
      {progress && <SubmissionProgress progress={progress} />}
      <ErrorNotice error={error} />
    </Modal>
  );
}
function EnvironmentDialog({ instance, onClose, onSaved }) {
  const vacant = uninstalled(instance);
  const [name, setName] = useState(instance.name);
  const [environment, setEnvironment] = useState(instance.environment);
  const [value, setValue] = useState({
      ...instance.environmentConfig,
      engineMode: instance.environmentConfig?.engineMode || "shared",
    }),
    [error, setError] = useState("");
  return (
    <Modal
      title={vacant ? "编辑服务器信息" : `环境组成 · ${instance.name}`}
      helpTopic="instances"
      onClose={onClose}
      actions={
        <>
          <Button onClick={onClose}>取消</Button>
          <Button
            primary
            onClick={async () => {
              try {
                await put(`/instances/${instance.id}/environment`, {
                  instanceRevision: instance.revision ?? 0,
                  name: name.trim(), environment, ...(!vacant && { environmentConfig: value }),
                });
                await onSaved();
              } catch (error) {
                setError(error);
              }
            }}
          >
            保存
          </Button>
        </>
      }
    >
      <div className="form-grid">
        <Field label={vacant ? "服务器名称" : "实例名称"} value={name} onChange={(event) => setName(event.target.value)} />
        <Field label="环境标识">
          <Select aria-label="环境标识" value={environment} onChange={(event) => setEnvironment(event.target.value)}>
            {INSTANCE_ENVIRONMENTS.map((tag) => <option key={tag}>{tag}</option>)}
          </Select>
        </Field>
      </div>
      {!vacant && <>
      <Field label="部署方式">
        <Select
          aria-label="部署方式"
          value={value.deployment || "single-compose"}
          onChange={(event) =>
            setValue({ ...value, deployment: event.target.value })
          }
        >
          <option value="single-compose">单机 Docker Compose</option>
          <option value="cluster">多节点 / 集群（仅识别）</option>
        </Select>
      </Field>
      <Field label="数据引擎">
        <Select
          aria-label="数据引擎"
          value={value.engineMode}
          onChange={(event) =>
            setValue({ ...value, engineMode: event.target.value })
          }
        >
          <option value="shared">与元数据库共库</option>
          <option value="external">独立数据引擎</option>
        </Select>
      </Field>
      {value.engineMode === "external" && (
        <>
          <Field
            label="引擎地址"
            value={value.engineHost || ""}
            onChange={(event) =>
              setValue({ ...value, engineHost: event.target.value })
            }
          />
          <Field
            label="外部备份记录编号"
            value={value.engineRef || ""}
            onChange={(event) =>
              setValue({ ...value, engineRef: event.target.value })
            }
          />
        </>
      )}
      {value.engineMode === "external" && (
        <Notice>独立引擎需单独备份。可在这里备份资源，暂不支持整体备份、迁移和环境重建。</Notice>
      )}
      </>}
      <ErrorNotice error={error} />
    </Modal>
  );
}
function planFrequency(plan) {
  if (plan.frequency !== "weekly") return "每天";
  const day = plan.weekDay || ["周一", "周二", "周三", "周四", "周五", "周六", "周日"][plan.dayOfWeek - 1];
  return day ? `每${day}` : "每周";
}

function needsImageChange(plan) {
  return plan.kind !== "check" && plan.includeImages === true;
}

function NextRun({ plan }) {
  if (needsImageChange(plan) && plan.enabled) return <small>不支持打包容器镜像</small>;
  return plan.enabled && plan.nextRunAt ? <small>下次 {plan.nextRunAt.replace("T", " ")}（北京时间）</small> : null;
}

function PlanRun({ plan, tasks, onTask }) {
  const task = tasks.find((item) => item.id === plan.lastTaskId);
  return <>
    <span>{typeof plan.lastScheduledFor === "string" ? plan.lastScheduledFor.replace("T", " ") : date(plan.lastRunAt)}</span>
    {plan.lastMissedFor && plan.lastMissedFor === plan.lastScheduledFor ? <small>已错过，未补跑</small>
      : plan.lastError ? <details className="check-technical"><summary>查看未提交原因</summary><p>{plan.lastError}</p></details>
      : task && <small><button className="link" onClick={() => onTask(task.id)}>{taskResultLabel(task)} · 查看任务</button></small>}
  </>;
}

function PlanOwner({ plan, instance }) {
  return <>
    <strong>{instance?.name || plan.instanceName}</strong>
    {instance && <small className="plan-deployment">{instance.version} · {instance.archivedByMigrationTo ? "已迁移" : statusLabel(instance.status)}</small>}
  </>;
}

function PlanDialog({ plan, owner, destination, enable, onClose, onSaved }) {
  const changeImages = needsImageChange(plan);
  const [value, setValue] = useState(destination || enable ? { ...plan, enabled: true } : plan),
    [error, setError] = useState(""),
    [busy, setBusy] = useState(false);
  return (
    <Modal
      title={destination ? "复制计划到 V3" : plan.kind === "check" ? "修改巡检计划" : "修改备份计划"}
      helpTopic={plan.kind === "check" ? "health" : "backups"}
      onClose={onClose}
      busy={busy}
      wide={false}
      actions={
        <>
          <Button disabled={busy} onClick={onClose}>取消</Button>
          <Button
            primary
            disabled={busy}
            onClick={async () => {
              try {
                setBusy(true);
                setError("");
                if (destination) {
                  await post("/plans", {
                    copyFromPlanId: plan.id, instanceId: destination.id, instanceRevision: destination.revision,
                    kind: plan.kind, scope: plan.scope, consistent: plan.consistent, includeImages: plan.includeImages,
                    ...(changeImages && value.enabled && { copyWithoutImages: true }),
                    frequency: plan.frequency, dayOfWeek: plan.dayOfWeek,
                    time: value.time, retention: value.retention, enabled: value.enabled,
                  });
                } else {
                  const changes = Object.fromEntries(["time", "retention", "enabled"]
                    .filter((key) => value[key] !== plan[key]).map((key) => [key, value[key]]));
                  if (changeImages && value.enabled) {
                    changes.includeImages = false;
                    changes.enabled = true;
                  }
                  await put(`/plans/${plan.id}`, { ...changes, instanceRevision: owner?.revision ?? 0 });
                }
                await onSaved();
              } catch (error) {
                setError(error);
              } finally {
                setBusy(false);
              }
            }}
          >
            {destination ? "确认复制" : "保存计划"}
          </Button>
        </>
      }
    >
      {destination && <Notice>将为 {destination.name}（{destination.version} · {destination.host}）新建{plan.kind === "check" ? "巡检" : plan.scope}计划。原 V2 计划保持暂停，历史记录和保留份数分开计算。</Notice>}
      {!destination && plan.requiresRebind && owner && <Notice>请确认计划将用于{rehearsalTarget(owner) ? "演练" : "当前"}实例 {owner.name}（{owner.version} · {owner.host}）上执行。</Notice>}
      <Field label={`${planFrequency(plan)}执行时间（北京时间）`}>
        <TimeSelect
          label="计划执行时间"
          value={value.time || "02:00"}
          onChange={(event) => setValue({ ...value, time: event.target.value })}
        />
      </Field>
      {plan.kind !== "check" && (
        <Field
          label="保留最近成功备份数"
          type="number"
          min="1"
          max="365"
          value={value.retention ?? 7}
          onChange={(event) =>
            setValue({ ...value, retention: Number(event.target.value) })
          }
        />
      )}
      {changeImages && (
        <Notice tone="amber">
          旧计划要求打包容器镜像，当前不支持。{value.enabled
            ? `确认${destination ? "复制" : "保存"}后，${destination ? "V3 " : ""}计划将不再打包镜像。请另行保留对应版本的离线包。`
            : "保持暂停可保留原设置。"}
        </Notice>
      )}
      <Check
        checked={value.enabled}
        onChange={(enabled) => setValue({ ...value, enabled })}
      >
        {changeImages ? "启用计划（不含容器镜像）" : "启用计划"}
      </Check>
      <ErrorNotice error={error} />
    </Modal>
  );
}
function parseMediaManifest(text) {
  let value;
  try {
    value = JSON.parse(text);
  } catch (error) {
    // Never echo the parser's input excerpt; it may contain configuration values.
    const location = error.message.match(/line (\d+) column (\d+)/i);
    const position = error.message.match(/position (\d+)/i);
    const lines = position && text.slice(0, Number(position[1])).split("\n");
    const at = location ? `第 ${location[1]} 行第 ${location[2]} 列附近`
      : lines ? `第 ${lines.length} 行第 ${lines.at(-1).length + 1} 列附近` : "";
    throw new Error(`清单${at}的 JSON 格式有误，请检查双引号、逗号和括号。`);
  }
  if (!value || Array.isArray(value) || typeof value !== "object")
    throw new Error("清单须为 JSON 对象，请用一对大括号包住清单内容。");
  return value;
}

function canInstallPlugin(item) {
  return item.kind === "plugin" && item.status === "已校验" && item.installSupported !== false;
}

function MediaDetail({ item, onClose, onSaved, onInstall, onUpload, onRefresh }) {
  const canAttachManifest = item.status !== "已校验" && item.status !== "待校验";
  const [manifest, setManifest] = useState(""),
    [error, setError] = useState(""),
    [busy, setBusy] = useState(false);
  return (
    <Modal
      title="软件包详情"
      helpTopic={item.kind === "plugin" ? "plugins" : "packages"}
      onClose={onClose}
      busy={busy}
      busyLabel="正在校验软件包"
      actions={
        <>
          <Button disabled={busy} onClick={onClose}>关闭</Button>
          {canInstallPlugin(item) && <Button primary onClick={onInstall}>安装到实例</Button>}
          {item.status === "待校验" && <Button primary disabled={busy} onClick={onUpload}>重新上传</Button>}
          {["待校验", "已校验"].includes(item.status) && (
            <Button disabled={busy} onClick={async () => {
              setBusy(true);
              setError("");
              try {
                await post(`/packages/${item.id}/verify`);
                await onSaved();
              } catch (error) {
                setError(error);
                await onRefresh().catch(() => {});
              } finally {
                setBusy(false);
              }
            }}>重新校验</Button>
          )}
          {canAttachManifest && (
            <Button
              primary
              disabled={busy || !manifest.trim()}
              onClick={async () => {
                setBusy(true);
                try {
                  await put(
                    `/packages/${item.id}/manifest`,
                    parseMediaManifest(manifest),
                  );
                  await onSaved();
                } catch (error) {
                  setError(error);
                } finally {
                  setBusy(false);
                }
              }}
            >
              保存并校验清单
            </Button>
          )}
        </>
      }
    >
      <Facts
        rows={[
          ...(item.name && item.name !== item.fileName ? [["软件包名称", item.name]] : []),
          ["文件名", item.fileName],
          ...(item.marketVersion ? [["市场标注版本", item.marketVersion]] : []),
          [item.kind === "plugin" ? "包内版本" : "版本", item.version],
          ...(item.requireVersion ? [["最低 DataEase 版本", item.requireVersion]] : []),
          ...(item.arch ? [["CPU 架构", item.arch]] : []),
          ...(item.dbTypes?.length ? [["适用数据库", item.dbTypes.join("、")]] : []),
          ...(item.minimumUpgradeSource ? [["最低升级来源", item.minimumUpgradeSource]] : []),
          ["SHA-256", item.sha256],
          ["状态", item.status],
        ]}
      />
      {item.validationMessage && (
        <Notice tone={item.status === "已校验" ? "blue" : "amber"}>
          {item.validationMessage}
        </Notice>
      )}
      {canAttachManifest && (
        <Field label={item.kind === "plugin" ? "插件清单（JSON）" : "离线包清单（JSON）"}>
          <textarea
            rows="12"
            value={manifest}
            onChange={(event) => { setManifest(event.target.value); setError(""); }}
            placeholder={item.kind === "plugin" ? "请粘贴插件提供方出具的清单，包含插件版本和兼容的 DataEase 版本。"
              : "请粘贴软件包提供方出具的清单，包含版本、架构、执行入口和文件摘要。"}
          />
        </Field>
      )}
      {item.status === "已校验" && (
        <details>
          <summary>查看校验清单</summary>
          <pre className="live-json">
            {JSON.stringify(
              item.manifest || {
                version: item.version,
                arch: item.arch,
                dbTypes: item.dbTypes,
                purposes: item.purposes,
              },
              null,
              2,
            )}
          </pre>
        </details>
      )}
      <ErrorNotice error={error} />
    </Modal>
  );
}
