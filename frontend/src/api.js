let csrfToken = "";
const gatewayFailure = (status) => [408, 502, 503, 504].includes(status);
function httpMessage(status) {
  if (status === 413) return "文件或请求过大（HTTP 413）。请检查反向代理和运维中心的上传限制。";
  if (gatewayFailure(status)) {
    const reason = { 408: "请求超时", 502: "网关未收到有效响应", 503: "服务暂不可用", 504: "网关等待响应超时" };
    return `${reason[status]}（HTTP ${status}）。如已提交操作，请先核对结果，避免重复执行。`;
  }
  return `请求失败（HTTP ${status}）`;
}
function apiError(value, fallback) {
  const error = new Error(value?.message || fallback);
  if (value?.diagnostic) error.diagnostic = value.diagnostic;
  if (value?.activeDownloadId) error.activeDownloadId = value.activeDownloadId;
  return error;
}

async function request(path, options = {}) {
  const headers = { ...options.headers };
  if (options.body && !(options.body instanceof FormData))
    headers["Content-Type"] = "application/json";
  if (options.method && !["GET", "HEAD"].includes(options.method))
    headers["X-CSRF-Token"] = csrfToken;
  const response = await fetch("/api/ops" + path, {
    ...options,
    headers,
    credentials: "same-origin",
    body:
      options.body instanceof FormData
        ? options.body
        : options.body === undefined
          ? undefined
          : JSON.stringify(options.body),
  });
  if (!response.ok) {
    const contentType = response.headers.get("content-type") || "";
    const value = contentType.includes("application/json")
      ? await response.json().catch(() => null)
      : null;
    if (response.status === 401)
      window.dispatchEvent(new Event("session-expired"));
    const error = apiError(value, httpMessage(response.status));
    error.status = response.status;
    throw error;
  }
  return response;
}
export async function api(path, options = {}) {
  const response = await request(path, options);
  const contentType = response.headers.get("content-type") || "";
  const value = contentType.includes("application/json")
    ? await response.json()
    : await response.text();
  if (value?.csrfToken !== undefined) csrfToken = value.csrfToken;
  return value;
}
export const put = (path, body) => api(path, { method: "PUT", body });
export const post = (path, body = {}) => api(path, { method: "POST", body });
export function uploadFile(path, body, onProgress) {
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    xhr.open("POST", "/api/ops" + path);
    xhr.responseType = "json";
    xhr.setRequestHeader("X-CSRF-Token", csrfToken);
    xhr.upload.onprogress = (event) => {
      onProgress({
        phase: "uploading",
        percent: event.lengthComputable && event.total > 0
          ? Math.min(100, Math.floor(event.loaded * 100 / event.total)) : null,
      });
    };
    xhr.upload.onload = () => onProgress({ phase: "awaiting-validation" });
    xhr.onload = () => {
      if (xhr.status >= 200 && xhr.status < 300 && xhr.response) resolve(xhr.response);
      else {
        if (xhr.status === 401) window.dispatchEvent(new Event("session-expired"));
        reject(apiError(xhr.response, httpMessage(xhr.status)));
      }
    };
    xhr.onerror = () => reject(new Error("上传中断。请先刷新" + (path === "/backups/import" ? "备份" : "软件包") + "列表，确认未入库后再上传。"));
    xhr.send(body);
  });
}
export async function pollTaskSubmission(body, onUpdate, signal) {
  const connectionLost = (cause) => {
    const code = cause?.status ? `（HTTP ${cause.status}）` : "";
    const error = new Error(`暂时无法确认提交结果${code}。请先在任务中心按实例和提交时间核对，避免重复执行。`);
    error.uncertain = true;
    return error;
  };
  const interrupted = (error) => error instanceof TypeError || error instanceof SyntaxError || gatewayFailure(error.status);
  const validate = (result) => {
    if (!result?.id || !result.state) throw new TypeError("任务提交响应不完整");
    return result;
  };
  let snapshot;
  try {
    snapshot = validate(await api("/task-submissions", { method: "POST", body, signal }));
  } catch (error) {
    throw interrupted(error) ? connectionLost(error) : error;
  }
  const path = `/task-submissions/${encodeURIComponent(snapshot.id)}`;
  let failures = 0;
  for (;;) {
    onUpdate(snapshot);
    if (snapshot.state === "completed") return snapshot.submission;
    if (snapshot.state === "failed") throw apiError({
      message: snapshot.error, diagnostic: snapshot.diagnostic,
    }, "检查未完成，请重试。");
    await new Promise((resolve) => setTimeout(resolve, 500));
    if (signal.aborted) return null;
    try {
      snapshot = validate(await api(path, { cache: "no-store", signal }));
      failures = 0;
    } catch (error) {
      if (signal.aborted) return null;
      if (!interrupted(error) || ++failures >= 5) throw connectionLost(error);
      snapshot = { ...snapshot, state: "reconnecting" };
    }
  }
}
export function exportJson(filename, value) {
  const url = URL.createObjectURL(
    new Blob([JSON.stringify(value, null, 2)], { type: "application/json" }),
  );
  const link = document.createElement("a");
  link.href = url;
  link.download = filename;
  link.click();
  setTimeout(() => URL.revokeObjectURL(url), 0);
}
export async function readPrivateKey(file) {
  if (!file) return "";
  if (file.size > 128 * 1024) throw new Error("私钥文件不能超过 128 KB");
  return file.text();
}
