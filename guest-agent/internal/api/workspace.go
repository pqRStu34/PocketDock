package api

import (
	"encoding/json"
	"net/http"
	"strconv"
	"strings"

	"pocketdock-agent/internal/workspace"
)

func (s *Server) handleWorkspaceList(w http.ResponseWriter, r *http.Request) {
	rel := r.URL.Query().Get("path")
	entries, err := s.workspace.List(rel)
	if err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"baseDir": s.workspace.BaseDir(),
		"path":    strings.Trim(strings.TrimSpace(rel), "/"),
		"entries": entries,
	})
}

func (s *Server) handleWorkspaceMkdir(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Path string `json:"path"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 16*1024)).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid json"})
		return
	}
	if err := s.workspace.Mkdir(req.Path); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (s *Server) handleWorkspaceGetFile(w http.ResponseWriter, r *http.Request) {
	rel := r.URL.Query().Get("path")
	content, size, err := s.workspace.ReadFile(rel)
	if err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"path":    strings.Trim(strings.TrimSpace(rel), "/"),
		"content": content,
		"size":    size,
	})
}

func (s *Server) handleWorkspaceSaveFile(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Path    string `json:"path"`
		Content string `json:"content"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, workspace.MaxFileWriteBytes+64*1024)).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid json or file too large"})
		return
	}
	if err := s.workspace.WriteFile(req.Path, req.Content); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (s *Server) handleWorkspaceDelete(w http.ResponseWriter, r *http.Request) {
	rel := r.URL.Query().Get("path")
	if err := s.workspace.Delete(rel); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (s *Server) handleWorkspaceRun(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Path string   `json:"path"`
		Args []string `json:"args"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 64*1024)).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid json"})
		return
	}
	flusher, canFlush := startSSE(w)
	err := s.workspace.RunFileStream(r.Context(), req.Path, req.Args, func(line string) {
		payload, _ := json.Marshal(map[string]string{"line": line})
		sendSSE(w, flusher, canFlush, "output", string(payload))
	})
	if err != nil {
		payload, _ := json.Marshal(map[string]string{"error": err.Error()})
		sendSSE(w, flusher, canFlush, "error", string(payload))
		return
	}
	sendSSE(w, flusher, canFlush, "done", `{"ok":true}`)
}

func (s *Server) handleWorkspaceInstallRuntime(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Runtime string `json:"runtime"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 16*1024)).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid json"})
		return
	}
	flusher, canFlush := startSSE(w)
	err := s.workspace.InstallRuntimeStream(r.Context(), req.Runtime, func(line string) {
		payload, _ := json.Marshal(map[string]string{"line": line})
		sendSSE(w, flusher, canFlush, "output", string(payload))
	})
	if err != nil {
		payload, _ := json.Marshal(map[string]string{"error": err.Error()})
		sendSSE(w, flusher, canFlush, "error", string(payload))
		return
	}
	sendSSE(w, flusher, canFlush, "done", `{"ok":true}`)
}

func (s *Server) handleWorkspaceStartJob(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Path string   `json:"path"`
		Args []string `json:"args"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 64*1024)).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid json"})
		return
	}
	job, err := s.workspace.StartJob(req.Path, req.Args)
	if err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, job)
}

func (s *Server) handleWorkspaceListJobs(w http.ResponseWriter, _ *http.Request) {
	writeJSON(w, http.StatusOK, s.workspace.ListJobs())
}

func (s *Server) handleWorkspaceStopJob(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	if err := s.workspace.StopJob(id); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (s *Server) handleWorkspaceJobLogs(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	tail, _ := strconv.Atoi(r.URL.Query().Get("tail"))
	logs, running, err := s.workspace.JobLogs(id, tail)
	if err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"logs":    logs,
		"running": running,
	})
}
