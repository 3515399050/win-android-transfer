package main

import (
	"crypto/rand"
	"encoding/json"
	"errors"
	"fmt"
	"math/big"
	"sync"
	"time"
)

var (
	ErrRoomNotFound = errors.New("room_not_found")
	ErrRoomFull     = errors.New("room_full")
	ErrTooManyRooms = errors.New("too_many_rooms")
	ErrRateLimited  = errors.New("rate_limited")
)

type PeerSender interface {
	SendJSON(v any) error
	Close() error
}

type Peer struct {
	ID     string
	Role   string // "host" or "guest"
	Room   string
	Sender PeerSender
}

type Room struct {
	Code       string
	Host       *Peer
	Guest      *Peer
	LastActive time.Time
}

type failState struct {
	count       int
	lockedUntil time.Time
}

type RoomManager struct {
	mu          sync.Mutex
	rooms       map[string]*Room
	failures    map[string]*failState
	maxRooms    int
	roomTTL     time.Duration
	maxFailures int
	lockout     time.Duration
	nowFn       func() time.Time
}

func NewRoomManager(maxRooms int, roomTTL time.Duration) *RoomManager {
	if maxRooms <= 0 {
		maxRooms = 256
	}
	if roomTTL <= 0 {
		roomTTL = 10 * time.Minute
	}
	return &RoomManager{
		rooms:       make(map[string]*Room),
		failures:    make(map[string]*failState),
		maxRooms:    maxRooms,
		roomTTL:     roomTTL,
		maxFailures: 5,
		lockout:     15 * time.Second,
		nowFn:       time.Now,
	}
}

func (m *RoomManager) CreateRoom(host *Peer) (string, error) {
	m.mu.Lock()
	defer m.mu.Unlock()

	if host.Room != "" {
		m.leaveLocked(host)
	}
	if len(m.rooms) >= m.maxRooms {
		return "", ErrTooManyRooms
	}

	code := m.generateCodeLocked()
	host.Role = "host"
	host.Room = code
	m.rooms[code] = &Room{
		Code:       code,
		Host:       host,
		LastActive: m.nowFn(),
	}
	return code, nil
}

func (m *RoomManager) JoinRoom(code string, guest *Peer, clientKey string) (*Peer, int, error) {
	m.mu.Lock()
	defer m.mu.Unlock()

	now := m.nowFn()
	if st, ok := m.failures[clientKey]; ok && now.Before(st.lockedUntil) {
		retry := int((st.lockedUntil.Sub(now) + time.Second - 1) / time.Second)
		if retry < 1 {
			retry = 1
		}
		return nil, retry, ErrRateLimited
	}

	room, ok := m.rooms[code]
	if !ok {
		retry, limited := m.recordFailureLocked(clientKey, now)
		if limited {
			return nil, retry, ErrRateLimited
		}
		return nil, 0, ErrRoomNotFound
	}
	if room.Guest != nil {
		return nil, 0, ErrRoomFull
	}

	delete(m.failures, clientKey)
	if guest.Room != "" {
		m.leaveLocked(guest)
	}
	guest.Role = "guest"
	guest.Room = code
	room.Guest = guest
	room.LastActive = now
	return room.Host, 0, nil
}

func (m *RoomManager) TargetForSignal(sender *Peer) *Peer {
	m.mu.Lock()
	defer m.mu.Unlock()

	room, ok := m.rooms[sender.Room]
	if !ok {
		return nil
	}
	room.LastActive = m.nowFn()
	if sender == room.Host {
		return room.Guest
	}
	if sender == room.Guest {
		return room.Host
	}
	return nil
}

func (m *RoomManager) Leave(peer *Peer) *Peer {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.leaveLocked(peer)
}

func (m *RoomManager) leaveLocked(peer *Peer) *Peer {
	if peer.Room == "" {
		return nil
	}
	code := peer.Room
	peer.Room = ""
	room, ok := m.rooms[code]
	if !ok {
		return nil
	}
	if peer == room.Host {
		other := room.Guest
		if other != nil {
			other.Room = ""
		}
		delete(m.rooms, code)
		return other
	}
	if peer == room.Guest {
		room.Guest = nil
		room.LastActive = m.nowFn()
		return room.Host
	}
	return nil
}

func (m *RoomManager) CleanupExpired(now time.Time) int {
	m.mu.Lock()
	defer m.mu.Unlock()

	removed := 0
	for code, room := range m.rooms {
		if now.Sub(room.LastActive) > m.roomTTL {
			if room.Host != nil {
				room.Host.Room = ""
				_ = room.Host.Sender.Close()
			}
			if room.Guest != nil {
				room.Guest.Room = ""
				_ = room.Guest.Sender.Close()
			}
			delete(m.rooms, code)
			removed++
		}
	}
	for key, st := range m.failures {
		if st.count == 0 && !now.Before(st.lockedUntil) {
			delete(m.failures, key)
		}
	}
	return removed
}

func (m *RoomManager) RoomCount() int {
	m.mu.Lock()
	defer m.mu.Unlock()
	return len(m.rooms)
}

func (m *RoomManager) recordFailureLocked(key string, now time.Time) (int, bool) {
	st, ok := m.failures[key]
	if !ok {
		st = &failState{}
		m.failures[key] = st
	}
	st.count++
	if st.count >= m.maxFailures {
		st.count = 0
		st.lockedUntil = now.Add(m.lockout)
		retry := int((m.lockout + time.Second - 1) / time.Second)
		return retry, true
	}
	return 0, false
}

func (m *RoomManager) generateCodeLocked() string {
	for {
		n, err := rand.Int(rand.Reader, big.NewInt(1_000_000))
		if err != nil {
			code := fmt.Sprintf("%06d", m.nowFn().UnixNano()%1_000_000)
			if _, exists := m.rooms[code]; !exists {
				return code
			}
			continue
		}
		code := fmt.Sprintf("%06d", n.Int64())
		if _, exists := m.rooms[code]; !exists {
			return code
		}
	}
}

type SignalMessage struct {
	Type          string          `json:"type"`
	Room          string          `json:"room,omitempty"`
	Role          string          `json:"role,omitempty"`
	DeviceName    string          `json:"deviceName,omitempty"`
	Payload       json.RawMessage `json:"payload,omitempty"`
	IceServers    []IceServer     `json:"iceServers,omitempty"`
	Error         string          `json:"error,omitempty"`
	RetryAfterSec int             `json:"retryAfterSec,omitempty"`
}
