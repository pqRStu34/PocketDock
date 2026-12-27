package api

import (
	"bufio"
	"crypto/rand"
	"encoding/base64"
	"encoding/binary"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"pocketdock-agent/internal/docker"
)

func writeMaskedFrame(c net.Conn, opcode byte, payload []byte) error {
	hdr := []byte{0x80 | opcode}
	n := len(payload)
	if n < 126 {
		hdr = append(hdr, 0x80|byte(n))
	} else {
		hdr = append(hdr, 0x80|126, byte(n>>8), byte(n))
	}
	var mask [4]byte
	_, _ = rand.Read(mask[:])
	hdr = append(hdr, mask[:]...)
	masked := make([]byte, n)
	for i := range payload {
		masked[i] = payload[i] ^ mask[i%4]
	}
	_, err := c.Write(append(hdr, masked...))
	return err
}

func readServerFrame(br *bufio.Reader) (byte, []byte, error) {
	var hdr [2]byte
	if _, err := io.ReadFull(br, hdr[:]); err != nil {
		return 0, nil, err
	}
	op := hdr[0] & 0x0f
	l := int(hdr[1] & 0x7f)
	if l == 126 {
		var b2 [2]byte
		if _, err := io.ReadFull(br, b2[:]); err != nil {
			return 0, nil, err
		}
		l = int(binary.BigEndian.Uint16(b2[:]))
	}
	buf := make([]byte, l)
	if _, err := io.ReadFull(br, buf); err != nil {
		return 0, nil, err
	}
	return op, buf, nil
}

func TestTerminalWebSocketRoundTripAndCloseFrame(t *testing.T) {
	srv := NewServer(docker.NewClient("/var/run/docker.sock"), docker.NewStackManager(t.TempDir()), "tok", t.TempDir())
	ts := httptest.NewServer(srv.Handler())
	defer ts.Close()
	addr := strings.TrimPrefix(ts.URL, "http://")

	conn, err := net.Dial("tcp", addr)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(3 * time.Second))

	var keyRaw [16]byte
	_, _ = rand.Read(keyRaw[:])
	key := base64.StdEncoding.EncodeToString(keyRaw[:])
	req := fmt.Sprintf(
		"GET /v1/terminal/ws HTTP/1.1\r\nHost: %s\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: %s\r\nSec-WebSocket-Version: 13\r\nAuthorization: Bearer tok\r\n\r\n",
		addr, key,
	)
	if _, err := conn.Write([]byte(req)); err != nil {
		t.Fatal(err)
	}

	br := bufio.NewReader(conn)
	status, err := br.ReadString('\n')
	if err != nil || !strings.Contains(status, "101") {
		t.Fatalf("expected 101 upgrade, got %q err=%v", status, err)
	}
	for {
		line, err := br.ReadString('\n')
		if err != nil {
			t.Fatal(err)
		}
		if line == "\r\n" {
			break
		}
	}

	// Send echo + exit so we verify both output streaming AND graceful RFC 6455 close frame.
	if err := writeMaskedFrame(conn, 2, []byte("echo POCKETDOCK_WS_OK && exit\n")); err != nil {
		t.Fatal(err)
	}

	var out strings.Builder
	gotClose := false
	for i := 0; i < 12; i++ {
		op, payload, err := readServerFrame(br)
		if err != nil {
			break
		}
		if op == 8 {
			gotClose = true
			break
		}
		if op == 1 || op == 2 {
			out.Write(payload)
		}
	}
	if !strings.Contains(out.String(), "POCKETDOCK_WS_OK") {
		t.Fatalf("expected command output in %q", out.String())
	}
	if !gotClose {
		t.Fatalf("expected graceful RFC 6455 close frame (opcode 8) when shell exited")
	}
}

func TestTerminalExecHTTP(t *testing.T) {
	srv := NewServer(docker.NewClient("/var/run/docker.sock"), docker.NewStackManager(t.TempDir()), "tok", t.TempDir())
	ts := httptest.NewServer(srv.Handler())
	defer ts.Close()

	client := ts.Client()
	reqBody := strings.NewReader(`{"container":"","command":"echo EXEC_OK && exit 3"}`)
	req, err := http.NewRequest("POST", ts.URL+"/v1/terminal/exec", reqBody)
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("Authorization", "Bearer tok")
	req.Header.Set("Content-Type", "application/json")
	resp, err := client.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		t.Fatalf("expected 200, got %d", resp.StatusCode)
	}
	bodyBytes, _ := io.ReadAll(resp.Body)
	body := string(bodyBytes)
	if !strings.Contains(body, "EXEC_OK") || !strings.Contains(body, `"exitCode":3`) {
		t.Fatalf("unexpected response: %s", body)
	}
}
