import React, { useEffect, useState } from "react";
import { api, post } from "./api";
import { Button, ErrorNotice, Icon, Modal, Notice } from "./components";
import { bytes } from "./PackageDownloads";

// Refresh only the visible page. Never show a previous healthy sample after a failed probe.
function useSample(path, version, interval) {
  const [sample, setSample] = useState({});
  useEffect(() => {
    if (!path) { setSample({}); return; }
    const controller = new AbortController();
    let timer;
    async function read() {
      try {
        const data = await api(path, { signal: controller.signal });
        if (!controller.signal.aborted) setSample({ data });
      } catch (error) {
        if (!controller.signal.aborted) setSample({ error });
      } finally {
        if (!controller.signal.aborted) timer = setTimeout(read, interval);
      }
    }
    read();
    return () => { controller.abort(); clearTimeout(timer); };
  }, [path, version, interval]);
  return sample;
}

function uptime(ms) {
  const minutes = Math.floor(ms / 60000);
  if (!minutes) return "不足 1 分钟";
  if (minutes < 60) return minutes + " 分钟";
  const hours = Math.floor(minutes / 60);
  return hours < 24 ? hours + " 小时 " + minutes % 60 + " 分钟" : Math.floor(hours / 24) + " 天 " + hours % 24 + " 小时";
}

function Meter({ value, total }) {
  if (!(total > 0 && value >= 0)) return null;
  const ratio = Math.min(100, 100 * value / total);
  return <span className={"resource-track" + (ratio >= 90 ? " high" : "")} aria-hidden="true">
    <i style={{ width: ratio + "%" }} />
  </span>;
}

export function CenterBar({ version, onStorage, onLogs }) {
  const { data, error } = useSample("/center/status", version, 15000);
  if (!data) return <section className="center-bar" role="status">
    {error ? "无法读取运维中心状态，请刷新重试。" : "正在读取运维中心状态…"}
  </section>;
  const { disk, memory, warnings, recentErrors, status } = data;
  const warn = warnings.length > 0;
  return <section className="center-bar" aria-label="运维中心状态">
    <div className="center-bar-grid">
      <div className="center-state" title={"运行时长 " + uptime(data.uptimeMs)}>
        <span className={"center-dot" + (warn ? " warn" : "")} />
        <strong>运维中心</strong><span>{status}</span>
        <span className="center-uptime">已运行{uptime(data.uptimeMs)}</span>
      </div>
      <button className="center-reading" onClick={onStorage} title="查看软件包占用和清理空间">
        <span>数据盘已用</span>
        <strong>{disk.totalBytes > 0 ? bytes(disk.totalBytes - disk.availableBytes) + " / " + bytes(disk.totalBytes) : "未知"}</strong>
        <Meter value={disk.totalBytes - disk.availableBytes} total={disk.totalBytes} />
      </button>
      <div className="center-reading">
        <span>{memory.label}</span>
        <strong>{bytes(memory.usedBytes)} / {bytes(memory.totalBytes)}</strong>
        <Meter value={memory.usedBytes} total={memory.totalBytes} />
      </div>
      <button className={"center-errors" + (recentErrors > 0 ? " has-errors" : "")}
        onClick={() => onLogs(recentErrors > 0)} title={recentErrors > 0 ? "查看错误日志" : "查看平台运行日志"}>
        近 1 小时错误 <strong>{recentErrors ?? "—"}</strong><Icon name="arrow" size={14} />
      </button>
    </div>
    {warn && <div className="center-warning" role="status"><Icon name="warning" size={15} />
      <span>{warnings.join("、")}</span>
      <button className="link" onClick={disk.warning ? onStorage : () => onLogs(false)}>
        {disk.warning ? "查看空间" : "运行日志"}
      </button>
    </div>}
  </section>;
}

export function usePackageStorage(active, state, version) {
  const changes = active ? [...state.packages, ...state.plugins, ...state.downloads].map(i => [i.id,i.revision,i.status]) : [];
  return useSample(active ? "/packages/storage" : null, JSON.stringify([version,changes]), 30000);
}

export function PackageSummary({ sample, state }) {
  const { data, error } = sample;
  const disk = data?.disk;
  const size = value => error ? "读取失败" : !data ? "—" : bytes(value);
  const verified = state.packages.filter(i => i.status === "已校验").length;
  const attention = state.plugins.filter(i => i.status !== "已校验").length;
  const unfinished = state.downloads.filter(i => !["completed","cancelled"].includes(i.state)).length;
  return <div className="module-summary storage-summary">
    {[
      ["数据盘可用", size(disk?.availableBytes), disk?.totalBytes > 0 ? "总容量 " + bytes(disk.totalBytes) : disk?.warning, disk?.warning],
      ["离线包", size(data?.packages), state.packages.length + " 个 · 已校验 " + verified + " 个"],
      ["插件包", size(data?.plugins), state.plugins.length + " 个" + (attention ? " · 待处理 " + attention + " 个" : "")],
      ["传输临时文件", size(data?.downloads), data?.unclaimedBytes > 0
        ? "另有 " + bytes(data.unclaimedBytes) + " 未登记，请核对"
        : unfinished ? unfinished + " 个下载未完成" : "上传和下载临时占用"],
    ].map(([label, value, detail, warn]) => <div key={label} className="module-summary-item storage-cell">
      <span>{label}</span><strong className={warn ? "storage-warn" : ""} title={warn}>{value}</strong>
      <small>{detail}</small>
    </div>)}
  </div>;
}

export function CleanupDialog({ onClose, onDone, onRefresh }) {
  const [data, setData] = useState(null), [error, setError] = useState(null);
  const [chosen, setChosen] = useState([]), [confirm, setConfirm] = useState(false), [busy, setBusy] = useState(false);
  const [attempt, setAttempt] = useState(0);
  useEffect(() => {
    const controller = new AbortController();
    api("/packages/storage", { signal: controller.signal })
      .then(value => { if (!controller.signal.aborted) setData(value); })
      .catch(failure => { if (!controller.signal.aborted) setError(failure); });
    return () => controller.abort();
  }, [attempt]);
  const available = data?.items.filter(item => !item.reason) ?? [];
  const protectedItems = data?.items.filter(item => item.reason) ?? [];
  const selected = available.filter(item => chosen.includes(item.id));
  const total = selected.reduce((sum, item) => sum + item.bytes, 0);
  const clean = async () => {
    if (busy || !selected.length) return;
    setBusy(true);
    try {
      const result = await post("/packages/cleanup", selected.map(({ id, sha256, revision }) => ({ id, sha256, revision })));
      onDone(result.removed);
    } catch (failure) {
      setConfirm(false); setError(failure); setChosen([]); setData(null); onRefresh();
    } finally { setBusy(false); }
  };
  return <Modal title={confirm ? "确认清理软件包" : "清理空间"} helpTopic="packages" className="cleanup-dialog"
    onClose={onClose} busy={busy} busyLabel="正在清理" actions={<>
      <Button disabled={busy} onClick={confirm ? () => setConfirm(false) : onClose}>{confirm ? "返回" : "取消"}</Button>
      {error ? <Button primary onClick={() => { setError(null); setAttempt(v => v + 1); }}>重新读取</Button> :
        <Button primary disabled={busy || !selected.length} onClick={confirm ? clean : () => setConfirm(true)}>
          {confirm ? "确认清理" : "清理所选"}{selected.length ? "（" + selected.length + "）" : ""}
        </Button>}
    </>}>
    <ErrorNotice error={error} />
    {!data && !error && <div className="cleanup-loading" role="status"><span className="task-spinner" />正在核对文件和引用…</div>}
    {data && <>
      {confirm ? <Notice tone="amber">将永久删除下列软件包及其解压文件。保留现有实例、备份和下载记录。</Notice> :
        <p className="cleanup-intro">仅可清理未被引用的软件包。大小包含原包和解压文件。</p>}
      <div className="cleanup-head">
        {!confirm && available.length > 0 ? <label><input type="checkbox" checked={selected.length === available.length}
          onChange={e => setChosen(e.target.checked ? available.map(i => i.id) : [])} />全选可清理项</label>
          : <strong>{confirm ? "已选 " + selected.length + " 个" : "暂无可清理的软件包"}</strong>}
        <span>所选文件 <strong>{bytes(total)}</strong></span>
      </div>
      {(confirm ? selected : available).map(item => <label key={item.id} className="cleanup-item">
        {!confirm && <input type="checkbox" checked={chosen.includes(item.id)}
          onChange={e => setChosen(e.target.checked ? [...chosen,item.id] : chosen.filter(id => id !== item.id))} />}
        <span>{item.fileName}</span><small>{item.kind === "plugin" ? "插件包" : "离线包"}</small><strong>{bytes(item.bytes)}</strong>
      </label>)}
      {!confirm && protectedItems.length > 0 && <details className="cleanup-protected" open={!available.length}>
        <summary>保留的文件（{protectedItems.length}）</summary>
        {protectedItems.map(item => <div className="cleanup-item" key={item.id}>
          <span>{item.fileName}</span><small>{item.reason}</small>
        </div>)}
      </details>}
    </>}
  </Modal>;
}
