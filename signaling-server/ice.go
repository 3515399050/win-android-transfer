package main

import (
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha1"
	"encoding/base64"
	"encoding/hex"
	"fmt"
	"strings"
	"time"
)

type IceServer struct {
	URLs       []string `json:"urls"`
	Username   string   `json:"username,omitempty"`
	Credential string   `json:"credential,omitempty"`
}

type IceConfig struct {
	StunURLs   []string
	TurnURLs   []string
	TurnSecret string
	TurnTTL    time.Duration
}

func defaultStunURLs() []string {
	return []string{
		"stun:stun.l.google.com:19302",
		"stun:stun.cloudflare.com:3478",
	}
}

func parseURLList(raw string) []string {
	var out []string
	for _, item := range strings.Split(raw, ",") {
		trimmed := strings.TrimSpace(item)
		if trimmed != "" {
			out = append(out, trimmed)
		}
	}
	return out
}

func (c IceConfig) BuildIceServers(now time.Time) []IceServer {
	stun := c.StunURLs
	if len(stun) == 0 {
		stun = defaultStunURLs()
	}
	servers := []IceServer{{URLs: stun}}

	if len(c.TurnURLs) > 0 && strings.TrimSpace(c.TurnSecret) != "" {
		ttl := c.TurnTTL
		if ttl <= 0 {
			ttl = 30 * time.Minute
		}
		expiry := now.Add(ttl).Unix()
		nonceBytes := make([]byte, 4)
		_, _ = rand.Read(nonceBytes)
		username := fmt.Sprintf("%d:%s", expiry, hex.EncodeToString(nonceBytes))

		mac := hmac.New(sha1.New, []byte(c.TurnSecret))
		_, _ = mac.Write([]byte(username))
		credential := base64.StdEncoding.EncodeToString(mac.Sum(nil))

		servers = append(servers, IceServer{
			URLs:       c.TurnURLs,
			Username:   username,
			Credential: credential,
		})
	}
	return servers
}
