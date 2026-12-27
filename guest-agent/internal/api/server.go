package api

import (
	"bufio"
	"encoding/json"
	"fmt"
	"net/http"
	"strconv"
	"strings"
	"time"

	"pocketdock-agent/internal/auth"
	"pocketdock-agent/internal/docker"
	"pocketdock-agent/internal/system"
	"pocketdock-agent/internal/workspace"
)

const AgentVersion = "1.1.0"

type Server struct {
	docker    *docker.Client
	stacks    *docker.StackManager
	workspace *workspace.Manager
	token     string
	diskPath  string
	startedAt time.Time
}

func NewServer(dockerClient *docker.Client, stacks *docker.StackManager, token, diskPath string, ws ...*workspace.Manager) *Server {
	var wsMgr *workspace.Manager
	if len(ws) > 0 && ws[0] != nil {
		wsMgr = ws[0]
	} else {
		wsMgr = workspace.NewManager("/var/lib/pocketdock/workspace")
	}
	return &Server{
		docker:    dockerClient,
		stacks:    stacks,
		workspace: wsMgr,
		token:     token,
		diskPath:  diskPath,
		startedAt: time.Now(),
	}
}

func (s *Server) Handler() http.Handler {
	root := http.NewServeMux()
	// Unauthenticated health probe for Android boot polling.
	root.HandleFunc("GET /health", s.handleHealth)

	authed := http.NewServeMux()
	authed.HandleFunc("GET /v1/system/stats", s.handleStats)

	authed.HandleFunc("GET /v1/containers", s.handleListContainers)
	authed.HandleFunc("POST /v1/containers/pull", s.handlePullImage)
	authed.HandleFunc("POST /v1/containers/run", s.handleRunContainer)
	authed.HandleFunc("POST /v1/containers/{id}/{action}", s.handleContainerAction)
	authed.HandleFunc("DELETE /v1/containers/{id}", s.handleDeleteContainer)
	authed.HandleFunc("GET /v1/containers/{id}/logs", s.handleContainerLogs)

	authed.HandleFunc("GET /v1/images", s.handleListImages)
	authed.HandleFunc("DELETE /v1/images/{id}", s.handleDeleteImage)

	authed.HandleFunc("GET /v1/volumes", s.handleListVolumes)
	authed.HandleFunc("DELETE /v1/volumes/{name}", s.handleDeleteVolume)

	authed.HandleFunc("GET /v1/stacks", s.handleListStacks)
	authed.HandleFunc("GET /v1/stacks/{name}", s.handleGetStack)
	authed.HandleFunc("PUT /v1/stacks/{name}", s.handleSaveStack)
	authed.HandleFunc("DELETE /v1/stacks/{name}", s.handleDeleteStack)
	authed.HandleFunc("POST /v1/stacks/{name}/{action}", s.handleStackAction)

	authed.HandleFunc("GET /v1/workspace/list", s.handleWorkspaceList)
	authed.HandleFunc("POST /v1/workspace/mkdir", s.handleWorkspaceMkdir)
	authed.HandleFunc("GET /v1/workspace/file", s.handleWorkspaceGetFile)
	authed.HandleFunc("PUT /v1/workspace/file", s.handleWorkspaceSaveFile)
	authed.HandleFunc("DELETE /v1/workspace/entry", s.handleWorkspaceDelete)
	authed.HandleFunc("POST /v1/workspace/run", s.handleWorkspaceRun)
	authed.HandleFunc("POST /v1/workspace/install-runtime", s.handleWorkspaceInstallRuntime)
	authed.HandleFunc("GET /v1/workspace/jobs", s.handleWorkspaceListJobs)
	authed.HandleFunc("POST /v1/workspace/jobs", s.handleWorkspaceStartJob)
	authed.HandleFunc("GET /v1/workspace/jobs/{id}/logs", s.handleWorkspaceJobLogs)
	authed.HandleFunc("POST /v1/workspace/jobs/{id}/stop", s.handleWorkspaceStopJob)

	authed.HandleFunc("GET /v1/terminal/ws", s.handleTerminalWS)
	authed.HandleFunc("POST /v1/terminal/exec", s.handleTerminalExec)

	root.Handle("/v1/", auth.BearerMiddleware(s.token, authed))
	return root
}

func (s *Server) handleHealth(w http.ResponseWriter, r *http.Request) {
	dockerReady := s.docker.Ping(r.Context()) == nil
	writeJSON(w, http.StatusOK, map[string]any{
		"status":      "ok",
		"dockerReady": dockerReady,
		"version":     AgentVersion,
		"uptimeSec":   int64(time.Since(s.startedAt).Seconds()),
	})
}

func (s *Server) handleStats(w http.ResponseWriter, r *http.Request) {
	stats := system.Collect(s.diskPath)
	ver, _ := s.docker.Version(r.Context())
	containers, _ := s.docker.ListContainers(r.Context(), true)
	running := 0
	for _, c := range containers {
		if strings.EqualFold(c.State, "running") {
			running++
		}
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"system":          stats,
		"dockerVersion":   ver.Version,
		"dockerApi":       ver.APIVersion,
		"containersTotal": len(containers),
		"containersUp":    running,
		"uptimeSec":       int64(time.Since(s.startedAt).Seconds()),
	})
}

func (s *Server) handleListContainers(w http.ResponseWriter, r *http.Request) {
	all := r.URL.Query().Get("all") != "false"
	list, err := s.docker.ListContainers(r.Context(), all)
	if err != nil {
		writeJSON(w, http.StatusBadGateway, map[string]string{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, list)
}

func (s *Server) handlePullImage(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Image string `json:"image"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 64*1024)).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid json"})
		return
	}
	rc, err := s.docker.PullImageStream(r.Context(), req.Image)
	if err != nil {
		writeJSON(w, http.StatusBadGateway, map[string]string{"error": err.Error()})
		return
	}
	defer rc.Close()

	flusher, canFlush := startSSE(w)
	sc := bufio.NewScanner(rc)
	sc.Buffer(make([]byte, 64*1024), 1024*1024)
	for sc.Scan() {
		sendSSE(w, flusher, canFlush, "progress", sc.Text())
	}
	if err := sc.Err(); err != nil {
		sendSSE(w, flusher, canFlush, "error", err.Error())
		return
	}
	sendSSE(w, flusher, canFlush, "done", `{"ok":true}`)
}

func (s *Server) handleRunContainer(w http.ResponseWriter, r *http.Request) {
	var req docker.RunContainerRequest
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 256*1024)).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid json"})
		return
	}
	id, err := s.docker.CreateAndStartContainer(r.Context(), req)
	if err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusCreated, map[string]string{"id": id})
}

func (s *Server) handleContainerAction(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	action := r.PathValue("action")
	if err := s.docker.ContainerAction(r.Context(), id, action); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true, "id": id, "action": action})
}

func (s *Server) handleDeleteContainer(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	force := r.URL.Query().Get("force") == "true"
	if err := s.docker.RemoveContainer(r.Context(), id, force); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true, "id": id})
}

func (s *Server) handleContainerLogs(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	tail, _ := strconv.Atoi(r.URL.Query().Get("tail"))
	follow := r.URL.Query().Get("follow") != "false"

	rc, err := s.docker.StreamLogs(r.Context(), id, tail, follow)
	if err != nil {
		writeJSON(w, http.StatusBadGateway, map[string]string{"error": err.Error()})
		return
	}
	defer rc.Close()

	flusher, canFlush := startSSE(w)
	err = docker.ReadDemuxedLogs(rc, func(stream, line string) {
		payload, _ := json.Marshal(map[string]string{"stream": stream, "line": line})
		sendSSE(w, flusher, canFlush, "log", string(payload))
	})
	if err != nil && r.Context().Err() == nil {
		sendSSE(w, flusher, canFlush, "error", err.Error())
	}
	sendSSE(w, flusher, canFlush, "done", `{"ok":true}`)
}

func (s *Server) handleListImages(w http.ResponseWriter, r *http.Request) {
	imgs, err := s.docker.ListImages(r.Context())
	if err != nil {
		writeJSON(w, http.StatusBadGateway, map[string]string{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, imgs)
}

func (s *Server) handleDeleteImage(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	force := r.URL.Query().Get("force") == "true"
	if err := s.docker.RemoveImage(r.Context(), id, force); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (s *Server) handleListVolumes(w http.ResponseWriter, r *http.Request) {
	vols, err := s.docker.ListVolumes(r.Context())
	if err != nil {
		writeJSON(w, http.StatusBadGateway, map[string]string{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, vols)
}

func (s *Server) handleDeleteVolume(w http.ResponseWriter, r *http.Request) {
	name := r.PathValue("name")
	force := r.URL.Query().Get("force") == "true"
	if err := s.docker.RemoveVolume(r.Context(), name, force); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (s *Server) handleListStacks(w http.ResponseWriter, _ *http.Request) {
	list, err := s.stacks.List()
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, list)
}

func (s *Server) handleGetStack(w http.ResponseWriter, r *http.Request) {
	rec, err := s.stacks.Get(r.PathValue("name"))
	if err != nil {
		writeJSON(w, http.StatusNotFound, map[string]string{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, rec)
}

func (s *Server) handleSaveStack(w http.ResponseWriter, r *http.Request) {
	name := r.PathValue("name")
	var req struct {
		ComposeYAML string `json:"composeYaml"`
		EnvContent  string `json:"envContent"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 2*1024*1024)).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid json"})
		return
	}
	if err := s.stacks.Save(name, req.ComposeYAML, req.EnvContent); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true, "name": name})
}

func (s *Server) handleDeleteStack(w http.ResponseWriter, r *http.Request) {
	name := r.PathValue("name")
	if err := s.stacks.Delete(name); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (s *Server) handleStackAction(w http.ResponseWriter, r *http.Request) {
	name := r.PathValue("name")
	action := r.PathValue("action")
	flusher, canFlush := startSSE(w)
	err := s.stacks.RunAction(r.Context(), name, action, func(line string) {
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

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

func startSSE(w http.ResponseWriter) (http.Flusher, bool) {
	w.Header().Set("Content-Type", "text/event-stream")
	w.Header().Set("Cache-Control", "no-cache")
	w.Header().Set("Connection", "keep-alive")
	flusher, ok := w.(http.Flusher)
	if ok {
		flusher.Flush()
	}
	return flusher, ok
}

func sendSSE(w http.ResponseWriter, f http.Flusher, canFlush bool, event, data string) {
	_, _ = fmt.Fprintf(w, "event: %s\ndata: %s\n\n", event, data)
	if canFlush {
		f.Flush()
	}
}
