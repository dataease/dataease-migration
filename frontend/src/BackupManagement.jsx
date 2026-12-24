import React, { useEffect, useId, useRef, useState } from "react";
import { Button, ErrorNotice, Field, Modal, Notice, OperationFooter, Select, tone } from "./components";
import { post } from "./api";
import { bytes } from "./PackageDownloads";
import { backupCopyLabel, backupOrigin, backupPurpose, backupProtection, backupStatusLabel, date, restoreOptions } from "./backupProtection";
import { ListFooter, TableRegion } from "./ModuleLayout";
import { Badge, Empty } from "./ui";
import "./backup-management.css";

export const sizeLabel = (items) => items.every((item) => Number.isFinite(item.sizeBytes))
  ? bytes(items.reduce((sum, item) => sum + item.sizeBytes, 0)) : "大小未知";

export function BackupCleanup({ items, state, onClose, onRemoved }) {
  const tasks = new Map(state.tasks.map((task) => [task.id, task]));
  const selectedIds = new Set(items.map((item) => item.id));
  const remaining = state.backups.filter((item) => !selectedIds.has(item.id));
  const losingCoverage = state.instances.filter((instance) =>
    backupProtection(instance, state.backups).protected && !backupProtection(instance, remaining).protected);
  const [password, setPassword] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState(null);
  const submitting = useRef(false);
  const form = useId();
  const submit = async (event) => {
    event.preventDefault();
    if (submitting.current || !password) return;
    submitting.current = true;
    setBusy(true);
    setError(null);
    try {
      const result = await post("/backups/cleanup", {
        password,
        items: items.map(({ id, cleanupRevision }) => ({ id, revision: cleanupRevision })),
      });
      onRemoved(result);
    } catch (failure) {
      setError(failure);
    } finally {
      setPassword("");
      setBusy(false);
      submitting.current = false;
    }
  };
  return (
    <Modal title="删除备份" wide={false} onClose={onClose} busy={busy}
      footer={<OperationFooter busyLabel={busy && "正在删除备份"}>
        <Button disabled={busy} onClick={onClose}>取消</Button>
        <Button className="button cleanup-confirm" form={form} type="submit" disabled={!password || busy}>确认删除</Button>
      </OperationFooter>}>
      <Notice tone="amber">将永久删除 {items.length} 份备份（{sizeLabel(items)}）。保留实例、任务记录和已导出的副本。
        {losingCoverage.length > 0 && <div>删除后，{losingCoverage.map((i) => i.name).join("、")} 将没有已校验的停服整体备份。</div>}
      </Notice>
      <ul className="backup-delete-list">
        {items.map((item) => <li key={item.id}>
          <strong>{[item.name, backupOrigin(item, state.instances).group,
            backupCopyLabel(item) || backupPurpose(item, tasks.get(item.taskId))].filter(Boolean).join(" · ")}</strong>
          <span>{item.id.slice(0, 11)} · {item.version} · {date(item.recoveryPoint || item.createdAt)} · {sizeLabel([item])}</span>
        </li>)}
      </ul>
      <form id={form} onSubmit={submit}>
        <Field label="运维中心 admin 密码" type="password" autoComplete="current-password"
          value={password} onChange={(event) => setPassword(event.target.value)} />
      </form>
      <ErrorNotice error={error} />
    </Modal>
  );
}

export function BackupRecords({ state, backups, query, filter, toolbar, onDetails, onRestore, onDelete }) {
  const [group, setGroup] = useState("全部备份");
  const [selection, setSelection] = useState(new Map());
  useEffect(() => { setSelection(new Map()); }, [group, query, filter]);
  const tasks = new Map(state.tasks.map((t) => [t.id, t]));
  const records = backups.map((backup) => ({
    backup,
    origin: backupOrigin(backup, state.instances),
    purpose: backupPurpose(backup, tasks.get(backup.taskId)),
  })).filter((r) => group === "全部备份" || group === r.origin.group || (group === "保护备份" && r.purpose));
  const shown = records.map((r) => r.backup);
  const eligible = shown.filter((b) => !b.cleanupBlocked);
  const picked = (b) => !b.cleanupBlocked && selection.get(b.id) === b.cleanupRevision && selection.has(b.id);
  const selected = eligible.filter(picked);
  const toggle = (b) => {
    const next = new Map(selection);
    if (picked(b)) next.delete(b.id);
    else next.set(b.id, b.cleanupRevision);
    setSelection(next);
  };
  const all = eligible.length > 0 && selected.length === eligible.length;
  const actions = (
    <>
      <Select aria-label="备份归属" value={group} onChange={(event) => setGroup(event.target.value)}>
        {["全部备份", "当前部署", "历史部署", "导入备份", "保护备份"].map((value) =>
          <option key={value} value={value}>{value}</option>)}
      </Select>
      <Button disabled={!selected.length} icon="trash" onClick={() => onDelete(selected)}>
        {selected.length ? `删除所选（${selected.length}）` : "批量清理"}
      </Button>
    </>
  );
  return (
    <>
      {toolbar("名称、编号或 IP", [
        "全部",
        "整体备份",
        "数据备份",
        "资源备份",
        "已校验",
        ...["待复核", "版本不一致", "不可访问", "已损坏", "校验失败"].filter(
          status => filter === status || state.backups.some(backup => backup.status === status)
        ),
      ], (value) => value === "全部" ? "范围 / 状态" : backupStatusLabel(value), actions, "backup-toolbar")}
      <TableRegion label="备份记录">
        <table className="backup-records">
          <thead>
            <tr>
              <th><label className="backup-choice">
                <input type="checkbox" aria-label="全选筛选结果中可删除的备份" checked={all} disabled={!eligible.length}
                  ref={(input) => { if (input) input.indeterminate = !all && selected.length > 0; }}
                  onChange={() => setSelection(all ? new Map() : new Map(eligible.map(b => [b.id, b.cleanupRevision])))} />
                备份名称
              </label></th>
              <th>来源实例</th>
              <th>范围 / 版本</th>
              <th>校验 / 存放位置</th>
              <th>备份时间</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            {records.map(({ backup, origin, purpose }) => {
              const options = restoreOptions(backup, state.instances, state.packages);
              return (
                <tr key={backup.id}>
                  <td>
                    <label className="backup-choice" title={backup.cleanupBlocked || undefined}>
                      <input type="checkbox" disabled={!!backup.cleanupBlocked} checked={picked(backup)}
                        aria-label={`选择 ${backup.name} ${backup.id}`} onChange={() => toggle(backup)} />
                      <span>{backup.name}<small title={backup.id}>{backup.id.slice(0, 11)} · {sizeLabel([backup])}</small></span>
                    </label>
                  </td>
                  <td>
                    {backup.instanceName || "来源未记录"}
                    <small title={origin.detail}>{[origin.group, backup.instanceSnapshot?.host].filter(Boolean).join(" · ")}</small>
                  </td>
                  <td>
                    {backup.scope} · {backup.version}
                    <small>{[backup.dbType, options.label].filter(Boolean).join(" · ")}</small>
                  </td>
                  <td>
                    <Badge tone={tone(backup.status)}>
                      {backupStatusLabel(backup.status)}
                    </Badge>
                    <small>
                      {backup.offsite === true
                        ? "异机保存"
                        : backup.offsite === false
                          ? "同机保存"
                          : "是否异机待核对"}
                    </small>
                  </td>
                  <td>
                    {date(backup.recoveryPoint || backup.createdAt)}
                    <small>{[backupCopyLabel(backup), backup.restoredProtection || backup.lastRestoreKind === "rollback" ? "已用于回退"
                      : backup.lastRestoredAt ? "已还原" : purpose || (backup.restoreResourceCopy ? "恢复前副本" : backup.beforeRestore ? "还原前" : backup.beforeMigration ? "迁移前" : ""),
                      backup.lastDrillAt && "演练通过"].filter(Boolean).join(" · ")}</small>
                  </td>
                  <td>
                    <div className="table-actions">
                      <button className="link" onClick={() => onDetails(backup.id)}>详情</button>
                      {options.available && <button className="link" onClick={() => onRestore(backup)}>还原</button>}
                      <button type="button" className="link cleanup-delete"
                        disabled={!!backup.cleanupBlocked} title={backup.cleanupBlocked || "删除备份"}
                        onClick={() => onDelete([backup])}>{backup.cleanupBlocked ? "暂不可删" : "删除"}</button>
                    </div>
                  </td>
                </tr>
              );
            })}
          </tbody>
        </table>
        {!shown.length && <Empty text={state.backups.length ? "没有符合条件的备份" : "暂无备份记录"} />}
      </TableRegion>
      <ListFooter count={shown.length}>
        {selected.length ? `已选 ${selected.length} 份 · ${sizeLabel(selected)}` : `合计 ${sizeLabel(shown)}`}
      </ListFooter>
    </>
  );
}
