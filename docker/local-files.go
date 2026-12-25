package main

import (
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"log"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
)

// The host marker and DMI may be readable by root only. The JVM only needs
// their digests. Preserve the exact byte representation used by HostCommands.
var machineID = regexp.MustCompile("^[0-9a-f]{32}$")

func identityDigest(file string) string {
	raw, err := os.ReadFile(file)
	if err != nil {
		return ""
	}
	id := strings.ToLower(strings.ReplaceAll(strings.TrimRight(string(raw), "\n"), "-", ""))
	if !machineID.MatchString(id) || id == strings.Repeat("0", 32) || id == strings.Repeat("f", 32) {
		return ""
	}
	return fmt.Sprintf("%x", sha256.Sum256(raw))
}

// Keep the host marker private. Reading or verifying a registered host must
// never recreate its missing identity.
func localIdentity(register bool) (string, error) {
	marker := hostState + "/host-id"
	st, err := os.Lstat(marker)
	if err == nil {
		if st.Mode().IsRegular() && st.Size() <= 128 {
			if digest := identityDigest(marker); digest != "" {
				return digest, nil
			}
		}
		return "", errors.New("Invalid host identity marker")
	}
	if !os.IsNotExist(err) {
		return "", err
	}
	if hardware := os.Getenv("DEOPS_HARDWARE_DIGEST"); hardware != "" {
		return hardware, nil
	}
	if !register {
		return "", err
	}
	id, err := os.ReadFile("/proc/sys/kernel/random/uuid")
	if err != nil {
		return "", err
	}
	f, err := os.CreateTemp(hostState, ".host-id.")
	if err != nil {
		return "", err
	}
	defer os.Remove(f.Name())
	_, err = f.Write(id)
	closeErr := f.Close()
	if err != nil || closeErr != nil {
		return "", errors.New("Cannot persist host identity")
	}
	if err := os.Link(f.Name(), marker); err != nil && !os.IsExist(err) {
		return "", err
	}
	return localIdentity(false)
}

// Grant the service account access to a directory or read access to an
// owner-only configuration file. Do not change ownership or grant access to
// other users. Pin the inode before applying its ACL and skip links.
func grantAccess(dir, rel string, write bool) error {
	root, err := os.OpenRoot(dir)
	if err != nil {
		return err
	}
	defer root.Close()
	f, err := root.OpenFile(rel, os.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0)
	if err != nil {
		return err
	}
	defer f.Close()
	st, err := f.Stat()
	if err != nil {
		return err
	}
	stat := st.Sys().(*syscall.Stat_t)
	if stat.Uid == appID {
		return nil
	}
	access := "r--"
	if st.IsDir() {
		access = "r-x"
		if write {
			access = "rwx"
		}
	} else if !st.Mode().IsRegular() || stat.Nlink != 1 {
		return errors.New("Cannot grant access to linked or special files")
	} else if st.Mode()&0100 != 0 {
		access = "r-x"
	}
	if (access == "r--" && st.Mode()&4 != 0) || (access == "r-x" && st.Mode()&5 == 5) || (access == "rwx" && st.Mode()&7 == 7) {
		return nil
	}
	// Check as the service UID first. Do not rewrite ACLs on each inspection
	// or require ACL support on mounts that already permit this access.
	check := exec.Command("/bin/bash", "-c", `test -r /proc/self/fd/3 &&
		{ [[ "$1" == r-- ]] || test -x /proc/self/fd/3; } &&
		{ [[ "$1" != rwx ]] || test -w /proc/self/fd/3; }`, "access", access)
	check.Env = []string{"PATH=/usr/bin:/bin"}
	check.ExtraFiles = []*os.File{f}
	check.SysProcAttr = &syscall.SysProcAttr{Credential: &syscall.Credential{Uid: appID, Gid: appID}}
	if check.Run() == nil {
		return nil
	}
	cmd := exec.Command("/usr/bin/setfacl", "-m", fmt.Sprintf("u:%d:%s", appID, access), "/proc/self/fd/3")
	cmd.Env = []string{"PATH=/usr/bin:/bin"}
	cmd.ExtraFiles = []*os.File{f}
	if err := cmd.Run(); err != nil {
		return errors.New("Cannot grant migration access to the configured mount. Check filesystem ACL support")
	}
	return nil
}

func deploymentAccess(dir string, resources bool) error {
	root, err := os.OpenRoot(dir)
	if err != nil {
		return err
	}
	defer root.Close()
	paths := []string{".env", "install.conf", "docker-compose.yml", "docker-compose.yaml", "compose.yml", "compose.yaml",
		"docker-compose-apisix.yml", "docker-compose-mysql.yml", "docker-compose-task.yml", "docker-compose-playwright.yml",
		".ops-compose-guard.yml", ".ops-compose-instance.yml", ".ops-compose-release.yml",
		".ops-runtime", ".ops-install-claim", "conf", "config", "apisix", "bin", "data", "data/driver", "data/plugin", "logs"}
	if resources {
		// Only traverse known application resources, never a live database.
		paths = []string{"data", "logs", "data/i18n", "data/font", "data/exportData", "data/map", "data/geo", "data/appearance",
			"data/static-resource", "data/report", "data/report-artifacts", "logs/sync-task"}
	}
	for _, rel := range paths {
		if _, err := root.Lstat(rel); os.IsNotExist(err) {
			continue
		}
		err := fs.WalkDir(root.FS(), rel, func(p string, d fs.DirEntry, err error) error {
			if err != nil {
				return err
			}
			if d.Type()&fs.ModeSymlink != 0 {
				if p == "data" || p == "logs" {
					return errors.New("Invalid application directory")
				}
				return nil
			}
			if d.IsDir() && (p == "apisix/logs" || p == "logs" || p == "data") {
				if p == "data" || p == "logs" {
					if err := grantAccess(dir, p, true); err != nil {
						return err
					}
				}
				return fs.SkipDir
			}
			return grantAccess(dir, p, d.IsDir())
		})
		if err != nil {
			return err
		}
	}
	return nil
}

// Only named operations on a configured deployment. Callers cannot supply a
// path or a command. Database files retain the ownership expected by MySQL.
var fileLocks = map[string]*sync.Mutex{"v2": {}, "v3": {}}

// A receipt identifies one completed archive. The privileged helper independently
// verifies the marker and the original mount, never a path supplied by the JVM.
var archiveReceipt = regexp.MustCompile(`^[A-Za-z0-9]{8}\.[0-9a-f-]{36}$`)

func unusedArchive(suffix string) bool {
	dir := hostState + "/.dataease-uninstalled-" + suffix
	var items []struct{ Mounts []struct{ Source string } }
	if !inspect("containers/json?all=1", &items) {
		return false
	}
	for _, item := range items {
		for _, m := range item.Mounts {
			if m.Source == dir || m.Source == dir+".purging" || strings.HasPrefix(m.Source, dir+"/") {
				return false
			}
		}
	}
	return true
}

var localArchiveAction = regexp.MustCompile(`^archive-(run|lookup)-([a-f0-9]{64})-([a-z0-9][a-z0-9_-]*)$`)
var localMysqlAction = regexp.MustCompile(`^mysql-(hold|restore)-([a-f0-9]{64})$`)
var localMysqlCopy = regexp.MustCompile(`^mysql-copy-([a-f0-9]{64})-([a-f0-9]{64})$`)

type mysqlOperation struct {
	id, startDigest string
}

func localFiles(w http.ResponseWriter, r *http.Request) {
	parts := strings.Split(r.URL.Path, "/")
	if len(parts) != 5 || roots[parts[3]] == "" || r.Method != "POST" {
		refuse(w, http.StatusForbidden, "FILES", "REQUEST")
		return
	}
	dir, action := roots[parts[3]], parts[4]
	lock := fileLocks[parts[3]]
	lock.Lock()
	defer lock.Unlock()
	if receipt, ok := strings.CutPrefix(action, "purge-"); ok {
		if archiveReceipt.MatchString(receipt) && unusedArchive(receipt[:8]) {
			cmd := exec.Command("/usr/local/sbin/de-uninstall-archive", "purge", "mounted", dir, receipt)
			cmd.Env = []string{"PATH=/usr/bin:/bin"}
			if output, err := cmd.Output(); err == nil {
				w.Write(output)
				return
			} else if exit, ok := err.(*exec.ExitError); ok {
				switch exit.ExitCode() {
				case 41:
					fmt.Fprint(w, "unexpected-files")
					return
				case 42:
					fmt.Fprint(w, "mounted")
					return
				}
			}
		}
		refuse(w, http.StatusConflict, "FILES", "FILE_OWNER")
		return
	}
	args := []string{action, dir, strconv.Itoa(appID)}
	var mysql mysqlOperation
	if match := localMysqlAction.FindStringSubmatch(action); match != nil {
		action, mysql.id = "mysql-"+match[1], match[2]
		args[0] = action
	} else if match := localMysqlCopy.FindStringSubmatch(action); match != nil {
		action, mysql.id, mysql.startDigest = "mysql-copy", match[1], match[2]
		args[0] = action
	} else if action == "mysql-hold" || action == "mysql-copy" || action == "mysql-restore" {
		refuse(w, http.StatusForbidden, "FILES", "REQUEST")
		return
	}
	if match := localArchiveAction.FindStringSubmatch(action); match != nil {
		action = "archive-" + match[1]
		args[0] = action
		args = append(args, match[2], match[3])
		if !unusedArchive(match[2][:8]) {
			refuse(w, http.StatusConflict, "FILES", "FILE_OWNER")
			return
		}
	} else if action == "archive-run" || action == "archive-lookup" {
		refuse(w, http.StatusForbidden, "FILES", "REQUEST")
		return
	}
	switch action {
	case "deployment", "resources":
		if deploymentAccess(dir, action == "resources") == nil {
			fmt.Fprint(w, "ready")
			return
		}
	case "gateway-check", "gateway-export", "gateway-import", "mysql-check", "mysql-copy", "mysql-recovery-id", "mysql-restore", "mysql-hold", "mysql-clean", "archive-space", "archive-run", "archive-lookup":
		if action != "archive-space" && !permitsFiles(dir, action, &mysql) {
			log.Printf("Local %s %s refused: deployment, mount or state mismatch", parts[3], action)
			refuse(w, http.StatusConflict, "FILES", "FILE_OWNER")
			return
		}
		if action == "mysql-hold" {
			// No generic container-update endpoint. The request can only disable
			// restart on the exact stopped MySQL owner of this V2 cold copy.
			client := http.Client{Transport: daemon, Timeout: 10 * time.Second}
			resp, err := client.Post("http://localhost/containers/"+mysql.id+"/update", "application/json",
				strings.NewReader(`{"RestartPolicy":{"Name":"no","MaximumRetryCount":0}}`))
			if err == nil {
				resp.Body.Close()
				if resp.StatusCode == http.StatusOK {
					return
				}
			}
			refuse(w, http.StatusConflict, "FILES", "FILE_OWNER")
			return
		}
		cmd := exec.Command("/usr/local/sbin/de-local-files", args...)
		cmd.Env = []string{"PATH=/usr/bin:/bin"}
		if output, err := cmd.Output(); err == nil {
			if action == "mysql-copy" {
				// The copy can take minutes. Only this request may switch a completed
				// copy, and only if MySQL has stayed stopped throughout.
				if !permitsFiles(dir, action, &mysql) {
					refuse(w, http.StatusConflict, "FILES", "FILE_OWNER")
					return
				}
				move := exec.Command("/usr/local/sbin/de-local-files", "mysql-switch", dir, strconv.Itoa(appID))
				move.Env = cmd.Env
				if move.Run() != nil {
					refuse(w, http.StatusConflict, "FILES", "FILES")
					return
				}
			}
			w.Write(output)
			return
		}
	default:
		refuse(w, http.StatusForbidden, "FILES", "REQUEST")
		return
	}
	log.Printf("Local %s %s failed", parts[3], action)
	refuse(w, http.StatusConflict, "FILES", "FILES")
}

// The fixed directory alone is insufficient: check the live Compose owner,
// bind mount and service state again at the privileged boundary.
func permitsFiles(dir, action string, mysql *mysqlOperation) bool {
	if mysql.id != "" {
		saved := dir + "/.ops-v2-patch/config-saved"
		st, err := os.Lstat(saved)
		if dir != roots["v2"] || !bound(dir, saved) || err != nil || !st.Mode().IsRegular() {
			return false
		}
	}
	filter, _ := json.Marshal(map[string][]string{"label": {project + ".working_dir=" + dir}})
	var items []struct{ ID string }
	if !inspect("containers/json?all=1&filters="+url.QueryEscape(string(filter)), &items) {
		return false
	}
	if action == "archive-run" || action == "archive-lookup" {
		if len(items) != 0 {
			return false
		}
		// Include stopped containers. Only the supervisor's own deployment bind is expected.
		var containers []struct {
			ID     string
			Mounts []struct{ Source, Destination string }
		}
		if !inspect("containers/json?all=1", &containers) {
			return false
		}
		self := setupContainer()
		for _, c := range containers {
			for _, mount := range c.Mounts {
				if mount.Source == dir && mount.Destination == dir && strings.HasPrefix(c.ID, self) {
					continue
				}
				if mount.Source == "/" || mount.Source == dir || strings.HasPrefix(mount.Source, dir+"/") ||
					(mount.Source != "" && strings.HasPrefix(dir, mount.Source+"/")) {
					return false
				}
			}
		}
		return true
	}
	role, source, dest := "etcd", "/data/etcd_data", "/bitnami/etcd"
	if strings.HasPrefix(action, "mysql-") {
		if dir != roots["v2"] {
			return false
		}
		role, source, dest = "mysql", "/data/mysql", "/var/lib/mysql"
	}
	matches := 0
	var owner string
	for _, item := range items {
		var current struct {
			Config     deployment
			HostConfig struct{ RestartPolicy struct{ Name string } }
			State      struct {
				Status, StartedAt                            string
				Running, Paused, Restarting, Dead, OOMKilled bool
				ExitCode                                     int
			}
			Mounts []struct {
				Type, Source, Destination string
				RW                        bool
			}
		}
		if !objectID.MatchString(item.ID) || !inspect("containers/"+item.ID+"/json", &current) {
			return false
		}
		if repository(current.Config.Image) != role {
			continue
		}
		if current.Config.refusal() != "" || current.Config.Labels[project+".working_dir"] != dir {
			return false
		}
		if action != "mysql-check" && action != "mysql-recovery-id" && action != "gateway-check" && action != "mysql-clean" && current.State.Status != "exited" && current.State.Status != "created" {
			return false
		}
		state := current.State
		if role == "mysql" && (state.Paused || state.Restarting || state.Dead ||
			action == "mysql-copy" && (state.Status != "exited" || state.Running || state.ExitCode != 0 || state.OOMKilled) ||
			(action == "mysql-restore" || action == "mysql-hold") && state.Running ||
			(action == "mysql-copy" || action == "mysql-restore") && current.HostConfig.RestartPolicy.Name != "no") {
			return false
		}
		if action == "mysql-copy" {
			if state.StartedAt == "" || mysql.startDigest != fmt.Sprintf("%x", sha256.Sum256([]byte(state.StartedAt))) {
				return false
			}
		}
		for _, m := range current.Mounts {
			if m.Type == "bind" && m.Source == dir+source && m.Destination == dest && m.RW {
				matches++
				owner = item.ID
			}
		}
	}
	if matches != 1 || (mysql.id != "" && owner != mysql.id) {
		return false
	}
	if action == "mysql-copy" || action == "mysql-restore" || action == "mysql-hold" || action == "mysql-clean" || action == "mysql-recovery-id" {
		return exclusiveMysqlMount(dir, owner)
	}
	return true
}

// Include stopped containers and mounts of parent directories. The supervisor
// itself holds the configured host bind; no other peer may own either tree.
func exclusiveMysqlMount(dir, owner string) bool {
	var items []struct {
		ID     string
		Mounts []struct{ Type, Source, Destination string }
	}
	if !inspect("containers/json?all=1", &items) {
		return false
	}
	self, found := setupContainer(), false
	for _, item := range items {
		for _, m := range item.Mounts {
			if m.Type != "bind" || (m.Source == dir && m.Destination == dir && strings.HasPrefix(item.ID, self)) {
				continue
			}
			if item.ID == owner && m.Source == dir+"/data/mysql" && m.Destination == "/var/lib/mysql" {
				found = true
				continue
			}
			for _, tree := range []string{dir + "/data/mysql", dir + "/.ops-v2-patch"} {
				if m.Source == "" || m.Source == "/" || m.Source == tree || strings.HasPrefix(m.Source, tree+"/") ||
					strings.HasPrefix(tree, m.Source+"/") {
					return false
				}
			}
		}
	}
	return found
}
