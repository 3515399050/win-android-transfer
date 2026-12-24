package main

import (
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"log"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"github.com/gorilla/websocket"
	qrcode "github.com/skip2/go-qrcode"
)

const (
	maxWsFrameBytes = 64 * 1024
	wsWriteTimeout  = 10 * time.Second
	wsPongWait      = 60 * time.Second
	wsPingPeriod    = 25 * time.Second
)

type Server struct {
	rooms     *RoomManager
	ice       IceConfig
	staticDir string
	upgrader  websocket.Upgrader
}

type wsSender struct {
	conn *websocket.Conn
	mu   sync.Mutex
}

func (s *wsSender) SendJSON(v any) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	_ = s.conn.SetWriteDeadline(time.Now().Add(wsWriteTimeout))
	return s.conn.WriteJSON(v)
}

func (s *wsSender) SendPing() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.conn.WriteControl(websocket.PingMessage, []byte("ping"), time.Now().Add(wsWriteTimeout))
}

func (s *wsSender) Close() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.conn.Close()
}

func NewServer(rooms *RoomManager, ice IceConfig, staticDir string) *Server {
	s := &Server{
		rooms:     rooms,
		ice:       ice,
		staticDir: staticDir,
	}
	s.upgrader = websocket.Upgrader{
		ReadBufferSize:  4096,
		WriteBufferSize: 4096,
		CheckOrigin:     isAllowedOrigin,
	}
	return s
}

func isAllowedOrigin(r *http.Request) bool {
	origin := r.Header.Get("Origin")
	if origin == "" {
		return true
	}
	parsed, err := url.Parse(origin)
	if err != nil {
		return false
	}
	return strings.EqualFold(parsed.Host, r.Host)
}

func (s *Server) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", s.handleHealth)
	mux.HandleFunc("GET /api/ice-servers", s.handleIceServers)
	mux.HandleFunc("GET /api/qr", s.handleQR)
	mux.HandleFunc("GET /api/bind-qr", s.handleBindQR)
	mux.HandleFunc("GET /ws", s.handleWebSocket)
	mux.HandleFunc("GET /", s.handleStatic)
	return mux
}

func (s *Server) handleHealth(w http.ResponseWriter, _ *http.Request) {
	writeJSON(w, http.StatusOK, map[string]any{
		"ok":    true,
		"rooms": s.rooms.RoomCount(),
	})
}

func (s *Server) handleIceServers(w http.ResponseWriter, _ *http.Request) {
	writeJSON(w, http.StatusOK, map[string]any{
		"iceServers": s.ice.BuildIceServers(time.Now()),
	})
}

func (s *Server) handleQR(w http.ResponseWriter, r *http.Request) {
	room := strings.TrimSpace(r.URL.Query().Get("room"))
	if !isSixDigitCode(room) {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "room must be 6 digits"})
		return
	}
	host := strings.TrimSpace(r.Host)
	if !isSafeHost(host) {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "invalid host"})
		return
	}
	scheme := "http"
	if r.TLS != nil || strings.EqualFold(strings.TrimSpace(r.Header.Get("X-Forwarded-Proto")), "https") {
		scheme = "https"
	}
	target := scheme + "://" + host + "/?room=" + room
	png, err := qrcode.Encode(target, qrcode.Medium, 256)
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, map[string]any{"error": "qr generation failed"})
		return
	}
	w.Header().Set("Content-Type", "image/png")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.Header().Set("Cache-Control", "private, no-cache")
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write(png)
}

func (s *Server) handleBindQR(w http.ResponseWriter, r *http.Request) {
	key := strings.TrimSpace(r.URL.Query().Get("key"))
	if !IsValidPairKey(key) {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "invalid pair key"})
		return
	}
	host := strings.TrimSpace(r.Host)
	if !isSafeHost(host) {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "invalid host"})
		return
	}
	scheme := "http"
	if r.TLS != nil || strings.EqualFold(strings.TrimSpace(r.Header.Get("X-Forwarded-Proto")), "https") {
		scheme = "https"
	}
	target := scheme + "://" + host + "/?bind=" + key
	png, err := qrcode.Encode(target, qrcode.Medium, 256)
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, map[string]any{"error": "qr generation failed"})
		return
	}
	w.Header().Set("Content-Type", "image/png")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.Header().Set("Cache-Control", "private, no-cache")
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write(png)
}

func isSixDigitCode(s string) bool {
	if len(s) != 6 {
		return false
	}
	for i := 0; i < 6; i++ {
		if s[i] < '0' || s[i] > '9' {
			return false
		}
	}
	return true
}

func isSafeHost(host string) bool {
	if host == "" || len(host) > 255 {
		return false
	}
	for i := 0; i < len(host); i++ {
		ch := host[i]
		ok := (ch >= 'a' && ch <= 'z') ||
			(ch >= 'A' && ch <= 'Z') ||
			(ch >= '0' && ch <= '9') ||
			ch == '.' || ch == '-' || ch == ':' || ch == '[' || ch == ']'
		if !ok {
			return false
		}
	}
	return true
}

func (s *Server) handleStatic(w http.ResponseWriter, r *http.Request) {
	if s.staticDir == "" {
		http.NotFound(w, r)
		return
	}
	rel := strings.TrimPrefix(r.URL.Path, "/")
	if rel == "" {
		rel = "index.html"
	}
	if strings.Contains(rel, "..") || strings.Contains(rel, "\\") {
		http.Error(w, "forbidden", http.StatusForbidden)
		return
	}
	cleanRoot := filepath.Clean(s.staticDir)
	fullPath := filepath.Join(cleanRoot, filepath.FromSlash(rel))
	if !strings.HasPrefix(fullPath, cleanRoot+string(os.PathSeparator)) && fullPath != cleanRoot {
		http.Error(w, "forbidden", http.StatusForbidden)
		return
	}

	data, err := os.ReadFile(fullPath)
	if err != nil {
		http.NotFound(w, r)
		return
	}
	if rel == "index.html" {
		data = injectServerModeMeta(data, "remote")
	}
	contentType := mimeForExt(filepath.Ext(fullPath))
	w.Header().Set("Content-Type", contentType)
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.Header().Set("Cache-Control", "no-cache")
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write(data)
}

func injectServerModeMeta(html []byte, mode string) []byte {
	s := string(html)
	if strings.Contains(s, `name="hc-mode"`) {
		return html
	}
	meta := `<meta name="hc-mode" content="` + mode + `">`
	if idx := strings.Index(s, "</head>"); idx >= 0 {
		return []byte(s[:idx] + "  " + meta + "\n" + s[idx:])
	}
	return html
}

func (s *Server) handleWebSocket(w http.ResponseWriter, r *http.Request) {
	conn, err := s.upgrader.Upgrade(w, r, nil)
	if err != nil {
		return
	}
	sender := &wsSender{conn: conn}
	peer := &Peer{
		ID:     randomHex(8),
		Sender: sender,
	}
	clientKey := clientIP(r)

	conn.SetReadLimit(maxWsFrameBytes)
	_ = conn.SetReadDeadline(time.Now().Add(wsPongWait))
	conn.SetPongHandler(func(string) error {
		return conn.SetReadDeadline(time.Now().Add(wsPongWait))
	})

	done := make(chan struct{})
	go func() {
		ticker := time.NewTicker(wsPingPeriod)
		defer ticker.Stop()
		for {
			select {
			case <-ticker.C:
				if err := sender.SendPing(); err != nil {
					_ = sender.Close()
					return
				}
			case <-done:
				return
			}
		}
	}()

	var closeErr error
	defer func() {
		close(done)
		room := peer.Room
		boundHash := shortKeyHash(peer.BoundKey)
		role := peer.Role
		if other := s.rooms.Leave(peer); other != nil {
			_ = other.Sender.SendJSON(SignalMessage{Type: "peer_left"})
		}
		if room != "" || boundHash != "" {
			log.Printf("ws closed: room=%s bound=%s role=%s err=%v", room, boundHash, role, closeErr)
		}
		_ = sender.Close()
	}()

	for {
		var msg SignalMessage
		if err := conn.ReadJSON(&msg); err != nil {
			closeErr = err
			return
		}
		_ = conn.SetReadDeadline(time.Now().Add(wsPongWait))
		s.dispatch(peer, msg, clientKey)
	}
}

func (s *Server) dispatch(peer *Peer, msg SignalMessage, clientKey string) {
	switch msg.Type {
	case "ping":
		_ = peer.Sender.SendJSON(SignalMessage{Type: "pong"})

	case "create_room":
		code, err := s.rooms.CreateRoom(peer)
		if err != nil {
			log.Printf("create_room failed: err=%v", err)
			_ = peer.Sender.SendJSON(SignalMessage{Type: "error", Error: "房间数量已达上限"})
			return
		}
		log.Printf("room_created: room=%s active=%d", code, s.rooms.RoomCount())
		_ = peer.Sender.SendJSON(SignalMessage{
			Type:       "room_created",
			Room:       code,
			Role:       "host",
			IceServers: s.ice.BuildIceServers(time.Now()),
		})

	case "join_room":
		code := strings.TrimSpace(msg.Room)
		if len(code) != 6 {
			_ = peer.Sender.SendJSON(SignalMessage{Type: "error", Error: "请输入 6 位房间码"})
			return
		}
		host, retry, err := s.rooms.JoinRoom(code, peer, clientKey)
		if err != nil {
			log.Printf("join_room failed: room=%s err=%v active=%d", code, err, s.rooms.RoomCount())
			switch {
			case errors.Is(err, ErrRateLimited):
				_ = peer.Sender.SendJSON(SignalMessage{
					Type:          "error",
					Error:         "尝试次数过多，请稍后再试",
					RetryAfterSec: retry,
				})
			case errors.Is(err, ErrRoomFull):
				_ = peer.Sender.SendJSON(SignalMessage{Type: "error", Error: "该房间已有设备连接"})
			default:
				_ = peer.Sender.SendJSON(SignalMessage{Type: "error", Error: "房间不存在或已过期"})
			}
			return
		}
		log.Printf("room_joined: room=%s device=%q", code, msg.DeviceName)
		_ = peer.Sender.SendJSON(SignalMessage{
			Type:       "joined",
			Room:       code,
			Role:       "guest",
			IceServers: s.ice.BuildIceServers(time.Now()),
		})
		_ = host.Sender.SendJSON(SignalMessage{
			Type:       "peer_joined",
			Room:       code,
			DeviceName: msg.DeviceName,
		})

	case "join_bound":
		key := strings.TrimSpace(msg.PairKey)
		role := strings.TrimSpace(msg.Role)
		other, replaced, err := s.rooms.JoinBound(key, role, msg.DeviceName, peer)
		if err != nil {
			log.Printf("join_bound failed: role=%s err=%v", role, err)
			_ = peer.Sender.SendJSON(SignalMessage{Type: "error", Error: "绑定凭证无效或已达上限"})
			return
		}
		if replaced != nil {
			_ = replaced.Sender.Close()
		}
		iceServers := s.ice.BuildIceServers(time.Now())
		peerName := ""
		if other != nil {
			peerName = other.DeviceName
		}
		log.Printf("bound_joined: id=%s role=%s paired=%t device=%q", shortKeyHash(key), role, other != nil, msg.DeviceName)
		_ = peer.Sender.SendJSON(SignalMessage{
			Type:           "bound_joined",
			Role:           role,
			Paired:         other != nil,
			PeerDeviceName: peerName,
			IceServers:     iceServers,
		})
		if other != nil {
			_ = peer.Sender.SendJSON(SignalMessage{
				Type:       "peer_online",
				DeviceName: other.DeviceName,
				IceServers: iceServers,
			})
			_ = other.Sender.SendJSON(SignalMessage{
				Type:       "peer_online",
				DeviceName: msg.DeviceName,
				IceServers: iceServers,
			})
		}

	case "signal":
		if len(msg.Payload) == 0 {
			return
		}
		sigType := extractSignalType(msg.Payload)
		target := s.rooms.TargetForSignal(peer)
		if target == nil {
			log.Printf("signal dropped: room=%s bound=%s role=%s type=%s (no peer)", peer.Room, shortKeyHash(peer.BoundKey), peer.Role, sigType)
			_ = peer.Sender.SendJSON(SignalMessage{Type: "error", Error: "对方尚未连接"})
			return
		}
		log.Printf("signal relay: room=%s bound=%s from=%s type=%s", peer.Room, shortKeyHash(peer.BoundKey), peer.Role, sigType)
		_ = target.Sender.SendJSON(SignalMessage{
			Type:    "signal",
			Room:    peer.Room,
			Payload: msg.Payload,
		})

	case "leave_room":
		if other := s.rooms.Leave(peer); other != nil {
			_ = other.Sender.SendJSON(SignalMessage{Type: "peer_left"})
		}

	default:
		_ = peer.Sender.SendJSON(SignalMessage{Type: "error", Error: "未知信令类型"})
	}
}

func clientIP(r *http.Request) string {
	if realIP := strings.TrimSpace(r.Header.Get("X-Real-IP")); realIP != "" {
		return realIP
	}
	if xff := r.Header.Get("X-Forwarded-For"); xff != "" {
		first := strings.TrimSpace(strings.Split(xff, ",")[0])
		if first != "" {
			return first
		}
	}
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err == nil && host != "" {
		return host
	}
	return r.RemoteAddr
}

func writeJSON(w http.ResponseWriter, status int, payload any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(payload)
}

func mimeForExt(ext string) string {
	switch strings.ToLower(ext) {
	case ".html":
		return "text/html; charset=utf-8"
	case ".css":
		return "text/css; charset=utf-8"
	case ".js", ".mjs":
		return "application/javascript; charset=utf-8"
	case ".json":
		return "application/json; charset=utf-8"
	case ".svg":
		return "image/svg+xml"
	case ".png":
		return "image/png"
	case ".ico":
		return "image/x-icon"
	default:
		return "application/octet-stream"
	}
}

func randomHex(byteCount int) string {
	b := make([]byte, byteCount)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

func shortKeyHash(key string) string {
	if key == "" {
		return ""
	}
	sum := sha256.Sum256([]byte(key))
	return hex.EncodeToString(sum[:4])
}

func extractSignalType(raw json.RawMessage) string {
	var hdr struct {
		Type string `json:"type"`
	}
	if err := json.Unmarshal(raw, &hdr); err != nil {
		return "unknown"
	}
	if hdr.Type == "" {
		return "unknown"
	}
	return hdr.Type
}
