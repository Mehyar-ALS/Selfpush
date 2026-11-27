package main

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	"github.com/Mehyar-ALS/Selfpush/internal/app"
)

var version = "dev"

func main() {
	logger := slog.New(slog.NewJSONHandler(os.Stdout, nil))
	if err := run(logger); err != nil {
		logger.Error("application stopped", "error", err)
		os.Exit(1)
	}
}

func run(logger *slog.Logger) error {
	if len(os.Args) > 1 {
		if len(os.Args) == 2 && os.Args[1] == "healthcheck" {
			return healthcheck()
		}
		return fmt.Errorf("usage: app [healthcheck]")
	}
	cfg, err := app.LoadConfig(os.Getenv)
	if err != nil {
		return err
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	startup, cancel := context.WithTimeout(ctx, 15*time.Second)
	defer cancel()
	db, err := app.OpenStore(startup, cfg.DataDir)
	if err != nil {
		return err
	}
	defer func() {
		if err := db.Close(); err != nil {
			logger.Error("close database", "error", err)
		}
	}()
	var auth *app.Auth
	outboxDone := make(chan struct{})
	if cfg.LoginMode != app.LoginDisabled {
		if auth, err = app.NewAuth(startup, db, cfg, logger); err != nil {
			return err
		}
		go auth.CheckOIDCProvider(ctx)
		go func() {
			defer close(outboxDone)
			auth.RunOutbox(ctx)
		}()
	} else {
		close(outboxDone)
	}
	// Deliveries use the database, so let the outbox stop before it closes.
	defer func() {
		stop()
		<-outboxDone
	}()
	cancel()
	srv := &http.Server{
		Addr:              cfg.ListenAddr,
		Handler:           app.Handler(db, auth, logger, version),
		ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout:       15 * time.Second,
		WriteTimeout:      15 * time.Second,
		IdleTimeout:       60 * time.Second,
		MaxHeaderBytes:    16 << 10,
		ErrorLog:          slog.NewLogLogger(logger.Handler(), slog.LevelError),
	}
	if auth != nil {
		srv.RegisterOnShutdown(auth.CloseLive)
	}
	listener, err := net.Listen("tcp", cfg.ListenAddr)
	if err != nil {
		return fmt.Errorf("listen: %w", err)
	}
	stopped := make(chan error, 1)
	go func() { stopped <- srv.Serve(listener) }()
	logger.Info("server started", "name", app.DisplayName, "version", version, "listen", listener.Addr().String(), "login", cfg.LoginMode)
	select {
	case err := <-stopped:
		return err
	case <-ctx.Done():
	}
	shutdown, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	if err := srv.Shutdown(shutdown); err != nil {
		if closeErr := srv.Close(); closeErr != nil {
			logger.Error("force close server", "error", closeErr)
		}
		return fmt.Errorf("shutdown: %w", err)
	}
	if err := <-stopped; !errors.Is(err, http.ErrServerClosed) {
		return err
	}
	logger.Info("server stopped")
	return nil
}

func healthcheck() error {
	addr := os.Getenv("APP_LISTEN_ADDR")
	if addr == "" {
		addr = ":8080"
	}
	if err := app.ValidateListenAddr(addr); err != nil {
		return err
	}
	host, port, _ := net.SplitHostPort(addr)
	if host == "" || net.ParseIP(host).IsUnspecified() {
		if host != "" && net.ParseIP(host).To4() == nil {
			host = "::1"
		} else {
			host = "127.0.0.1"
		}
	}
	client := &http.Client{Timeout: 3 * time.Second, Transport: &http.Transport{Proxy: nil}}
	resp, err := client.Get("http://" + net.JoinHostPort(host, port) + "/readyz")
	if err != nil {
		return fmt.Errorf("healthcheck: %w", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("healthcheck returned HTTP %d", resp.StatusCode)
	}
	return nil
}
