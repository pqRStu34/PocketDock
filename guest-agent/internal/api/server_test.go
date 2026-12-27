package api

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"

	"pocketdock-agent/internal/docker"
)

func TestHealthAndAuthGating(t *testing.T) {
	srv := NewServer(docker.NewClient("/nonexistent/docker.sock"), docker.NewStackManager(t.TempDir()), "tok-123", "/")
	h := srv.Handler()

	// Unauthenticated /health succeeds
	rr := httptest.NewRecorder()
	h.ServeHTTP(rr, httptest.NewRequest(http.MethodGet, "/health", nil))
	if rr.Code != http.StatusOK {
		t.Fatalf("expected 200 on /health, got %d", rr.Code)
	}
	var health map[string]any
	if err := json.Unmarshal(rr.Body.Bytes(), &health); err != nil {
		t.Fatalf("invalid health json: %v", err)
	}
	if health["status"] != "ok" {
		t.Fatalf("unexpected health status: %+v", health)
	}

	// Unauthenticated /v1/stacks fails 401
	rr = httptest.NewRecorder()
	h.ServeHTTP(rr, httptest.NewRequest(http.MethodGet, "/v1/stacks", nil))
	if rr.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 without token, got %d", rr.Code)
	}

	// Authenticated PUT/GET stack round-trip
	body := bytes.NewBufferString(`{"composeYaml":"services:\n  app:\n    image: node:22-alpine\n","envContent":"NODE_ENV=production\n"}`)
	req := httptest.NewRequest(http.MethodPut, "/v1/stacks/node-api", body)
	req.Header.Set("Authorization", "Bearer tok-123")
	rr = httptest.NewRecorder()
	h.ServeHTTP(rr, req)
	if rr.Code != http.StatusOK {
		t.Fatalf("expected 200 saving stack, got %d: %s", rr.Code, rr.Body.String())
	}

	req = httptest.NewRequest(http.MethodGet, "/v1/stacks/node-api", nil)
	req.Header.Set("Authorization", "Bearer tok-123")
	rr = httptest.NewRecorder()
	h.ServeHTTP(rr, req)
	if rr.Code != http.StatusOK {
		t.Fatalf("expected 200 reading stack, got %d", rr.Code)
	}
}
