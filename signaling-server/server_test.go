package main

import (
	"crypto/hmac"
	"crypto/sha1"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

type fakeSender struct {
	sent   []any
	closed bool
}

func (f *fakeSender) SendJSON(v any) error {
	f.sent = append(f.sent, v)
	return nil
}

func (f *fakeSender) Close() error {
	f.closed = true
	return nil
}

func TestBuildIceServersGeneratesTurnCredential(t *testing.T) {
	now := time.Unix(1700000000, 0)
	cfg := IceConfig{
		StunURLs:   []string{"stun:example.com:3478"},
		TurnURLs:   []string{"turn:example.com:3478?transport=udp"},
		TurnSecret: "super-secret",
		TurnTTL:    600 * time.Second,
	}

	servers := cfg.BuildIceServers(now)
	if len(servers) != 2 {
		t.Fatalf("expected 2 ice servers, got %d", len(servers))
	}
	turn := servers[1]
	if !strings.HasPrefix(turn.Username, "1700000600:") {
		t.Fatalf("unexpected TURN username: %s", turn.Username)
	}
	mac := hmac.New(sha1.New, []byte("super-secret"))
	mac.Write([]byte(turn.Username))
	expected := base64.StdEncoding.EncodeToString(mac.Sum(nil))
	if turn.Credential != expected {
		t.Fatalf("TURN credential mismatch: got %s want %s", turn.Credential, expected)
	}
}

func TestRoomManagerLifecycleAndRateLimit(t *testing.T) {
	now := time.Unix(1000, 0)
	m := NewRoomManager(2, 60*time.Second)
	m.nowFn = func() time.Time { return now }
	m.maxFailures = 3
	m.lockout = 10 * time.Second

	host := &Peer{ID: "h1", Sender: &fakeSender{}}
	code, err := m.CreateRoom(host)
	if err != nil {
		t.Fatalf("CreateRoom failed: %v", err)
	}
	if len(code) != 6 {
		t.Fatalf("expected 6-digit code, got %q", code)
	}

	// Rate limit wrong room attempts
	wrong := &Peer{ID: "g-bad", Sender: &fakeSender{}}
	if _, _, err := m.JoinRoom("999999", wrong, "1.2.3.4"); !errors.Is(err, ErrRoomNotFound) {
		t.Fatalf("expected ErrRoomNotFound, got %v", err)
	}
	if _, _, err := m.JoinRoom("999998", wrong, "1.2.3.4"); !errors.Is(err, ErrRoomNotFound) {
		t.Fatalf("expected ErrRoomNotFound, got %v", err)
	}
	if _, retry, err := m.JoinRoom("999997", wrong, "1.2.3.4"); !errors.Is(err, ErrRateLimited) || retry != 10 {
		t.Fatalf("expected ErrRateLimited(10), got err=%v retry=%d", err, retry)
	}

	// Even valid code blocked during lockout
	guest := &Peer{ID: "g1", Sender: &fakeSender{}}
	if _, _, err := m.JoinRoom(code, guest, "1.2.3.4"); !errors.Is(err, ErrRateLimited) {
		t.Fatalf("expected ErrRateLimited during lockout, got %v", err)
	}

	// After lockout expires, join succeeds
	now = now.Add(10 * time.Second)
	gotHost, _, err := m.JoinRoom(code, guest, "1.2.3.4")
	if err != nil || gotHost != host {
		t.Fatalf("expected join success, got host=%v err=%v", gotHost, err)
	}

	// Second guest rejected
	extra := &Peer{ID: "g2", Sender: &fakeSender{}}
	if _, _, err := m.JoinRoom(code, extra, "5.6.7.8"); !errors.Is(err, ErrRoomFull) {
		t.Fatalf("expected ErrRoomFull, got %v", err)
	}

	// Idle TTL expiry cleans up room and closes senders
	now = now.Add(61 * time.Second)
	if removed := m.CleanupExpired(now); removed != 1 {
		t.Fatalf("expected 1 expired room, got %d", removed)
	}
	if m.RoomCount() != 0 {
		t.Fatalf("expected 0 rooms left, got %d", m.RoomCount())
	}
}

func TestWebSocketSignalingAndStaticRoutes(t *testing.T) {
	dir := t.TempDir()
	if err := os.WriteFile(filepath.Join(dir, "index.html"), []byte("<html><head></head><body><h1>hello</h1></body></html>"), 0o600); err != nil {
		t.Fatal(err)
	}
	srv := NewServer(NewRoomManager(16, time.Minute), IceConfig{}, dir)
	ts := httptest.NewServer(srv.Handler())
	defer ts.Close()

	// Health check and static serving
	healthRes, err := http.Get(ts.URL + "/healthz")
	if err != nil || healthRes.StatusCode != http.StatusOK {
		t.Fatalf("healthz failed: res=%v err=%v", healthRes, err)
	}
	_ = healthRes.Body.Close()

	indexRes, err := http.Get(ts.URL + "/")
	if err != nil || indexRes.StatusCode != http.StatusOK || indexRes.Header.Get("X-Content-Type-Options") != "nosniff" {
		t.Fatalf("static index check failed: res=%v err=%v", indexRes, err)
	}
	indexBody, _ := io.ReadAll(indexRes.Body)
	_ = indexRes.Body.Close()
	if !strings.Contains(string(indexBody), `<meta name="hc-mode" content="remote">`) {
		t.Fatalf("expected hc-mode remote meta injected, got %s", string(indexBody))
	}

	badRes, err := http.Get(ts.URL + "/../secret")
	if err != nil || (badRes.StatusCode != http.StatusForbidden && badRes.StatusCode != http.StatusNotFound) {
		t.Fatalf("expected traversal blocked, got res=%v err=%v", badRes, err)
	}
	_ = badRes.Body.Close()

	// WebSocket signaling flow
	wsURL := "ws" + strings.TrimPrefix(ts.URL, "http") + "/ws"
	hostConn, _, err := websocket.DefaultDialer.Dial(wsURL, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer hostConn.Close()

	guestConn, _, err := websocket.DefaultDialer.Dial(wsURL, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer guestConn.Close()

	if err := hostConn.WriteJSON(SignalMessage{Type: "ping"}); err != nil {
		t.Fatal(err)
	}
	var pong SignalMessage
	if err := hostConn.ReadJSON(&pong); err != nil || pong.Type != "pong" {
		t.Fatalf("expected pong, got %+v err=%v", pong, err)
	}

	if err := hostConn.WriteJSON(SignalMessage{Type: "create_room"}); err != nil {
		t.Fatal(err)
	}
	var created SignalMessage
	if err := hostConn.ReadJSON(&created); err != nil {
		t.Fatal(err)
	}
	if created.Type != "room_created" || len(created.Room) != 6 || len(created.IceServers) == 0 {
		t.Fatalf("unexpected room_created: %+v", created)
	}

	if err := guestConn.WriteJSON(SignalMessage{Type: "join_room", Room: created.Room, DeviceName: "Edge-PC"}); err != nil {
		t.Fatal(err)
	}
	var joined SignalMessage
	if err := guestConn.ReadJSON(&joined); err != nil || joined.Type != "joined" {
		t.Fatalf("unexpected joined: %+v err=%v", joined, err)
	}
	var peerJoined SignalMessage
	if err := hostConn.ReadJSON(&peerJoined); err != nil || peerJoined.Type != "peer_joined" || peerJoined.DeviceName != "Edge-PC" {
		t.Fatalf("unexpected peer_joined: %+v err=%v", peerJoined, err)
	}

	offerPayload := json.RawMessage(`{"sdp":"v=0","type":"offer"}`)
	if err := hostConn.WriteJSON(SignalMessage{Type: "signal", Payload: offerPayload}); err != nil {
		t.Fatal(err)
	}
	var relayed SignalMessage
	if err := guestConn.ReadJSON(&relayed); err != nil || relayed.Type != "signal" || string(relayed.Payload) != string(offerPayload) {
		t.Fatalf("unexpected relayed signal: %+v err=%v", relayed, err)
	}

	if err := guestConn.WriteJSON(SignalMessage{Type: "leave_room"}); err != nil {
		t.Fatal(err)
	}
	var left SignalMessage
	if err := hostConn.ReadJSON(&left); err != nil || left.Type != "peer_left" {
		t.Fatalf("unexpected peer_left: %+v err=%v", left, err)
	}
}

func TestQrEndpointValidatesRoomAndReturnsPng(t *testing.T) {
	srv := NewServer(NewRoomManager(8, time.Minute), IceConfig{}, "")
	ts := httptest.NewServer(srv.Handler())
	defer ts.Close()

	res, err := http.Get(ts.URL + "/api/qr?room=123456")
	if err != nil {
		t.Fatal(err)
	}
	defer res.Body.Close()
	if res.StatusCode != http.StatusOK {
		t.Fatalf("expected 200, got %d", res.StatusCode)
	}
	if ct := res.Header.Get("Content-Type"); ct != "image/png" {
		t.Fatalf("expected image/png, got %q", ct)
	}
	if res.Header.Get("X-Content-Type-Options") != "nosniff" {
		t.Fatalf("missing nosniff header")
	}
	buf := make([]byte, 8)
	n, _ := res.Body.Read(buf)
	if n < 8 || string(buf[:4]) != "\x89PNG" {
		t.Fatalf("expected PNG header bytes, got %x", buf[:n])
	}

	badRoom, err := http.Get(ts.URL + "/api/qr?room=abc")
	if err != nil {
		t.Fatal(err)
	}
	_ = badRoom.Body.Close()
	if badRoom.StatusCode != http.StatusBadRequest {
		t.Fatalf("expected 400 for bad room, got %d", badRoom.StatusCode)
	}

	if isSafeHost("evil.com/path") || isSafeHost("evil.com?x=1") {
		t.Fatalf("expected unsafe host rejected")
	}
	if !isSafeHost("8.137.99.122:8787") || !isSafeHost("transfer.example.com") {
		t.Fatalf("expected valid host accepted")
	}
}

func TestBoundPairFlowAndBindQrEndpoint(t *testing.T) {
	srv := NewServer(NewRoomManager(8, time.Minute), IceConfig{}, "")
	ts := httptest.NewServer(srv.Handler())
	defer ts.Close()

	key := "0123456789abcdef0123456789abcdef"

	// Bind QR validation
	badRes, err := http.Get(ts.URL + "/api/bind-qr?key=short")
	if err != nil {
		t.Fatal(err)
	}
	_ = badRes.Body.Close()
	if badRes.StatusCode != http.StatusBadRequest {
		t.Fatalf("expected 400 for short key, got %d", badRes.StatusCode)
	}

	okRes, err := http.Get(ts.URL + "/api/bind-qr?key=" + key)
	if err != nil {
		t.Fatal(err)
	}
	defer okRes.Body.Close()
	if okRes.StatusCode != http.StatusOK || okRes.Header.Get("Content-Type") != "image/png" {
		t.Fatalf("expected 200 image/png for bind-qr, got %d %q", okRes.StatusCode, okRes.Header.Get("Content-Type"))
	}

	wsURL := "ws" + strings.TrimPrefix(ts.URL, "http") + "/ws"
	pcConn, _, err := websocket.DefaultDialer.Dial(wsURL, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer pcConn.Close()
	phoneConn, _, err := websocket.DefaultDialer.Dial(wsURL, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer phoneConn.Close()

	if err := pcConn.WriteJSON(SignalMessage{Type: "join_bound", PairKey: key, Role: "pc", DeviceName: "Edge"}); err != nil {
		t.Fatal(err)
	}
	var pcJoined SignalMessage
	if err := pcConn.ReadJSON(&pcJoined); err != nil || pcJoined.Type != "bound_joined" || pcJoined.Paired {
		t.Fatalf("unexpected pc bound_joined: %+v err=%v", pcJoined, err)
	}

	if err := phoneConn.WriteJSON(SignalMessage{Type: "join_bound", PairKey: key, Role: "phone", DeviceName: "V2405A"}); err != nil {
		t.Fatal(err)
	}
	var phoneJoined SignalMessage
	if err := phoneConn.ReadJSON(&phoneJoined); err != nil || phoneJoined.Type != "bound_joined" || !phoneJoined.Paired || phoneJoined.PeerDeviceName != "Edge" {
		t.Fatalf("unexpected phone bound_joined: %+v err=%v", phoneJoined, err)
	}
	var phoneOnline SignalMessage
	if err := phoneConn.ReadJSON(&phoneOnline); err != nil || phoneOnline.Type != "peer_online" || phoneOnline.DeviceName != "Edge" {
		t.Fatalf("unexpected phone peer_online: %+v err=%v", phoneOnline, err)
	}
	var pcOnline SignalMessage
	if err := pcConn.ReadJSON(&pcOnline); err != nil || pcOnline.Type != "peer_online" || pcOnline.DeviceName != "V2405A" {
		t.Fatalf("unexpected pc peer_online: %+v err=%v", pcOnline, err)
	}

	// Relay lan_offer from phone to pc over bound pair
	offer := json.RawMessage(`{"type":"lan_offer","urls":["http://192.168.1.5:8080/?token=abc"]}`)
	if err := phoneConn.WriteJSON(SignalMessage{Type: "signal", Payload: offer}); err != nil {
		t.Fatal(err)
	}
	var relayed SignalMessage
	if err := pcConn.ReadJSON(&relayed); err != nil || relayed.Type != "signal" || string(relayed.Payload) != string(offer) {
		t.Fatalf("unexpected bound relay: %+v err=%v", relayed, err)
	}
}
