package docker

import (
	"bufio"
	"encoding/binary"
	"io"
	"strings"
)

// ReadDemuxedLogs reads Docker multiplexed log streams (8-byte header: stream, 0,0,0, uint32 BE size)
// and falls back gracefully to line-by-line reading for TTY streams.
func ReadDemuxedLogs(r io.Reader, emit func(stream, line string)) error {
	br := bufio.NewReader(r)
	header := make([]byte, 8)
	for {
		peek, err := br.Peek(8)
		if err != nil {
			if err == io.EOF {
				return nil
			}
			// Short final read: emit as stdout line
			if len(peek) > 0 {
				emit("stdout", strings.TrimRight(string(peek), "\r\n"))
			}
			return nil
		}

		// Docker multiplexed frame header always has stream byte 1 (stdout) or 2 (stderr)
		// and bytes 1..3 equal to 0.
		if (peek[0] == 1 || peek[0] == 2) && peek[1] == 0 && peek[2] == 0 && peek[3] == 0 {
			if _, err := io.ReadFull(br, header); err != nil {
				return err
			}
			size := binary.BigEndian.Uint32(header[4:8])
			if size > 16*1024*1024 {
				// Defensive cap against malformed stream
				size = 16 * 1024 * 1024
			}
			payload := make([]byte, size)
			if _, err := io.ReadFull(br, payload); err != nil {
				return err
			}
			stream := "stdout"
			if header[0] == 2 {
				stream = "stderr"
			}
			for _, line := range strings.Split(strings.TrimRight(string(payload), "\r\n"), "\n") {
				emit(stream, line)
			}
		} else {
			line, err := br.ReadString('\n')
			if len(line) > 0 {
				emit("stdout", strings.TrimRight(line, "\r\n"))
			}
			if err != nil {
				if err == io.EOF {
					return nil
				}
				return err
			}
		}
	}
}
