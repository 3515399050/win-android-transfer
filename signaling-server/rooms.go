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
	ErrRoomNotFound  = errors.New("room_not_found")
	ErrRoomFull      = errors.New("room_full")
	ErrTooManyRooms  = errors.New("too_many_rooms")
	ErrRateLimited   = errors.New("rate_limited")
	ErrInvalidPair   = errors.New("invalid_pair_key")
	ErrInvalidRole   = errors.New("invalid_role")
)

type PeerSender interface {
	SendJSON(v any) error
	Close() error
}

type Peer struct {
	ID         string
	Role       string // "host", "guest", "pc", or "phone"
	Room       string
	BoundKey   string
	DeviceName string
	Sender     PeerSender
}

type Room struct {
	Code       string
	Host       *Peer
	Guest      *Peer
	LastActive time.Time
}

type BoundPair struct {
	Key        string
	PC         *Peer
	Phone      *Peer
	LastActive time.Time
}

type failState struct {
	count       int
	lockedUntil time.Time
}

type RoomManager struct {
	mu          sync.Mutex
	rooms       map[string]*Room
	boundPairs  map[string]*BoundPair
	failures    map[string]*failState
	maxRooms    int
	maxBound    int
	roomTTL     time.Duration
	boundTTL    time.Duration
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
		boundPairs:  make(map[string]*BoundPair),
		failures:    make(map[string]*failState),
		maxRooms:    maxRooms,
		maxBound:    1024,
		roomTTL:     roomTTL,
		boundTTL:    24 * time.Hour,
		maxFailures: 5,
		lockout:     15 * time.Second,
		nowFn:       time.Now,
	}
}

func IsValidPairKey(key string) bool {
	if len(key) < 24 || len(key) > 128 {
		return false
	}
	for i := 0; i < len(key); i++ {
		ch := key[i]
		ok := (ch >= 'a' && ch <= 'z') ||
			(ch >= 'A' && ch <= 'Z') ||
			(ch >= '0' && ch <= '9') ||
			ch == '-' || ch == '_'
		if !ok {
			return false
		}
	}
	return true
}

func (m *RoomManager) JoinBound(key, role, deviceName string, peer *Peer) (other *Peer, replaced *Peer, err error) {
	if !IsValidPairKey(key) {
		return nil, nil, ErrInvalidPair
	}
	if role != "pc" && role != "phone" {
		return nil, nil, ErrInvalidRole
	}

	m.mu.Lock()
	defer m.mu.Unlock()

	if peer.Room != "" || peer.BoundKey != "" {
		m.leaveLocked(peer)
	}
	bp, ok := m.boundPairs[key]
	if !ok {
		if len(m.boundPairs) >= m.maxBound {
			return nil, nil, ErrTooManyRooms
		}
		bp = &BoundPair{Key: key}
		m.boundPairs[key] = bp
	}

	peer.Role = role
	peer.BoundKey = key
	peer.DeviceName = deviceName
	bp.LastActive = m.nowFn()

	if role == "pc" {
		if bp.PC != nil && bp.PC != peer {
			replaced = bp.PC
			replaced.BoundKey = ""
		}
		bp.PC = peer
		other = bp.Phone
	} else {
		if bp.Phone != nil && bp.Phone != peer {
			replaced = bp.Phone
			replaced.BoundKey = ""
		}
		bp.Phone = peer
		other = bp.PC
	}
	return other, replaced, nil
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

	if sender.BoundKey != "" {
		bp, ok := m.boundPairs[sender.BoundKey]
		if !ok {
			return nil
		}
		bp.LastActive = m.nowFn()
		if sender == bp.PC {
			return bp.Phone
		}
		if sender == bp.Phone {
			return bp.PC
		}
		return nil
	}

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
	if peer.BoundKey != "" {
		key := peer.BoundKey
		peer.BoundKey = ""
		bp, ok := m.boundPairs[key]
		if !ok {
			return nil
		}
		bp.LastActive = m.nowFn()
		if peer == bp.PC {
			bp.PC = nil
			return bp.Phone
		}
		if peer == bp.Phone {
			bp.Phone = nil
			return bp.PC
		}
		return nil
	}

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
	for key, bp := range m.boundPairs {
		if bp.PC == nil && bp.Phone == nil && now.Sub(bp.LastActive) > m.boundTTL {
			delete(m.boundPairs, key)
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
	Type           string          `json:"type"`
	Room           string          `json:"room,omitempty"`
	PairKey        string          `json:"pairKey,omitempty"`
	Role           string          `json:"role,omitempty"`
	DeviceName     string          `json:"deviceName,omitempty"`
	PeerDeviceName string          `json:"peerDeviceName,omitempty"`
	Paired         bool            `json:"paired,omitempty"`
	Payload        json.RawMessage `json:"payload,omitempty"`
	IceServers     []IceServer     `json:"iceServers,omitempty"`
	Error          string          `json:"error,omitempty"`
	RetryAfterSec  int             `json:"retryAfterSec,omitempty"`
}
