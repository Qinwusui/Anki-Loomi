// Command loomi-server hosts the API, WebSocket hub and embedded console.
package main

import (
	"com.anki.loomi/server/internal/cache"
	"com.anki.loomi/server/internal/config"
	"com.anki.loomi/server/internal/geocode"
	"com.anki.loomi/server/internal/httpapi"
	"com.anki.loomi/server/internal/mailer"
	"com.anki.loomi/server/internal/store/sqlite"
	"com.anki.loomi/server/internal/ws"
	"context"
	"errors"
	"io"
	"log"
	"log/slog"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"sync"
	"syscall"
	"time"
	// The minimal runtime image has no zoneinfo directory.
	_ "time/tzdata"
)

func main() {
	slog.SetDefault(slog.New(slog.NewJSONHandler(os.Stderr, nil)))
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	if e := run(ctx); e != nil {
		slog.Error("service failed", "stage", e.Error())
		os.Exit(1)
	}
}

// run restricts log output to fixed stages, including during bootstrap failure.
func run(ctx context.Context) error {
	cfg, e := config.Load()
	if e != nil {
		return e
	}
	if os.MkdirAll(filepath.Join(cfg.DataDir, "media"), 0700) != nil {
		return errors.New("data directory")
	}
	db, e := sqlite.Open(ctx, filepath.Join(cfg.DataDir, "loomi.db"), cfg)
	if e != nil {
		return errors.New("database migration")
	}
	defer db.Close()
	if _, e = db.Load(ctx); e != nil {
		return errors.New("settings decryption")
	}
	if db.Seed(ctx, cfg.Email, cfg.Password) != nil {
		return errors.New("admin seed")
	}
	cfg.Password = ""
	hub := ws.New(db, db)
	cacheStore := new(cache.Cache)
	api := httpapi.API{Config: cfg, Auth: db, Profiles: db, Cycles: db, Pairs: db, Settings: db, Hub: hub, Cache: cacheStore, Mail: mailer.Sender{Settings: db}, Geo: geocode.New()}
	srv := http.Server{Addr: ":" + cfg.Port, Handler: api.Router(), ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 90 * time.Second, WriteTimeout: 100 * time.Second, IdleTimeout: 90 * time.Second, ErrorLog: log.New(io.Discard, "", 0)}
	workers, cancel := context.WithCancel(ctx)
	defer cancel()
	done := make(chan struct{})
	errCh := make(chan error, 8)
	var tasks sync.WaitGroup
	// Card delivery must stay responsive while periodic reports or reviews wait for a provider.
	start := func(interval time.Duration, task func(context.Context) error) {
		tasks.Add(1)
		go func() {
			defer tasks.Done()
			defer func() {
				if recover() != nil {
					errCh <- errors.New("chat task")
				}
			}()
			ticker := time.NewTicker(interval)
			defer ticker.Stop()
			for workers.Err() == nil {
				if e := task(workers); e != nil && workers.Err() == nil {
					slog.Warn("chat task failed")
				}
				select {
				case <-workers.Done():
					return
				case <-ticker.C:
				}
			}
		}()
	}
	start(time.Second, func(ctx context.Context) error { return db.FlushBotCards(ctx, hub.Publish) })
	start(2*time.Second, func(ctx context.Context) error { return db.ReviewDecision(ctx, api.DecisionComment) })
	start(5*time.Second, func(ctx context.Context) error { return db.FlushScheduled(ctx, hub.Publish) })
	start(time.Minute, func(ctx context.Context) error { return db.ClearArchivedParts(ctx, api.RemoveArchivedPart) })
	start(time.Minute, db.ReleaseDaily)
	start(time.Minute, api.RunBotJobs)
	go func() {
		defer close(done)
		defer func() {
			if recover() != nil {
				errCh <- errors.New("maintenance")
			}
		}()
		cacheStore.Run(workers, func(ctx context.Context) {
			if e := db.Expire(ctx); e != nil && ctx.Err() == nil {
				slog.Warn("expiry sweep failed")
			}
		})
	}()
	go func() {
		defer func() {
			if recover() != nil {
				errCh <- errors.New("http worker")
			}
		}()
		if e := srv.ListenAndServe(); e != nil && !errors.Is(e, http.ErrServerClosed) {
			errCh <- errors.New("listener")
		}
	}()
	slog.Info("Loomi starting", "port", cfg.Port)
	var failure error
	select {
	case <-ctx.Done():
	case failure = <-errCh:
	}
	cancel()
	shutdown, stop := context.WithTimeout(context.Background(), 12*time.Second)
	defer stop()
	hub.Close()
	if e = srv.Shutdown(shutdown); e != nil {
		if srv.Close() != nil {
			slog.Warn("forced shutdown")
		}
		failure = errors.New("shutdown timeout")
	}
	<-done
	tasks.Wait()
	slog.Info("Loomi stopped")
	return failure
}
