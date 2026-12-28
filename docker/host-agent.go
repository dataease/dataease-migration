// Local executor. No TCP listener or general-purpose command endpoint.
// Container operations are scoped to the two mounted DataEase deployments.
package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/http/httputil"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strings"
	"time"
)

const socket = "/run/dataease-host/docker.sock"
const project = "com.docker.compose.project"
const private = "/run/de-private"
const link = private + "/host-bin/dectl"
const preBootHoldDectlHash = "708a6452aee6e132428fe4c743200885c2902d21097d20100ae24b7bb7c6a7d7"
const preExtraDectlHash = "e0fa8a48f8f6785a43f69852d90d3e7915c5dac270896467b7d0ca5e8ebc9026"
const previousDectlHash = "f92cfd957be02cd72b554c0b98171b6c4319830015ac433cb920ad5ff3535f09"

var dectlHash string // embedded by the image build
var migrationProject = regexp.MustCompile("^deops-v3-[0-9a-f]{12}$")
var roots = map[string]string{
	"v2": installationRoot("OPERATIONS_LOCAL_V2_DIR", "/opt/dataease2.0"),
	"v3": installationRoot("OPERATIONS_LOCAL_V3_DIR", "/opt/dataease3.0"),
}
var version = regexp.MustCompile("^/v[0-9]+[.][0-9]+/")
var objectID = regexp.MustCompile("^[a-zA-Z0-9][a-zA-Z0-9_.-]*$")
var projectName = regexp.MustCompile("^[a-z0-9][a-z0-9_-]*$")
var imageID = regexp.MustCompile("^sha256:[a-f0-9]{64}$")
var helperMkdir = regexp.MustCompile("^umask 077; mkdir '/tmp/deops-http-[a-f0-9-]{36}'$")
var helper = regexp.MustCompile("^/tmp/deops-http-[a-f0-9-]{36}(/(request[.]sealed|upload[.]jar|bridge[.]jar))?$")

// Only the operator's explicit Compose mounts are eligible, never a request-supplied path.
func installationRoot(key, fallback string) string {
	dir := os.Getenv(key)
	if dir == "" {
		return fallback
	}
	dir = strings.TrimRight(dir, "/")
	if !filepath.IsAbs(dir) || filepath.Clean(dir) != dir || filepath.Dir(dir) == "/" ||
		strings.ContainsAny(dir, ":\\\r\n") {
		log.Fatalf("Invalid DataEase installation directory in %s", key)
	}
	return dir
}

func transport(path string) *http.Transport {
	return &http.Transport{DialContext: func(ctx context.Context, _, _ string) (net.Conn, error) {
		return (&net.Dialer{Timeout: 3 * time.Second}).DialContext(ctx, "unix", path)
	}, DisableCompression: true}
}

var daemon = transport(private + "/engine.sock")

func inspect(path string, dst any) bool {
	client := http.Client{Transport: daemon, Timeout: 5 * time.Second}
	resp, err := client.Get("http://localhost/" + path)
	if err != nil {
		return false
	}
	defer resp.Body.Close()
	return resp.StatusCode == 200 && json.NewDecoder(io.LimitReader(resp.Body, 16<<20)).Decode(dst) == nil
}

// The vendor installer substitutes the database host for the Compose service
// name. Service and container names are not reliable indicators of a role.
func repository(image string) string {
	name, _, _ := strings.Cut(filepath.Base(image), ":")
	name, _, _ = strings.Cut(name, "@")
	switch name {
	case "dataease", "mysql", "etcd", "apisix", "de-playwright-api", "dataease-sync-task", "sync-task-actuator":
		return name
	}
	return ""
}

type deployment struct {
	Image  string
	Labels map[string]string
}

// Managed enterprise installs pin their project even while all services are
// stopped. Never fall back to labels if the marker exists but cannot be read.
func pinnedProject(root string) (string, bool) {
	file := root + "/.ops-runtime/compose-project"
	if !bound(root, file) {
		return "", true
	}
	st, err := os.Lstat(file)
	if os.IsNotExist(err) {
		return "", false
	}
	if err != nil || !st.Mode().IsRegular() || st.Size() > 256 {
		return "", true
	}
	value, err := os.ReadFile(file)
	if err != nil {
		return "", true
	}
	return strings.TrimSpace(string(value)), true
}

// A nonempty result is a stable refusal code. Never pass engine output,
// request arguments or installation paths through the error channel.
func (d deployment) refusal() string {
	dir, name := d.Labels[project+".working_dir"], d.Labels[project]
	if dir != roots["v2"] && dir != roots["v3"] {
		return "ROOT"
	}
	if !projectName.MatchString(name) || !objectID.MatchString(d.Labels["com.docker.compose.service"]) {
		return "LABEL"
	}
	if strings.EqualFold(d.Labels["com.docker.compose.oneoff"], "true") {
		return "ONE_OFF"
	}
	if pinned, present := pinnedProject(dir); present {
		if !projectName.MatchString(pinned) {
			return "PROJECT_RECORD"
		}
		if pinned != name {
			return "PROJECT"
		}
	}
	if files := d.Labels[project+".config_files"]; files != "" {
		for _, file := range strings.Split(files, ",") {
			if filepath.Dir(file) != dir || !bound(dir, file) {
				return "CONFIG"
			}
		}
	}
	if repository(d.Image) == "" {
		return "IMAGE"
	}
	return ""
}

func container(id string) (deployment, string) {
	var data struct{ Config deployment }
	if !objectID.MatchString(id) || !inspect("containers/"+id+"/json", &data) {
		return deployment{}, "INSPECT"
	}
	return data.Config, data.Config.refusal()
}

func readBody(r *http.Request, dst any) bool {
	data, err := io.ReadAll(io.LimitReader(r.Body, 2<<20))
	r.Body.Close()
	if err != nil || len(data) >= 2<<20 || json.Unmarshal(data, dst) != nil {
		return false
	}
	r.Body = io.NopCloser(bytes.NewReader(data))
	return true
}

func bound(root, src string) bool {
	if !strings.HasPrefix(src, root+"/") || filepath.Clean(src) != src {
		return false
	}
	// Docker can create a missing directory, but existing path components must be real.
	for p := src; p != root; p = filepath.Dir(p) {
		st, err := os.Lstat(p)
		if os.IsNotExist(err) {
			continue
		}
		if err != nil || st.Mode()&os.ModeSymlink != 0 || (!st.IsDir() && !st.Mode().IsRegular()) {
			return false
		}
	}
	return true
}

func create(r *http.Request) string {
	var spec struct {
		deployment
		HostConfig struct {
			Privileged, PublishAllPorts, UseAPISocket                                               bool
			NetworkMode, PidMode, IpcMode, UTSMode, UsernsMode, CgroupnsMode, Runtime, VolumeDriver string
			Devices, DeviceRequests, DeviceCgroupRules, SecurityOpt, VolumesFrom, CapAdd            []any
			Binds                                                                                   []string
			Mounts                                                                                  []struct {
				Type, Source string
				BindOptions  struct{ Propagation string }
			}
		}
		NetworkingConfig struct{ EndpointsConfig map[string]json.RawMessage }
	}
	if !readBody(r, &spec) {
		return "REQUEST"
	}
	if reason := spec.refusal(); reason != "" {
		return reason
	}
	h := spec.HostConfig
	if h.Privileged {
		return "PRIVILEGED"
	}
	if h.PublishAllPorts || h.UseAPISocket || h.NetworkMode == "host" || strings.HasPrefix(h.NetworkMode, "container:") ||
		h.PidMode != "" || h.UTSMode != "" || h.UsernsMode != "" || h.CgroupnsMode == "host" ||
		(h.IpcMode != "" && h.IpcMode != "private" && h.IpcMode != "shareable") || h.VolumeDriver != "" ||
		(h.Runtime != "" && h.Runtime != "runc") || len(h.Devices)+len(h.DeviceRequests)+len(h.DeviceCgroupRules)+len(h.SecurityOpt)+len(h.VolumesFrom)+len(h.CapAdd) > 0 {
		return "PRIVILEGE"
	}
	dir := spec.Labels[project+".working_dir"]
	for _, v := range h.Binds {
		parts := strings.Split(v, ":")
		if len(parts) < 2 || len(parts) > 3 || !bound(dir, parts[0]) || (len(parts) == 3 && parts[2] != "ro" && parts[2] != "rw") {
			return "MOUNT"
		}
	}
	for _, m := range h.Mounts {
		if m.Type != "bind" || !bound(dir, m.Source) || m.BindOptions.Propagation != "" {
			return "MOUNT"
		}
	}
	for name := range spec.NetworkingConfig.EndpointsConfig {
		if !networkOf(name, spec.Labels[project]) {
			return "NETWORK"
		}
	}
	if _, checked := spec.NetworkingConfig.EndpointsConfig[h.NetworkMode]; !checked &&
		h.NetworkMode != "" && h.NetworkMode != "none" && !networkOf(h.NetworkMode, spec.Labels[project]) {
		return "NETWORK"
	}
	return ""
}

type network struct {
	Name, Driver string
	Internal     bool
	Labels       map[string]string
	Containers   map[string]any
}

func (n network) owner() string {
	if n.Driver != "" && n.Driver != "bridge" {
		return ""
	}
	if name := n.Labels["io.dataease.operations.project"]; name != "" {
		if n.Internal && n.Name == "deops_"+name && projectName.MatchString(name) {
			return name
		}
		return ""
	}
	if name := n.Labels[project]; projectName.MatchString(name) && n.Labels["com.docker.compose.network"] != "" {
		return name
	}
	return ""
}

func networkOf(id, owner string) bool {
	var n network
	return objectID.MatchString(id) && inspect("networks/"+id, &n) && n.owner() == owner
}

func communityExternalDB(dir string) bool {
	file := dir + "/.env"
	if !bound(dir, file) {
		return false
	}
	info, err := os.Lstat(file)
	if err != nil || !info.Mode().IsRegular() || info.Size() > 65536 {
		return false
	}
	raw, err := os.ReadFile(file)
	return err == nil && strings.Contains("\n"+string(raw)+"\n", "\nDE_EXTERNAL_DB=true\n")
}

// Network creation precedes the first container and cleanup follows the last.
// Use the installed project marker or the generated community JSON in that gap.
// Native installs have neither; require a matching container on the engine.
func managedProject(name string) bool {
	if !projectName.MatchString(name) {
		return false
	}
	for _, dir := range roots {
		if pinned, present := pinnedProject(dir); present {
			if pinned == name {
				return true
			}
			continue
		}
		file := dir + "/docker-compose.yml"
		if !bound(dir, file) {
			continue
		}
		st, err := os.Lstat(file)
		if err == nil && st.Mode().IsRegular() && st.Size() < 2<<20 {
			var cfg struct {
				Name     string
				Services map[string]deployment
			}
			if raw, err := os.ReadFile(file); err == nil && json.Unmarshal(raw, &cfg) == nil && cfg.Name == name &&
				repository(cfg.Services["dataease"].Image) == "dataease" &&
				(repository(cfg.Services["mysql"].Image) == "mysql" || len(cfg.Services) == 1 && communityExternalDB(dir)) {
				return true
			}
		}
	}
	var active []deployment
	filter, _ := json.Marshal(map[string][]string{"label": {project + "=" + name}})
	if inspect("containers/json?all=1&filters="+url.QueryEscape(string(filter)), &active) {
		for _, d := range active {
			if d.Labels[project] == name && d.refusal() == "" {
				return true
			}
		}
	}
	return false
}

// Never forward arbitrary container updates. Docker's CLI also sends default
// resource fields, so rebuild the request from the only two allowed policies.
func restartPolicyOnly(r *http.Request) bool {
	var input struct{ RestartPolicy struct{ Name string } }
	if !readBody(r, &input) {
		return false
	}
	name := input.RestartPolicy.Name
	if name != "no" && name != "always" {
		return false
	}
	body, err := json.Marshal(input)
	if err != nil {
		return false
	}
	r.Body = io.NopCloser(bytes.NewReader(body))
	r.ContentLength = int64(len(body))
	r.Header.Del("Content-Length")
	r.TransferEncoding = nil
	return true
}

func admit(ok bool, reason string) string {
	if ok {
		return ""
	}
	return reason
}

func authorize(r *http.Request, path string) string {
	get := r.Method == "GET" || r.Method == "HEAD"
	post := r.Method == "POST"
	del := r.Method == "DELETE"
	switch path {
	case "/_ping", "/version", "/info", "/containers/json", "/networks", "/volumes", "/images/json", "/events":
		return admit(get, "METHOD")
	case "/images/load":
		return admit(post, "METHOD")
	case "/containers/create":
		if !post {
			return "METHOD"
		}
		return create(r)
	case "/networks/create":
		var n network
		return admit(post && readBody(r, &n) && managedProject(n.owner()), "NETWORK")
	}
	if get && strings.HasPrefix(path, "/images/") && strings.HasSuffix(path, "/json") {
		return ""
	}
	parts := strings.Split(strings.TrimPrefix(path, "/"), "/")
	if len(parts) < 2 || len(parts) > 3 {
		return "METHOD"
	}
	id := parts[1]
	action := ""
	if len(parts) == 3 {
		action = parts[2]
	}
	switch parts[0] {
	case "images":
		force := r.URL.Query().Get("force")
		var data struct{ RepoTags []string }
		return admit(del && action == "" && (force == "" || force == "0" || force == "false") && imageID.MatchString(id) &&
			inspect("images/"+id+"/json", &data) && len(data.RepoTags) == 1 && repository(data.RepoTags[0]) != "", "IMAGE_DELETE")
	case "networks":
		if !objectID.MatchString(id) {
			return "NETWORK"
		}
		if get {
			return admit(action == "", "METHOD")
		}
		var n network
		if !inspect("networks/"+id, &n) || n.owner() == "" {
			return "NETWORK"
		}
		if del {
			if len(n.Containers) != 0 {
				return "NETWORK_BUSY"
			}
			return admit(action == "" && managedProject(n.owner()), "NETWORK")
		}
		var body struct{ Container string }
		if !post || (action != "connect" && action != "disconnect") || !readBody(r, &body) {
			return "METHOD"
		}
		d, reason := container(body.Container)
		if reason != "" {
			return reason
		}
		return admit(d.Labels[project] == n.owner(), "NETWORK_PROJECT")
	case "containers":
		d, reason := container(id)
		if reason != "" {
			return reason
		}
		role := repository(d.Image)
		switch action {
		case "":
			return admit(del && len(parts) == 2, "METHOD")
		case "json", "logs", "stats":
			return admit(get, "METHOD")
		case "start", "stop", "restart", "kill", "rename", "wait":
			return admit(post, "METHOD")
		case "update":
			return admit(post && len(parts) == 3 && restartPolicyOnly(r), "RESTART_POLICY")
		case "archive":
			file := r.URL.Query().Get("path")
			return admit((role == "mysql" && get && file == "/var/lib/mysql/auto.cnf") ||
				(role == "dataease" && (get || r.Method == "PUT") && helper.MatchString(file)), "ARCHIVE")
		case "exec":
			var body struct {
				Cmd        []string
				Privileged bool
			}
			if !post || !readBody(r, &body) || body.Privileged || len(body.Cmd) < 1 {
				return "EXEC"
			}
			return admit(allowedCommand(role, body.Cmd), "EXEC")
		}
	case "exec":
		var data struct{ ContainerID string }
		if !objectID.MatchString(id) || !((post && action == "start") || (get && action == "json")) ||
			!inspect("exec/"+id+"/json", &data) {
			return "EXEC"
		}
		_, reason := container(data.ContainerID)
		return reason
	}
	return "METHOD"
}

func allowedCommand(role string, args []string) bool {
	switch args[0] {
	case "cat":
		return len(args) == 2 && ((role == "mysql" && args[1] == "/var/lib/mysql/auto.cnf") ||
			((role == "mysql" || role == "etcd") && args[1] == "/proc/1/comm"))
	case "java":
		return role == "dataease" && len(args) == 6 && args[1] == "-cp" && helper.MatchString(args[2]) && filepath.Base(args[2]) == "bridge.jar" &&
			args[3] == "com.dataease.migration.operations.exec.ContainerHttpBridge" && args[4] == filepath.Dir(args[2])+"/request.sealed"
	case "sh":
		return role == "dataease" && len(args) == 3 && args[1] == "-c" && helperMkdir.MatchString(args[2])
	case "rm":
		return role == "dataease" && len(args) == 4 && args[1] == "-rf" && args[2] == "--" && helper.MatchString(args[3])
	case "etcdctl":
		return role == "etcd" && len(args) == 3 && args[1] == "endpoint" && args[2] == "health"
	case "curl":
		if role != "de-playwright-api" || len(args) != 9 || strings.Join(args[1:8], " ") != "-sS --max-time 4 -o /dev/null -w %{http_code}" {
			return false
		}
		switch args[8] {
		case "http://127.0.0.1:3000/health", "http://sync-task-actuator:9001/", "http://apisix-etcd:2379/version",
			"http://apisix:9180/apisix/admin/routes", "http://apisix:9080/":
			return true
		}
	}
	return false
}

// Use only fixed action names in diagnostics. Docker paths can contain IDs,
// private image addresses or file names and are never returned or logged.
func operation(path string) string {
	parts := strings.Split(strings.TrimPrefix(path, "/"), "/")
	switch parts[0] {
	case "containers":
		if len(parts) == 2 && parts[1] == "create" {
			return "CREATE"
		}
		if len(parts) == 3 {
			switch parts[2] {
			case "json", "logs", "stats", "start", "stop", "restart", "kill", "rename", "wait", "archive", "exec":
				return strings.ToUpper(parts[2])
			}
		}
		return "CONTAINER"
	case "networks":
		return "NETWORK"
	case "exec":
		return "EXEC"
	case "images":
		return "IMAGE"
	}
	return "DOCKER"
}

func refuse(w http.ResponseWriter, status int, action, reason string) {
	marker := fmt.Sprintf("[DEOPS_HOST:%s:%s]", action, reason)
	log.Print(marker)
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	json.NewEncoder(w).Encode(map[string]string{"message": marker})
}

func local(w http.ResponseWriter, r *http.Request) {
	if r.URL.Path == "/deops/identity" && (r.Method == "GET" || r.Method == "POST") {
		if hash, err := localIdentity(r.Method == "POST"); err == nil {
			fmt.Fprint(w, hash)
		} else {
			refuse(w, http.StatusConflict, "FILES", "FILES")
		}
		return
	}
	if r.Method == "GET" && r.URL.Path == "/deops/ready" {
		var engine struct{ ID string }
		if inspect("info", &engine) && engine.ID != "" {
			fmt.Fprint(w, "ready")
			return
		}
		refuse(w, http.StatusServiceUnavailable, "DOCKER", "ENGINE")
		return
	}
	if r.Method == "GET" && r.URL.Path == "/deops/dectl/check" {
		for _, name := range []string{link, private + "/system-bin/dectl"} {
			if _, err := os.Lstat(name); !os.IsNotExist(err) {
				fmt.Fprint(w, "occupied")
				return
			}
		}
		fmt.Fprint(w, "available")
		return
	}
	parts := strings.Split(r.URL.Path, "/")
	if len(parts) == 5 && r.Method == "POST" && parts[2] == "dectl" && roots[parts[3]] != "" {
		dir := roots[parts[3]]
		target := dir + "/bin/dectl"
		switch parts[4] {
		case "check-native", "adopt-native":
			expected := r.URL.Query().Get("project")
			if !regexp.MustCompile("^[a-z0-9][a-z0-9_-]{0,62}$").MatchString(expected) {
				break
			}
			original := r.URL.Query().Get("original")
			if parts[4] == "adopt-native" && !regexp.MustCompile("^[a-f0-9]{64}$").MatchString(original) {
				break
			}
			cmd := exec.Command("/usr/local/sbin/de-migration-dectl", parts[4], dir, dir, expected, dectlHash,
				private+"/host-bin", private+"/system-bin", original)
			cmd.Env = []string{"PATH=/usr/bin:/bin"}
			if data, err := cmd.Output(); err == nil {
				w.Write(data)
				return
			}
		case "check-migration", "promote", "restore", "remove-new", "inspect-return":
			// Only the immutable image helper can move the host's dectl entry.
			// Never accept a script, executable, digest or filesystem path from the caller.
			action, expected := parts[4], r.URL.Query().Get("project")
			if parts[3] != "v3" || (action != "check-migration" && !migrationProject.MatchString(expected)) {
				break
			}
			if action == "check-migration" {
				action, expected = "check", ""
			}
			cmd := exec.Command("/usr/local/sbin/de-migration-dectl", action, roots["v2"], roots["v3"],
				expected, dectlHash, private+"/host-bin", private+"/system-bin")
			cmd.Env = []string{"PATH=/usr/bin:/bin"}
			if data, err := cmd.Output(); err == nil {
				w.Write(data)
				return
			}
		case "destination":
			if _, err := os.Lstat(private + "/system-bin/dectl"); !os.IsNotExist(err) {
				fmt.Fprint(w, "occupied")
			} else if _, err := os.Lstat(link); os.IsNotExist(err) {
				fmt.Fprint(w, "available")
			} else if dest, err := os.Readlink(link); err == nil && dest == target && bound(dir, target) {
				if _, err := os.Lstat(target); os.IsNotExist(err) {
					fmt.Fprint(w, "stale")
				} else {
					fmt.Fprint(w, "occupied")
				}
			} else {
				fmt.Fprint(w, "occupied")
			}
			return
		case "link", "verify-link":
			if !bound(dir, target) {
				refuse(w, http.StatusConflict, "DECTL", "MOUNT")
				return
			}
			data, err := os.ReadFile(target)
			// An existing peer may still own the pre-archive launcher. Never create a link to it.
			digest := fmt.Sprintf("%x", sha256.Sum256(data))
			previousOwner := parts[4] == "verify-link" && (digest == preExtraDectlHash || digest == previousDectlHash || digest == preBootHoldDectlHash)
			if err != nil || (digest != dectlHash && !previousOwner) {
				refuse(w, http.StatusConflict, "DECTL", "SCRIPT")
				return
			}
			if parts[4] == "verify-link" {
				if dest, err := os.Readlink(link); err == nil && dest == target {
					return
				}
				break
			}
			if err = os.Symlink(target, link); err == nil {
				return
			} else if os.IsExist(err) {
				refuse(w, http.StatusConflict, "DECTL", "OCCUPIED")
				return
			}
		case "unlink":
			if dest, _ := os.Readlink(link); dest != target || os.Remove(link) == nil {
				return
			}
		}
	}
	refuse(w, http.StatusConflict, "DECTL", "LINK")
}

func agentServer() *http.Server {
	engine, _ := url.Parse("http://localhost")
	proxy := httputil.NewSingleHostReverseProxy(engine)
	proxy.Transport = daemon
	proxy.FlushInterval = -1
	proxy.ErrorHandler = func(w http.ResponseWriter, _ *http.Request, _ error) {
		refuse(w, http.StatusBadGateway, "DOCKER", "ENGINE")
	}
	mux := http.NewServeMux()
	mux.HandleFunc("/deops/files/", localFiles)
	mux.HandleFunc("/deops/", local)
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		path := version.ReplaceAllString(r.URL.Path, "/")
		reason := "METHOD"
		if filepath.Clean(path) == path {
			reason = authorize(r, path)
		}
		if reason != "" {
			refuse(w, http.StatusForbidden, operation(path), reason)
			return
		}
		r.Host = "localhost"
		r.URL.RawPath = ""
		proxy.ServeHTTP(w, r)
	})
	return &http.Server{Handler: mux, ReadHeaderTimeout: 10 * time.Second}
}
