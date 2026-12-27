package docker

import (
	"bufio"
	"context"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
	"sync"
)

var validStackName = regexp.MustCompile(`^[a-z0-9][a-z0-9_-]{0,62}$`)

type StackManager struct {
	baseDir string
}

type StackRecord struct {
	Name        string `json:"name"`
	ComposeYAML string `json:"composeYaml,omitempty"`
	EnvContent  string `json:"envContent,omitempty"`
	UpdatedAt   int64  `json:"updatedAt"`
}

func NewStackManager(baseDir string) *StackManager {
	if baseDir == "" {
		baseDir = "/var/lib/pocketdock/stacks"
	}
	return &StackManager{baseDir: baseDir}
}

func ValidateStackName(name string) error {
	if !validStackName.MatchString(name) {
		return fmt.Errorf("invalid stack name %q: use lowercase alphanumeric, '-' or '_'", name)
	}
	return nil
}

func (m *StackManager) stackDir(name string) (string, error) {
	if err := ValidateStackName(name); err != nil {
		return "", err
	}
	cleanBase := filepath.Clean(m.baseDir)
	full := filepath.Join(cleanBase, name)
	rel, err := filepath.Rel(cleanBase, full)
	if err != nil || strings.HasPrefix(rel, "..") || strings.Contains(rel, string(filepath.Separator)) {
		return "", fmt.Errorf("invalid stack path")
	}
	return full, nil
}

func (m *StackManager) List() ([]StackRecord, error) {
	entries, err := os.ReadDir(m.baseDir)
	if err != nil {
		if os.IsNotExist(err) {
			return []StackRecord{}, nil
		}
		return nil, err
	}
	out := make([]StackRecord, 0, len(entries))
	for _, e := range entries {
		if !e.IsDir() || ValidateStackName(e.Name()) != nil {
			continue
		}
		info, _ := e.Info()
		var mod int64
		if info != nil {
			mod = info.ModTime().Unix()
		}
		out = append(out, StackRecord{
			Name:      e.Name(),
			UpdatedAt: mod,
		})
	}
	sort.Slice(out, func(i, j int) bool { return out[i].Name < out[j].Name })
	return out, nil
}

func (m *StackManager) Get(name string) (StackRecord, error) {
	dir, err := m.stackDir(name)
	if err != nil {
		return StackRecord{}, err
	}
	yamlBytes, err := os.ReadFile(filepath.Join(dir, "docker-compose.yml"))
	if err != nil {
		return StackRecord{}, err
	}
	envBytes, _ := os.ReadFile(filepath.Join(dir, ".env"))
	info, _ := os.Stat(filepath.Join(dir, "docker-compose.yml"))
	var mod int64
	if info != nil {
		mod = info.ModTime().Unix()
	}
	return StackRecord{
		Name:        name,
		ComposeYAML: string(yamlBytes),
		EnvContent:  string(envBytes),
		UpdatedAt:   mod,
	}, nil
}

func (m *StackManager) Save(name, composeYAML, envContent string) error {
	dir, err := m.stackDir(name)
	if err != nil {
		return err
	}
	if strings.TrimSpace(composeYAML) == "" {
		return fmt.Errorf("composeYaml cannot be empty")
	}
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	if err := os.WriteFile(filepath.Join(dir, "docker-compose.yml"), []byte(composeYAML), 0o600); err != nil {
		return err
	}
	if err := os.WriteFile(filepath.Join(dir, ".env"), []byte(envContent), 0o600); err != nil {
		return err
	}
	return nil
}

func (m *StackManager) Delete(name string) error {
	dir, err := m.stackDir(name)
	if err != nil {
		return err
	}
	return os.RemoveAll(dir)
}

func (m *StackManager) RunAction(ctx context.Context, name, action string, emit func(line string)) error {
	dir, err := m.stackDir(name)
	if err != nil {
		return err
	}
	var args []string
	composeFile := filepath.Join(dir, "docker-compose.yml")
	if _, err := os.Stat(composeFile); err != nil {
		return fmt.Errorf("stack %q not found", name)
	}
	baseArgs := []string{"compose", "-p", name, "-f", composeFile}
	switch action {
	case "up":
		args = append(baseArgs, "up", "-d", "--remove-orphans")
	case "down":
		args = append(baseArgs, "down")
	case "restart":
		args = append(baseArgs, "restart")
	case "pull":
		args = append(baseArgs, "pull")
	default:
		return fmt.Errorf("unsupported stack action: %s", action)
	}
	cmd := exec.CommandContext(ctx, "docker", args...)
	cmd.Dir = dir
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		return err
	}
	stderr, err := cmd.StderrPipe()
	if err != nil {
		return err
	}
	if err := cmd.Start(); err != nil {
		return err
	}

	var mu sync.Mutex
	var wg sync.WaitGroup
	pipe := func(r io.Reader) {
		defer wg.Done()
		sc := bufio.NewScanner(r)
		for sc.Scan() {
			mu.Lock()
			emit(sc.Text())
			mu.Unlock()
		}
	}
	wg.Add(2)
	go pipe(stdout)
	go pipe(stderr)
	wg.Wait()
	return cmd.Wait()
}
