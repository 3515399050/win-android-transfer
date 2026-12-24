package main

import (
	"context"
	"log"
	"net/http"
	"os"
	"os/signal"
	"strconv"
	"syscall"
	"time"
)

func main() {
	port := envOrDefault("PORT", "8787")
	bindAddr := envOrDefault("BIND_ADDR", "0.0.0.0")
	staticDir := envOrDefault("STATIC_DIR", "/web")
	maxRooms := envInt("MAX_ROOMS", 256)
	roomTTL := time.Duration(envInt("ROOM_TTL_SEC", 600)) * time.Second
	turnTTL := time.Duration(envInt("TURN_TTL_SEC", 1800)) * time.Second

	iceCfg := IceConfig{
		StunURLs:   parseURLList(os.Getenv("STUN_URLS")),
		TurnURLs:   parseURLList(os.Getenv("TURN_URLS")),
		TurnSecret: os.Getenv("TURN_SECRET"),
		TurnTTL:    turnTTL,
	}

	rooms := NewRoomManager(maxRooms, roomTTL)
	srv := NewServer(rooms, iceCfg, staticDir)

	httpServer := &http.Server{
		Addr:              bindAddr + ":" + port,
		Handler:           srv.Handler(),
		ReadHeaderTimeout: 10 * time.Second,
	}

	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()

	go func() {
		ticker := time.NewTicker(time.Minute)
		defer ticker.Stop()
		for {
			select {
			case <-ticker.C:
				rooms.CleanupExpired(time.Now())
			case <-ctx.Done():
				return
			}
		}
	}()

	go func() {
		log.Printf("signaling server listening on %s (static: %s)", httpServer.Addr, staticDir)
		if err := httpServer.ListenAndServe(); err != nil && err != http.ErrServerClosed {
			log.Fatalf("server error: %v", err)
		}
	}()

	<-ctx.Done()
	shutdownCtx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	_ = httpServer.Shutdown(shutdownCtx)
}

func envOrDefault(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}

func envInt(key string, fallback int) int {
	v := os.Getenv(key)
	if v == "" {
		return fallback
	}
	n, err := strconv.Atoi(v)
	if err != nil {
		return fallback
	}
	return n
}
