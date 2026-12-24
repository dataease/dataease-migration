import React, { useLayoutEffect, useMemo, useRef, useState } from "react";
import { Button, Elapsed, taskActivity } from "./components";
import TaskStageList, { taskStageView } from "./TaskStageList";
import { failureAnchor, logFailurePreview, stageTitle, taskFailureText, taskLogView } from "./taskLog";

const markerClass = { "完成": "is-complete", "失败": "is-failed", "状态待确认": "is-unknown" };

function LogFailure({ preview }) {
  const [expanded, setExpanded] = useState(false);
  return <>
    {preview.marker}{"\n"}
    {!expanded && preview.summary}
    <button className="task-log-expand" type="button" aria-expanded={expanded}
      onClick={() => setExpanded(!expanded)}>{expanded ? "收起详情" : "查看详情"}</button>
    {expanded && <span className="task-log-original">{preview.detail}</span>}
  </>;
}

export default function TaskExecution({ task, active, initialStage }) {
  const logPane = useRef(null);
  const [logView, setLogView] = useState(() => Number.isInteger(initialStage) ? { stage: initialStage } : null);
  const { stages, failure: failureIndex, focused: focusedIndex } = taskStageView(task, active);
  const selectedIndex = logView?.stage ?? (logView === null && !active ? failureIndex : -1);
  const selected = stages[selectedIndex];
  const unlocatedError = !active && failureIndex < 0 ? taskFailureText(task, task.error) : "";
  const showUnlocatedError = unlocatedError && (logView === null || logView?.error);
  const followLogs = selectedIndex < 0 && (logView?.follow ?? !unlocatedError);
  const { rows, anchors } = useMemo(() => taskLogView(task, task.stages || []), [task]);
  const startAnchor = anchors.get(selectedIndex);
  const failureKey = selected && selectedIndex === failureIndex ? failureAnchor(rows, startAnchor) : null;
  const atFailure = failureKey && (logView === null || logView?.error);
  const selectedAnchor = atFailure ? failureKey : startAnchor;
  const rollbackProblem = task.upgradeRollbackError && selected && (
    stageTitle(selected) === task.interruptedStage
    || (["failed", "unknown", "interrupted"].includes(selected.status) && stageTitle(selected).startsWith("回退"))
  );
  const diagnostic = selectedIndex === failureIndex && task.state === "failed" && task.failureDiagnostic;
  const selectedError = selected && taskFailureText(task,
    (rollbackProblem && task.upgradeRollbackError)
    || (diagnostic && [diagnostic.step, diagnostic.code, diagnostic.reason, diagnostic.check].filter(Boolean).join(" · "))
    || (["failed", "unknown", "interrupted"].includes(selected.status) && (selected.detail || selected.message))
    || (selectedIndex === failureIndex ? task.error : "")
  );
  const activity = active ? taskActivity(task) : null;
  const runningDetail = task.currentCheck ? activity?.title : activity?.detail;
  const problemLabel = task.state === "reconciliation_required" || selected?.status === "unknown"
    ? "待核查原因" : "失败原因";

  useLayoutEffect(() => {
    const pane = logPane.current;
    if (!followLogs || !pane) return;
    let width, height, contentHeight;
    const follow = () => {
      width = pane.clientWidth;
      height = pane.clientHeight;
      contentHeight = pane.scrollHeight;
      pane.scrollTop = contentHeight;
    };
    const onScroll = () => {
      // Rewrapping or clamping the viewport may emit a scroll before ResizeObserver.
      if (pane.clientWidth !== width || pane.clientHeight !== height || pane.scrollHeight !== contentHeight) {
        follow();
      } else if (contentHeight - pane.scrollTop - height > 1) {
        setLogView({ follow: false });
      }
    };
    follow();
    pane.addEventListener("scroll", onScroll);
    const observer = new ResizeObserver(follow);
    observer.observe(pane);
    const log = pane.querySelector("pre");
    if (log) observer.observe(log);
    return () => {
      pane.removeEventListener("scroll", onScroll);
      observer.disconnect();
    };
  }, [rows, followLogs, logView]);

  useLayoutEffect(() => {
    const pane = logPane.current;
    if (!pane || (selectedIndex < 0 && !showUnlocatedError)) return;
    const row = selectedAnchor && pane.querySelector(`[data-log-anchor="${selectedAnchor}"]`);
    const reveal = () => {
      pane.scrollTop = row ? row.offsetTop : 0;
    };
    reveal();
    const observer = new ResizeObserver(reveal);
    observer.observe(pane);
    return () => observer.disconnect();
  }, [selectedIndex, selectedAnchor, showUnlocatedError, logView]);

  return (
    <div className="task-execution">
      <section className="task-pane">
        <header className="task-pane-head">
          <h3>执行阶段</h3>
          {active && <Elapsed since={activity?.since} label="当前步骤已用" />}
        </header>
        <TaskStageList stages={stages}
          focusedIndex={selected ? selectedIndex : focusedIndex}
          selectedIndex={selectedIndex}
          empty={active ? "等待执行阶段" : "暂无阶段记录"}
          canSelect={(stage, index) => Boolean(stage.startedAt || anchors.has(index) || stage.status === "failed")}
          onSelect={(index) => setLogView({ stage: index })} />
      </section>
      <section className="task-pane task-log-pane">
        <header className="task-pane-head">
          <h3>执行日志</h3>
          {active ? <Button small onClick={() => setLogView(followLogs ? { follow: false } : null)}>
            {followLogs ? "暂停跟随" : "跟随最新日志"}
          </Button> : <div className="button-row">
            {(failureIndex >= 0 || unlocatedError) && <Button small onClick={() =>
              setLogView(failureIndex >= 0 ? { stage: failureIndex, error: true } : { error: true })}>
              {task.state === "reconciliation_required" ? "定位待核查原因" : "定位失败原因"}
            </Button>}
            {rows.length > 0 && <Button small onClick={() => setLogView({ follow: true })}>日志末尾</Button>}
          </div>}
        </header>
        {selected ? <p className="task-log-activity" title={stageTitle(selected)}>{stageTitle(selected)}</p>
          : runningDetail && <p className="task-log-activity" title={runningDetail} aria-live="polite">{runningDetail}</p>}
        <div ref={logPane} className={`task-log-scroll ${selectedAnchor && !atFailure ? "has-anchor" : ""}`} tabIndex={0}
          role="region" aria-label="执行日志内容">
          {unlocatedError && <p className="task-log-missing">
            <span className="task-log-error">{problemLabel} · {unlocatedError}</span>
          </p>}
          {selected && !selectedAnchor && <p className="task-log-missing">
            {selectedError && <span className="task-log-error">{problemLabel} · {selectedError}</span>}
            该阶段的起始日志不在保留记录中。
          </p>}
          {rows.length ? <pre>{rows.map((row) => {
            const preview = logFailurePreview(row);
            const showReason = row.key === selectedAnchor && (!failureKey || row.key.startsWith("legacy-end-")) && selectedError;
            return <React.Fragment key={row.key}>
              <span data-log-anchor={row.key} title={row.timestamp}
                className={`task-log-line ${row.kind ? `task-log-marker ${markerClass[row.kind] || ""}` : ""}${row.checkStatus ? ` task-log-check-${row.checkStatus}` : ""}`}>
                {preview ? <LogFailure preview={preview} /> : row.text}
              </span>
              {showReason && <span className="task-log-line task-log-error">{problemLabel} · {selectedError}</span>}
            </React.Fragment>;
          })}</pre> : <p className="task-pane-empty">{active ? "等待日志输出" : "暂无日志记录"}</p>}
        </div>
      </section>
    </div>
  );
}
