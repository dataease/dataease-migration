import React, { useContext, useEffect, useId, useRef, useState } from "react";
import { Badge, ManualLink } from "./ui";
import { ambiguousRecoveryHint, currentProtection, stopTargetHint } from "./backupProtection";
import { mergeTaskDetail, blockedAcceptance, checkSummary, failedMigrationCheck, failureSummary, taskFailureText, migrationImpact, portReturnLabel, recoveryGuide } from "./taskLog";
import {
  Button,
  Select,
  Field,
  Check,
  Notice,
  ErrorNotice,
  OpenPlatformLogs,
  Modal,
  OperationFooter,
  CredentialFields,
  sshAddressHint,
  sshCredentials,
  clearConnectionSecrets,
  sshIssue,
  validPort,
  DatabaseFields,
  Facts, OperationLimits,
  CheckResults,
  Elapsed,
  SubmissionProgress,
  taskInProgress,
  taskResult,
  taskResultLabel,
} from "./components";
import { api, post, put, uploadFile } from "./api";
import { useTaskSubmission } from "./useTaskSubmission";
import { INSTANCE_ENVIRONMENTS, VENDOR_ENTERPRISE_ADAPTER, instanceEnvironment, rehearsalTarget } from "./instanceEnvironment";
import TaskExecution from "./TaskExecution";

function SetupCodeHelp({ container, customDirectory }) {
  const commandRef = useRef(null);
  const [copyStatus, setCopyStatus] = useState("");
  const identified = typeof container === "string" && /^[0-9a-f]{12}$/.test(container);
  const command = identified
    ? `docker exec ${container} setup-code`
    : "docker ps --filter label=io.dataease.migration --format '{{.Names}}  docker exec {{.ID}} setup-code'";

  const copy = async () => {
    try {
      if (navigator.clipboard) {
        await navigator.clipboard.writeText(command);
      } else {
        // Clipboard API is unavailable on a plain HTTP server.
        window.getSelection().selectAllChildren(commandRef.current);
        if (!document.execCommand("copy")) throw new Error();
        window.getSelection().removeAllRanges();
      }
      setCopyStatus("已复制");
    } catch {
      window.getSelection()?.selectAllChildren(commandRef.current);
      setCopyStatus("请手动复制");
    }
  };

  return (
    <details className="setup-code-help">
      <summary>如何获取初始化码？</summary>
      {container ? (
        <>
          <div className="setup-command-header">
            <span>{identified ? "在运维中心服务器任意目录执行" : "在运维中心服务器列出取码命令"}</span>
            <button type="button" className="link" onClick={copy} aria-live="polite">
              {copyStatus || "复制命令"}
            </button>
          </div>
          <code ref={commandRef}>{command}</code>
          {!identified && <p>找到当前运维中心，执行容器名右侧的命令。</p>}
        </>
      ) : customDirectory ? (
        <p>此服务使用自定义运维数据目录。请在运行 JAR 的服务器上，读取 OPERATIONS_DATA_DIRECTORY 或 operations.data-directory 指定目录中的 setup-code 文件。</p>
      ) : (
        <p>另开终端，进入启动 JAR 时的工作目录，执行 <code>cat data/operations/setup-code</code></p>
      )}
      <p>服务重启后请刷新页面，重新取码。</p>
    </details>
  );
}

function passwordIssue(password, confirmation, label) {
  if (password.length < 8) return label + "至少需要 8 个字符。";
  if (password.length > 256) return label + "最多允许 256 个字符。";
  return password === confirmation ? "" : "两次输入的密码不一致，请重新确认。";
}

export function Login({ session, onLogin }) {
  const [password, setPassword] = useState(""),
    [confirm, setConfirm] = useState(""),
    [setupCode, setSetupCode] = useState(""),
    [busy, setBusy] = useState(false),
    [error, setError] = useState("");
  const needsCode = session.setupRequired && session.setupCodeRequired;
  const submit = async (event) => {
    event.preventDefault();
    if (busy || (needsCode && !setupCode.trim())) return;
    const issue = session.setupRequired && passwordIssue(password, confirm, "密码");
    if (issue) return setError(issue);
    setBusy(true);
    setError("");
    try {
      await post(session.setupRequired ? "/session/setup" : "/session/login", {
        username: "admin",
        password,
        ...(needsCode && { setupCode: setupCode.trim() }),
      });
      await onLogin();
    } catch (error) {
      if (error.status === 409) {
        setPassword("");
        setConfirm("");
        setSetupCode("");
        await onLogin();
      }
      setError(error.message);
    } finally {
      setBusy(false);
    }
  };
  return (
    <main className="admin-login">
      <div className="login-brand">
        <img src="/assets/logo.svg" alt="DataEase" />
        <span>运维中心</span>
      </div>
      <section className="login-card">
        <div className="login-symbol">◈</div>
        <h1>{session.setupRequired ? "初始化管理员" : "管理员登录"}</h1>
        <p>
          {session.setupRequired
            ? "请为 admin 设置密码（8–256 个字符）"
            : "登录后管理实例与运维任务。"}
        </p>
        <form onSubmit={submit}>
          {session.setupRequired ? (
            <input type="hidden" value="admin" autoComplete="username" />
          ) : (
            <Field label="管理员账号" value="admin" readOnly autoComplete="username" />
          )}
          {needsCode && (
            <>
              <Field
                label="一次性初始化码"
                type="password"
                autoComplete="one-time-code"
                placeholder="输入从服务器获取的初始化码"
                value={setupCode}
                onChange={(event) => setSetupCode(event.target.value)}
                required
              />
              <SetupCodeHelp container={session.setupContainer} customDirectory={session.customSetupDirectory} />
            </>
          )}
          <Field
            label={session.setupRequired ? "设置密码" : "密码"}
            type="password"
            autoComplete={
              session.setupRequired ? "new-password" : "current-password"
            }
            value={password}
            onChange={(event) => setPassword(event.target.value)}
            minLength={session.setupRequired ? 8 : undefined}
          />
          {session.setupRequired && (
            <Field
              label="确认密码"
              type="password"
              autoComplete="new-password"
              value={confirm}
              onChange={(event) => setConfirm(event.target.value)}
            />
          )}
          {error && (
            <p className="account-error" role="alert">
              {error}
            </p>
          )}
          <Button primary type="submit" disabled={busy || !password || (needsCode && !setupCode.trim())}>
            {busy ? "正在处理…" : session.setupRequired ? "设置并登录" : "登录"}
          </Button>
        </form>
        <ManualLink topic={session.setupRequired ? "installation" : "faq"} label={session.setupRequired ? "部署与初始化帮助" : "登录帮助"} />
      </section>
    </main>
  );
}
export function PasswordDialog({ onClose, onSaved }) {
  const formId = useId();
  const [currentPassword, setCurrent] = useState(""),
    [newPassword, setNext] = useState(""),
    [confirm, setConfirm] = useState(""),
    [error, setError] = useState(""),
    [busy, setBusy] = useState(false);
  const submit = async (event) => {
    event.preventDefault();
    if (busy) return;
    const issue = passwordIssue(newPassword, confirm, "新密码");
    if (issue) return setError(issue);
    setError("");
    setBusy(true);
    try {
      await put("/session/password", { currentPassword, newPassword });
      await post("/session/logout");
      onSaved();
    } catch (error) {
      setError(error);
    } finally {
      setBusy(false);
    }
  };
  return (
    <Modal
      title="修改密码"
      helpTopic="faq"
      onClose={onClose}
      busy={busy}
      wide={false}
      actions={
        <>
          <Button disabled={busy} onClick={onClose}>
            取消
          </Button>
          <Button primary type="submit" form={formId} disabled={busy || !currentPassword || !newPassword || !confirm}>
            保存并重新登录
          </Button>
        </>
      }
    >
      <form id={formId} onSubmit={submit}>
        <Field
          label="当前密码"
          type="password"
          autoComplete="current-password"
          value={currentPassword}
          onChange={(event) => setCurrent(event.target.value)}
        />
        <Field
          label="新密码"
          type="password"
          hint="8–256 个字符"
          autoComplete="new-password"
          value={newPassword}
          onChange={(event) => setNext(event.target.value)}
        />
        <Field
          label="确认新密码"
          type="password"
          autoComplete="new-password"
          value={confirm}
          onChange={(event) => setConfirm(event.target.value)}
        />
        <ErrorNotice error={error} />
      </form>
    </Modal>
  );
}
const defaultInstallPaths = { v2: "/opt/dataease2.0", v3: "/opt/dataease3.0" };

export function ConnectDialog({ instance, registerHost = false, containerized = false, localManagement = false, remoteOnly = false,
  localHost, localInstallPaths = defaultInstallPaths, adoptionPath, onClose, onSaved }) {
  const hostOnly = registerHost || instance?.status === "未安装";
  const pairing = !!instance?.needsHostConnection;
  const [config, setConfig] = useState(
    instance
      ? { ...instance, ...(pairing ? { connection: "ssh", host: "" } : {}) }
      : {
          name: localHost?.name || "",
          environment: localHost?.environment || "",
          connection: localHost ? "local" : "ssh",
          host: "",
          path: localHost ? localHost.adoptionPath || localInstallPaths.v3 : defaultInstallPaths.v3,
          dbType: "MySQL",
          dbHost: "",
          dbPort: 3306,
          dbName: "",
          dbUser: "",
        },
  );
  const [credentials, setCredentials] = useState({
      sshUser: instance?.sshUser || "root",
      sshPort: instance?.sshPort || 22,
      sshAuth: instance?.sshAuth || "password",
      sshPassword: "",
      privateKey: "",
      passphrase: "",
      hostKey: instance?.hostFingerprint || instance?.hostKey || "",
      dbUser: instance?.dbUser || "",
      dbPassword: "",
    }),
    [probe, setProbe] = useState(null),
    [entrances, setEntrances] = useState(instance?.businessPorts),
    [entryPort, setEntryPort] = useState(String(instance?.port || "")),
    [advanced, setAdvanced] = useState(false),
    [busy, setBusy] = useState(false),
    [error, setError] = useState("");
  const epoch = useRef(0);
  const resultPanel = useRef(null);
  const installPaths = config.connection === "local" ? localInstallPaths : defaultInstallPaths;
  const directory = config.path?.trim().replace(/\/+$/, "");
  const unmounted = !instance && !hostOnly && containerized && localManagement && config.connection === "local"
    && directory?.startsWith("/") && ![installPaths.v2, installPaths.v3].includes(directory);
  const savedAuth = !!instance && !pairing && (instance.sshAuth || "password") === credentials.sshAuth;
  useEffect(() => {
    if (probe) resultPanel.current?.scrollIntoView({ block: "nearest" });
  }, [probe]);
  const change = (setter, value) => {
    epoch.current += 1;
    if (setter === setConfig && ["connection", "host", "path"].some(key => value[key] !== config[key])) {
      setEntrances(undefined);
      setEntryPort("");
    }
    setter(value);
    setProbe(null);
    setError("");
  };
  const inspect = async () => {
    if (pairing && !config.host.trim()) {
      setError("请填写运维中心所在宿主机的内网 IP 或主机名。");
      return;
    }
    if (!instance && (
      !config.name.trim() ||
      !INSTANCE_ENVIRONMENTS.includes(config.environment)
    )) {
      setError(!config.name.trim() ? (hostOnly ? "请填写服务器名称。" : "请填写实例名称。") : "请选择环境标识。");
      return;
    }
    if (!hostOnly && !instance && !directory?.startsWith("/")) {
      setError("安装目录须以 / 开头，例如 " + installPaths.v2 + "。");
      return;
    }
    if (!instance && !hostOnly && advanced && !validPort(config.dbPort))
      return setError("数据库端口须为 1 到 65535 之间的整数。");
    if (config.connection === "ssh") {
      const issue = !config.host?.trim() ? "请填写服务器 IP 或主机名。" : sshIssue(credentials, savedAuth);
      if (issue) return setError(issue);
    }
    const requestEpoch = epoch.current;
    setBusy(true);
    setError("");
    try {
      const { dbUser, dbPassword } = credentials;
      const authentication = config.connection === "ssh" ? sshCredentials(credentials) : {};
      if (instance) {
        if (!hostOnly) Object.assign(authentication, { dbUser, dbPassword });
        const updated = await put(`/instances/${instance.id}/connection`, {
          instanceRevision: instance.revision ?? 0,
          ...(entrances && entryPort ? { businessPort: entryPort } : {}),
          ...(pairing ? { connection: "ssh", host: config.host.trim() } : {}),
          credentials: authentication,
        });
        await onSaved(updated);
        return;
      }
      const target = {
        name: config.name, environment: config.environment, connection: config.connection,
        host: config.connection === "local" ? "127.0.0.1" : config.host.trim(),
      };
      if (!hostOnly) target.path = directory;
      if (!hostOnly && entrances && entryPort) {
        target.port = entryPort;
        target.businessProxy = entrances.length === 0;
      }
      if (!hostOnly && advanced) {
        Object.assign(target, {
          dbType: config.dbType, dbName: config.dbName,
          dbHost: config.dbHost, dbPort: config.dbPort,
        });
        Object.assign(authentication, { dbUser: config.dbUser, dbPassword: config.dbPassword });
      }
      const result = await post("/instances/probe", {
        mode: registerHost ? "host" : undefined,
        config: target,
        credentials: authentication,
      });
      if (requestEpoch !== epoch.current) return;
      if (registerHost) await register(result);
      else {
        setConfig((previous) => ({ ...previous, path: result.instance.path }));
        setEntrances(result.instance.businessPorts);
        if (result.instance.entryRequired) {
          setError(result.instance.businessPorts.length ? "请选择业务端口后重新识别。" : "未发现网关端口，请填写目标服务器上的 HTTP 代理端口。");
          return;
        }
        setProbe(result);
      }
    } catch (error) {
      if (requestEpoch === epoch.current) setError(error);
    } finally {
      setBusy(false);
    }
  };
  const register = async (result) => {
    await onSaved(await post("/instances", {
      probeId: result.probeId,
      name: config.name.trim(),
      environment: config.environment,
    }));
  };
  const save = async () => {
    setBusy(true);
    setError("");
    try {
      await register(probe);
    } catch (error) {
      // A changed registration invalidates the probe just like an expired one.
      // Keep the in-memory form so the next click tests the connection again.
      if (error.status === 409 || error.status === 410) setProbe(null);
      setError(error);
    } finally {
      setBusy(false);
    }
  };
  const detected = probe?.instance;
  return (
    <Modal
      title={instance ? `连接设置 · ${instance.name}` : registerHost ? "添加服务器" : "接入已有实例"}
      helpTopic="instances"
      onClose={onClose}
      busy={busy}
      busyLabel={instance || registerHost ? "正在验证连接" : probe ? "正在接入实例" : "正在识别部署并核对数据库"}
      actions={
        <>
          <Button disabled={busy} onClick={onClose}>
            取消
          </Button>
          <Button
            primary
            disabled={busy || unmounted}
            onClick={instance || !probe ? inspect : save}
          >
            {busy
              ? "正在处理…"
              : instance
                ? "验证并保存"
                : registerHost
                  ? containerized && config.connection === "local" ? "添加服务器" : "验证并添加"
                  : probe
                  ? "确认接入"
                  : "测试并识别"}
          </Button>
        </>
      }
    >
      <div className="form-grid">
        <Field
          label={hostOnly ? "服务器名称" : "实例名称"}
          readOnly={!!instance}
          value={config.name}
          onChange={(event) =>
            change(setConfig, { ...config, name: event.target.value })
          }
        />
        {instance ? (
          <Field label="环境标识" value={instanceEnvironment(instance)} readOnly />
        ) : (
          <Field label="环境标识">
            <Select
              aria-label="环境标识"
              value={config.environment || ""}
              onChange={(event) =>
                change(setConfig, { ...config, environment: event.target.value })
              }
            >
              <option value="">请选择环境</option>
              {INSTANCE_ENVIRONMENTS.map((item) => (
                <option key={item}>{item}</option>
              ))}
            </Select>
          </Field>
        )}
      </div>
      {!instance && !localHost && !remoteOnly && localManagement && !registerHost && (
        <Field label="连接方式">
          <Select
            aria-label="连接方式"
            value={config.connection}
            onChange={(event) => {
              const connection = event.target.value;
              if (connection === config.connection) return;
              const path = connection === "local" ? adoptionPath || localInstallPaths.v3 : defaultInstallPaths.v3;
              setCredentials(clearConnectionSecrets);
              change(setConfig, {
                ...config, connection, path, host: "", dbPassword: "",
                dbHost: config.dbHost === config.host ? "" : config.dbHost,
              });
            }}
          >
            <option value="ssh">{containerized ? "服务器 · SSH" : "远程服务器 · SSH"}</option>
            <option value="local">运维中心所在服务器</option>
          </Select>
        </Field>
      )}
      {config.connection === "local" ? (
        <Notice>
          {localManagement ? hostOnly ? "本机已由运维中心直接管理，无需 SSH。" : "直接读取运维中心所在服务器的安装目录，无需 SSH。"
            : containerized ? "可先登记本机，无需 SSH。安装或还原前，再连接运维中心所在的宿主机。"
            : hostOnly ? "通过运维中心服务运行账户验证本机连接。" : "本机指运维中心服务所在的服务器，由服务运行账户读取安装目录。"}
        </Notice>
      ) : (
        <Field
          label={pairing ? "宿主机 IP / 主机名" : "服务器 IP / 主机名"}
          hint={pairing ? "填写运维中心所在服务器的内网地址。验证通过后，安装和还原会复用此连接。"
            : !remoteOnly && containerized && !localManagement && !hostOnly && !instance ? "接入本机时，请填写宿主机的内网地址。"
            : !instance ? sshAddressHint : undefined}
          value={config.host}
          readOnly={!!instance && !pairing}
          onChange={(event) =>
            change(setConfig, { ...config, host: event.target.value })
          }
        />
      )}
      <CredentialFields
        value={credentials}
        onChange={(value) => change(setCredentials, value)}
        local={config.connection === "local"}
        saved={savedAuth}
      />
      {!hostOnly && !instance ? (
        <div className="field">
          <span><label htmlFor="adopt-directory">已有安装目录</label></span>
          <Select id="adopt-directory" aria-label="已有安装目录" pickerLabel="选择目录" placeholder="输入安装目录的绝对路径" value={config.path}
            aria-describedby={unmounted ? "adopt-mount-hint" : undefined}
            onChange={(event) => change(setConfig, { ...config, path: event.target.value })}>
            {[installPaths.v2, installPaths.v3].map((path) => <option key={path} value={path}>{path}</option>)}
          </Select>
          {unmounted && <small id="adopt-mount-hint" role="status">
            请选择已挂载的目录。使用其他路径时，在运维中心原部署目录的 .env 中将 OPERATIONS_LOCAL_V2_DIR 或 OPERATIONS_LOCAL_V3_DIR 设为实际安装目录。
            等运维任务结束，在该目录执行 <code>docker compose up -d migration</code>，保留原启动参数，刷新页面后再接入。
          </small>}
        </div>
      ) : !hostOnly && <Field label="已有安装目录" readOnly value={config.path} />}
      {!hostOnly && (instance ? (
        <>
          <Field
            label="数据库用户名"
            value={credentials.dbUser}
            onChange={(event) =>
              change(setCredentials, {
                ...credentials,
                dbUser: event.target.value,
              })
            }
          />
          <Field
            label="更新数据库密码"
            type="password"
            value={credentials.dbPassword}
            onChange={(event) =>
              change(setCredentials, {
                ...credentials,
                dbPassword: event.target.value,
              })
            }
            placeholder="留空复用已保存认证"
          />
        </>
      ) : (
        <>
          <Check
            checked={advanced}
            onChange={(value) => {
              change(setAdvanced, value);
              if (!value) {
                setConfig((old) => ({
                  ...old,
                  dbType: "MySQL",
                  dbHost: "",
                  dbPort: 3306,
                  dbName: "",
                  dbUser: "",
                  dbPassword: "",
                }));
                setCredentials((old) => ({
                  ...old,
                  dbUser: "",
                  dbPassword: "",
                }));
              }
            }}
          >
            手动补充数据库连接
          </Check>
          {advanced && (
            <DatabaseFields
              value={config}
              onChange={(value) => change(setConfig, value)}
            />
          )}
        </>
      ))}
      {!hostOnly && entrances && entrances.length !== 1 && (entrances.length ?
        <div className="field"><span>APISIX 业务端口</span>
          <Select aria-label="APISIX 业务端口" value={entryPort} onChange={e => change(setEntryPort, e.target.value)}>
            <option value="">请选择业务端口</option>
            {entrances.map(port => <option key={port} value={port}>{port}</option>)}
          </Select>
        </div> :
        <Field label="目标服务器的 HTTP 代理端口" value={entryPort} placeholder="例如 8080，须能从该机回环地址访问"
          onChange={e => change(setEntryPort, e.target.value)} />)}
      {detected && (
        <section className="discovery-result" ref={resultPanel} role="status">
          <strong>{detected.readOnlyReason ? "已识别部署，可只读接入" : "实例识别成功"}</strong>
          <Facts
            rows={[
              ["版本", detected.version],
              ["应用状态", detected.status],
              ["业务端口", detected.port],
              ["架构", detected.arch],
              ["安装目录", detected.path],
              [
                "元数据库",
                `${detected.dbType} · ${detected.dbHost}:${detected.dbPort} / ${detected.dbName}`,
              ],
            ]}
          />
          {rehearsalTarget(detected) && <Notice>该部署仅用于恢复演练，重新接入后仍保留演练用途。</Notice>}
          <OperationLimits instance={detected} />
        </section>
      )}
      <ErrorNotice error={error} />
    </Modal>
  );
}
export function UploadDialog({ kind, repair, onClose, onSaved }) {
  const [file, setFile] = useState(null),
    [password, setPassword] = useState(""),
    [transfer, setTransfer] = useState(null),
    [error, setError] = useState("");
  const busy = !!transfer;
  const submit = async () => {
    if (!file) return;
    setTransfer({ phase: "uploading", percent: null, startedAt: new Date().toISOString() });
    setError("");
    try {
      const form = new FormData();
      form.append("file", file);
      form.append("kind", kind);
      if (kind === "backup") form.append("password", password);
      if (repair) form.append("repairPackageId", repair.id);
      const result = await uploadFile(
        kind === "backup" ? "/backups/import" : "/packages",
        form,
        (update) => setTransfer((current) => ({ ...current, ...update })),
      );
      if (repair && result.id !== repair.id)
        throw new Error("返回的软件包与原任务不匹配，请重新打开任务核对。");
      await onSaved(result);
    } catch (error) {
      setError(error);
    } finally {
      setTransfer(null);
    }
  };
  return (
    <Modal
      helpTopic={kind === "backup" ? "backups" : kind === "plugin" ? "plugins" : "packages"}
      title={
        kind === "backup"
          ? "导入备份"
          : kind === "plugin"
            ? "上传插件包"
            : repair ? "补回回退所需的离线包" : "上传离线包"
      }
      onClose={onClose}
      busy={busy}
      busyLabel={null}
      wide={false}
      actions={
        <>
          <Button disabled={busy} onClick={onClose}>
            取消
          </Button>
          <Button primary disabled={!file || busy} onClick={submit}>
            {kind === "backup" ? "导入并校验" : "上传并校验"}
          </Button>
        </>
      }
    >
      {repair && <Notice tone="amber">{repair.reason}</Notice>}
      {repair?.media && <Facts rows={[
        ["原文件", repair.media.fileName || repair.media.name],
        ["SHA-256 前缀", repair.media.sha256?.slice(0, 12)],
      ]} />}
      <Field label="选择文件">
        <span className="file-picker">
          <span>{file?.name || "选择本地文件"}</span>
          <input
            aria-label="选择上传文件"
            type="file"
            accept={
              kind === "plugin"
                ? ".jar,.zip"
                : kind === "backup"
                  ? ".debackup"
                  : ".tar.gz,.tgz,.tar,.zip,.gz"
            }
            onChange={(event) => {
              setFile(event.target.files?.[0] || null);
              setError("");
            }}
          />
        </span>
      </Field>
      {kind === "backup" && (
        <Field
          label="备份密码"
          type="password"
          value={password}
          autoComplete="off"
          maxLength={256}
          onChange={(event) => setPassword(event.target.value)}
          hint="填写导出时设置的密码。旧版无密码备份只能导回原平台，密码留空。"
        />
      )}
      <Notice>
        {kind === "backup"
          ? "导入只保存备份，不会还原实例。演练与异机保护状态需重新确认。"
          : kind === "plugin" ? "请选择原始 JAR 或 ZIP 插件包。"
          : repair ? "请选择本次升级使用的原文件。平台会核对 SHA-256，校验通过后请在原任务中确认回退。"
          : "请选择完整离线包，无需解压。上传后自动校验。"}
      </Notice>
      {transfer && <div className="wf-check-progress">
        <strong role="status"><span className="task-spinner" aria-hidden="true" />
          {transfer.phase === "uploading" ? "正在上传文件" : "上传完成，等待服务端校验"}
        </strong>
        <Elapsed since={transfer.startedAt} />
        {transfer.phase === "uploading" && transfer.percent != null &&
          <span aria-label="文件上传进度">{transfer.percent}%</span>}
      </div>}
      <ErrorNotice error={error} />
    </Modal>
  );
}
export function ExportBackupDialog({ backup, onClose, onSaved }) {
  const [password, setPassword] = useState(""),
    [confirmation, setConfirmation] = useState(""),
    [busy, setBusy] = useState(false),
    [error, setError] = useState("");
  const submit = async () => {
    const issue = passwordIssue(password, confirmation, "备份密码");
    if (issue) return setError(issue);
    setBusy(true);
    setError("");
    try {
      const result = await post(`/backups/${backup.id}/export`, { password });
      const link = document.createElement("a");
      link.href = result.downloadUrl;
      link.download = "dataease-backup.debackup";
      document.body.append(link);
      link.click();
      link.remove();
      onSaved();
    } catch (error) {
      setError(error);
    } finally {
      setBusy(false);
    }
  };
  return (
    <Modal
      title="导出备份"
      helpTopic="backups"
      wide={false}
      busy={busy}
      busyLabel="正在校验并打包备份"
      onClose={onClose}
      actions={
        <>
          <Button disabled={busy} onClick={onClose}>
            取消
          </Button>
          <Button
            primary
            disabled={busy || !password || !confirmation}
            onClick={submit}
          >
            导出并下载
          </Button>
        </>
      }
    >
      <Facts
        rows={[
          ["备份", backup.name],
          ["范围 / 版本", `${backup.scope} / ${backup.version}`],
        ]}
      />
      <Notice>
        导出包可在重装后的运维平台导入。请将备份密码单独保管，密码遗失无法恢复；平台不保存此密码。
      </Notice>
      <Field
        label="设置备份密码"
        type="password"
        value={password}
        autoComplete="new-password"
        minLength={8}
        maxLength={256}
        onChange={(event) => setPassword(event.target.value)}
      />
      <Field
        label="确认备份密码"
        type="password"
        value={confirmation}
        autoComplete="new-password"
        maxLength={256}
        onChange={(event) => setConfirmation(event.target.value)}
      />
      <p className="wf-help">
        下载后请存放到其他服务器或存储设备。平台不会将下载操作视为已完成异机保护。
      </p>
      <ErrorNotice error={error} />
    </Modal>
  );
}

export function InstanceAdminDialog({ instance, stale, uninstall, reset, save = false, acceptanceTaskId = instance.adminAcceptanceTaskId, onClose, onQueued, onChanged }) {
  const [password, setPassword] = useState("");
  const [saveExisting, setSaveExisting] = useState(save);
  const [purgeArchive, setPurgeArchive] = useState(false);
  const [confirmName, setConfirmName] = useState("");
  const [dataeasePassword, setDataeasePassword] = useState("");
  const [initialAdmin, setInitialAdmin] = useState(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [copyStatus, setCopyStatus] = useState("");
  const formId = useId();
  const passwordInput = useRef(null);
  const resultInput = useRef(null);
  const submitting = useRef(false);
  useEffect(() => {
    if (!uninstall && !busy && error) passwordInput.current?.focus();
  }, [uninstall, busy, error]);

  const canSubmit = password && (!saveExisting || dataeasePassword.trim())
    && (!purgeArchive || confirmName === instance.name);
  const canUpdatePassword = !stale && !saveExisting && !reset && !uninstall && instance.canSaveDataEaseAdmin
    && [404, 409].includes(error?.status);
  const confirm = async (event) => {
    event.preventDefault();
    if (!canSubmit || submitting.current || initialAdmin) return;
    submitting.current = true;
    setBusy(true);
    setError("");
    try {
      const action = uninstall ? "uninstall" : reset ? "reset-admin" : saveExisting ? "save-admin" : "initial-admin";
      const result = await post(`/instances/${instance.id}/${action}`, reset || saveExisting
        ? { password, confirmTargetName: instance.name, instanceRevision: instance.revision ?? 0, acceptanceTaskId,
            ...(saveExisting && { dataeaseAdminPassword: dataeasePassword }) }
        : uninstall ? { password, instanceRevision: instance.revision ?? 0, purgeArchive,
            ...(purgeArchive && { confirmTargetName: confirmName }) }
          : { password, instanceRevision: instance.revision ?? 0, acceptanceTaskId });
      if (uninstall) onQueued(result);
      else {
        setInitialAdmin(result);
        if (reset || saveExisting) onChanged?.();
      }
    } catch (failure) {
      setError(failure);
      if (!uninstall && failure.status === 409) onChanged?.();
    } finally {
      submitting.current = false;
      setPassword("");
      setDataeasePassword("");
      setBusy(false);
    }
  };
  const copy = async () => {
    try {
      if (navigator.clipboard) await navigator.clipboard.writeText(initialAdmin.password);
      else {
        resultInput.current?.select();
        if (!document.execCommand("copy")) throw new Error("copy failed");
      }
      setCopyStatus("已复制");
    } catch {
      resultInput.current?.select();
      setCopyStatus("密码已选中，请手动复制。");
    }
  };
  const passwordField = <Field label="运维中心 admin 密码" type="password" value={password}
    autoComplete="current-password" ref={passwordInput} data-dialog-autofocus={!uninstall || undefined}
    onChange={(event) => setPassword(event.target.value)} />;
  return (
    <Modal title={uninstall ? "卸载 DataEase" : reset ? "重置 DataEase 管理员密码"
      : saveExisting ? "保存已有管理员密码" : "查看 DataEase 管理员密码"} wide={false}
      helpTopic={uninstall ? "instances" : "faq"}
      onClose={onClose} busy={busy}
      busyLabel={uninstall ? "正在处理" : reset ? "正在重置密码并验证登录" : "正在核对实例并验证登录"}
      actions={
        <>
          <Button type="button" onClick={onClose} disabled={busy}>{initialAdmin ? "关闭" : "取消"}</Button>
          {!initialAdmin && (
            <Button className={purgeArchive ? "button cleanup-confirm" : "button primary"}
              type="submit" form={formId} disabled={busy || !canSubmit}>
              {busy ? "正在确认…" : purgeArchive ? "卸载并清理" : uninstall ? "确认卸载" : reset ? "重置并验证" : saveExisting ? "验证并保存" : "验证并查看"}
            </Button>
          )}
        </>
      }>
      <Facts rows={[["实例", [instance.name, instance.version].filter(Boolean).join(" · ")], ["服务器", instance.host]]} />
      {uninstall && (
        <Notice tone="amber">
          卸载会移除实例容器、专用网络和独占镜像。保留服务器登记、Docker、Compose 和备份。
          {instance.dbMode === "external" && <strong>外部 MySQL 和库中数据均会保留。</strong>}
          {instance.deploymentAdapter === VENDOR_ENTERPRISE_ADAPTER
            && <strong className="operation-error-reason">原机重建需保留暂停写入的整体备份及对应版本的离线包。</strong>}
        </Notice>
      )}
      {reset && !initialAdmin && <Notice tone="amber">此操作会替换目标实例的 DataEase admin 密码。登录和业务接口验证通过后可查看新密码。</Notice>}
      {saveExisting && initialAdmin ? (
        <Notice>登录验证通过，密码已加密保存。DataEase 密码未更改。</Notice>
      ) : initialAdmin ? (
        <>
          <Facts rows={[["用户名", initialAdmin.username]]} />
          <Field label={reset ? "已验证的新密码" : "已验证的密码"}
            value={initialAdmin.password} readOnly autoComplete="off" ref={resultInput} />
          <div className="button-row">
            <Button small onClick={copy}>复制密码</Button>
            {copyStatus && <span role="status">{copyStatus}</span>}
          </div>
        </>
      ) : (
        <form id={formId} onSubmit={confirm}>
          {uninstall && <>
            <Check checked={purgeArchive} disabled={busy}
              onChange={(value) => { setPurgeArchive(value); setConfirmName(""); }}>
              卸载后永久删除本次安装数据
            </Check>
            {purgeArchive ? <ArchiveConfirmation name={instance.name} value={confirmName}
              onChange={setConfirmName} disabled={busy} /> : (
              <p className="wf-help">默认在服务器上保留安装目录的归档，稍后可从卸载任务清理。</p>
            )}
          </>}
          {passwordField}
          {saveExisting && <Field label="当前 DataEase admin 密码" type="password"
            autoComplete="off" maxLength={256} value={dataeasePassword}
            onChange={(event) => setDataeasePassword(event.target.value)}
            hint="验证登录后加密保存，不会修改 DataEase 密码。" />}
        </form>
      )}
      <ErrorNotice error={error} />
      {canUpdatePassword && (
        <button className="link" type="button" onClick={() => {
          setError("");
          setSaveExisting(true);
          passwordInput.current?.focus();
        }}>验证并保存当前密码</button>
      )}
    </Modal>
  );
}

export function BusinessComparison({ rows }) {
  if (!rows?.length) return null;
  const changes = rows.filter((r) => r.status === "different").length;
  const unknown = rows.filter((r) => r.status === "unknown").length;
  return (
    <details className="business-comparison">
      <summary>迁移前后数量对比 · {rows.length - changes - unknown} 项一致
        {(changes > 0 || unknown > 0) && <span> · {changes} 项差异，{unknown} 项未核对</span>}
      </summary>
          <p>这里对比停写期间的记录数。请另行核对授权、用户权限、看板和同步结果，并在 DataEase 中测试外部数据源连接和预览。</p>
      {rows.some((r) => r.label === "角色" && r.status === "different" && r.target > r.source) && (
        <p>V3 会为缺少「数据分析师」的组织补建该角色。请核对新增角色及原有授权。</p>
      )}
      <table>
        <thead><tr><th>业务对象</th><th>V2 源端</th><th>V3 目标</th><th>数量对比</th></tr></thead>
        <tbody>{rows.map((r) => (
          <tr key={r.label} className={r.status !== "equal" ? "needs-review" : undefined}>
            <td>{r.label}</td><td>{r.source ?? "—"}</td><td>{r.target ?? "—"}</td>
            <td>{r.status === "equal" ? "一致" : r.status === "unknown" ? "未核对" : "有差异"}</td>
          </tr>
        ))}</tbody>
      </table>
    </details>
  );
}

function TaskIssue({ task, canRetry, canRecover, target, protection, recoveryProgress, retryingProtection, blockers, resources, onInspect }) {
  const openLogs = useContext(OpenPlatformLogs);
  const reference = task.reconciliation?.status === "blocked"
    ? task.reconciliation.diagnostic?.reference
    : task.failureDiagnostic?.reference || task.failureLogReference;
  const { reason, advice } = failureSummary(task);
  const uncertain = task.state === "reconciliation_required";
  const checkFailed = blockers.length > 0;
  const rollbackError = !task.upgradeRecovered && task.upgradeRollbackError;
  const guide = recoveryGuide(task, { backup: protection, canRecover, recoveryProgress, target });
  const message = uncertain ? guide.summary : checkFailed
    ? blockers.slice(0, 2).join(" ") + (blockers.length > 2 ? ` 另有 ${blockers.length - 2} 项未通过，详见日志。` : "")
    : task.portReturnBlocked || reason;
  const failedCheck = failedMigrationCheck(task);
  const cause = failedCheck ? taskFailureText(task, message) || "运行核验未通过。"
    : checkFailed ? checkSummary(message) : message;
  const impact = guide || rollbackError ? ""
    : migrationImpact(task)
      || (checkFailed ? "运行核验未通过，请核对目标服务。"
      : task.serviceRecoveryError ? `恢复目标服务失败，${task.serviceRecoveryError}`
      : task.targetServiceRecovered ? "未写入目标数据，服务状态已恢复。"
      : task.kind === "backup" ? (task.backupId ? "备份已校验入库。" : "请核对备份是否入库。") + (task.backupServiceResult || "请核对应用状态。")
      : task.kind === "uninstall" ? "实例登记已保留，请核对容器和归档状态。"
      : task.dataChanged ? "目标已发生变更，未自动回退。" : "");
  const next = checkFailed && canRetry
    ? blockers.some(item => item.includes("截图服务（api）未运行"))
      ? "检查截图服务的启动日志，恢复服务后点击「重新核验」。"
      : "按日志修复未通过的检查项后，点击「重新核验」。"
    : guide ? guide.action : rollbackError ? (canRecover
      ? "排除回退故障后，点击「还原目标保护备份」。" : "请在实例管理中核对当前状态。")
    : failedCheck && task.sameHostMigration
      ? "先核对两端服务和端口，停写并保留新增数据。" + (canRecover
        ? "目标保护备份仅用于恢复迁移前的 V3。" : "")
    : canRecover
      ? retryingProtection ? "排除故障后可重试还原原任务的保护备份。" : "如需回退，点击「还原目标保护备份」。"
      : task.failureStage === "任务已终止" && (task.kind === "install" || task.kind === "restore" && !task.targetBackupId)
        ? stopTargetHint(task)
      : task.incompleteDeployment ? "如需重试，先在实例详情中卸载本次未完成的部署。"
      : task.kind === "install" && task.deploymentStarted ? "重试前请检查本次安装创建的容器和目录。"
      : task.kind === "automation" ? "刷新自动任务列表，核对调度状态。已启动的任务可能仍在执行。"
      : task.dataChanged && task.currentTarget === false ? "当前部署已变化，请核对实例和恢复点。"
      : task.dataChanged && !task.upgradeRecovered && target && !target.recoveryRequired ? "当前状态见实例管理。"
      : task.dataChanged ? "请先核对目标和保护备份，避免重复覆盖。" : "";
  const diagnosticAdvice = !guide && !failedCheck && !checkFailed && !rollbackError && advice;
  return (
    <section className="migration-issue" role="alert" aria-label="任务失败诊断">
      <div className="migration-issue-head">
        <strong>{cause}</strong>
        <div className="task-issue-links">
          {resources.map(({ type, id, label }) => (
            <button type="button" key={id} className="link" onClick={() => onInspect(type, id)}>{label}</button>
          ))}
          {reference && openLogs && <button type="button" className="link" onClick={() => openLogs(reference)}>查看平台日志</button>}
        </div>
      </div>
      {impact && <div><b>影响</b>{impact}</div>}
      {uncertain && task.upgradeRollbackError && reason && <div><b>升级失败原因</b>{reason}</div>}
      {guide && !uncertain && guide.summary !== cause && <div><b>恢复</b>{guide.summary}</div>}
      {rollbackError && !uncertain && !recoveryProgress && !task.interruptedStage && <div><b>回退失败</b>{rollbackError}</div>}
      {(next || diagnosticAdvice) && <div><b>建议</b>{diagnosticAdvice}{next}</div>}
    </section>
  );
}

function ArchiveConfirmation({ name, value, onChange, disabled }) {
  return <>
    <Notice tone="red">将永久删除本次部署的配置、资源、日志及内置数据库。其他部署、外部数据库和备份库不受影响。</Notice>
    <Field label={`输入“${name}”确认`} value={value} disabled={disabled}
      autoComplete="off" onChange={(event) => onChange(event.target.value)} />
  </>;
}

function ArchiveResult({ task }) {
  if (task.archiveState === "untracked")
    return <Notice tone="amber">无法确认归档归属，已保留数据。请在原服务器核对。</Notice>;
  if (task.archiveState === "removed" || task.archiveState === "absent")
    return <Notice>
      {task.archiveState === "removed" ? "本次卸载归档已清理。" : "原归档已不存在。"}
      {task.archiveClearedAt && task.state === "failed" && "卸载时清理失败，后续已处理。原记录保留在日志中。"}
    </Notice>;
  if (!task.canCleanArchive)
    return <Notice tone="amber">原服务器登记已变化，无法从此处清理归档。</Notice>;
  if (task.archiveState === "cleanup_failed")
    return <Notice tone="red">{task.archiveDetail || "实例已卸载，归档清理失败。请重试清理。"}</Notice>;
  return <Notice>安装数据已在原服务器归档。确认不再需要后可清理。</Notice>;
}

function ArchiveCleanupDialog({ task, onClose, onRefresh }) {
  const [name, setName] = useState("");
  const [password, setPassword] = useState("");
  const [error, setError] = useState(null);
  const [busy, setBusy] = useState(false);
  const submitting = useRef(false);
  const form = useId();
  const ready = name === task.targetName && password && !busy && task.canCleanArchive;
  const submit = async (event) => {
    event.preventDefault();
    if (submitting.current || !ready) return;
    submitting.current = true;
    setBusy(true);
    setError(null);
    try {
      await post(`/tasks/${task.id}/cleanup-archive`, { password, confirmTargetName: name });
      await onRefresh();
      onClose();
    } catch (failure) {
      setError(failure);
    } finally {
      setPassword("");
      submitting.current = false;
      setBusy(false);
    }
  };
  return <Modal title="清理卸载归档" wide={false} onClose={onClose} busy={busy}
    footer={<OperationFooter busyLabel={busy && "正在核对并清理归档"}>
      <Button disabled={busy} onClick={onClose}>取消</Button>
      <Button className="button cleanup-confirm" type="submit" form={form} disabled={!ready}>永久删除</Button>
    </OperationFooter>}>
    <Facts rows={[["原实例", [task.targetName, task.version].filter(Boolean).join(" · ")],
      ["服务器", task.host], ["卸载时间", new Date(task.endedAt).toLocaleString("zh-CN", { hour12: false })]]} />
    <form id={form} onSubmit={submit}>
      <ArchiveConfirmation name={task.targetName} value={name} onChange={setName} disabled={busy} />
      <Field label="运维中心 admin 密码" type="password" value={password} disabled={busy}
        autoComplete="current-password" onChange={(event) => setPassword(event.target.value)} />
    </form>
    <ErrorNotice error={error} />
  </Modal>;
}

// Only the open dialog follows the detail endpoint. Coalesce ticks while a
// request is in flight so slow connections cannot reorder or starve updates.
export function TaskDialog(props) {
  const { task, onClose } = props;
  const [detail, setDetail] = useState(null);
  const [loadError, setLoadError] = useState(null);
  const refresh = useRef();
  useEffect(() => {
    const controller = new AbortController();
    const { signal } = controller;
    let last = null, pending = false, again = false;
    refresh.current = async () => {
      if (pending) {
        again = true;
        return;
      }
      pending = true;
      do {
        again = false;
        try {
          const next = await api("/tasks/" + encodeURIComponent(task.id) + "?logFrom=" + (last?.logEnd ?? 0), { signal });
          if (signal.aborted) return;
          last = mergeTaskDetail(last, next);
          setDetail(last);
          setLoadError(null);
        } catch (e) {
          if (!signal.aborted) setLoadError(e);
        }
      } while (again && !signal.aborted);
      pending = false;
    };
    return () => controller.abort();
  }, [task.id]);
  useEffect(() => { refresh.current(); }, [task]);

  const retry = () => refresh.current();
  if (detail?.id !== task.id) return (
    <Modal title={task.title || task.kind} className="task-dialog" onClose={onClose}
      footer={<OperationFooter busyLabel={!loadError && "正在读取任务详情"}>
        <Button onClick={onClose}>关闭</Button>
        {loadError && <Button primary onClick={retry}>重试</Button>}
      </OperationFooter>}>
      <ErrorNotice error={loadError} />
    </Modal>
  );
  return <TaskDialogContent {...props} task={detail} loadError={loadError} retryLoad={retry} />;
}

function TaskDialogContent({
  loadError,
  retryLoad,
  task,
  state,
  activeTargetTask,
  onOpenTask,
  onInspect,
  initialStage,
  onClose,
  onRefresh,
  onRestore,
  onAbort,
  onRepairPackage,
  onReleaseProtection,
  onStartSource,
  onCheckRuntime,
  onReconcile,
  onAutomation,
  onInstanceAdmin,
}) {
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const [cleaning, setCleaning] = useState(false);
  const rehearsal = task.restorePurpose === "rehearsal";
  const port = task.targetInstanceSnapshot?.port;
  const running = taskInProgress(task);
  const uninstalling = state.tasks.some((item) => item.kind === "uninstall" && item.targetId === task.targetId
    && ["queued", "running", "reconciliation_required", "reconciling"].includes(item.state));
  const awaitingDecision = task.state === "pending_acceptance" && task.status === "待验收" && !uninstalling;
  const registeredTarget = task.currentTarget === false ? null
    : state.instances.find((item) => item.id === task.targetId);
  const currentChange = registeredTarget?.latestChangeTaskId === task.id;
  const target = registeredTarget || task.targetInstanceSnapshot;
  const enterpriseMigration = task.kind === "migrate" &&
    (task.sameHostMigration || target?.deploymentAdapter === VENDOR_ENTERPRISE_ADAPTER);
  const retry = awaitingDecision && !task.portReturnPending && registeredTarget?.status === "待验收" && !registeredTarget.needsComposeRestart;
  const execute = async () => {
    setBusy(true);
    setError("");
    try {
      await post(`/tasks/${task.id}/retry-verification`);
      await onRefresh();
    } catch (error) {
      setError(error);
    } finally {
      setBusy(false);
    }
  };
  // A failed protection restore must keep the original operation's backup and
  // rollback package, including when the retry failed before its first write.
  const retryingProtection = task.kind === "restore" && task.state === "failed"
    && (task.inheritedProtectionTaskId || task.protectionTaskId);
  const protectionTask = retryingProtection
    ? state.tasks.find((item) => item.id === retryingProtection && item.targetId === task.targetId
      && item.targetBackupId === (task.targetBackupId || task.backupId))
    : task;
  const protectionId = protectionTask?.targetBackupId || protectionTask?.protectionBackups?.targetId;
  const protection = state.backups.find((item) => item.id === protectionId);
  const failedCheck = failedMigrationCheck(task);
  const needsPortCheck = task.portReturnBlocked || task.canReturnPort || task.portReturnPending
    || (failedCheck && task.sameHostMigration && ["taking_over", "taken_over"].includes(task.portPhase));
  const ambiguous = task.ambiguousRecovery || registeredTarget?.ambiguousRecovery;
  const resumeRollback = task.canResumeV2Rollback || task.canResumeRollback;
  const canRecover = !task.resumeOnly && !ambiguous && !activeTargetTask && !needsPortCheck && !task.rollbackBlockReason && protectionTask
    && currentProtection(state, protectionTask.id, registeredTarget, protection);
  const recovering = registeredTarget && protectionTask && activeTargetTask?.kind === "restore"
    && activeTargetTask.targetId === task.targetId && activeTargetTask.protectionTaskId === protectionTask.id;
  const restored = protectionTask && protectionId && state.tasks.find(item => item.kind === "restore"
    && item.state === "succeeded" && item.targetId === task.targetId && item.backupId === protectionId
    && (item.protectionTaskId === protectionTask.id
      || (task.kind === "migrate" && task.state === "succeeded" && ["recovery", "disaster"].includes(item.restorePurpose)
        && item.scope === "整体备份" && !item.protectionTaskId)));
  const reconnected = task.currentTarget === false && state.instances.find(item => item.recoveryTaskId === task.id);
  const originalFailure = task.state === "failed" && task.firstFailureTaskId !== task.id && task.firstFailureTaskId;
  const faultRetry = task.kind === "restore" && task.state === "failed" && (task.faultCopyBeforeRestore || protection?.recoveryCopy);
  const recoveryProgress = recovering ? `已发起目标保护备份还原，当前状态为「${activeTargetTask.status}」。`
    : restored ? "已用本任务的保护备份完成还原。"
    : ambiguous ? ambiguousRecoveryHint
    : faultRetry ? "本次副本创建于故障期间，不能用于解除故障。"
    : reconnected ? `原部署已重新接入为「${reconnected.name}」。请核对故障前的整体备份，无法原地还原时可用兼容备份在空机重建。` : "";
  const requiresReconciliation = task.state === "reconciliation_required" || !!task.recheckBackupId;
  const blockers = blockedAcceptance(task);
  const showIssue = blockers.length > 0 || failedCheck || requiresReconciliation || task.state === "failed"
    && (task.failureDiagnostic || task.failureReason || task.failureStage === "任务已终止" || task.migrationImpact || task.requiresPortReturn || resumeRollback
      || (registeredTarget?.requiresComponentRollback && registeredTarget.recoveryTaskId === task.id)
      || task.portReturnBlocked || task.upgradeRollbackError || recoveryProgress || task.upgradeRecovered);
  const resources = [];
  if (showIssue && onInspect && protection && (task.kind === "upgrade" || reconnected))
    resources.push({ type: "backup", id: protection.id, label: "查看保护备份" });
  if (showIssue && onInspect && (task.failureStage === "复核两端保护备份" || task.portReturnBlocked || failedCheck)) {
    for (const [id, label] of [[task.sourceBackupId, "查看 V2 备份"], [protectionId, "查看 V3 备份"]]) {
      if (id && state.backups.some(item => item.id === id))
        resources.push({ type: "backup", id, label });
    }
  }
  if (showIssue && onInspect && task.packageSnapshot?.id && /离线包|介质文件|解包文件/.test(task.failureReason)) {
    const media = state.packages.find(item => item.id === task.packageSnapshot.id);
    if (media) resources.push({ type: "media", id: media.id, label: "查看离线包 " + (media.version || "") });
  }
  const adminTask = registeredTarget?.adminAcceptanceTaskId;
  const adminTarget = adminTask ? awaitingDecision && adminTask === task.id : currentChange;
  const showAdminPassword = adminTarget && ["install", "migrate", "restore"].includes(task.kind)
    && registeredTarget?.canViewDataEaseAdmin;
  const showAdminSave = currentChange && task.kind === "migrate" && registeredTarget?.usesMigratedAdmin
    && registeredTarget.canSaveDataEaseAdmin;
  const showAdminReset = adminTarget && task.kind === "restore" && awaitingDecision && registeredTarget?.canResetDataEaseAdmin;
  if (cleaning && task.canCleanArchive)
    return <ArchiveCleanupDialog task={task} onRefresh={onRefresh} onClose={() => setCleaning(false)} />;
  const stoppedSource = task.canStartSource && state.instances.find((item) =>
    item.id === task.instanceId && item.status === "已停止" && !item.recoveryRequired);
  const verifyPlugin = task.canVerifyPluginRuntime && currentChange && registeredTarget;
  const contextActions = (verifyPlugin || stoppedSource || originalFailure || resumeRollback
    || task.canReleaseProtection || task.canCleanArchive || canRecover || recovering || restored || requiresReconciliation || awaitingDecision || task.canReturnPort || showAdminPassword || showAdminSave || showAdminReset) ? (
    <>
      {task.canCleanArchive && <Button icon="trash" disabled={busy || !!activeTargetTask}
        onClick={() => setCleaning(true)}>清理卸载归档</Button>}
      {recovering && <Button onClick={() => onOpenTask(activeTargetTask.id)}>查看恢复进度</Button>}
      {restored && !recovering && <Button onClick={() => onOpenTask(restored.id)}>查看还原任务</Button>}
      {originalFailure && <Button onClick={() => onOpenTask(originalFailure)}>查看首次失败任务</Button>}
      {resumeRollback && !task.rollbackBlockReason && (
        <Button disabled={busy || !!loadError || !!activeTargetTask} onClick={() => onAbort(task)}>继续回退升级</Button>
      )}
      {canRecover && (
        <Button onClick={() => onRestore(protection, task.targetId, protectionTask.id, protectionTask.rollbackPackageId)}>
          {retryingProtection ? "重试还原目标保护备份" : "还原目标保护备份"}
        </Button>
      )}
      {task.canReleaseProtection && <Button disabled={busy} onClick={() => onReleaseProtection(task)}>放弃回退保护</Button>}
      {requiresReconciliation && (
        <Button onClick={() => onReconcile(task)}>{task.recheckBackupId ? "重新核查端口" : "核查执行状态"}</Button>
      )}
      {verifyPlugin && (
        <Button disabled={busy || !!activeTargetTask} onClick={() => onCheckRuntime(registeredTarget)}>重新核验运行状态</Button>
      )}
      {stoppedSource && (
        <Button disabled={busy} onClick={() => onStartSource(stoppedSource)}>启动原 V2</Button>
      )}
      {task.canReturnPort && !uninstalling && (
        <Button disabled={busy} onClick={() => onAbort(task, true)}>
          {portReturnLabel(task)}
        </Button>
      )}
      {awaitingDecision && !task.portReturnPending && !task.rollbackBlockReason && (
        <Button disabled={busy || !!loadError} onClick={() => onAbort(task)}>
          {task.v2ComponentUpgrade || task.apisixUpgrade ? "回退升级" : "停止目标并结束任务"}
        </Button>
      )}
      {showAdminPassword && <Button onClick={() => onInstanceAdmin(registeredTarget, "initial-admin")}>查看管理员密码</Button>}
      {showAdminSave && <Button onClick={() => onInstanceAdmin(registeredTarget, "save-admin")}>保存已有密码</Button>}
      {showAdminReset && <Button onClick={() => onInstanceAdmin(registeredTarget, "reset-admin", task.id)}>重置管理员密码</Button>}
    </>
  ) : null;
  const timeLabel = task.startedAt ? "开始时间" : "提交时间";
  const taskTime = task.startedAt || task.createdAt
    ? new Date(task.startedAt || task.createdAt).toLocaleString("zh-CN", { hour12: false })
    : task.date || "—";
  return (
    <>
      <Modal
        title={task.title || task.name || task.kind}
        onClose={onClose}
        busy={busy}
        className="task-dialog"
        helpTopic={task.state === "failed" ? "troubleshooting" : "tasks"}
        footer={
          <OperationFooter contextActions={contextActions} busyLabel={busy ? "正在提交核验" : null}>
            <Button disabled={busy} onClick={onClose}>
              关闭
            </Button>
            {retry && (
              <Button primary disabled={busy} onClick={() => execute()}>
                重新核验
              </Button>
            )}
          </OperationFooter>
        }
      >
        <div className="task-dialog-content">
          <div className="task-summary">
            <Badge tone={running ? "blue" : task.status === "失败" ? "red" : taskResult(task) === "成功" ? "green" : "amber"}>
              {taskResultLabel(task) || "未知"}
            </Badge>
            <dl>
              {(task.kind === "migrate" ? [
                ["V2 源实例", task.instanceName || task.instanceSnapshot?.name],
                ["V3 目标实例", target?.name || task.targetName],
              ] : [["操作实例", target?.name || task.targetName || task.instanceName]]).map(([label, value]) => (
                <div className="task-summary-instance" key={label}>
                  <dt>{label}</dt><dd title={value}>{value || "—"}</dd>
                </div>
              ))}
              <div className="task-summary-time"><dt>{timeLabel}</dt><dd>{taskTime}</dd></div>
              <div className="task-summary-id"><dt>任务编号</dt><dd>{task.id}</dd></div>
            </dl>
          </div>
          <TaskExecution task={task} active={running} initialStage={initialStage} />
          <div className="task-context" tabIndex={0} role="region" aria-label="补充任务信息">
            {loadError && <Notice tone="amber">详情更新失败，当前显示上次结果。<Button onClick={retryLoad}>重试</Button></Notice>}
            {task.checkLegacyV2Rollback && !task.upgradeRecovered && !task.upgradeRollbackError && <Notice tone="amber">
              旧版 V2 升级任务。回退前会检查原 MySQL 目录标识和停库记录。缺少记录时请保留原机，校验升级前整体备份后在空服务器重建 V2。
            </Notice>}
            {task.rollbackBlockReason && <Notice tone="amber">
              {task.rollbackBlockReason}
              {task.rollbackRepairPackageId && <Button small disabled={busy || !!loadError}
                onClick={() => onRepairPackage(task.rollbackRepairPackageId, task.rollbackBlockReason)}>补回离线包</Button>}
            </Notice>}
            {task.kind === "uninstall" && !running && task.archiveState &&
              (task.state === "succeeded" || task.failureStage === "清理本次卸载归档") ? (
              <ArchiveResult task={task} />
            ) : showIssue ? (
              <TaskIssue task={task} canRetry={retry} canRecover={canRecover} target={registeredTarget} protection={protection} recoveryProgress={recoveryProgress}
                retryingProtection={retryingProtection} blockers={blockers} resources={resources} onInspect={onInspect} />
            ) : task.error && <Notice tone="red">{task.error}</Notice>}
            {task.kind === "backup" && task.backupAutomationNotice && (
              <Notice tone={task.needsAttention ? "amber" : "blue"}>
                {task.backupAutomationNotice}
                {!running && !activeTargetTask && registeredTarget?.canManageAutomation && onAutomation &&
                  <Button small onClick={() => onAutomation(registeredTarget.id)}>管理自动任务</Button>}
              </Notice>
            )}
            <BusinessComparison rows={task.businessComparison} />
            {task.state === "succeeded" && ["migrate", "restore", "install", "upgrade", "plugin"].includes(task.kind) && (
              !currentChange ? (
                <Notice>
                  {restored ? "目标实例已还原到本次迁移前的状态。"
                    : "目标实例已有后续变更，请在实例管理中查看当前状态。"}
                </Notice>
              ) : (
                <Notice>
                  {rehearsal ? "演练核验通过，自动任务保持暂停。" : "运行核验通过，自动任务在本次操作结束时已暂停。"}
                  {port && !registeredTarget?.needsComposeRestart && `业务端口 ${port}。`}
                  {task.kind === "migrate" && (
                    <span>
                      {enterpriseMigration && "若只有 admin 能登录，请用 admin 核对 V3 企业授权，失效时导入 V3 授权文件。"}
                      请核对 V3 用户权限、仪表板和数据源，再恢复自动任务。
                    </span>
                  )}
                  {!activeTargetTask && registeredTarget?.canManageAutomation && onAutomation && (
                    <Button small onClick={() => onAutomation(task.targetId)}>
                      管理自动任务
                    </Button>
                  )}
                </Notice>
              )
            )}
            {task.automationResult && (
              <>
                <Notice>
                  {task.automationResult.schedulingSuspended
                    ? task.automationResult.runningJobs > 0
                      ? `后续自动调度已暂停，核验时仍有 ${task.automationResult.runningJobs} 个已开始的任务在执行。`
                      : "自动调度已暂停。"
                    : "仅所选任务获准运行，应用重启后需要重新授权。"}
                </Notice>
                <CheckResults checks={task.automationResult.jobs
                  .filter((job) => job.category !== "unsupported")
                  .map((job) => ({ title: job.name, status: "passed", detail: job.enabled ? "已恢复调度" : "后续调度已暂停" }))} />
              </>
            )}
            {task.status === "待验收" && uninstalling && <Notice>该实例正在处理卸载，请在任务中心查看卸载任务。</Notice>}
            {awaitingDecision && registeredTarget?.needsComposeRestart && (
              <Notice tone="amber">该任务使用旧版端口配置。请终止任务，核对网络后重新执行。</Notice>
            )}
            {(awaitingDecision || task.state === "succeeded") && task.kind === "restore" && !showAdminPassword && (
              <p>{task.restoredAdminAccount === true ? "本次还原使用备份时的 DataEase 账号和密码。"
                : task.restoredAdminAccount === false ? "本次还原保留目标原有的 DataEase 账号和密码。"
                : "请核对还原后的 DataEase 管理员密码。"}
                {showAdminReset && "忘记密码可在此重置。"}</p>
            )}
            <ErrorNotice error={error} />
            <details className="task-compact-meta">
              <summary>任务信息</summary>
              <Facts rows={[[timeLabel, taskTime], ["任务编号", task.id]]} />
            </details>
          </div>
        </div>
      </Modal>

    </>
  );
}

const automationLabels = { sync: "数据同步", reports: "定时报告", alerts: "阈值告警", unsupported: "其他任务" };
export function AutomationDialog({ instance, onClose, onQueued }) {
  const loadGeneration = useRef(0);
  const [catalog, setCatalog] = useState(null),
    [selected, setSelected] = useState([]),
    [confirmName, setConfirmName] = useState(""),
    [busy, setBusy] = useState(false),
    [error, setError] = useState("");
  const { progress, submit, reset } = useTaskSubmission();
  const load = async () => {
    const generation = ++loadGeneration.current;
    setBusy(true); setError(""); setCatalog(null); setSelected([]); setConfirmName(""); reset();
    try {
      const actual = await api(`/instances/${instance.id}/automation`);
      if (generation !== loadGeneration.current) return;
      setCatalog(actual);
      setSelected(actual.jobs.filter((job) => job.enabled && job.available).map((job) => job.id));
    } catch (failure) {
      if (generation === loadGeneration.current) { setCatalog(null); setError(failure); }
    }
    finally { if (generation === loadGeneration.current) setBusy(false); }
  };
  useEffect(() => { load(); return () => { loadGeneration.current++; }; }, [instance.id]);
  const alreadyPaused = catalog?.schedulingSuspended ?? catalog?.schedulersPaused;
  const unchanged = catalog && (selected.length
    ? catalog.jobs.every((job) => Boolean(job.enabled) === selected.includes(job.id))
    : alreadyPaused);
  const pausing = catalog && !unchanged && (!selected.length ||
    catalog.jobs.some((job) => job.enabled && !selected.includes(job.id)));
  const updateSelection = (selection) => {
    setConfirmName("");
    setSelected(selection);
    reset();
  };
  const confirm = async () => {
    if (!catalog || busy || unchanged || confirmName !== instance.name) return;
    setBusy(true); setError("");
    try {
      const result = await submit({
        kind: "automation", sourceId: instance.id, automationSnapshot: catalog.snapshot,
        selectedJobs: selected, confirmTargetName: confirmName,
      });
      if (result?.task) onQueued(result.task);
    } catch (failure) { setError(failure); }
    finally { setBusy(false); }
  };
  return (
    <Modal title="管理自动任务" helpTopic="automation" busy={busy} busyLabel={progress ? null : "读取实际调度状态"} onClose={onClose} actions={<>
      <Button disabled={busy} onClick={onClose}>取消</Button>
      <Button disabled={busy} onClick={load}>刷新实际状态</Button>
      <Button primary disabled={busy || progress?.state === "uncertain" || !catalog || unchanged || confirmName !== instance.name} onClick={confirm}>
        {unchanged ? (selected.length ? "未更改选择" : catalog?.runningJobs > 0 ? "已暂停后续调度" : "已全部暂停") : selected.length ? "确认恢复所选任务" : "确认全部暂停"}
      </Button>
    </>}>
      <Facts rows={[["操作实例", instance.name], ["环境", instance.environment || instance.tag || "—"], ["服务器", instance.host || "—"]]} />
      <ErrorNotice error={error} />
      {catalog && <>
        <Notice>
          {!alreadyPaused && catalog.runningJobs > 0 && <>有 {catalog.runningJobs} 个任务正在执行。可立即暂停后续调度，调整恢复范围请等执行结束后刷新。<br /></>}
          {alreadyPaused && catalog.runningJobs > 0 && <>后续调度已暂停，仍有 {catalog.runningJobs} 个任务在执行。确认恢复后会等待它们结束，最多等 2 分钟。<br /></>}
          仅勾选的任务会按计划执行，错过的任务不会补跑。同步会写入目标数据源，报告和告警可能发给原接收人。
        </Notice>
        <div className="automation-selection-heading">
          <strong>已选择 {selected.length} 项</strong>
          <Button small disabled={!selected.length} onClick={() => updateSelection([])}>清空选择</Button>
        </div>
        {Object.entries(automationLabels).filter(([category]) => category !== "unsupported").map(([category, label]) => {
          const jobs = catalog.jobs.filter((job) => job.category === category);
          return <section className="automation-category" key={category}>
            <h3 className="section-title">{label} <span className="muted">{jobs.length} 项</span></h3>
            {jobs.length ? jobs.map((job) => <div className="automation-job" key={job.id}>
              <Check checked={selected.includes(job.id)} disabled={!job.available}
                onChange={(checked) => updateSelection(checked ? [...selected, job.id] : selected.filter((id) => id !== job.id))}>
                {job.name}
              </Check>
              <Badge tone={job.enabled ? "green" : "gray"}>{job.enabled ? "已获调度授权" : "保持暂停"}</Badge>
              <p className="muted">{job.available ? `任务 ${job.taskId} · 下一计划时点 ${job.nextRunAt ? new Date(job.nextRunAt).toLocaleString("zh-CN", { hour12: false }) : "—"}` : job.reason}</p>
            </div>) : <p className="muted">未发现已注册的{label}计划。</p>}
          </section>;
        })}
        {catalog.jobs.some((job) => job.category === "unsupported") && (
          <p className="muted">另有 {catalog.jobs.filter((job) => job.category === "unsupported").length} 项系统或暂不支持的计划，继续保持暂停。</p>
        )}
        {pausing
          ? <Notice tone="amber">{selected.length
            ? "核验通过前仍按原计划执行。需要先暂停全部任务时，请清空选择并确认暂停。"
            : "先暂停后续调度，再核验结果。已开始的任务会继续运行。"}</Notice>
          : <Notice>应用重启后，所有自动任务会重新暂停。任务已停用、过期或缺少企业授权时，请先在 DataEase 处理。</Notice>}
        {!unchanged && <Field label={`输入“${instance.name}”确认目标`} value={confirmName}
          onChange={(event) => setConfirmName(event.target.value)} autoComplete="off" />}
      </>}
      {progress && <SubmissionProgress progress={progress} />}
    </Modal>
  );
}
