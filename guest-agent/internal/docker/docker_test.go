package docker

import (
	"bytes"
	"encoding/binary"
	"strings"
	"testing"
)

func TestReadDemuxedLogs(t *testing.T) {
	var buf bytes.Buffer
	writeFrame := func(stream byte, msg string) {
		hdr := make([]byte, 8)
		hdr[0] = stream
		binary.BigEndian.PutUint32(hdr[4:8], uint32(len(msg)))
		buf.Write(hdr)
		buf.WriteString(msg)
	}
	writeFrame(1, "hello stdout\nsecond line\n")
	writeFrame(2, "oops stderr\n")

	type entry struct{ stream, line string }
	var got []entry
	err := ReadDemuxedLogs(&buf, func(stream, line string) {
		got = append(got, entry{stream, line})
	})
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if len(got) != 3 {
		t.Fatalf("expected 3 entries, got %d: %+v", len(got), got)
	}
	if got[0] != (entry{"stdout", "hello stdout"}) ||
		got[1] != (entry{"stdout", "second line"}) ||
		got[2] != (entry{"stderr", "oops stderr"}) {
		t.Fatalf("unexpected entries: %+v", got)
	}
}

func TestReadDemuxedLogs_TTYFallback(t *testing.T) {
	in := strings.NewReader("plain line 1\nplain line 2\n")
	var lines []string
	err := ReadDemuxedLogs(in, func(stream, line string) {
		if stream != "stdout" {
			t.Fatalf("expected stdout, got %s", stream)
		}
		lines = append(lines, line)
	})
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if len(lines) != 2 || lines[0] != "plain line 1" || lines[1] != "plain line 2" {
		t.Fatalf("unexpected lines: %+v", lines)
	}
}

func TestStackManager_CRUDAndTraversal(t *testing.T) {
	dir := t.TempDir()
	mgr := NewStackManager(dir)

	badNames := []string{"../evil", "a/b", "UPPER", "", "-dash", "a..b"}
	for _, bad := range badNames {
		if err := ValidateStackName(bad); err == nil {
			t.Fatalf("expected error for invalid stack name %q", bad)
		}
	}

	if err := mgr.Save("pocketbase", "services:\n  pb:\n    image: alpine\n", "PORT=8090\n"); err != nil {
		t.Fatalf("save failed: %v", err)
	}
	list, err := mgr.List()
	if err != nil || len(list) != 1 || list[0].Name != "pocketbase" {
		t.Fatalf("unexpected list: %+v err=%v", list, err)
	}
	rec, err := mgr.Get("pocketbase")
	if err != nil || !strings.Contains(rec.EnvContent, "PORT=8090") {
		t.Fatalf("unexpected get: %+v err=%v", rec, err)
	}
	if err := mgr.Delete("pocketbase"); err != nil {
		t.Fatalf("delete failed: %v", err)
	}
	list, _ = mgr.List()
	if len(list) != 0 {
		t.Fatalf("expected empty list after delete, got %+v", list)
	}
}
