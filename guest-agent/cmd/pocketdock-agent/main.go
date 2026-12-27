package main

import (
	"context"
	"flag"
	"log"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	"pocketdock-agent/internal/api"
	"pocketdock-agent/internal/auth"
	"pocketdock-agent/internal/docker"
	"pocketdock-agent/internal/workspace"
)

func main() {
	listenAddr := flag.String("listen", "0.0.0.0:7080", "HTTP listen address (must be 0.0.0.0 inside QEMU SLIRP)")
	dockerSock := flag.String("docker-sock", "/var/run/docker.sock", "Path to Docker daemon Unix socket")
	stacksDir := flag.String("stacks-dir", "/var/lib/pocketdock/stacks", "Directory storing Docker Compose stacks")
	workspaceDir := flag.String("workspace-dir", "/var/lib/pocketdock/workspace", "Directory storing user automation scripts/files")
	diskPath := flag.String("disk-path", "/var/lib/docker", "Path checked for disk usage stats")
	tokenFlag := flag.String("token", "", "Explicit bearer token (overrides token file and /proc/cmdline)")
	tokenFile := flag.String("token-file", "", "Optional path to file containing bearer token")
	cmdlinePath := flag.String("cmdline-path", "/proc/cmdline", "Path to kernel cmdline")
	flag.Parse()

	token := auth.LoadToken(*tokenFlag, *tokenFile, *cmdlinePath)
	if token == "" {
		token = auth.LoadToken(os.Getenv("POCKETDOCK_TOKEN"), "", *cmdlinePath)
	}
	if token == "" {
		log.Println("WARNING: no pocketdock_token found; /v1/* endpoints will fail closed (503) until configured")
	}

	dockerClient := docker.NewClient(*dockerSock)
	stackMgr := docker.NewStackManager(*stacksDir)
	wsMgr := workspace.NewManager(*workspaceDir)
	srv := api.NewServer(dockerClient, stackMgr, token, *diskPath, wsMgr)

	httpServer := &http.Server{
		Addr:              *listenAddr,
		Handler:           srv.Handler(),
		ReadHeaderTimeout: 10 * time.Second,
	}

	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()

	go func() {
		log.Printf("pocketdock-agent %s listening on %s (docker=%s)", api.AgentVersion, *listenAddr, *dockerSock)
		if err := httpServer.ListenAndServe(); err != nil && err != http.ErrServerClosed {
			log.Fatalf("server error: %v", err)
		}
	}()

	<-ctx.Done()
	log.Println("shutting down pocketdock-agent...")
	shutCtx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	_ = httpServer.Shutdown(shutCtx)
}
