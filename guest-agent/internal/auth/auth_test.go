package auth

import (
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestParseTokenFromCmdline(t *testing.T) {
	cases := []struct {
		name string
		in   string
		want string
	}{
		{"normal", "console=ttyAMA0 root=/dev/vda rw pocketdock_token=abc-123 quiet", "abc-123"},
		{"missing", "console=ttyAMA0 root=/dev/vda rw quiet", ""},
		{"empty_value", "console=ttyAMA0 pocketdock_token= quiet", ""},
		{"at_end", "root=/dev/vda pocketdock_token=deadbeef-01\n", "deadbeef-01"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if got := ParseTokenFromCmdline(tc.in); got != tc.want {
				t.Fatalf("got %q want %q", got, tc.want)
			}
		})
	}
}

func TestBearerMiddleware(t *testing.T) {
	okHandler := http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.WriteHeader(http.StatusOK)
	})

	t.Run("fail_closed_when_empty", func(t *testing.T) {
		req := httptest.NewRequest(http.MethodGet, "/v1/containers", nil)
		rr := httptest.NewRecorder()
		BearerMiddleware("", okHandler).ServeHTTP(rr, req)
		if rr.Code != http.StatusServiceUnavailable {
			t.Fatalf("expected 503, got %d", rr.Code)
		}
	})

	t.Run("reject_missing_header", func(t *testing.T) {
		req := httptest.NewRequest(http.MethodGet, "/v1/containers", nil)
		rr := httptest.NewRecorder()
		BearerMiddleware("secret-uuid", okHandler).ServeHTTP(rr, req)
		if rr.Code != http.StatusUnauthorized {
			t.Fatalf("expected 401, got %d", rr.Code)
		}
	})

	t.Run("reject_wrong_token", func(t *testing.T) {
		req := httptest.NewRequest(http.MethodGet, "/v1/containers", nil)
		req.Header.Set("Authorization", "Bearer wrong")
		rr := httptest.NewRecorder()
		BearerMiddleware("secret-uuid", okHandler).ServeHTTP(rr, req)
		if rr.Code != http.StatusUnauthorized {
			t.Fatalf("expected 401, got %d", rr.Code)
		}
	})

	t.Run("accept_valid_token", func(t *testing.T) {
		req := httptest.NewRequest(http.MethodGet, "/v1/containers", nil)
		req.Header.Set("Authorization", "Bearer secret-uuid")
		rr := httptest.NewRecorder()
		BearerMiddleware("secret-uuid", okHandler).ServeHTTP(rr, req)
		if rr.Code != http.StatusOK {
			t.Fatalf("expected 200, got %d", rr.Code)
		}
	})
}
