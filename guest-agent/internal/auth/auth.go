package auth

import (
	"crypto/subtle"
	"net/http"
	"os"
	"strings"
)

const CmdlineParam = "pocketdock_token="

// ParseTokenFromCmdline extracts pocketdock_token=<value> from Linux kernel cmdline content.
func ParseTokenFromCmdline(cmdline string) string {
	for _, field := range strings.Fields(cmdline) {
		if strings.HasPrefix(field, CmdlineParam) {
			val := strings.TrimSpace(strings.TrimPrefix(field, CmdlineParam))
			if val != "" {
				return val
			}
		}
	}
	return ""
}

// LoadToken resolves the API bearer token from explicit flag/env, token file, or /proc/cmdline.
func LoadToken(explicit, tokenFile, cmdlinePath string) string {
	if t := strings.TrimSpace(explicit); t != "" {
		return t
	}
	if tokenFile != "" {
		if b, err := os.ReadFile(tokenFile); err == nil {
			if t := strings.TrimSpace(string(b)); t != "" {
				return t
			}
		}
	}
	if cmdlinePath == "" {
		cmdlinePath = "/proc/cmdline"
	}
	if b, err := os.ReadFile(cmdlinePath); err == nil {
		return ParseTokenFromCmdline(string(b))
	}
	return ""
}

// BearerMiddleware enforces Authorization: Bearer <token> using constant-time comparison.
// If expectedToken is empty, all protected requests are rejected (fail closed).
func BearerMiddleware(expectedToken string, next http.Handler) http.Handler {
	expected := []byte(expectedToken)
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if len(expected) == 0 {
			http.Error(w, `{"error":"agent token not configured"}`, http.StatusServiceUnavailable)
			return
		}
		header := r.Header.Get("Authorization")
		const prefix = "Bearer "
		if !strings.HasPrefix(header, prefix) {
			http.Error(w, `{"error":"unauthorized"}`, http.StatusUnauthorized)
			return
		}
		provided := []byte(strings.TrimSpace(strings.TrimPrefix(header, prefix)))
		if len(provided) != len(expected) || subtle.ConstantTimeCompare(provided, expected) != 1 {
			http.Error(w, `{"error":"unauthorized"}`, http.StatusUnauthorized)
			return
		}
		next.ServeHTTP(w, r)
	})
}
