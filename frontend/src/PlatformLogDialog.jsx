import React, { useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import { Button, Icon, Modal, OperationFooter, Select } from "./components";
import { api, put } from "./api";
import "./platform-logs.css";

const levels = ["TRACE", "DEBUG", "INFO", "WARN", "ERROR"];
const options = levels.map(level => <option key={level} value={level}>{level}</option>);
const dateTime = new Intl.DateTimeFormat("zh-CN", {
  year: "numeric", month: "2-digit", day: "2-digit", hour: "2-digit",
  minute: "2-digit", second: "2-digit", fractionalSecondDigits: 3, hourCycle: "h23",
});
const path = "/platform-logs";
const windowSize = 500;

function LogRow({ entry, openTask, pause }) {
  const { level, source, reference, message } = entry;
  const [expanded, setExpanded] = useState(false);
  const row = useRef(null);
  const shortName = source.split(".").at(-1);
  const firstFrame = message.search(/\n[ \t]+at /);
  const stack = firstFrame > 0 ? message.slice(firstFrame) : "";
  const root = stack.includes("\nCaused by: ") && stack.split("\nCaused by: ").at(-1).split("\n")[0];
  useLayoutEffect(() => {
    if (!expanded) return;
    const node = row.current;
    const viewport = node.parentElement;
    const rect = node.getBoundingClientRect();
    if (rect.bottom > viewport.getBoundingClientRect().bottom)
      viewport.scrollTop += rect.top - viewport.getBoundingClientRect().top - 6;
  }, [expanded]);
  return <div ref={row} className={"platform-line line-" + level}>
    <time dateTime={entry.time}>{dateTime.format(new Date(entry.time))}</time>
    <b>{level}</b>
    <div className="platform-message">
      <span className="platform-source" title={source}>{shortName === "[/]" ? "Tomcat" : shortName}</span>
      {stack ? message.slice(0, firstFrame) : message}
      {root && <span> · {root}</span>}
      {reference && !message.includes(reference) && <span className="platform-reference"> [{reference}]</span>}
      {stack && <button type="button" className="console-action" aria-expanded={expanded}
        onClick={() => {
          if (!expanded) pause();
          setExpanded(!expanded);
        }}>{expanded ? "收起堆栈" : "展开堆栈"}</button>}
      {openTask && <button type="button" className="console-action" onClick={() => openTask(reference)}>查看任务</button>}
    </div>
    {expanded && <div className="platform-stack">{stack.slice(1)}</div>}
  </div>;
}

export default function PlatformLogDialog({ onClose, reference = "", initialLevel = "", tasks, onOpenTask }) {
  const [draft, setDraft] = useState(reference);
  const [request, setRequest] = useState({ level: initialLevel, query: reference, mode: "tail" });
  const [page, setPage] = useState(null);
  const [error, setError] = useState("");
  const [output, setOutput] = useState("");
  const [saving, setSaving] = useState(false);
  const [changeError, setChangeError] = useState("");
  const list = useRef(null);
  const revision = useRef(0);
  const taskIds = useMemo(() => new Set(tasks?.map(t => t.id)), [tasks]);
  const changed = draft.trim() !== request.query;
  const following = request.mode === "tail";
  const ready = page && (page.request === request || request.mode === "paused");
  const latest = (level = request.level) => setRequest({ level, query: draft.trim(), mode: "tail" });
  const pause = () => setRequest(prev => ({ ...prev, mode: "paused" }));

  useEffect(() => {
    if (request.mode === "paused") return;
    const abort = new AbortController();
    const { level, query, mode, cursor } = request;
    let timer;
    let after = null;
    setError("");
    const load = async () => {
      const params = new URLSearchParams({ level, query });
      if (mode === "before" || mode === "after") params.set(mode, cursor);
      else if (after !== null) params.set("after", after);
      const version = revision.current;
      let delay = 1500;
      try {
        const data = await api(path + "?" + params, { cache: "no-store", signal: abort.signal });
        if (abort.signal.aborted) return;
        if (version === revision.current && data.outputLevel) setOutput(data.outputLevel);
        setError("");
        const append = after !== null;
        const rows = params.has("after") ? data.entries : [...data.entries].reverse();
        if (!append || rows.length) {
          after = rows.at(-1)?.sequence ?? 0;
          setPage(prev => {
            const merged = append ? prev.entries.concat(rows) : rows;
            return {
              request, entries: merged.slice(-windowSize),
              earlier: append ? prev.earlier || merged.length > windowSize : !!data.nextBefore || mode === "after",
              newer: mode === "before" || (mode === "after" && data.moreAfter),
            };
          });
        }
        if (data.moreAfter) delay = 50;
      } catch (failure) {
        if (abort.signal.aborted) return;
        setError(failure.message);
        delay = 5000;
      }
      if (mode === "tail") timer = window.setTimeout(load, delay);
    };
    load();
    return () => { abort.abort(); window.clearTimeout(timer); };
  }, [request]);

  useLayoutEffect(() => {
    if (!list.current || !ready || request.mode === "paused") return;
    const node = list.current;
    if (!following) {
      node.scrollTop = 0;
      return;
    }
    const pin = () => { node.scrollTop = node.scrollHeight; };
    pin();
    const resizer = new ResizeObserver(pin);
    resizer.observe(node);
    return () => resizer.disconnect();
  }, [request, page, ready, following]);

  async function changeLevel(level) {
    if (level === output || saving) return;
    setSaving(true);
    setChangeError("");
    try {
      const saved = await put(path + "/level", { level });
      revision.current++;
      setOutput(saved.outputLevel);
    } catch (failure) {
      setChangeError(failure.message);
    } finally {
      setSaving(false);
    }
  }

  const entries = ready ? page.entries : [];
  return (
    <Modal title="平台运行日志" helpTopic="tasks" className="platform-logs-dialog" onClose={onClose}
      footer={<OperationFooter information={<>
        <span>平台输出级别</span>
        <Select aria-label="平台输出级别" title="仅影响后续平台输出，重启后恢复配置" disabled={!output || saving} value={output}
          onChange={event => changeLevel(event.target.value)}>{options}</Select>
        <span className="platform-setting-note">{saving ? "正在调整…" : "仅影响后续平台输出，重启后恢复配置"}</span>
      </>}>
        <Button type="button" onClick={onClose}>关闭</Button>
      </OperationFooter>}>
      <form className="platform-log-filters" onSubmit={event => {
        event.preventDefault();
        latest();
      }}>
        <label className="search platform-log-search">
          <Icon name="search" size={16} />
          <input aria-label="搜索日志" placeholder="搜索内容、来源、任务或诊断编号" type="search"
            maxLength={128} value={draft} onChange={event => {
              setDraft(event.target.value);
              if (!event.target.value && request.query) setRequest({ level: request.level, query: "", mode: "tail" });
            }} />
        </label>
        <Select aria-label="筛选日志级别" value={request.level} onChange={event => latest(event.target.value)}>
          <option value="">全部级别</option>
          {options}
        </Select>
        <Button type="submit" icon={changed ? "search" : "refresh"} primary={changed}>
          {changed ? "查询" : "刷新"}
        </Button>
      </form>
      {(changeError || error) && <div className="platform-log-error" role="alert">{changeError || error}</div>}
      <div className="platform-terminal">
        <div className="platform-terminal-bar">
          <span className={following && !error && ready ? "is-following" : ""} role="status">
            {error ? "读取失败" : !ready ? "读取中" : following ? "实时跟随" : "已暂停"}
          </span>
          <button type="button" className="console-action" disabled={!entries.length || !page?.earlier}
            onClick={() => setRequest({ ...request, mode: "before", cursor: entries[0].sequence })}>更早</button>
          <button type="button" className="console-action" disabled={!entries.length || !page?.newer}
            onClick={() => setRequest({ ...request, mode: "after", cursor: entries.at(-1).sequence })}>较新</button>
          <button type="button" className="console-action" disabled={!ready && !error}
            onClick={following && !error ? pause : () => latest()}>{following && !error ? "暂停跟随" : "跟随最新"}</button>
        </div>
        <div className="platform-lines" ref={list} role="region" tabIndex={0} aria-label="后台控制台输出"
          onScroll={event => {
            const node = event.currentTarget;
            if (following && ready && node.scrollHeight - node.clientHeight - node.scrollTop > 12) pause();
          }}>
          {entries.map(entry => <LogRow key={entry.sequence} entry={entry} pause={pause}
            openTask={taskIds.has(entry.reference) || /^task-[0-9a-f-]{36}$/.test(entry.reference) ? onOpenTask : undefined} />)}
          {!entries.length && !error && <div className="platform-log-status">
            {!ready && <span className="task-spinner" aria-hidden="true" />}
            {ready ? "暂无符合条件的日志" : "正在读取日志…"}
          </div>}
        </div>
      </div>
    </Modal>
  );
}
