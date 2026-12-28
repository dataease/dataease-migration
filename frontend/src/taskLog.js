const marker = /^── (开始|完成|失败|状态待确认) · .+ ──$/;
const checkMarker = /^检查(通过|阻断|关注) · /;
const checkStatus = { "通过": "passed", "阻断": "blocked", "关注": "warning" };
const boundaryLabel = { passed: "完成", completed: "完成", failed: "失败", unknown: "状态待确认", interrupted: "状态待确认" };
const healthStage = "检查应用、数据库与资源";
const acceptanceStages = new Set(["自动核验验收条件", "核验应用、数据库与自动任务", "切换前复核运行条件"]);

// Cursors and stage anchors are absolute. Drop lines trimmed by the server
// even when the requested cursor is still inside the retained window.
export function mergeTaskDetail(previous, next) {
  if (!previous || next.logFrom === next.logOffset || next.id !== previous.id) return next;
  const kept = previous.logs.slice(next.logOffset - previous.logOffset);
  return { ...next, logs: kept.concat(next.logs) };
}

export function stageTitle(stage) {
  return stage.title || stage.name || "";
}

// Keep stage clicks at the start. The failure shortcut goes straight to the
// first blocked check or the end marker, before any recovery stages.
export function failureAnchor(rows, start) {
  if (!start) return null;
  const from = rows.findIndex(row => row.key === start);
  if (from < 0) return null;
  for (let i = from + 1; i < rows.length; i++) {
    const row = rows[i];
    if (row.checkStatus === "blocked" || row.kind === "失败" || row.kind === "状态待确认") return row.key;
    if (row.kind) break;
  }
  return null;
}

// Older tasks record both the deadline and the full probe trace in the
// diagnostic. Only shorten this exact known message, never guess a port.
export function failureSummary(task) {
  const diagnostic = task.failureDiagnostic;
  const reason = diagnostic?.reason || task.failureReason || task.error;
  const advice = diagnostic?.advice;
  if (diagnostic?.step === "核对 APISIX 网关" && reason && !reason.includes("APISIX")) {
    return { reason: "APISIX 网关" + (reason.startsWith("容器") ? "" : "，") + reason, advice };
  }
  const migrationStartup = task.kind === "migrate" &&
    ["在同一主机准备独立 V3", "隔离启动目标环境", "启动目标环境并暂停自动任务"].includes(task.failureStage);
  const app = migrationStartup ? "V3" : "DataEase";
  if (diagnostic?.step === "应用启动与调度核验") {
    if (/^等待应用调度核验超时（\d+ 秒）。无法连接容器内的应用端口。$/.test(reason)) {
      const port = diagnostic.check?.match(/容器内端口 (\d+)/)?.[1];
      return {
        reason: app + " 启动超时，无法连接容器内的" + (port ? " " + port + " 端口。" : "应用端口。"),
        advice: "查看 " + app + " 启动日志，检查数据库连接和可用内存。",
      };
    }
    if (migrationStartup && reason?.startsWith("应用启动超时"))
      return { reason: reason.replace("应用启动超时", "V3 启动超时"), advice };
  }
  if (reason === "介质文件不存在或记录路径不匹配" && task.failureStage === "在同一主机准备独立 V3")
    return { reason: "运维中心无法在登记位置读取 V3 离线包。", advice: "检查离线包是否存在，文件缺失时重新上传。" };
  if (reason === "备份文件不可访问，请检查运维中心备份卷的挂载、文件和读取权限，再重新校验。")
    return { reason: "运维中心无法读取备份文件。", advice: "检查备份卷是否已挂载、文件是否可读，再到「备份与还原」重新校验。" };
  return { reason, advice };
}

export function portReturnLabel(task) {
  if (task.sourceAlreadyRestored) return "完成端口交还";
  if (task.temporaryPortSaved) return task.restartSource ? "继续恢复 V2" : "完成端口交还";
  return task.restartSource ? "交还端口并恢复 V2" : "交还 V2 端口";
}

// Keep the original failure in the log, but only suggest the action still relevant now.
export function upgradeRecoverySummary(task, version = "升级前版本") {
  if (task.upgradeBackupRestored === false) return "版本未切换，已启动原服务，未还原备份。自动任务保持暂停。";
  if (task.upgradeBackupRestored || task.v2ComponentUpgrade) return `已回退到${version}，数据已恢复，自动任务保持暂停。`;
  return "原版本已恢复，自动任务保持暂停。";
}

export function recoveryGuide(task, { backup, canRecover, recoveryProgress, target }) {
  if (task.state === "reconciliation_required") {
    const reconciliation = task.reconciliation;
    if (reconciliation?.status === "blocked" && reconciliation.diagnostic)
      return { summary: task.error || reconciliation.diagnostic.reason, action: reconciliation.diagnostic.advice };
    if (task.kind === "automation") return {
      summary: "自动任务授权结果待核实，任务可能仍在运行。",
      action: "确认原控制请求已结束，点击「核查执行状态」。无需停服。",
    };
    if (task.registrationOnly) return {
      summary: "部署前检查中断，尚未写入目标。",
      action: "确认原命令已结束，点击「核查执行状态」恢复原登记。无需停服。",
    };
    if (task.checkMigrationServices) return {
      summary: "V2 恢复结果待确认，两端仍锁定。",
      action: "确认没有遗留命令或 SQL 后，点击「核查执行状态」。已恢复原状的服务无需停服。",
    };
    if (task.checkMigrationLauncher) return {
      summary: "同机迁移中断，需核对 dectl 和开机自启。",
      action: "停止两端应用和配套服务，暂停自启，保持 MySQL 现状。确认原命令结束后点击「核查执行状态」。",
    };
    if (task.checkReturnedPort) return {
      summary: task.temporaryPortSaved ? "V3 已退回临时端口，V2 恢复结果待确认。" : "端口切换中断，需要核对 V2 和 V3 的实际状态。",
      action: "确认原命令已结束，点击「核查执行状态」。无需停止已恢复的 V2。",
    };
    if (task.beforeTargetClaim) return {
      summary: "部署准备中断，尚未确认目标目录归属。",
      action: task.sameHostMigration
        ? "确认原命令已结束、V2 应用已停止且 MySQL 仍在运行，点击「核查执行状态」检查 V3 目录和容器。"
        : "确认原命令已结束，点击「核查执行状态」检查目标目录和容器。无需停止其他实例。",
    };
    if (task.additionalInstall) return {
      summary: "同机另装中断，原实例无需停服。",
      action: "确认本次安装进程已结束、新实例已停止，点击「核查执行状态」。",
    };
    if (task.sourceOnlyRecovery) return {
      summary: "V3 尚未部署，仅需核查源 V2。",
      action: "确认 V2 应用已停止且无遗留进程或 SQL，保留 MySQL 运行，再点击「核查执行状态」。",
    };
    if (task.onlineBackupInterrupted) return {
      summary: "在线备份中断，实例仍锁定。",
      action: "确认没有遗留的备份进程或 SQL 后，点击「核查执行状态」。无需停服。",
    };
    if (task.kind === "uninstall") {
      const failure = task.uncertaintyReason === "service_restart" ? null : task.failureDiagnostic;
      return {
        summary: failure?.reason || "卸载中断，实例仍锁定。",
        action: [failure?.advice, "确认卸载和归档进程均已结束后，点击「核查执行状态」。"].filter(Boolean).join(" "),
      };
    }
    if (task.resumeOnly) return {
      summary: "网关回退核验中断，实例仍锁定。",
      action: "停止应用及配套服务，保留 MySQL 运行。核查执行状态后从原任务继续核验，无需再次还原。",
    };
    if (task.v2ComponentUpgrade && task.dataChanged) return {
      summary: "V2 组件升级或回退中断，实例仍锁定。",
      action: "停止应用及配套服务，保持 MySQL 和数据目录现状。确认遗留进程和 SQL 已结束后核查，再从原任务继续回退升级。",
    };
    const interrupted = task.interruptedStage || task.currentStage;
    const upgrade = task.kind === "upgrade";
    return {
      summary: task.upgradeRollbackError ? "升级失败，自动回退中断。"
        : interrupted ? `「${interrupted}」中断，实例仍锁定。` : "执行状态待核查，实例仍锁定。",
      action: upgrade
        ? "停止应用及配套服务，保持 MySQL 可连接。确认没有遗留进程或 SQL 后，点击「核查执行状态」。"
        : "确认相关应用已停止、没有遗留进程或 SQL 后，点击「核查执行状态」。",
    };
  }
  if (task.canVerifyPluginRuntime) return {
    summary: "插件安装未提交，尚未确认原服务状态。",
    action: "确认应用正在运行后，点击「重新核验运行状态」。核验不会安装插件或恢复自动任务。",
  };
  if (task.kind === "plugin" && task.runtimeCheckTaskId) return { summary: "插件安装未提交，原服务已通过核验。" };
  if (task.portReturned) return { summary: task.migrationImpact || task.error };
  if (task.portReturnBlocked) return {
    summary: task.portReturnBlocked,
    action: task.recheckBackupId ? "停止 V3 应用及配套服务，确认没有遗留进程后，点击「重新核查端口」。"
      : task.portReturnWaiting ? undefined
      : "先保留新增数据，核对两端服务、实际端口和 dectl 指向。如需恢复，请用对应版本的停写整体备份在空机重建。",
  };
  if (task.portReturnPending && task.canReturnPort) return {
    summary: task.reconciliation?.status === "resolved" ? task.error : "端口交还未完成。",
    action: task.sourceAlreadyRestored ? "保持 V3 停止，点击「完成端口交还」。无需重启 V2。"
      : task.temporaryPortSaved ? `确认 V3 已停写，点击「${portReturnLabel(task)}」。` : "先交还 V2 业务端口，再还原 V3 目标保护备份。",
  };
  if (task.requiresPortReturn && task.state === "failed") return {
    summary: "V2 业务端口尚未交还。", action: "请先在原任务完成端口交还，再还原 V3 目标保护备份。",
  };
  if (task.canReturnPort) return {
    summary: "V3 仍使用 V2 的业务端口。",
    action: "需要恢复原入口时，请先停止向 V3 写入并保留新增数据，再交还端口。",
  };
  if (task.targetUnchanged && task.reconciliation?.status === "resolved")
    return { summary: task.error, action: task.canStartSource ? "如需恢复业务，点击「启动原 V2」。" : undefined };
  if (recoveryProgress) return { summary: recoveryProgress };
  if (canRecover && task.kind === "migrate" && task.reconciliation?.status === "resolved"
      && task.reconciliation.applicationChecks?.some(item => item.instanceId === task.targetId && item.migrationDatabaseStopped === true)) {
    return {
      summary: "现场核查时，V3 的 MySQL 已停止。",
      action: "如需回退，保持两端应用停止，仅启动 V3 的 MySQL，再点击「还原目标保护备份」。",
    };
  }
  if (task.kind === "install" && task.installRollbackError) {
    return {
      summary: "安装回退未完成。" + task.installRollbackError,
      action: "先核对本次安装的容器和目录，处理回退错误后再试。",
    };
  }
  if (task.kind === "install" && task.installRolledBack) {
    return {
      summary: task.externalDatabaseRetained
        ? "已回退 DataEase 安装，外部数据库未回滚。"
        : task.pendingTargetRemoved
          ? "已回退同机另装并撤销临时登记，原实例保留。"
          : "已回退本次 DataEase 安装，安装目录已归档。",
      action: [failureSummary(task).advice, task.externalDatabaseRetained && "重试前请核对外部数据库。"]
        .filter(Boolean).join(""),
    };
  }
  if (task.kind !== "upgrade") return null;
  const version = backup?.version ? ` ${backup.version}` : "升级前版本";
  if (task.upgradeRecovered) return { summary: upgradeRecoverySummary(task, version) };
  if (task.rollbackBlockReason) return { summary: "回退条件尚未满足，请先处理上方提示。" };
  if (task.resumeOnly && task.state === "failed" && task.currentTarget !== false && target?.recoveryRequired)
    return { summary: "网关回退仍需核验，不要重新还原。",
      action: task.canResumeRollback ? "点击「继续回退升级」，核验已恢复的应用和网关。"
        : "请核对原任务、实例登记、备份和两版离线包。" };
  if (task.v2ComponentUpgrade && task.state === "failed" && task.dataChanged && target?.recoveryRequired && task.currentTarget !== false)
    return { summary: "V2 升级未完成，需同时恢复应用和 MySQL。",
      action: task.canResumeV2Rollback ? "排除故障后，点击「继续回退升级」。"
        : !backup ? "未找到升级前的整体备份，请检查备份记录和存储卷。"
        : backup.status !== "已校验" ? "请检查备份文件，在「备份记录」重新校验升级前的整体备份后再回退。"
        : "请核对两版离线包、实例登记和任务占用情况，排除问题后再回退。" };
  if (canRecover) return {
    summary: "目标已变更，尚未恢复。",
    action: `点击「还原目标保护备份」，用升级前的备份恢复到${version}。`,
  };
  if (task.dataChanged && task.currentTarget !== false && target?.recoveryRequired && backup && backup.status !== "已校验") {
    if (backup.status === "版本不一致") return {
      summary: "保护备份中的应用版本与数据库升级记录不符，无法回退。",
      action: "请保留现场，核对升级前的其他整体备份。",
    };
    return { summary: `保护备份${backup.status}，暂不能回退。`,
      action: "打开保护备份，先重新校验。" };
  }
  if (task.reconciliation?.status === "resolved" && !task.dataChanged && target?.status === "已停止")
    return { summary: "核查完成，应用已停止，升级尚未写入。", action: "先在实例管理中启动应用，再重新升级。" };
  return null;
}

export function migrationImpact(task) {
  const impact = task.migrationImpact
    ?.replace("已恢复迁移前运行的 V2 服务。", "V2 服务已恢复。")
    .replace("已迁入数据和资源，迁移未完成，未自动回退。", "V3 已写入数据和资源，未回退。");
  if (impact === "尚未向 V3 复制 V2 数据和资源。V2 服务已恢复。" || impact === "尚未向 V3 复制数据和资源。V2 服务已恢复。")
    return "V2 服务已恢复，数据和资源尚未复制到 V3。";
  if (impact && failedMigrationCheck(task) && task.sameHostMigration && task.portPhase === "temporary")
    return "V3 已退回临时端口。" + impact;
  return impact;
}

// The marker and the full diagnostic share a single saved log entry.
// Collapse only its details; retain the original timestamp and text.
export function logFailurePreview(row) {
  if (row.kind !== "失败" && row.kind !== "状态待确认") return null;
  const split = row.text.indexOf("\n");
  if (split < 0 || row.text.length - split < 70) return null;
  const detail = row.text.slice(split + 1);
  const probe = detail.match(/第 (\d+) 次核验，已等待 (\d+) 秒/);
  const port = detail.match(/容器内端口 (\d+)/)?.[1];
  const summary = probe && detail.includes("超时") && detail.includes("无法连接容器内")
    ? "连接超时 · 等待 " + probe[2] + " 秒 · 检查 " + probe[1] + " 次" + (port ? " · 容器内端口 " + port : "")
    : detail.split(" 检查项 · ")[0].split("。").filter(Boolean).slice(0, 2).join("。");
  if (!summary || summary.length + 6 >= detail.length) return null;
  return { marker: row.text.slice(0, split), summary, detail };
}

export function failedMigrationCheck(task) {
  return task.kind === "migrate" && task.state === "failed"
    && acceptanceStages.has(task.failureStage || task.currentStage);
}

// Historical diagnostics also contain instructions for pending tasks. Keep the raw log intact.
export function checkSummary(message) {
  return typeof message === "string" ? message.replace(/(?:，(?:请|再)|后再?)重新核验。/g, "。") : message;
}

export function taskFailureText(task, message) {
  if (!failedMigrationCheck(task) || typeof message !== "string") return message;
  const stopped = "V2 应用迁移前已停止，未自动启动。";
  const text = checkSummary(message);
  return task.migrationImpact?.endsWith(stopped)
    ? text.replace(/(?:已恢复迁移前运行的 V2 服务|V2 服务已恢复)。$/, stopped) : text;
}

// Do not report a prior acceptance check as the cause of a later switch failure.
export function blockedAcceptance(task) {
  if (!["failed", "pending_acceptance"].includes(task.state) || task.acceptance?.automatedPassed) return [];
  const stage = task.stages?.find(row => stageTitle(row) === (task.failureStage || task.currentStage));
  if (!stage || !acceptanceStages.has(stageTitle(stage)) || stage.status !== "failed") return [];
  const checks = task.acceptance?.checks || [];
  if (Date.parse(task.acceptance?.checkedAt) < Date.parse(stage.startedAt)) return [];
  const reasons = checks.filter(check => check.status === "blocked").map(check => {
    const text = check.detail || check.message || check.title;
    if (text === "企业版服务 api 未运行。") return "截图服务（api）未运行。";
    if (text === "当前网络或端口已偏离隔离配置，禁止完成验收") return "旧版任务的网络或端口与预期不一致。";
    return task.kind === "migrate" && check.title && !text.includes(check.title)
      ? `${check.title} · ${text}` : text;
  }).filter(Boolean);
  return [...new Set(reasons)];
}

function addSavedChecks(task, stages, rows, anchors) {
  const isHealthCheck = task.kind === "check";
  const isCheckStage = (stage) => isHealthCheck ? stageTitle(stage) === healthStage : acceptanceStages.has(stageTitle(stage));
  const liveStage = stages.findIndex((stage) => isCheckStage(stage) && stageTitle(stage) === task.currentStage);
  const live = liveStage >= 0 && task.liveChecks?.length > 0;
  const report = isHealthCheck ? task.report : task.acceptance;
  const checks = live ? task.liveChecks : report?.checks;
  if (!checks?.length) return;
  let index = live ? liveStage : -1;
  if (!live) {
    const checkedAt = Date.parse(report.checkedAt);
    let mostRecent = -Infinity;
    stages.forEach((stage, candidate) => {
      const started = Date.parse(stage.startedAt);
      if (!isCheckStage(stage) || !Number.isFinite(started)
          || (Number.isFinite(checkedAt) ? started > checkedAt : stage.status === "running")
          || started < mostRecent) return;
      index = candidate;
      mostRecent = started;
    });
  }
  const stage = stages[index];
  if (stage?.checkResultsInLog) return;
  const savedRows = checks.map((check, position) => {
    const label = ["passed", "通过", "正常"].includes(check.status) ? "通过"
      : ["warning", "注意", "关注"].includes(check.status) ? "关注" : "阻断";
    const detail = check.detail || check.message;
    const hint = check.remediation?.hint;
    return {
      key: `saved-check-${position}`,
      checkStatus: checkStatus[label],
      text: [`检查${label} · ${[check.title || check.name, detail].filter(Boolean).join(" · ")}`,
        hint && hint !== detail ? hint : null].filter(Boolean).join("\n"),
    };
  });
  const start = rows.findIndex((row) => row.key === anchors.get(index));
  if (start >= 0) {
    const end = rows.findIndex((row, position) => position > start && row.kind);
    rows.splice(end < 0 ? rows.length : end, 0, ...savedRows);
  } else {
    const key = "saved-check-start";
    const title = stage ? stageTitle(stage) : isHealthCheck ? "健康检查结果" : "已记录的核验结果";
    rows.push({ key, kind: "开始", text: `── ${title} ──` }, ...savedRows);
    if (stage) anchors.set(index, key);
  }
}

// Use the task header's local clock. Keep the original UTC instant for matching server logs.
const taskClock = new Intl.DateTimeFormat("zh-CN", {
  year: "numeric", month: "2-digit", day: "2-digit",
  hour: "2-digit", minute: "2-digit", second: "2-digit", hourCycle: "h23",
});

export function taskLogView(task, stages) {
  const entries = Array.isArray(task.logs) ? task.logs : task.logs ? String(task.logs).split("\n") : [];
  const offset = Number.isInteger(task.logOffset) ? task.logOffset : 0;
  const lines = entries.map((entry) => {
    const raw = typeof entry === "string" ? entry : entry?.message || JSON.stringify(entry) || "";
    const parsed = raw.match(/^\[([^\]]+)\] ([\s\S]*)$/);
    const message = parsed?.[2] || raw;
    const kind = message.split("\n", 1)[0].match(marker)?.[1];
    const outcome = message.match(checkMarker)?.[1];
    const time = Date.parse(parsed?.[1]);
    const timestamp = parsed && Number.isFinite(time) && /^\d{4}-\d{2}-\d{2}T.*Z$/.test(parsed[1]) ? parsed[1] : undefined;
    const text = timestamp ? `[${taskClock.format(time)}] ${message}` : raw;
    return { text, message, time, timestamp, kind, checkStatus: checkStatus[outcome] };
  });
  const legacyStarts = stages.map((stage) => {
    if (Number.isInteger(stage.logStart) || !stage.startedAt) return -1;
    const start = Date.parse(stage.startedAt);
    return lines.findIndex((line) => line.message === stageTitle(stage) && line.time >= start);
  });
  const before = new Map();
  const anchors = new Map();
  const add = (position, row) => {
    if (!before.has(position)) before.set(position, []);
    before.get(position).push(row);
  };
  stages.forEach((stage, index) => {
    if (Number.isInteger(stage.logStart)) {
      if (stage.logStart >= offset && stage.logStart - offset < lines.length) {
        anchors.set(index, `log-${stage.logStart}`);
      }
      return;
    }
    // Older tasks logged the title alone. Update their presentation using the recorded stage times.
    const start = legacyStarts[index];
    if (start < 0) return;
    const key = `log-${offset + start}`;
    anchors.set(index, key);
    lines[start].text = lines[start].text.replace(stageTitle(stage), `── 开始 · ${stageTitle(stage)} ──`);
    lines[start].kind = "开始";
    const endLabel = boundaryLabel[stage.status];
    if (!endLabel || !stage.endedAt) return;
    const endedAt = Date.parse(stage.endedAt);
    const afterEnd = lines.findIndex((line, position) => position > start && line.time > endedAt);
    const nextStart = Math.min(lines.length, ...legacyStarts.filter((position) => position > start));
    const position = Math.min(nextStart, afterEnd < 0 ? lines.length : afterEnd);
    add(position, { key: `legacy-end-${index}`, kind: endLabel, text: `── ${endLabel} · ${stageTitle(stage)} ──` });
  });
  const rows = lines.flatMap((line, index) => [
    ...(before.get(index) || []),
    { key: `log-${offset + index}`, kind: line.kind, checkStatus: line.checkStatus, text: line.text, timestamp: line.timestamp },
  ]);
  rows.push(...(before.get(lines.length) || []));
  addSavedChecks(task, stages, rows, anchors);
  if (failedMigrationCheck(task)) {
    for (const row of rows) row.text = taskFailureText(task, row.text);
  }
  return { rows, anchors };
}
