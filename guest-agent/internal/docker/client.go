package docker

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"time"
)

var validContainerID = regexp.MustCompile(`^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,127}$`)

func IsValidIDOrName(id string) bool {
	return validContainerID.MatchString(id)
}

type Client struct {
	socketPath string
	httpClient *http.Client
}

func NewClient(socketPath string) *Client {
	if socketPath == "" {
		socketPath = "/var/run/docker.sock"
	}
	transport := &http.Transport{
		DialContext: func(ctx context.Context, _, _ string) (net.Conn, error) {
			var d net.Dialer
			return d.DialContext(ctx, "unix", socketPath)
		},
	}
	return &Client{
		socketPath: socketPath,
		httpClient: &http.Client{
			Transport: transport,
			Timeout:   60 * time.Second,
		},
	}
}

func (c *Client) streamHTTPClient() *http.Client {
	return &http.Client{
		Transport: c.httpClient.Transport,
		Timeout:   0,
	}
}

func (c *Client) request(ctx context.Context, method, path string, body any) (*http.Response, error) {
	var r io.Reader
	if body != nil {
		b, err := json.Marshal(body)
		if err != nil {
			return nil, err
		}
		r = bytes.NewReader(b)
	}
	req, err := http.NewRequestWithContext(ctx, method, "http://docker"+path, r)
	if err != nil {
		return nil, err
	}
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	return c.httpClient.Do(req)
}

func (c *Client) Ping(ctx context.Context) error {
	ctx, cancel := context.WithTimeout(ctx, 2*time.Second)
	defer cancel()
	resp, err := c.request(ctx, http.MethodGet, "/_ping", nil)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode >= 300 {
		return fmt.Errorf("docker ping status %d", resp.StatusCode)
	}
	return nil
}

type VersionInfo struct {
	Version    string `json:"Version"`
	APIVersion string `json:"ApiVersion"`
	Arch       string `json:"Arch"`
}

func (c *Client) Version(ctx context.Context) (VersionInfo, error) {
	var info VersionInfo
	resp, err := c.request(ctx, http.MethodGet, "/version", nil)
	if err != nil {
		return info, err
	}
	defer resp.Body.Close()
	if resp.StatusCode >= 300 {
		return info, readAPIError(resp)
	}
	err = json.NewDecoder(resp.Body).Decode(&info)
	return info, err
}

type PortBinding struct {
	IP          string `json:"IP,omitempty"`
	PrivatePort int    `json:"PrivatePort"`
	PublicPort  int    `json:"PublicPort,omitempty"`
	Type        string `json:"Type"`
}

type ContainerSummary struct {
	ID      string            `json:"Id"`
	Names   []string          `json:"Names"`
	Image   string            `json:"Image"`
	State   string            `json:"State"`
	Status  string            `json:"Status"`
	Created int64             `json:"Created"`
	Ports   []PortBinding     `json:"Ports"`
	Labels  map[string]string `json:"Labels"`
}

func (c *Client) ListContainers(ctx context.Context, all bool) ([]ContainerSummary, error) {
	path := "/containers/json?all=" + strconv.FormatBool(all)
	resp, err := c.request(ctx, http.MethodGet, path, nil)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode >= 300 {
		return nil, readAPIError(resp)
	}
	var out []ContainerSummary
	if err := json.NewDecoder(resp.Body).Decode(&out); err != nil {
		return nil, err
	}
	if out == nil {
		out = []ContainerSummary{}
	}
	return out, nil
}

type RunContainerRequest struct {
	Name          string            `json:"name"`
	Image         string            `json:"image"`
	Env           []string          `json:"env"`
	Ports         map[string]int    `json:"ports"` // containerPort/proto -> hostPort
	Volumes       []string          `json:"volumes"`
	RestartPolicy string            `json:"restartPolicy"`
	Cmd           []string          `json:"cmd"`
	Labels        map[string]string `json:"labels"`
}

func (c *Client) CreateAndStartContainer(ctx context.Context, req RunContainerRequest) (string, error) {
	if req.Image == "" {
		return "", fmt.Errorf("image is required")
	}
	if req.Name != "" && !IsValidIDOrName(req.Name) {
		return "", fmt.Errorf("invalid container name")
	}
	exposed := map[string]any{}
	portBindings := map[string][]map[string]string{}
	for cPort, hPort := range req.Ports {
		key := cPort
		if !strings.Contains(key, "/") {
			key += "/tcp"
		}
		exposed[key] = struct{}{}
		if hPort > 0 {
			portBindings[key] = []map[string]string{
				{"HostIp": "0.0.0.0", "HostPort": strconv.Itoa(hPort)},
			}
		}
	}
	restartName := req.RestartPolicy
	if restartName == "" {
		restartName = "unless-stopped"
	}
	payload := map[string]any{
		"Image":        req.Image,
		"Env":          req.Env,
		"ExposedPorts": exposed,
		"Labels":       req.Labels,
		"HostConfig": map[string]any{
			"PortBindings":  portBindings,
			"Binds":         req.Volumes,
			"RestartPolicy": map[string]any{"Name": restartName},
		},
	}
	if len(req.Cmd) > 0 {
		payload["Cmd"] = req.Cmd
	}
	createPath := "/containers/create"
	if req.Name != "" {
		createPath += "?name=" + url.QueryEscape(req.Name)
	}
	resp, err := c.request(ctx, http.MethodPost, createPath, payload)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()
	if resp.StatusCode >= 300 {
		return "", readAPIError(resp)
	}
	var created struct {
		ID string `json:"Id"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&created); err != nil {
		return "", err
	}
	if err := c.ContainerAction(ctx, created.ID, "start"); err != nil {
		return created.ID, err
	}
	return created.ID, nil
}

func (c *Client) ContainerAction(ctx context.Context, id, action string) error {
	if !IsValidIDOrName(id) {
		return fmt.Errorf("invalid container id")
	}
	switch action {
	case "start", "stop", "restart":
	default:
		return fmt.Errorf("unsupported action: %s", action)
	}
	resp, err := c.request(ctx, http.MethodPost, fmt.Sprintf("/containers/%s/%s", url.PathEscape(id), action), nil)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode >= 300 && resp.StatusCode != http.StatusNotModified {
		return readAPIError(resp)
	}
	return nil
}

func (c *Client) RemoveContainer(ctx context.Context, id string, force bool) error {
	if !IsValidIDOrName(id) {
		return fmt.Errorf("invalid container id")
	}
	path := fmt.Sprintf("/containers/%s?force=%t", url.PathEscape(id), force)
	resp, err := c.request(ctx, http.MethodDelete, path, nil)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode >= 300 {
		return readAPIError(resp)
	}
	return nil
}

func (c *Client) StreamLogs(ctx context.Context, id string, tail int, follow bool) (io.ReadCloser, error) {
	if !IsValidIDOrName(id) {
		return nil, fmt.Errorf("invalid container id")
	}
	if tail <= 0 || tail > 5000 {
		tail = 200
	}
	path := fmt.Sprintf("/containers/%s/logs?stdout=1&stderr=1&timestamps=1&follow=%t&tail=%d", url.PathEscape(id), follow, tail)
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, "http://docker"+path, nil)
	if err != nil {
		return nil, err
	}
	resp, err := c.streamHTTPClient().Do(req)
	if err != nil {
		return nil, err
	}
	if resp.StatusCode >= 300 {
		defer resp.Body.Close()
		return nil, readAPIError(resp)
	}
	return resp.Body, nil
}

func (c *Client) PullImageStream(ctx context.Context, image string) (io.ReadCloser, error) {
	if strings.TrimSpace(image) == "" {
		return nil, fmt.Errorf("image is required")
	}
	ref := image
	tag := ""
	if idx := strings.LastIndex(image, ":"); idx > strings.LastIndex(image, "/") {
		ref = image[:idx]
		tag = image[idx+1:]
	}
	if tag == "" {
		tag = "latest"
	}
	path := fmt.Sprintf("/images/create?fromImage=%s&tag=%s", url.QueryEscape(ref), url.QueryEscape(tag))
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, "http://docker"+path, nil)
	if err != nil {
		return nil, err
	}
	resp, err := c.streamHTTPClient().Do(req)
	if err != nil {
		return nil, err
	}
	if resp.StatusCode >= 300 {
		defer resp.Body.Close()
		return nil, readAPIError(resp)
	}
	return resp.Body, nil
}

type ImageSummary struct {
	ID       string   `json:"Id"`
	RepoTags []string `json:"RepoTags"`
	Size     int64    `json:"Size"`
	Created  int64    `json:"Created"`
}

func (c *Client) ListImages(ctx context.Context) ([]ImageSummary, error) {
	resp, err := c.request(ctx, http.MethodGet, "/images/json", nil)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode >= 300 {
		return nil, readAPIError(resp)
	}
	var out []ImageSummary
	if err := json.NewDecoder(resp.Body).Decode(&out); err != nil {
		return nil, err
	}
	if out == nil {
		out = []ImageSummary{}
	}
	return out, nil
}

func (c *Client) RemoveImage(ctx context.Context, id string, force bool) error {
	if strings.TrimSpace(id) == "" {
		return fmt.Errorf("image id required")
	}
	path := fmt.Sprintf("/images/%s?force=%t", url.PathEscape(id), force)
	resp, err := c.request(ctx, http.MethodDelete, path, nil)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode >= 300 {
		return readAPIError(resp)
	}
	return nil
}

type VolumeSummary struct {
	Name       string `json:"Name"`
	Driver     string `json:"Driver"`
	Mountpoint string `json:"Mountpoint"`
	CreatedAt  string `json:"CreatedAt"`
}

func (c *Client) ListVolumes(ctx context.Context) ([]VolumeSummary, error) {
	resp, err := c.request(ctx, http.MethodGet, "/volumes", nil)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode >= 300 {
		return nil, readAPIError(resp)
	}
	var wrap struct {
		Volumes []VolumeSummary `json:"Volumes"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&wrap); err != nil {
		return nil, err
	}
	if wrap.Volumes == nil {
		wrap.Volumes = []VolumeSummary{}
	}
	return wrap.Volumes, nil
}

func (c *Client) RemoveVolume(ctx context.Context, name string, force bool) error {
	if !IsValidIDOrName(name) {
		return fmt.Errorf("invalid volume name")
	}
	path := fmt.Sprintf("/volumes/%s?force=%t", url.PathEscape(name), force)
	resp, err := c.request(ctx, http.MethodDelete, path, nil)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode >= 300 {
		return readAPIError(resp)
	}
	return nil
}

func readAPIError(resp *http.Response) error {
	b, _ := io.ReadAll(io.LimitReader(resp.Body, 4096))
	msg := strings.TrimSpace(string(b))
	if msg == "" {
		return fmt.Errorf("docker API HTTP %d", resp.StatusCode)
	}
	return fmt.Errorf("docker API HTTP %d: %s", resp.StatusCode, msg)
}
