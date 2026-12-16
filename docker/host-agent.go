// Local Compose companion. No TCP listener or general-purpose command endpoint.
// Only the two DataEase projects are eligible for container operations.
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
const link = "/run/host-bin/dectl"

var dectlHash string // embedded by the image build
var migrationProject = regexp.MustCompile("^deops-v3-[0-9a-f]{12}$")
var roots = map[string]string{
	"v2": installationRoot("OPERATIONS_LOCAL_V2_DIR", "/opt/dataease2.0"),
	"v3": installationRoot("OPERATIONS_LOCAL_V3_DIR", "/opt/dataease3.0"),
}
var version = regexp.MustCompile("^/v[0-9]+[.][0-9]+/")
var objectID = regexp.MustCompile("^[a-zA-Z0-9][a-zA-Z0-9_.-]*$")
var service = regexp.MustCompile("^(dataease|mysql([-_]?(de|[23]))?[0-9]*|etcd|apisix|api|task-actuator)$")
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

var daemon = transport("/run/engine.sock")

func inspect(path string, dst any) bool {
	client := http.Client{Transport: daemon, Timeout: 5 * time.Second}
	resp, err := client.Get("http://localhost/" + path)
	if err != nil {
		return false
	}
	defer resp.Body.Close()
	return resp.StatusCode == 200 && json.NewDecoder(io.LimitReader(resp.Body, 16<<20)).Decode(dst) == nil
}

func owned(labels map[string]string) bool {
	dir := labels[project+".working_dir"]
	return (dir == roots["v2"] || dir == roots["v3"]) && objectID.MatchString(labels[project]) && service.MatchString(labels["com.docker.compose.service"])
}

func container(id string) bool {
	var data struct {
		Config struct{ Labels map[string]string }
	}
	return objectID.MatchString(id) && inspect("containers/"+id+"/json", &data) && owned(data.Config.Labels)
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

func create(r *http.Request) bool {
	var spec struct {
		Labels     map[string]string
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
	}
	if !readBody(r, &spec) || !owned(spec.Labels) {
		return false
	}
	h := spec.HostConfig
	if h.Privileged || h.PublishAllPorts || h.UseAPISocket || h.NetworkMode == "host" || strings.HasPrefix(h.NetworkMode, "container:") ||
		h.PidMode != "" || h.UTSMode != "" || h.UsernsMode != "" || h.CgroupnsMode == "host" ||
		(h.IpcMode != "" && h.IpcMode != "private" && h.IpcMode != "shareable") || h.VolumeDriver != "" ||
		(h.Runtime != "" && h.Runtime != "runc") || len(h.Devices)+len(h.DeviceRequests)+len(h.DeviceCgroupRules)+len(h.SecurityOpt)+len(h.VolumesFrom)+len(h.CapAdd) > 0 {
		return false
	}
	dir := spec.Labels[project+".working_dir"]
	for _, v := range h.Binds {
		parts := strings.Split(v, ":")
		if len(parts) < 2 || !bound(dir, parts[0]) || (len(parts) > 2 && parts[2] != "ro" && parts[2] != "rw") {
			return false
		}
	}
	for _, m := range h.Mounts {
		if m.Type != "bind" || !bound(dir, m.Source) || m.BindOptions.Propagation != "" {
			return false
		}
	}
	return true
}

type network struct {
	Name, Driver string
	Internal     bool
	Labels       map[string]string
	Containers   map[string]any
}

func managedNetwork(n network) bool {
	return (n.Driver == "" || n.Driver == "bridge") && ((n.Internal && strings.HasPrefix(n.Name, "deops_")) ||
		(objectID.MatchString(n.Labels[project]) && n.Labels["com.docker.compose.network"] != ""))
}
func allowed(r *http.Request, path string) bool {
	get := r.Method == "GET" || r.Method == "HEAD"
	post := r.Method == "POST"
	del := r.Method == "DELETE"
	switch path {
	case "/_ping", "/version", "/info", "/containers/json", "/networks", "/volumes", "/images/json", "/events":
		return get
	case "/images/load":
		return post
	case "/containers/create":
		return post && create(r)
	case "/networks/create":
		var n network
		return post && readBody(r, &n) && managedNetwork(n)
	}
	if get && strings.HasPrefix(path, "/images/") && strings.HasSuffix(path, "/json") {
		return true
	}
	parts := strings.Split(strings.TrimPrefix(path, "/"), "/")
	if len(parts) < 2 || len(parts) > 3 {
		return false
	}
	id := parts[1]
	action := ""
	if len(parts) == 3 {
		action = parts[2]
	}
	switch parts[0] {
	case "images":
		if !del || action != "" || r.URL.Query().Get("force") != "" && r.URL.Query().Get("force") != "0" && r.URL.Query().Get("force") != "false" || !regexp.MustCompile("^sha256:[a-f0-9]{64}$").MatchString(id) {
			return false
		}
		var data struct{ RepoTags []string }
		if !inspect("images/"+id+"/json", &data) || len(data.RepoTags) != 1 {
			return false
		}
		repo := strings.Split(filepath.Base(data.RepoTags[0]), ":")[0]
		return service.MatchString(repo) || repo == "dataease-sync-task" || repo == "sync-task-actuator" || repo == "de-playwright-api"
	case "networks":
		if !objectID.MatchString(id) {
			return false
		}
		if get {
			return action == ""
		}
		var n network
		if !inspect("networks/"+id, &n) || !managedNetwork(n) {
			return false
		}
		if del {
			return action == "" && len(n.Containers) == 0
		}
		var body struct{ Container string }
		return post && (action == "connect" || action == "disconnect") && readBody(r, &body) && container(body.Container)
	case "containers":
		if !container(id) {
			return false
		}
		switch action {
		case "":
			return del
		case "json", "logs", "stats":
			return get
		case "start", "stop", "restart", "kill", "rename", "wait":
			return post
		case "archive":
			file := r.URL.Query().Get("path")
			return (get && file == "/var/lib/mysql/auto.cnf") || ((get || r.Method == "PUT") && helper.MatchString(file))
		case "exec":
			var body struct {
				Cmd        []string
				Privileged bool
			}
			if !post || !readBody(r, &body) || body.Privileged || len(body.Cmd) < 1 {
				return false
			}
			args := body.Cmd
			switch args[0] {
			case "cat":
				return len(args) == 2 && args[1] == "/var/lib/mysql/auto.cnf"
			case "java":
				return len(args) == 6 && args[1] == "-cp" && helper.MatchString(args[2]) && filepath.Base(args[2]) == "bridge.jar" &&
					args[3] == "com.dataease.migration.operations.exec.ContainerHttpBridge" && args[4] == filepath.Dir(args[2])+"/request.sealed"
			case "sh":
				return len(args) == 3 && args[1] == "-c" && regexp.MustCompile("^umask 077; mkdir '/tmp/deops-http-[a-f0-9-]{36}'$").MatchString(args[2])
			case "rm":
				return len(args) == 4 && args[1] == "-rf" && args[2] == "--" && helper.MatchString(args[3])
			case "etcdctl":
				return len(args) == 3 && args[1] == "endpoint" && args[2] == "health"
			case "curl":
				if len(args) != 9 || strings.Join(args[1:8], " ") != "-sS --max-time 4 -o /dev/null -w %{http_code}" {
					return false
				}
				switch args[8] {
				case "http://127.0.0.1:3000/health", "http://sync-task-actuator:9001/", "http://apisix:9180/apisix/admin/routes", "http://apisix:9080/":
					return true
				}
			}
		}
	case "exec":
		var data struct{ ContainerID string }
		return objectID.MatchString(id) && ((post && action == "start") || (get && action == "json")) && inspect("exec/"+id+"/json", &data) && container(data.ContainerID)
	}
	return false
}

func local(w http.ResponseWriter, r *http.Request) {
	if r.Method == "GET" && r.URL.Path == "/deops/ready" {
		var engine struct{ ID string }
		if inspect("info", &engine) && engine.ID != "" {
			fmt.Fprint(w, "ready")
			return
		}
		http.Error(w, "engine unavailable", 503)
		return
	}
	if r.Method == "GET" && r.URL.Path == "/deops/dectl/check" {
		for _, name := range []string{link, "/run/system-bin/dectl"} {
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
		case "check-migration", "promote", "restore", "remove-new":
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
				expected, dectlHash, "/run/host-bin", "/run/system-bin")
			if data, err := cmd.Output(); err == nil {
				w.Write(data)
				return
			}
		case "link":
			if bound(dir, target) {
				data, err := os.ReadFile(target)
				if err == nil && fmt.Sprintf("%x", sha256.Sum256(data)) == dectlHash && os.Symlink(target, link) == nil {
					return
				}
			}
		case "unlink":
			if dest, _ := os.Readlink(link); dest != target || os.Remove(link) == nil {
				return
			}
		}
	}
	http.Error(w, "local operation refused", 409)
}

func main() {
	if strings.HasPrefix(roots["v2"]+"/", roots["v3"]+"/") || strings.HasPrefix(roots["v3"]+"/", roots["v2"]+"/") {
		log.Fatal("DataEase installation directories must be separate")
	}
	if len(os.Args) > 1 && os.Args[1] == "check" {
		client := http.Client{Transport: transport(socket), Timeout: 3 * time.Second}
		res, err := client.Get("http://localhost/deops/ready")
		if err != nil || res.StatusCode != 200 {
			os.Exit(1)
		}
		return
	}
	if st, err := os.Lstat(socket); err == nil && st.Mode()&os.ModeSocket != 0 {
		os.Remove(socket)
	}
	ln, err := net.Listen("unix", socket)
	if err != nil {
		log.Fatal(err)
	}
	if err = os.Chmod(socket, 0600); err != nil {
		log.Fatal(err)
	}
	engine, _ := url.Parse("http://localhost")
	proxy := httputil.NewSingleHostReverseProxy(engine)
	proxy.Transport = daemon
	proxy.FlushInterval = -1
	mux := http.NewServeMux()
	mux.HandleFunc("/deops/", local)
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		path := version.ReplaceAllString(r.URL.Path, "/")
		if filepath.Clean(path) != path || !allowed(r, path) {
			// Never log request bodies, arguments, credentials or query parameters.
			log.Printf("Unsupported Docker operation %.10s %.120q", r.Method, path)
			http.Error(w, "DataEase host operation refused", 403)
			return
		}
		r.Host = "localhost"
		r.URL.RawPath = ""
		proxy.ServeHTTP(w, r)
	})
	server := http.Server{Handler: mux, ReadHeaderTimeout: 10 * time.Second}
	log.Fatal(server.Serve(ln))
}
