package workspace

import (
	"context"
	"strings"
	"testing"
	"time"
)

func TestWorkspacePathTraversalBlocked(t *testing.T) {
	mgr := NewManager(t.TempDir())
	for _, bad := range []string{"../etc/passwd", "../../x", "sub/../../x", ".jobs/abc.log", "a\x00b"} {
		if _, _, err := mgr.ResolvePath(bad); err == nil {
			t.Fatalf("expected error for traversal path %q", bad)
		}
	}
}

func TestWorkspaceCRUDAndRunShellScript(t *testing.T) {
	mgr := NewManager(t.TempDir())
	if err := mgr.Mkdir("bots/telegram"); err != nil {
		t.Fatal(err)
	}
	if err := mgr.WriteFile("bots/telegram/hello.sh", "#!/bin/sh\necho HELLO_WORKSPACE\n"); err != nil {
		t.Fatal(err)
	}
	entries, err := mgr.List("bots/telegram")
	if err != nil || len(entries) != 1 || entries[0].Name != "hello.sh" {
		t.Fatalf("unexpected entries: %+v err=%v", entries, err)
	}
	content, _, err := mgr.ReadFile("bots/telegram/hello.sh")
	if err != nil || !strings.Contains(content, "HELLO_WORKSPACE") {
		t.Fatalf("unexpected read: %q err=%v", content, err)
	}
	var out []string
	if err := mgr.RunFileStream(context.Background(), "bots/telegram/hello.sh", nil, func(l string) { out = append(out, l) }); err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(strings.Join(out, "\n"), "HELLO_WORKSPACE") {
		t.Fatalf("expected HELLO_WORKSPACE in %v", out)
	}

	job, err := mgr.StartJob("bots/telegram/hello.sh", nil)
	if err != nil {
		t.Fatal(err)
	}
	time.Sleep(150 * time.Millisecond)
	logs, _, err := mgr.JobLogs(job.ID, 50)
	if err != nil || !strings.Contains(logs, "HELLO_WORKSPACE") {
		t.Fatalf("unexpected job logs: %q err=%v", logs, err)
	}

	if err := mgr.Delete("bots"); err != nil {
		t.Fatal(err)
	}
	after, err := mgr.List("")
	if err != nil || len(after) != 0 {
		t.Fatalf("expected empty root after delete, got %+v err=%v", after, err)
	}
}
