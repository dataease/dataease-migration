import React, { useEffect, useRef, useState } from "react";
import { Badge } from "./ui";
import { Button, Icon, Modal, Notice, OperationFooter, Select } from "./components";
import { TableRegion } from "./ModuleLayout";
import { api } from "./api";
import "./platform-logs.css";

const levelTones = { INFO: "blue", WARN: "amber", ERROR: "red" };
const timeFormat = new Intl.DateTimeFormat("zh-CN", {
  year: "numeric", month: "2-digit", day: "2-digit",
  hour: "2-digit", minute: "2-digit", second: "2-digit", hourCycle: "h23",
});

export default function PlatformLogDialog({ onClose, reference = "" }) {
  const [draft, setDraft] = useState(reference);
  const [request, setRequest] = useState({ level: "", query: reference, cursors: [null] });
  const [result, setResult] = useState(null);
  const list = useRef(null);
  const current = result?.request === request ? result : null;
  const page = request.cursors.length;
  const queryChanged = draft.trim() !== request.query;

  useEffect(() => {
    const abort = new AbortController();
    const params = new URLSearchParams({ level: request.level, query: request.query });
    const before = request.cursors.at(-1);
    if (before !== null) params.set("before", before);
    const region = list.current?.firstElementChild;
    if (region) region.scrollTop = 0;
    api(`/platform-logs?${params}`, { cache: "no-store", signal: abort.signal }).then((data) => {
      if (!abort.signal.aborted) setResult({ request, ...data });
    }).catch((error) => {
      if (!abort.signal.aborted) setResult({ request, error });
    });
    return () => abort.abort();
  }, [request]);

  const loadLatest = (level = request.level) => setRequest({ level, query: draft.trim(), cursors: [null] });
  const move = (cursors) => setRequest({ ...request, cursors });
  const entries = current?.entries ?? [];
  return (
    <Modal title="平台运行日志" className="platform-logs-dialog" onClose={onClose}
      footer={<OperationFooter information={`第 ${page} 页${current?.entries ? ` · ${entries.length} 条` : ""}`}>
        <Button type="button" disabled={!current || page === 1}
          onClick={() => move(request.cursors.slice(0, -1))}>上一页</Button>
        <Button type="button" disabled={!current?.nextBefore}
          onClick={() => move([...request.cursors, current.nextBefore])}>下一页</Button>
        <Button type="button" onClick={onClose}>关闭</Button>
      </OperationFooter>}>
      <form className="platform-log-filters" onSubmit={(event) => {
        event.preventDefault();
        loadLatest();
      }}>
        <label className="search platform-log-search">
          <Icon name="search" size={16} />
          <input aria-label="搜索日志或诊断编号" placeholder="搜索日志或诊断编号" type="search"
            maxLength={128} value={draft} onChange={(event) => setDraft(event.target.value)} />
        </label>
        <Select aria-label="日志级别" value={request.level} onChange={(event) => loadLatest(event.target.value)}>
          <option value="">全部级别</option>
          <option value="INFO">INFO</option>
          <option value="WARN">WARN</option>
          <option value="ERROR">ERROR</option>
        </Select>
        <Button type="submit" icon={queryChanged ? "search" : "refresh"} primary={queryChanged}>
          {queryChanged ? "查询" : "刷新"}
        </Button>
      </form>
      {current?.error && <Notice tone="red">{current.error.message}</Notice>}
      <div className="platform-log-list" ref={list} aria-busy={!current}>
        <TableRegion label="平台日志列表">
          <table className="platform-log-table" role="table">
            <thead><tr><th scope="col">时间</th><th scope="col">级别</th>
              <th scope="col">来源</th><th scope="col">内容</th></tr></thead>
            <tbody role="rowgroup">
              {entries.map((entry) => <tr key={entry.sequence} role="row">
                <td><time dateTime={entry.time}>{timeFormat.format(new Date(entry.time))}</time></td>
                <td><Badge tone={levelTones[entry.level]}>{entry.level}</Badge></td>
                <td>{entry.source}</td>
                <td>{entry.message}{entry.reference && <small>关联编号 {entry.reference}</small>}</td>
              </tr>)}
            </tbody>
          </table>
        </TableRegion>
        {!entries.length && !current?.error && <p className="platform-log-status" role="status">
          {!current && <span className="task-spinner" aria-hidden="true" />}
          {current ? "暂无符合条件的日志" : "正在读取日志…"}
        </p>}
      </div>
    </Modal>
  );
}
