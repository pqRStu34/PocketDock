package workspace

import (
	"bufio"
	"context"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"syscall"
	"time"
)

const MaxFileReadBytes = 1024 * 1024      // 1 MB
const MaxFileWriteBytes = 2 * 1024 * 1024 // 2 MB

type Entry struct {
	Name      string `json:"name"`
	Path      string `json:"path"`
	IsDir     bool   `json:"isDir"`
	Size      int64  `json:"size"`
	UpdatedAt int64  `json:"updatedAt"`
	Ext       string `json:"ext,omitempty"`
}

type Job struct {
	ID        string `json:"id"`
	Path      string `json:"path"`
	Command   string `json:"command"`
	PID       int    `json:"pid"`
	Running   bool   `json:"running"`
	StartedAt int64  `json:"startedAt"`
	ExitCode  int    `json:"exitCode"`
	logPath   string
	cmd       *exec.Cmd
	done      chan struct{}
}

type Manager struct {
	baseDir string
	jobsDir string
	mu      sync.Mutex
	jobs    map[string]*Job
}

func NewManager(baseDir string) *Manager {
	if baseDir == "" {
		baseDir = "/var/lib/pocketdock/workspace"
	}
	clean := filepath.Clean(baseDir)
	return &Manager{
		baseDir: clean,
		jobsDir: filepath.Join(clean, ".jobs"),
		jobs:    make(map[string]*Job),
	}
}

func (m *Manager) BaseDir() string {
	return m.baseDir
}

func (m *Manager) ensureDirs() error {
	return os.MkdirAll(m.jobsDir, 0o755)
}

// ResolvePath safely resolves a workspace-relative path and rejects traversal or symlink escape.
func (m *Manager) ResolvePath(rel string) (abs string, cleanRel string, err error) {
	if strings.ContainsRune(rel, 0) {
		return "", "", errors.New("invalid path")
	}
	trimmed := strings.TrimSpace(rel)
	trimmed = strings.ReplaceAll(trimmed, "\\", "/")
	trimmed = strings.TrimLeft(trimmed, "/")
	if trimmed == "" || trimmed == "." {
		return m.baseDir, "", nil
	}
	cleaned := filepath.Clean(trimmed)
	if cleaned == ".." || strings.HasPrefix(cleaned, ".."+string(filepath.Separator)) || filepath.IsAbs(cleaned) {
		return "", "", fmt.Errorf("path escapes workspace: %q", rel)
	}
	if cleaned == ".jobs" || strings.HasPrefix(cleaned, ".jobs"+string(filepath.Separator)) {
		return "", "", errors.New("reserved internal directory")
	}
	full := filepath.Join(m.baseDir, cleaned)
	r, err := filepath.Rel(m.baseDir, full)
	if err != nil || r == ".." || strings.HasPrefix(r, ".."+string(filepath.Separator)) {
		return "", "", fmt.Errorf("path escapes workspace: %q", rel)
	}
	// If target exists, verify resolved real path stays inside baseDir.
	if realBase, berr := filepath.EvalSymlinks(m.baseDir); berr == nil {
		if realTarget, terr := filepath.EvalSymlinks(full); terr == nil {
			rr, rerr := filepath.Rel(realBase, realTarget)
			if rerr != nil || rr == ".." || strings.HasPrefix(rr, ".."+string(filepath.Separator)) {
				return "", "", errors.New("symlink escapes workspace")
			}
		}
	}
	return full, filepath.ToSlash(cleaned), nil
}

func (m *Manager) List(relDir string) ([]Entry, error) {
	if err := m.ensureDirs(); err != nil {
		return nil, err
	}
	abs, cleanRel, err := m.ResolvePath(relDir)
	if err != nil {
		return nil, err
	}
	entries, err := os.ReadDir(abs)
	if err != nil {
		return nil, err
	}
	out := make([]Entry, 0, len(entries))
	for _, e := range entries {
		name := e.Name()
		if cleanRel == "" && name == ".jobs" {
			continue
		}
		info, ierr := e.Info()
		if ierr != nil {
			continue
		}
		childRel := name
		if cleanRel != "" {
			childRel = cleanRel + "/" + name
		}
		ext := ""
		if !e.IsDir() {
			ext = strings.ToLower(strings.TrimPrefix(filepath.Ext(name), "."))
		}
		out = append(out, Entry{
			Name:      name,
			Path:      childRel,
			IsDir:     e.IsDir(),
			Size:      info.Size(),
			UpdatedAt: info.ModTime().Unix(),
			Ext:       ext,
		})
	}
	sort.Slice(out, func(i, j int) bool {
		if out[i].IsDir != out[j].IsDir {
			return out[i].IsDir
		}
		return strings.ToLower(out[i].Name) < strings.ToLower(out[j].Name)
	})
	return out, nil
}

func (m *Manager) Mkdir(relDir string) error {
	if err := m.ensureDirs(); err != nil {
		return err
	}
	abs, cleanRel, err := m.ResolvePath(relDir)
	if err != nil {
		return err
	}
	if cleanRel == "" {
		return nil
	}
	return os.MkdirAll(abs, 0o755)
}

func (m *Manager) ReadFile(relPath string) (string, int64, error) {
	abs, cleanRel, err := m.ResolvePath(relPath)
	if err != nil {
		return "", 0, err
	}
	if cleanRel == "" {
		return "", 0, errors.New("cannot read root directory")
	}
	info, err := os.Stat(abs)
	if err != nil {
		return "", 0, err
	}
	if info.IsDir() {
		return "", 0, errors.New("path is a directory")
	}
	if info.Size() > MaxFileReadBytes {
		return "", info.Size(), fmt.Errorf("file exceeds %d KB editor limit", MaxFileReadBytes/1024)
	}
	data, err := os.ReadFile(abs)
	if err != nil {
		return "", 0, err
	}
	return string(data), info.Size(), nil
}

func (m *Manager) WriteFile(relPath, content string) error {
	if err := m.ensureDirs(); err != nil {
		return err
	}
	if len(content) > MaxFileWriteBytes {
		return fmt.Errorf("content exceeds %d KB limit", MaxFileWriteBytes/1024)
	}
	abs, cleanRel, err := m.ResolvePath(relPath)
	if err != nil {
		return err
	}
	if cleanRel == "" {
		return errors.New("file path required")
	}
	if err := os.MkdirAll(filepath.Dir(abs), 0o755); err != nil {
		return err
	}
	mode := os.FileMode(0o644)
	if strings.HasSuffix(strings.ToLower(cleanRel), ".sh") {
		mode = 0o755
	}
	return os.WriteFile(abs, []byte(content), mode)
}

func (m *Manager) Delete(relPath string) error {
	abs, cleanRel, err := m.ResolvePath(relPath)
	if err != nil {
		return err
	}
	if cleanRel == "" {
		return errors.New("refusing to delete workspace root")
	}
	return os.RemoveAll(abs)
}

// CommandForFile returns (binary, args, installHint, error) for running a workspace file.
func CommandForFile(filePath string, extraArgs []string) (string, []string, string, error) {
	base := strings.ToLower(filepath.Base(filePath))
	ext := strings.ToLower(filepath.Ext(base))
	switch {
	case base == "requirements.txt":
		return "python3", []string{"-m", "pip", "install", "--break-system-packages", "-r", filePath}, "apk add --no-cache python3 py3-pip", nil
	case base == "package.json":
		return "npm", []string{"install"}, "apk add --no-cache nodejs npm", nil
	case ext == ".py":
		args := append([]string{"-u", filePath}, extraArgs...)
		return "python3", args, "apk add --no-cache python3 py3-pip", nil
	case ext == ".js" || ext == ".mjs":
		args := append([]string{filePath}, extraArgs...)
		return "node", args, "apk add --no-cache nodejs npm", nil
	case ext == ".go":
		args := append([]string{"run", filePath}, extraArgs...)
		return "go", args, "apk add --no-cache go", nil
	case ext == ".sh":
		args := append([]string{filePath}, extraArgs...)
		return "sh", args, "", nil
	default:
		return "", nil, "", fmt.Errorf("unsupported file type %q (supported: .py, .js, .mjs, .go, .sh, requirements.txt, package.json)", base)
	}
}

func RuntimePackages(runtime string) ([]string, error) {
	switch strings.ToLower(strings.TrimSpace(runtime)) {
	case "python", "py", "python3":
		return []string{"python3", "py3-pip"}, nil
	case "node", "nodejs", "js":
		return []string{"nodejs", "npm"}, nil
	case "go", "golang":
		return []string{"go"}, nil
	default:
		return nil, fmt.Errorf("unknown runtime %q (use python, node, or go)", runtime)
	}
}

func streamCommand(ctx context.Context, dir, bin string, args []string, onLine func(string)) error {
	cmd := exec.CommandContext(ctx, bin, args...)
	cmd.Dir = dir
	cmd.Env = append(os.Environ(), "PYTHONUNBUFFERED=1")
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		return err
	}
	cmd.Stderr = cmd.Stdout
	if err := cmd.Start(); err != nil {
		return err
	}
	scanner := bufio.NewScanner(stdout)
	scanner.Buffer(make([]byte, 64*1024), 1024*1024)
	for scanner.Scan() {
		onLine(scanner.Text())
	}
	return cmd.Wait()
}

func (m *Manager) RunFileStream(ctx context.Context, relPath string, extraArgs []string, onLine func(string)) error {
	abs, cleanRel, err := m.ResolvePath(relPath)
	if err != nil {
		return err
	}
	if cleanRel == "" {
		return errors.New("file path required")
	}
	if info, serr := os.Stat(abs); serr != nil || info.IsDir() {
		return fmt.Errorf("file not found: %s", cleanRel)
	}
	bin, args, hint, err := CommandForFile(abs, extraArgs)
	if err != nil {
		return err
	}
	if _, lerr := exec.LookPath(bin); lerr != nil {
		if hint != "" {
			return fmt.Errorf("%s is not installed. Tap the runtime button or run: %s", bin, hint)
		}
		return fmt.Errorf("%s is not installed", bin)
	}
	onLine(fmt.Sprintf("$ %s %s", bin, strings.Join(args, " ")))
	return streamCommand(ctx, filepath.Dir(abs), bin, args, onLine)
}

func (m *Manager) InstallRuntimeStream(ctx context.Context, runtime string, onLine func(string)) error {
	pkgs, err := RuntimePackages(runtime)
	if err != nil {
		return err
	}
	if _, lerr := exec.LookPath("apk"); lerr != nil {
		return fmt.Errorf("apk not available on this host")
	}
	args := append([]string{"add", "--no-cache"}, pkgs...)
	onLine("$ apk " + strings.Join(args, " "))
	return streamCommand(ctx, m.baseDir, "apk", args, onLine)
}

func randomJobID() string {
	var b [4]byte
	_, _ = rand.Read(b[:])
	return hex.EncodeToString(b[:])
}

func (m *Manager) StartJob(relPath string, extraArgs []string) (Job, error) {
	if err := m.ensureDirs(); err != nil {
		return Job{}, err
	}
	abs, cleanRel, err := m.ResolvePath(relPath)
	if err != nil {
		return Job{}, err
	}
	if info, serr := os.Stat(abs); serr != nil || info.IsDir() {
		return Job{}, fmt.Errorf("file not found: %s", cleanRel)
	}
	bin, args, hint, err := CommandForFile(abs, extraArgs)
	if err != nil {
		return Job{}, err
	}
	if _, lerr := exec.LookPath(bin); lerr != nil {
		if hint != "" {
			return Job{}, fmt.Errorf("%s is not installed. Run: %s", bin, hint)
		}
		return Job{}, fmt.Errorf("%s is not installed", bin)
	}

	id := randomJobID()
	logPath := filepath.Join(m.jobsDir, id+".log")
	logFile, err := os.OpenFile(logPath, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o600)
	if err != nil {
		return Job{}, err
	}

	cmd := exec.Command(bin, args...)
	cmd.Dir = filepath.Dir(abs)
	cmd.Env = append(os.Environ(), "PYTHONUNBUFFERED=1")
	cmd.Stdout = logFile
	cmd.Stderr = logFile
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	if err := cmd.Start(); err != nil {
		_ = logFile.Close()
		return Job{}, err
	}

	job := &Job{
		ID:        id,
		Path:      cleanRel,
		Command:   bin + " " + filepath.Base(abs),
		PID:       cmd.Process.Pid,
		Running:   true,
		StartedAt: time.Now().Unix(),
		logPath:   logPath,
		cmd:       cmd,
		done:      make(chan struct{}),
	}
	snap := *job
	m.mu.Lock()
	m.jobs[id] = job
	m.mu.Unlock()

	go func() {
		waitErr := cmd.Wait()
		_ = logFile.Close()
		code := 0
		if waitErr != nil {
			var ee *exec.ExitError
			if errors.As(waitErr, &ee) {
				code = ee.ExitCode()
			} else {
				code = 1
			}
		}
		m.mu.Lock()
		job.Running = false
		job.ExitCode = code
		close(job.done)
		m.mu.Unlock()
	}()

	return snap, nil
}

func (m *Manager) ListJobs() []Job {
	m.mu.Lock()
	defer m.mu.Unlock()
	out := make([]Job, 0, len(m.jobs))
	for _, j := range m.jobs {
		out = append(out, Job{
			ID:        j.ID,
			Path:      j.Path,
			Command:   j.Command,
			PID:       j.PID,
			Running:   j.Running,
			StartedAt: j.StartedAt,
			ExitCode:  j.ExitCode,
		})
	}
	sort.Slice(out, func(i, j int) bool { return out[i].StartedAt > out[j].StartedAt })
	return out
}

func (m *Manager) StopJob(id string) error {
	m.mu.Lock()
	job, ok := m.jobs[id]
	running := ok && job.Running
	m.mu.Unlock()
	if !ok {
		return fmt.Errorf("job %q not found", id)
	}
	if !running || job.cmd == nil || job.cmd.Process == nil {
		return nil
	}
	// Terminate process group so child subprocesses stop cleanly too.
	_ = syscall.Kill(-job.PID, syscall.SIGTERM)
	select {
	case <-job.done:
	case <-time.After(3 * time.Second):
		_ = syscall.Kill(-job.PID, syscall.SIGKILL)
		<-job.done
	}
	return nil
}

func (m *Manager) JobLogs(id string, tailLines int) (string, bool, error) {
	if tailLines <= 0 || tailLines > 2000 {
		tailLines = 200
	}
	m.mu.Lock()
	job, ok := m.jobs[id]
	var logPath string
	var running bool
	if ok {
		logPath = job.logPath
		running = job.Running
	}
	m.mu.Unlock()
	if !ok {
		return "", false, fmt.Errorf("job %q not found", id)
	}
	f, err := os.Open(logPath)
	if err != nil {
		return "", running, err
	}
	defer f.Close()
	data, err := io.ReadAll(io.LimitReader(f, 512*1024))
	if err != nil {
		return "", running, err
	}
	lines := strings.Split(strings.TrimRight(string(data), "\n"), "\n")
	if len(lines) > tailLines {
		lines = lines[len(lines)-tailLines:]
	}
	return strings.Join(lines, "\n"), running, nil
}
