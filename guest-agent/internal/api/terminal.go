package api

import (
	"bufio"
	"context"
	"crypto/sha1"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"errors"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"os/exec"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
	"unsafe"

	"pocketdock-agent/internal/docker"
)

const wsGUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

// Simple pure-Go RFC 6455 WebSocket connection wrapper for PTY/pipe terminal streaming.
type wsConn struct {
	rw        io.ReadWriteCloser
	br        *bufio.Reader
	wmu       sync.Mutex
	closeOnce sync.Once
}

func upgradeWebSocket(w http.ResponseWriter, r *http.Request) (*wsConn, error) {
	if !strings.EqualFold(r.Header.Get("Upgrade"), "websocket") {
		return nil, errors.New("missing websocket upgrade header")
	}
	key := strings.TrimSpace(r.Header.Get("Sec-WebSocket-Key"))
	if key == "" {
		return nil, errors.New("missing Sec-WebSocket-Key")
	}
	hj, ok := w.(http.Hijacker)
	if !ok {
		return nil, errors.New("hijacking unsupported")
	}
	conn, buf, err := hj.Hijack()
	if err != nil {
		return nil, err
	}
	// Ensure no inherited HTTP server deadline cuts off the long-lived terminal stream.
	_ = conn.SetDeadline(time.Time{})
	if tc, ok := conn.(*net.TCPConn); ok {
		_ = tc.SetKeepAlive(true)
		_ = tc.SetKeepAlivePeriod(15 * time.Second)
	}
	h := sha1.Sum([]byte(key + wsGUID))
	accept := base64.StdEncoding.EncodeToString(h[:])
	resp := "HTTP/1.1 101 Switching Protocols\r\n" +
		"Upgrade: websocket\r\n" +
		"Connection: Upgrade\r\n" +
		"Sec-WebSocket-Accept: " + accept + "\r\n\r\n"
	if _, err := conn.Write([]byte(resp)); err != nil {
		conn.Close()
		return nil, err
	}
	return &wsConn{rw: conn, br: buf.Reader}, nil
}

func (c *wsConn) WriteMessage(opcode byte, payload []byte) error {
	c.wmu.Lock()
	defer c.wmu.Unlock()
	var hdr []byte
	hdr = append(hdr, 0x80|opcode)
	n := len(payload)
	switch {
	case n < 126:
		hdr = append(hdr, byte(n))
	case n <= 65535:
		hdr = append(hdr, 126, byte(n>>8), byte(n))
	default:
		hdr = append(hdr, 127)
		var b8 [8]byte
		binary.BigEndian.PutUint64(b8[:], uint64(n))
		hdr = append(hdr, b8[:]...)
	}
	if _, err := c.rw.Write(hdr); err != nil {
		return err
	}
	if len(payload) > 0 {
		_, err := c.rw.Write(payload)
		return err
	}
	return nil
}

func (c *wsConn) WriteClose(code uint16, reason string) {
	c.closeOnce.Do(func() {
		if len(reason) > 120 {
			reason = reason[:120]
		}
		payload := make([]byte, 2+len(reason))
		binary.BigEndian.PutUint16(payload[:2], code)
		copy(payload[2:], reason)
		_ = c.WriteMessage(8, payload)
	})
}

func (c *wsConn) ReadMessage() (byte, []byte, error) {
	var hdr [2]byte
	if _, err := io.ReadFull(c.br, hdr[:]); err != nil {
		return 0, nil, err
	}
	opcode := hdr[0] & 0x0f
	masked := (hdr[1] & 0x80) != 0
	length := uint64(hdr[1] & 0x7f)
	switch length {
	case 126:
		var b2 [2]byte
		if _, err := io.ReadFull(c.br, b2[:]); err != nil {
			return 0, nil, err
		}
		length = uint64(binary.BigEndian.Uint16(b2[:]))
	case 127:
		var b8 [8]byte
		if _, err := io.ReadFull(c.br, b8[:]); err != nil {
			return 0, nil, err
		}
		length = binary.BigEndian.Uint64(b8[:])
	}
	if length > 1024*1024 {
		return 0, nil, errors.New("frame too large")
	}
	var mask [4]byte
	if masked {
		if _, err := io.ReadFull(c.br, mask[:]); err != nil {
			return 0, nil, err
		}
	}
	payload := make([]byte, length)
	if _, err := io.ReadFull(c.br, payload); err != nil {
		return 0, nil, err
	}
	if masked {
		for i := range payload {
			payload[i] ^= mask[i%4]
		}
	}
	return opcode, payload, nil
}

func (c *wsConn) Close() error {
	return c.rw.Close()
}

type winsize struct {
	Rows uint16
	Cols uint16
	X    uint16
	Y    uint16
}

func openPTY() (*os.File, *os.File, error) {
	ptmx, err := os.OpenFile("/dev/ptmx", os.O_RDWR, 0)
	if err != nil {
		return nil, nil, err
	}
	var n uint32
	if _, _, errno := syscall.Syscall(syscall.SYS_IOCTL, ptmx.Fd(), syscall.TIOCGPTN, uintptr(unsafe.Pointer(&n))); errno != 0 {
		ptmx.Close()
		return nil, nil, errno
	}
	var unlock int32
	if _, _, errno := syscall.Syscall(syscall.SYS_IOCTL, ptmx.Fd(), syscall.TIOCSPTLCK, uintptr(unsafe.Pointer(&unlock))); errno != 0 {
		ptmx.Close()
		return nil, nil, errno
	}
	pts, err := os.OpenFile("/dev/pts/"+strconv.Itoa(int(n)), os.O_RDWR|syscall.O_NOCTTY, 0)
	if err != nil {
		ptmx.Close()
		return nil, nil, err
	}
	return ptmx, pts, nil
}

func setWinsize(f *os.File, cols, rows uint16) {
	if f == nil {
		return
	}
	if cols == 0 {
		cols = 80
	}
	if rows == 0 {
		rows = 24
	}
	ws := winsize{Rows: rows, Cols: cols}
	_, _, _ = syscall.Syscall(syscall.SYS_IOCTL, f.Fd(), syscall.TIOCSWINSZ, uintptr(unsafe.Pointer(&ws)))
}

type resizeMsg struct {
	Type string `json:"type"`
	Cols uint16 `json:"cols"`
	Rows uint16 `json:"rows"`
}

func buildShellCmd(ctx context.Context, containerID string, usePTY bool) *exec.Cmd {
	if containerID != "" {
		if usePTY {
			return exec.CommandContext(ctx, "docker", "exec", "-it", containerID, "/bin/sh")
		}
		return exec.CommandContext(ctx, "docker", "exec", "-i", containerID, "/bin/sh")
	}
	return exec.CommandContext(ctx, "/bin/sh", "-i")
}

func startShellSession(ctx context.Context, containerID string) (cmd *exec.Cmd, stdin io.WriteCloser, stdout io.Reader, ptyFile *os.File, usedPTY bool, err error) {
	// Attempt interactive PTY first.
	ptmx, pts, ptyErr := openPTY()
	if ptyErr == nil {
		setWinsize(ptmx, 80, 24)
		c := buildShellCmd(ctx, containerID, true)
		c.Env = append(os.Environ(), "TERM=xterm-256color")
		c.Stdin = pts
		c.Stdout = pts
		c.Stderr = pts
		c.SysProcAttr = &syscall.SysProcAttr{Setsid: true, Setctty: true, Ctty: 0}
		if startErr := c.Start(); startErr == nil {
			_ = pts.Close()
			return c, ptmx, ptmx, ptmx, true, nil
		} else {
			log.Printf("terminal: PTY start failed (container=%q): %v; retrying with pipes", containerID, startErr)
			_ = pts.Close()
			_ = ptmx.Close()
		}
	} else {
		log.Printf("terminal: openPTY failed (container=%q): %v; falling back to pipes", containerID, ptyErr)
	}

	// Fallback: plain stdin/stdout/stderr pipes (works even without /dev/pts or Setctty).
	c := buildShellCmd(ctx, containerID, false)
	c.Env = append(os.Environ(), "TERM=dumb")
	inPipe, err := c.StdinPipe()
	if err != nil {
		return nil, nil, nil, nil, false, err
	}
	outPipe, err := c.StdoutPipe()
	if err != nil {
		_ = inPipe.Close()
		return nil, nil, nil, nil, false, err
	}
	c.Stderr = c.Stdout
	if err := c.Start(); err != nil {
		_ = inPipe.Close()
		return nil, nil, nil, nil, false, err
	}
	return c, inPipe, outPipe, nil, false, nil
}

func (s *Server) handleTerminalWS(w http.ResponseWriter, r *http.Request) {
	containerID := strings.TrimSpace(r.URL.Query().Get("container"))
	if containerID != "" && !docker.IsValidIDOrName(containerID) {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid container id"})
		return
	}

	ws, err := upgradeWebSocket(w, r)
	if err != nil {
		log.Printf("terminal: upgrade failed: %v", err)
		return
	}
	closeCode := uint16(1000)
	closeReason := "session closed"
	defer func() {
		ws.WriteClose(closeCode, closeReason)
		time.Sleep(25 * time.Millisecond)
		_ = ws.Close()
	}()

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	cmd, stdinW, stdoutR, ptyFile, usedPTY, err := startShellSession(ctx, containerID)
	if err != nil {
		log.Printf("terminal: shell start failed (container=%q): %v", containerID, err)
		_ = ws.WriteMessage(1, []byte("Failed to start shell: "+err.Error()+"\r\n"))
		closeCode = 1011
		closeReason = "shell start failed"
		return
	}
	if !usedPTY {
		_ = ws.WriteMessage(1, []byte("[WARN] PTY unavailable; connected in pipe mode.\r\n"))
	}
	defer func() {
		_ = stdinW.Close()
		if cmd.Process != nil {
			_ = cmd.Process.Kill()
		}
		_ = cmd.Wait()
	}()

	outDone := make(chan struct{})
	go func() {
		defer close(outDone)
		buf := make([]byte, 4096)
		for {
			n, rerr := stdoutR.Read(buf)
			if n > 0 {
				if werr := ws.WriteMessage(2, buf[:n]); werr != nil {
					log.Printf("terminal: ws write error: %v", werr)
					return
				}
			}
			if rerr != nil {
				if rerr != io.EOF && !errors.Is(rerr, syscall.EIO) {
					log.Printf("terminal: shell read error (container=%q): %v", containerID, rerr)
				}
				return
			}
		}
	}()

	// If the shell process exits on its own, notify the client and close cleanly.
	go func() {
		<-outDone
		ws.WriteClose(1000, "shell exited")
		_ = ws.Close()
	}()

	for {
		opcode, payload, rerr := ws.ReadMessage()
		if rerr != nil {
			closeReason = "ws_read: " + rerr.Error()
			if rerr != io.EOF {
				log.Printf("terminal: ws read error (container=%q): %v", containerID, rerr)
			}
			break
		}
		switch opcode {
		case 8: // close
			if len(payload) >= 2 {
				ccode := binary.BigEndian.Uint16(payload[:2])
				creason := strings.TrimSpace(string(payload[2:]))
				if creason != "" {
					closeReason = "client_close " + strconv.Itoa(int(ccode)) + ": " + creason
				} else {
					closeReason = "client_close " + strconv.Itoa(int(ccode))
				}
			} else {
				closeReason = "client_close"
			}
			return
		case 9: // ping
			_ = ws.WriteMessage(10, payload)
		case 1: // text (may be resize control message)
			var rm resizeMsg
			if len(payload) > 0 && payload[0] == '{' && json.Unmarshal(payload, &rm) == nil && rm.Type == "resize" {
				setWinsize(ptyFile, rm.Cols, rm.Rows)
				continue
			}
			if _, werr := stdinW.Write(payload); werr != nil {
				closeReason = "stdin_write: " + werr.Error()
				return
			}
		case 2: // binary keystrokes
			if _, werr := stdinW.Write(payload); werr != nil {
				closeReason = "stdin_write: " + werr.Error()
				return
			}
		}
	}
	cancel()
	<-outDone
}

type terminalExecReq struct {
	Container string `json:"container"`
	Command   string `json:"command"`
	Cwd       string `json:"cwd"`
}

// handleTerminalExec provides a reliable HTTP command-execution fallback for VM/container shells
// when interactive WebSocket PTY sessions are unavailable or closed.
func (s *Server) handleTerminalExec(w http.ResponseWriter, r *http.Request) {
	var req terminalExecReq
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 64*1024)).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid json"})
		return
	}
	containerID := strings.TrimSpace(req.Container)
	if containerID != "" && !docker.IsValidIDOrName(containerID) {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid container id"})
		return
	}
	cmdStr := strings.TrimSpace(req.Command)
	if cmdStr == "" {
		writeJSON(w, http.StatusOK, map[string]any{"output": "", "exitCode": 0, "cwd": req.Cwd})
		return
	}

	ctx, cancel := context.WithTimeout(r.Context(), 60*time.Second)
	defer cancel()

	var cmd *exec.Cmd
	if containerID != "" {
		cmd = exec.CommandContext(ctx, "docker", "exec", containerID, "/bin/sh", "-c", cmdStr)
	} else {
		cmd = exec.CommandContext(ctx, "/bin/sh", "-c", cmdStr)
		if cwd := strings.TrimSpace(req.Cwd); cwd != "" {
			if info, err := os.Stat(cwd); err == nil && info.IsDir() {
				cmd.Dir = cwd
			}
		}
	}
	out, err := cmd.CombinedOutput()
	exitCode := 0
	if err != nil {
		var exitErr *exec.ExitError
		if errors.As(err, &exitErr) {
			exitCode = exitErr.ExitCode()
		} else {
			exitCode = 1
			if len(out) == 0 {
				out = []byte(err.Error())
			}
		}
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"output":   string(out),
		"exitCode": exitCode,
		"cwd":      req.Cwd,
	})
}
