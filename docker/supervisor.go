// The image has one entry point. In local mode the Unix-only agent is also
// PID 1. In SSH-only mode exec replaces it, leaving just the non-root JVM.
package main

import (
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"syscall"
	"time"
)

const appID = 61537
const stateDir = "/opt/apps/data/operations"
const hostState = "/opt/dataease-operations"

func main() {
	if len(os.Args) != 2 {
		log.Fatal("Expected run or check")
	}
	localHost := os.Getenv("OPERATIONS_LOCAL_HOST") == "true"
	switch os.Args[1] {
	case "check":
		if localHost {
			client := http.Client{Transport: transport(socket), Timeout: 3 * time.Second}
			res, err := client.Get("http://localhost/deops/ready")
			if err != nil || res.StatusCode != http.StatusOK {
				os.Exit(1)
			}
			res.Body.Close()
		}
		address := os.Getenv("SERVER_ADDRESS")
		if address == "" || address == "0.0.0.0" {
			address = "127.0.0.1"
		}
		port := os.Getenv("SERVER_PORT")
		if port == "" {
			port = "8080"
		}
		conn, err := net.DialTimeout("tcp", net.JoinHostPort(address, port), 2*time.Second)
		if err != nil {
			os.Exit(1)
		}
		conn.Close()
	case "run":
		if err := run(localHost); err != nil {
			log.Fatal(err)
		}
	default:
		log.Fatal("Expected run or check")
	}
}

// In host networking mode HOSTNAME can name the server, not the container.
// Docker bind-mounts its generated hostname file even with a custom hostname.
func setupContainer() string {
	mounts, err := os.ReadFile("/proc/self/mountinfo")
	if err == nil {
		pattern := regexp.MustCompile(`(?m)^[0-9]+ [0-9]+ [0-9]+:[0-9]+ [^ ]*/containers/([0-9a-f]{64})/hostname /etc/hostname `)
		if match := pattern.FindSubmatch(mounts); match != nil {
			return string(match[1][:12])
		}
	}
	// Non-standard mount layouts use the image label for discovery instead.
	return "docker"
}

func run(localHost bool) error {
	if os.Geteuid() != 0 {
		return errors.New("Container startup requires the default image user to drop privileges")
	}
	if os.Getenv("OPERATIONS_DATA_DIRECTORY") != stateDir {
		return errors.New("Mount the operations data volume at the default image location")
	}
	if localHost {
		if err := prepareHost(); err != nil {
			return err
		}
	}
	if err := prepareVolume(); err != nil {
		return fmt.Errorf("Cannot prepare operations data volume: %w", err)
	}
	os.Setenv("HOME", "/home/migration")
	os.Setenv("USER", "migration")
	os.Setenv("LOGNAME", "migration")
	os.Setenv("DEOPS_SETUP_CONTAINER", setupContainer())
	os.Unsetenv("DOCKER_CONTEXT")
	os.Unsetenv("DOCKER_HOST")
	os.Unsetenv("DEOPS_SUPERVISOR_PIPE")
	id := strconv.Itoa(appID)
	argv := []string{"/bin/setpriv", "--no-new-privs", "--reuid", id, "--regid", id,
		"--clear-groups", "/deployments/run-java.sh"}
	if !localHost {
		os.Setenv("OPERATIONS_LOCAL_HOST", "false")
		return syscall.Exec(argv[0], argv, os.Environ())
	}

	// Only the supervisor can change the socket or its parent. A restarted
	// container can have a stale socket after a power loss.
	if st, err := os.Lstat(socket); err == nil && st.Mode()&os.ModeSocket != 0 {
		if err := os.Remove(socket); err != nil {
			return err
		}
	}
	ln, err := net.Listen("unix", socket)
	if err != nil {
		return err
	}
	defer ln.Close()
	if err := os.Chown(socket, 0, appID); err != nil {
		return err
	}
	if err := os.Chmod(socket, 0660); err != nil {
		return err
	}
	os.Setenv("DOCKER_HOST", "unix://"+socket)
	signals := make(chan os.Signal, 2)
	signal.Notify(signals, syscall.SIGINT, syscall.SIGTERM)
	defer signal.Stop(signals)
	children := make(chan os.Signal, 1)
	signal.Notify(children, syscall.SIGCHLD)
	defer signal.Stop(children)
	server := agentServer()
	defer server.Close()
	failed := make(chan error, 1)
	go func() { failed <- server.Serve(ln) }()
	// In local mode Java has no interactive stdin. Mirror the supervisor's
	// own log lines over a one-way pipe, never the Docker socket or child I/O.
	input, output, err := os.Pipe()
	if err != nil {
		return err
	}
	defer output.Close()
	fd := int(output.Fd())
	if err := syscall.SetNonblock(fd, true); err != nil {
		input.Close()
		return err
	}
	log.SetOutput(io.MultiWriter(os.Stderr, logPipe(fd)))
	defer log.SetOutput(os.Stderr)
	log.Print("Local executor ready")
	java, err := os.StartProcess(argv[0], argv, &os.ProcAttr{
		Env: append(os.Environ(), "DEOPS_SUPERVISOR_PIPE=true"), Files: []*os.File{input, os.Stdout, os.Stderr},
		Sys: &syscall.SysProcAttr{Setpgid: true},
	})
	input.Close()
	if err != nil {
		return err
	}
	exited := make(chan error, 1)
	go func() {
		state, err := java.Wait()
		if err == nil && !state.Success() {
			err = fmt.Errorf("Java service stopped: %s", state)
		}
		exited <- err
	}()
	go func() {
		for range children {
			reapOrphans(java.Pid)
		}
	}()

	var failure error
	select {
	case err := <-exited:
		if err == nil {
			return errors.New("Java service exited unexpectedly")
		}
		return err
	case err := <-failed:
		failure = fmt.Errorf("Local executor stopped: %w", err)
	case <-signals:
		// Keep the agent available until Java's task shutdown completes.
	}
	java.Signal(syscall.SIGTERM)
	select {
	case <-exited:
		return failure
	case <-signals:
	case <-time.After(38 * time.Second):
	}
	syscall.Kill(-java.Pid, syscall.SIGKILL)
	return errors.New("Timed out stopping Java service")
}

// A full or closed log pipe must never block a host operation.
type logPipe int

func (fd logPipe) Write(p []byte) (int, error) {
	return syscall.Write(int(fd), p)
}

// PID 1 also adopts orphaned commands in other sessions. Never steal the
// JVM's status or that of an os/exec helper in the supervisor's own group.
func reapOrphans(java int) {
	processes, _ := os.ReadDir("/proc")
	for _, p := range processes {
		pid, err := strconv.Atoi(p.Name())
		if err != nil || pid <= 1 || pid == java {
			continue
		}
		if group, err := syscall.Getpgid(pid); err == nil && group != syscall.Getpgrp() {
			syscall.Wait4(pid, nil, syscall.WNOHANG, nil)
		}
	}
}

// Older images wrote private files as root. Transfer only the application's
// own volume, without following links. Change the root last so an interrupted
// first start can safely resume. No file contents or modes are rewritten.
func prepareVolume() error {
	st, err := os.Lstat(stateDir)
	if err != nil {
		return err
	}
	if !st.IsDir() {
		return errors.New("invalid data directory")
	}
	if st.Sys().(*syscall.Stat_t).Uid == appID {
		return nil
	}
	return transferOwnership(stateDir)
}

func transferOwnership(dir string) error {
	entries, err := os.ReadDir(dir)
	if err != nil {
		return err
	}
	for _, entry := range entries {
		name := filepath.Join(dir, entry.Name())
		if entry.IsDir() {
			if err := transferOwnership(name); err != nil {
				return err
			}
		} else {
			st, err := entry.Info()
			if err != nil {
				return err
			}
			if st.Mode().IsRegular() && st.Sys().(*syscall.Stat_t).Nlink != 1 {
				return errors.New("Data volume contains a hard-linked file")
			}
			if err := os.Lchown(name, appID, appID); err != nil {
				return err
			}
		}
	}
	return os.Chown(dir, appID, appID)
}

func overlaps(a, b string) bool {
	return strings.HasPrefix(a+"/", b+"/") || strings.HasPrefix(b+"/", a+"/")
}

func prepareHost() error {
	if overlaps(roots["v2"], roots["v3"]) {
		return errors.New("DataEase installation directories must be separate")
	}
	for _, dir := range roots {
		for _, restricted := range []string{"/run", "/etc", "/sys", "/dev", "/proc", "/usr", "/opt/apps", hostState, "/var/run", "/home/migration"} {
			if overlaps(dir, restricted) {
				return errors.New("Invalid DataEase mount: reserved system or application directory")
			}
		}
	}
	st, err := os.Lstat(private)
	if err != nil || !st.IsDir() || st.Mode().Perm() != 0700 || st.Sys().(*syscall.Stat_t).Uid != 0 {
		return errors.New("Host control directory must be private to the supervisor")
	}
	var engine struct{ ID string }
	if !inspect("info", &engine) || engine.ID == "" {
		return errors.New("Local Docker unavailable: check the Docker socket mount and restart migration")
	}
	os.Setenv("DEOPS_HARDWARE_DIGEST", identityDigest("/sys/class/dmi/id/product_uuid"))
	for _, dir := range roots {
		if err := grantAccess(dir, ".", true); err != nil {
			return err
		}
	}
	return nil
}
