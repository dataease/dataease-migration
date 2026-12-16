import React, { useContext, useEffect, useId, useRef, useState } from "react";
import { Badge } from "./ui";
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
  DatabaseFields,
  Facts,
  CheckResults,
  Elapsed,
  SubmissionProgress,
  taskInProgress,
} from "./components";
import { api, post, put, uploadFile } from "./api";
import { useTaskSubmission } from "./useTaskSubmission";
import { INSTANCE_ENVIRONMENTS, VENDOR_ENTERPRISE_ADAPTER, instanceEnvironment } from "./instanceEnvironment";
import TaskExecution from "./TaskExecution";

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
    if (
      session.setupRequired &&
      (password.length < 8 || password.length > 256 || password !== confirm)
    ) {
      setError("请设置 8–256 个字符的密码，并确认两次输入一致。");
      return;
    }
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
              <details className="setup-code-help">
                <summary>如何获取初始化码？</summary>
                <p>在服务器上按部署方式执行，服务重启后请重新获取。</p>
                <strong>Docker Compose 部署目录</strong>
                <code>docker compose exec migration setup-code</code>
                <strong>单独运行 Docker 容器</strong>
                <code>docker exec dataease-migration setup-code</code>
                <p>使用 JAR 时，请查看运维数据目录下的 setup-code 文件。</p>
              </details>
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
    if (newPassword.length < 8 || newPassword !== confirm) {
      setError("新密码至少 8 个字符，且两次输入应一致。");
      return;
    }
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
    [advanced, setAdvanced] = useState(false),
    [busy, setBusy] = useState(false),
    [error, setError] = useState("");
  const epoch = useRef(0);
  const resultPanel = useRef(null);
  const installPaths = config.connection === "local" ? localInstallPaths : defaultInstallPaths;
  const directory = config.path?.trim().replace(/\/+$/, "");
  const unmounted = containerized && localManagement && config.connection === "local" && directory?.startsWith("/")
    && ![installPaths.v2, installPaths.v3].some((path) => path.startsWith(directory));
  useEffect(() => {
    if (probe) resultPanel.current?.scrollIntoView({ block: "nearest" });
  }, [probe]);
  const change = (setter, value) => {
    epoch.current += 1;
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
      setError(hostOnly ? "请填写服务器名称并选择环境标识。" : "请填写实例名称并选择环境标识。");
      return;
    }
    if (!hostOnly && !instance && !directory?.startsWith("/")) {
      setError("请输入或选择 DataEase 安装目录的绝对路径。");
      return;
    }
    const requestEpoch = epoch.current;
    setBusy(true);
    setError("");
    try {
      const { dbUser, dbPassword, keyName, ...ssh } = credentials;
      const authentication = config.connection === "ssh" ? ssh : {};
      if (instance) {
        if (!hostOnly) Object.assign(authentication, { dbUser, dbPassword });
        const updated = await put(`/instances/${instance.id}/connection`, {
          instanceRevision: instance.revision ?? 0,
          ...(pairing ? { connection: "ssh", host: config.host.trim() } : {}),
          credentials: authentication,
        });
        await onSaved(updated);
        return;
      }
      const target = {
        name: config.name, environment: config.environment, connection: config.connection,
        host: config.connection === "local" ? "127.0.0.1" : config.host,
      };
      if (!hostOnly) target.path = directory;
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
      if (error.status === 410) setProbe(null);
      setError(error);
    } finally {
      setBusy(false);
    }
  };
  const detected = probe?.instance;
  return (
    <Modal
      title={instance ? `连接设置 · ${instance.name}` : registerHost ? "添加服务器" : "接入已有实例"}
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
            disabled={busy}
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
      {!instance && !localHost && !remoteOnly && (registerHost ? !localManagement : localManagement || !containerized) && (
        <Field label="连接方式">
          <Select
            aria-label="连接方式"
            value={config.connection}
            onChange={(event) => {
              const connection = event.target.value;
              if (connection === config.connection) return;
              const path = connection === "local" ? adoptionPath || localInstallPaths.v3 : defaultInstallPaths.v3;
              change(setConfig, { ...config, connection, path });
            }}
          >
            <option value="ssh">{containerized ? "服务器 · SSH" : "远程服务器 · SSH"}</option>
            <option value="local">运维中心所在服务器</option>
          </Select>
        </Field>
      )}
      {config.connection === "local" ? (
        <Notice>
          {localManagement ? "直接读取运维中心所在服务器的安装目录，无需 SSH。"
            : containerized ? "可先登记本机，无需 SSH。安装或还原前，再连接运维中心所在的宿主机。"
            : hostOnly ? "通过运维中心服务运行账户验证本机连接。" : "本机指运维中心服务所在的服务器，由服务运行账户读取安装目录。"}
        </Notice>
      ) : (
        <Field
          label={pairing ? "宿主机 IP / 主机名" : "服务器 IP / 主机名"}
          hint={pairing ? "填写运维中心所在服务器的内网地址。验证通过后，安装和还原会复用此连接。"
            : !remoteOnly && containerized && !localManagement && !hostOnly && !instance ? "接入本机时，请填写宿主机的内网地址。" : undefined}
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
        saved={!!instance && !pairing}
      />
      {!hostOnly && !instance ? (
        <div className="field">
          <span><label htmlFor="adopt-directory">已有安装目录</label></span>
          <Select id="adopt-directory" aria-label="已有安装目录" pickerLabel="选择目录" placeholder="输入安装目录的绝对路径" value={config.path}
            aria-describedby={unmounted ? "adopt-mount-hint" : undefined}
            onChange={(event) => change(setConfig, { ...config, path: event.target.value })}>
            {[installPaths.v2, installPaths.v3].map((path) => <option key={path} value={path}>{path}</option>)}
          </Select>
          {unmounted && <small id="adopt-mount-hint">此目录尚未挂载。请在运维中心的 .env 中设置对应的 OPERATIONS_LOCAL_V2_DIR 或 OPERATIONS_LOCAL_V3_DIR，再执行 docker compose up -d。</small>}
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
      {detected && (
        <section className="discovery-result" ref={resultPanel} role="status">
          <strong>实例识别成功</strong>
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
        </section>
      )}
      <ErrorNotice error={error} />
    </Modal>
  );
}
export function UploadDialog({ kind, onClose, onSaved }) {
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
      const result = await uploadFile(
        kind === "backup" ? "/backups/import" : "/packages",
        form,
        (update) => setTransfer((current) => ({ ...current, ...update })),
      );
      await onSaved(result);
    } catch (error) {
      setError(error);
    } finally {
      setTransfer(null);
    }
  };
  return (
    <Modal
      title={
        kind === "backup"
          ? "导入备份"
          : kind === "plugin"
            ? "上传插件包"
            : "上传离线包"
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
                  : ".tar.gz,.tgz,.zip,.gz"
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
          hint="填写导出时设置的密码；原平台直接下载的旧备份留空，且只能回到原平台导入。"
        />
      )}
      <Notice>
        {kind === "backup"
          ? "校验密码、备份清单和全部文件后入库。导入不会修改实例，也不会继承原来的演练或异机保护状态。"
          : "服务端计算 SHA-256、检查归档内容与能力清单；不从文件名推断兼容性。"}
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
    if (
      password.length < 8 ||
      password.length > 256 ||
      password !== confirmation
    )
      return setError("备份密码须为 8–256 个字符，且两次输入一致。");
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

export function InstanceAdminDialog({ instance, uninstall, reset, acceptanceTaskId, onClose, onQueued, onChanged }) {
  const [password, setPassword] = useState("");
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

  const confirm = async (event) => {
    event.preventDefault();
    if (!password || submitting.current || initialAdmin) return;
    submitting.current = true;
    setBusy(true);
    setError("");
    try {
      const action = uninstall ? "uninstall" : reset ? "reset-admin" : "initial-admin";
      const result = await post(`/instances/${instance.id}/${action}`, reset
        ? { password, confirmTargetName: instance.name, instanceRevision: instance.revision, acceptanceTaskId }
        : { password });
      if (uninstall) onQueued(result);
      else {
        setInitialAdmin(result);
        if (reset) onChanged?.();
      }
    } catch (failure) {
      setError(failure);
    } finally {
      submitting.current = false;
      setPassword("");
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
    <Modal title={uninstall ? "卸载 DataEase" : reset ? "重置 DataEase 管理员密码" : "查看 DataEase 管理员密码"} wide={false}
      onClose={onClose} busy={busy}
      busyLabel={uninstall ? "正在处理" : reset ? "正在重置密码并验证登录" : "正在核对实例并验证登录"}
      actions={
        <>
          <Button type="button" onClick={onClose} disabled={busy}>{initialAdmin ? "关闭" : "取消"}</Button>
          {!initialAdmin && (
            <Button primary type={uninstall ? "button" : "submit"} form={uninstall ? undefined : formId}
              disabled={busy || !password} onClick={uninstall ? confirm : undefined}>
              {busy ? "正在确认…" : uninstall ? "确认卸载" : reset ? "重置并验证" : "验证并查看"}
            </Button>
          )}
        </>
      }>
      <Facts rows={[["实例", instance.name], ["服务器", instance.host]]} />
      {uninstall && (
        <Notice tone="amber">移除实例容器、专用网络和当前独占镜像，归档原数据。历史版本与共享镜像保留。保留服务器登记、连接设置、Docker 和 Compose。卸载最后一个实例后，服务器显示为「未安装」。</Notice>
      )}
      {reset && !initialAdmin && <Notice tone="amber">此操作会替换目标实例的 DataEase admin 密码。新密码登录验证通过后可查看。</Notice>}
      {initialAdmin ? (
        <>
          <Facts rows={[["用户名", initialAdmin.username]]} />
          <Field label={reset ? "已验证的新密码" : "已验证的密码"}
            value={initialAdmin.password} readOnly autoComplete="off" ref={resultInput} />
          <div className="button-row">
            <Button small onClick={copy}>复制密码</Button>
            {copyStatus && <span role="status">{copyStatus}</span>}
          </div>
        </>
      ) : uninstall ? passwordField : <form id={formId} onSubmit={confirm}>{passwordField}</form>}
      <ErrorNotice error={error} />
    </Modal>
  );
}

function MigrationIssue({ task, canRecover, target }) {
  const openLogs = useContext(OpenPlatformLogs);
  const diagnostic = task.failureDiagnostic;
  const recovery = canRecover ? "如需回退，使用下方的「还原目标保护备份」。"
    : task.dataChanged && task.currentTarget === false ? "当前目标与任务记录不再对应，请先核对实例和恢复点。"
    : task.dataChanged && target && !target.recoveryRequired ? "请以实例管理中的当前状态为准。"
    : task.dataChanged ? "请先核对当前目标和保护备份，避免重复覆盖。" : "";
  return (
    <section className="migration-issue" role="alert" aria-label="迁移失败诊断">
      <div className="migration-issue-head">
        <strong>失败 · {task.failureStage || diagnostic?.step || "迁移"}{diagnostic?.code && <span> · {diagnostic.code}</span>}</strong>
        {diagnostic?.reference && openLogs && (
          <button type="button" className="link" onClick={() => openLogs(diagnostic.reference)}>查看对应平台日志</button>
        )}
      </div>
      <div className="migration-issue-reason">{diagnostic?.reason || task.failureReason || task.error}</div>
      {diagnostic?.check && <div className="migration-observation">{diagnostic.check}</div>}
      <div><b>影响</b>{task.migrationImpact}</div>
      {(diagnostic?.advice || recovery) && <div><b>建议</b>{diagnostic?.advice}{recovery}</div>}
    </section>
  );
}

export function TaskDialog({
  task,
  state,
  initialStage,
  onClose,
  onRefresh,
  onRestore,
  onAbort,
  onReconcile,
  onAutomation,
  onInstanceAdmin,
}) {
  const [releaseChoice, setReleaseChoice] = useState(null);
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const acceptance = task.acceptance || {};
  const plannedInstall = task.kind === "install" && !!task.installAccess;
  const plannedMigration = task.kind === "migrate" && !!task.migrationAccess;
  const releaseMode = plannedMigration ? acceptance.releaseMode ?? task.migrationAccess
    : releaseChoice ?? acceptance.releaseMode ?? "isolated";
  const installedPort = plannedInstall && task.targetInstanceSnapshot?.port;
  const businessEntry = task.targetInstanceSnapshot?.port ? `业务端口 ${task.targetInstanceSnapshot.port}` : "业务入口";
  const acceptanceReady = acceptance.automatedPassed === true;
  const running = taskInProgress(task);
  const uninstalling = state.tasks.some((item) => item.kind === "uninstall" && item.targetId === task.targetId
    && ["queued", "running", "reconciliation_required", "reconciling"].includes(item.state));
  const awaitingDecision = task.status === "待验收" && !uninstalling;
  const registeredTarget = task.currentTarget === false ? null
    : state.instances.find((item) => item.id === task.targetId);
  const target = registeredTarget || task.targetInstanceSnapshot;
  const migrationReminder = task.sameHostMigration || target?.deploymentAdapter === VENDOR_ENTERPRISE_ADAPTER
    ? "请核对迁移结果和 V3 企业授权。自动核验不含授权检查。"
    : "请确认迁移结果。";
  const retryInstall = plannedInstall && awaitingDecision && registeredTarget?.status === "待验收"
    && registeredTarget.accessMode === "isolated";
  const execute = async (action, mode = releaseMode) => {
    setBusy(true);
    setError("");
    try {
      await post(`/tasks/${task.id}/acceptance/${action}`, action === "complete"
        ? { releaseMode: mode, confirmRelease: true } : {});
      await onRefresh();
    } catch (error) {
      setError(error);
    } finally {
      setBusy(false);
    }
  };
  const protectionId = task.targetBackupId || task.protectionBackups?.targetId;
  const protection = state.backups.find((item) => item.id === protectionId);
  const canRecover = registeredTarget?.recoveryRequired && task.status === "失败" && task.dataChanged
    && protection && protection.restoreMode !== "manual"
    && state.tasks.find((item) => item.targetId === task.targetId && item.currentTarget !== false && item.dataChanged)?.targetBackupId === protectionId;
  const requiresReconciliation = task.state === "reconciliation_required";
  const migrationIssue = task.kind === "migrate" && task.state === "failed" && task.migrationImpact;
  const showAdminPassword = ["install", "migrate", "restore"].includes(task.kind)
    && registeredTarget?.canViewDataEaseAdmin;
  const showAdminReset = task.kind === "restore" && awaitingDecision && registeredTarget?.canResetDataEaseAdmin;
  const contextActions = (canRecover || requiresReconciliation || awaitingDecision || showAdminPassword || showAdminReset) ? (
    <>
      {canRecover && (
        <Button onClick={() => onRestore(protection, task.targetId, task.id, task.rollbackPackageId)}>
          还原目标保护备份
        </Button>
      )}
      {requiresReconciliation && (
        <Button onClick={() => onReconcile(task)}>核查执行状态</Button>
      )}
      {awaitingDecision && (
        <Button disabled={busy} onClick={() => onAbort(task)}>
          {task.v2ComponentUpgrade ? "回退并结束验收" : "停止并结束验收"}
        </Button>
      )}
      {showAdminPassword && <Button onClick={() => onInstanceAdmin(registeredTarget, "initial-admin")}>查看管理员密码</Button>}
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
        footer={
          <OperationFooter contextActions={contextActions} busyLabel={busy ? "正在提交验收" : null}>
            <Button disabled={busy} onClick={onClose}>
              关闭
            </Button>
            {retryInstall && (
              <Button primary disabled={busy} onClick={() => execute("complete")}>
                {releaseMode === "open" ? "重新核验并开放" : "重新核验并保持隔离"}
              </Button>
            )}
            {awaitingDecision && !plannedInstall && (
              <Button primary disabled={busy || !acceptanceReady} onClick={() => execute("complete")}>
                {plannedMigration
                  ? releaseMode === "open" ? "确认验收并开放" : "确认验收并保持隔离"
                  : releaseMode === "open" ? "完成验收并开放访问" : "完成验收，保持隔离"}
              </Button>
            )}
          </OperationFooter>
        }
      >
        <div className="task-dialog-content">
          <div className="task-summary">
            <Badge tone={running ? "blue" : task.status === "失败" ? "red" : task.status === "成功" ? "green" : "amber"}>
              {task.status || "未知"}
            </Badge>
            <dl>
              {(task.kind === "migrate" ? [
                ["源实例", task.instanceName || task.instanceSnapshot?.name],
                ["目标实例", target?.name || task.targetName],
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
            {migrationIssue
              ? <MigrationIssue task={task} canRecover={canRecover} target={registeredTarget} />
              : task.upgradeRecovered
              ? <Notice>已回退到升级前的版本和数据，实例保持隔离运行。</Notice>
              : task.error && <Notice tone="red">{task.error}</Notice>}
            {((task.status === "失败" && !migrationIssue && !task.upgradeRecovered && !["release", "backup", "check", "service", "uninstall"].includes(task.kind)) ||
              task.state === "reconciliation_required") && (
              <Notice tone="amber">
                {task.state === "reconciliation_required"
                  ? "执行是否结束尚未确认，请先核查现场状态，暂不重试或恢复。"
                  : task.kind === "automation"
                    ? "自动任务变更未完成。请刷新实时清单核对调度状态，已经开始的任务可能继续执行。"
                  : task.pendingTargetRemoved
                    ? "未创建 V3，已撤销临时登记。核对源 V2 状态并处理失败原因后可重试。"
                  : task.sameHostMigration
                    ? "源 V2 数据保留。请在实例管理核对源应用状态，必要时启动原 V2。若已创建独立 V3，可检查失败日志后卸载该 V3 再重试。"
                  : task.incompleteDeployment
                    ? "如需重试，请先在实例详情中核对目标，选择「卸载 DataEase」归档本次部署。服务器将保留，可重新安装或还原。"
                  : task.dataChanged
                    ? canRecover
                      ? "目标已发生变更，未自动回滚。可使用本任务保留的目标保护备份恢复变更前状态。"
                      : registeredTarget && !registeredTarget.recoveryRequired
                        ? "目标已完成后续处理。当前状态见实例管理。"
                        : "请核对目标状态与可用恢复点。"
                    : "请核对失败原因和实例状态，再重新发起操作。"}
              </Notice>
            )}
            {task.kind === "release" && task.state === "succeeded" && (
              <Notice>业务入口已开放并通过核验，自动任务保持暂停。</Notice>
            )}
            {task.state === "succeeded" &&
              ["migrate", "restore", "install", "upgrade", "plugin"].includes(
                task.kind,
              ) && (
                <Notice>
                  {task.restorePurpose === "rehearsal" ? "演练已通过，业务入口关闭，自动任务继续暂停。"
                    : acceptance.releaseMode === "open"
                      ? installedPort ? `安装完成，业务端口 ${installedPort} 已开放。自动任务保持暂停。` : "业务入口已开放，可按需恢复自动任务。"
                      : plannedInstall
                        ? "安装完成，业务端口保持关闭。需要时可在实例管理中点击「开放业务访问」。"
                        : "已保持隔离运行，业务入口关闭，自动任务继续暂停。"}
                  {task.acceptance?.releaseMode === "open" && registeredTarget?.canManageAutomation && onAutomation && (
                    <Button small onClick={() => onAutomation(task.targetId)}>
                      管理自动任务
                    </Button>
                  )}
                </Notice>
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
            {retryInstall && releaseMode === "open" && (
              <Button small disabled={busy} onClick={() => execute("complete", "isolated")}>
                重新核验并保持隔离
              </Button>
            )}
            {awaitingDecision && plannedMigration && (
              <Notice tone={acceptanceReady ? "blue" : "amber"}>
                {!acceptanceReady ? (
                  <>
                    请先处理未通过的核验项，业务验收尚未完成。
                    <Button small disabled={busy} onClick={() => execute("check")}>重新核验</Button>
                  </>
                ) : releaseMode === "open" ? (
                  <>
                    {migrationReminder}复核通过后开放 V3 {businessEntry}，自动任务保持暂停。
                    {task.stages?.some((stage) => stage.status === "failed") && (
                      <Button small disabled={busy} onClick={() => execute("complete", "isolated")}>
                        改为验收并保持隔离
                      </Button>
                    )}
                  </>
                ) : task.restorePurpose === "rehearsal"
                  ? migrationReminder + "演练环境继续隔离，自动任务保持暂停。"
                  : migrationReminder + "V3 将保持隔离，之后可在实例管理中开放业务访问。"}
              </Notice>
            )}
            {awaitingDecision && !plannedInstall && !plannedMigration && (
              <section className="lc-acceptance">
                <h3>{task.restorePurpose === "rehearsal" ? "演练验收" : "验收后的访问策略"}</h3>
                {task.kind === "restore" && !registeredTarget?.canViewDataEaseAdmin && (
                  <p>{task.restoredAdminAccount ? "请使用备份时的 DataEase 管理员密码。" : "请使用还原前的 DataEase 管理员密码。"}
                    {showAdminReset && "忘记密码可在此重置。"}</p>
                )}
                {!acceptanceReady && (
                  <div className="button-row">
                    <Button disabled={busy} onClick={() => execute("check")}>重新核验</Button>
                  </div>
                )}
                {task.restorePurpose !== "rehearsal" && <Field label="访问策略">
                  <Select aria-label="验收后的访问策略" value={releaseMode}
                    onChange={(event) => setReleaseChoice(event.target.value)}>
                    <option value="isolated">保持隔离</option>
                    <option value="open">开放业务访问</option>
                  </Select>
                </Field>}
                <Notice>
                  {task.restorePurpose === "rehearsal" ? "验收后继续隔离运行，业务入口关闭。" : releaseMode === "open"
                    ? "复核运行条件后切换至正式网络，按部署配置发布业务入口。切换会重建应用及相关容器，并等待入口核验通过。"
                    : "保留当前隔离网络和端口限制，应用继续运行，业务入口保持关闭。"}
                  自动任务继续暂停。
                </Notice>
              </section>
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
    <Modal title="管理自动任务" busy={busy} busyLabel={progress ? null : "读取实际调度状态"} onClose={onClose} actions={<>
      <Button disabled={busy} onClick={onClose}>取消</Button>
      <Button disabled={busy} onClick={load}>刷新实际状态</Button>
      <Button primary disabled={busy || !catalog || unchanged || confirmName !== instance.name} onClick={confirm}>
        {unchanged ? (selected.length ? "未更改选择" : "已全部暂停") : selected.length ? "确认恢复所选任务" : "确认全部暂停"}
      </Button>
    </>}>
      <Facts rows={[["操作实例", instance.name], ["环境", instance.environment || instance.tag || "—"], ["服务器", instance.host || "—"]]} />
      <ErrorNotice error={error} />
      {catalog && <>
        <Notice>
          仅恢复已在 DataEase 启用且已注册的计划任务。取消选择会暂停后续调度，不会取消已经开始的任务。
          恢复时跳过积压时点；同步将写入目标数据源，报告与告警可能向原接收人发送消息。
        </Notice>
        <div className="automation-selection-heading">
          <strong>已选择 {selected.length} 项</strong>
          <Button small disabled={!selected.length} onClick={() => updateSelection([])}>全部保持暂停</Button>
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
              <Badge tone={job.enabled ? "green" : "gray"}>{job.enabled ? "已恢复调度" : "保持暂停"}</Badge>
              <p className="muted">{job.available ? `任务 ${job.taskId} · 下一计划时点 ${job.nextRunAt ? new Date(job.nextRunAt).toLocaleString("zh-CN", { hour12: false }) : "—"}` : job.reason}</p>
            </div>) : <p className="muted">未发现已注册的{label}计划。</p>}
          </section>;
        })}
        {catalog.jobs.some((job) => job.category === "unsupported") && (
          <p className="muted">另有 {catalog.jobs.filter((job) => job.category === "unsupported").length} 项系统或暂不支持的计划，继续保持暂停。</p>
        )}
        <Notice>应用重启后恢复授权失效，所有自动任务重新暂停；刷新本页可核对实际状态。停用、过期或缺少有效企业授权的任务，请先在 DataEase 处理。</Notice>
        {!unchanged && <Field label={`输入“${instance.name}”确认目标`} value={confirmName}
          onChange={(event) => setConfirmName(event.target.value)} autoComplete="off" />}
      </>}
      {progress && <SubmissionProgress progress={progress} />}
    </Modal>
  );
}
