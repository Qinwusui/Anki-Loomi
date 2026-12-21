// Package sqlite implements serialized WAL transactions on one connection.
package sqlite

import (
	"com.anki.loomi/server/internal/config"
	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/store"
	"context"
	"database/sql"
	_ "embed"
	"encoding/json"
	"errors"
	"fmt"
	"github.com/google/uuid"
	"modernc.org/sqlite"
	"net/url"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

//go:embed 001.sql
var schema string

//go:embed 002.sql
var migration002 string

//go:embed 003.sql
var migration003 string

//go:embed 004.sql
var migration004 string

//go:embed 005.sql
var migration005 string

//go:embed 006.sql
var migration006 string

//go:embed 007.sql
var migration007 string

//go:embed 008.sql
var migration008 string

//go:embed 009.sql
var migration009 string

//go:embed 010.sql
var migration010 string

//go:embed 011.sql
var migration011 string

//go:embed 012.sql
var migration012 string

//go:embed 013.sql
var migration013 string

//go:embed 014.sql
var migration014 string

//go:embed 015.sql
var migration015 string

//go:embed 016.sql
var migration016 string

//go:embed 017.sql
var migration017 string

//go:embed 018.sql
var migration018 string

//go:embed 019.sql
var migration019 string

//go:embed 020.sql
var migration020 string

//go:embed 021.sql
var migration021 string

//go:embed 022.sql
var migration022 string

//go:embed 023.sql
var migration023 string

//go:embed 024.sql
var migration024 string

//go:embed 025.sql
var migration025 string

//go:embed 026.sql
var migration026 string

//go:embed 027.sql
var migration027 string

//go:embed 028.sql
var migration028 string

//go:embed 029.sql
var migration029 string

//go:embed 030.sql
var migration030 string

//go:embed 031.sql
var migration031 string

//go:embed 032.sql
var migration032 string

//go:embed 033.sql
var migration033 string

//go:embed 034.sql
var migration034 string

//go:embed 035.sql
var migration035 string

//go:embed 036.sql
var migration036 string

//go:embed 037.sql
var migration037 string

//go:embed 038.sql
var migration038 string

//go:embed 039.sql
var migration039 string

type DB struct {
	calls     sync.Map // Active cancellation handles, keyed by request ID.
	waitRetry func(context.Context) error
	db        *sql.DB
	now       func() time.Time
	key       []byte
	defaults  config.Settings
}

// Open applies the initial migration once, including on concurrent startup.
func Open(ctx context.Context, path string, c config.Config) (*DB, error) {
	abs, e := filepath.Abs(path)
	if e != nil {
		return nil, e
	}
	u := url.URL{Scheme: "file", Path: "/" + strings.TrimPrefix(filepath.ToSlash(abs), "/")}
	trend, e := trendPath(abs, c.TrendDir)
	if e != nil {
		return nil, e
	}
	db := sql.OpenDB(trendConnector{u.String() + "?_pragma=busy_timeout(5000)&_pragma=foreign_keys(1)&_pragma=journal_mode(WAL)&_txlock=immediate", trend, new(sqlite.Driver)})
	db.SetMaxOpenConns(1)
	d := &DB{db: db, now: time.Now, key: c.Master, defaults: c.Defaults, waitRetry: waitRetry}
	e = d.tx(ctx, func(t *sql.Tx) error {
		var v int
		if err := t.QueryRowContext(ctx, "PRAGMA user_version").Scan(&v); err != nil {
			return err
		}
		if v == 0 {
			if err := exec(ctx, t, schema); err != nil {
				return err
			}
			v = 1
		}
		if v == 1 {
			if err := exec(ctx, t, migration002); err != nil {
				return err
			}
			v = 2
		}
		if v == 2 {
			if err := exec(ctx, t, migration003); err != nil {
				return err
			}
			v = 3
		}
		if v == 3 {
			if err := exec(ctx, t, migration004); err != nil {
				return err
			}
			v = 4
		}
		if v == 4 {
			if err := exec(ctx, t, migration005); err != nil {
				return err
			}
			v = 5
		}
		if v == 5 {
			if err := exec(ctx, t, migration006); err != nil {
				return err
			}
			v = 6
		}
		if v == 6 {
			if err := exec(ctx, t, migration007); err != nil {
				return err
			}
			v = 7
		}
		if v == 7 {
			if err := exec(ctx, t, migration008); err != nil {
				return err
			}
			v = 8
		}
		if v == 8 {
			if err := exec(ctx, t, migration009); err != nil {
				return err
			}
			v = 9
		}
		if v == 9 {
			if err := exec(ctx, t, migration010); err != nil {
				return err
			}
			v = 10
		}
		if v == 10 {
			if err := exec(ctx, t, migration011); err != nil {
				return err
			}
			v = 11
		}
		if v == 11 {
			if err := exec(ctx, t, migration012); err != nil {
				return err
			}
			v = 12
		}
		if v == 12 {
			if err := exec(ctx, t, migration013); err != nil {
				return err
			}
			v = 13
		}
		if v == 13 {
			if err := exec(ctx, t, migration014); err != nil {
				return err
			}
			v = 14
		}
		if v == 14 {
			if err := exec(ctx, t, migration015); err != nil {
				return err
			}
			v = 15
		}
		if v == 15 {
			if err := exec(ctx, t, migration016); err != nil {
				return err
			}
			v = 16
		}
		if v == 16 {
			if err := exec(ctx, t, migration017); err != nil {
				return err
			}
			v = 17
		}
		if v == 17 {
			if err := exec(ctx, t, migration018); err != nil {
				return err
			}
			v = 18
		}
		if v == 18 {
			if err := exec(ctx, t, migration019); err != nil {
				return err
			}
			v = 19
		}
		if v == 19 {
			if err := exec(ctx, t, migration020); err != nil {
				return err
			}
			v = 20
		}
		if v == 20 {
			if err := exec(ctx, t, migration021); err != nil {
				return err
			}
			v = 21
		}
		if v == 21 {
			if err := exec(ctx, t, migration022); err != nil {
				return err
			}
			v = 22
		}
		if v == 22 {
			if err := exec(ctx, t, migration023); err != nil {
				return err
			}
			v = 23
		}
		if v == 23 {
			if err := exec(ctx, t, migration024); err != nil {
				return err
			}
			v = 24
		}
		if v == 24 {
			if err := exec(ctx, t, migration025); err != nil {
				return err
			}
			v = 25
		}
		if v == 25 {
			if err := exec(ctx, t, migration026); err != nil {
				return err
			}
			v = 26
		}
		if v == 26 {
			if err := exec(ctx, t, migration027); err != nil {
				return err
			}
			v = 27
		}
		if v == 27 {
			if err := exec(ctx, t, migration028); err != nil {
				return err
			}
			v = 28
		}
		if v == 28 {
			if err := exec(ctx, t, migration029); err != nil {
				return err
			}
			v = 29
		}
		if v == 29 {
			if err := exec(ctx, t, migration030); err != nil {
				return err
			}
			v = 30
		}
		if v == 30 {
			if err := exec(ctx, t, migration031); err != nil {
				return err
			}
			v = 31
		}
		if v == 31 {
			if err := exec(ctx, t, migration032); err != nil {
				return err
			}
			v = 32
		}
		if v == 32 {
			if err := exec(ctx, t, migration033); err != nil {
				return err
			}
			v = 33
		}
		if v == 33 {
			if err := exec(ctx, t, migration034); err != nil {
				return err
			}
			v = 34
		}
		if v == 34 {
			if err := exec(ctx, t, migration035); err != nil {
				return err
			}
			v = 35
		}
		if v == 35 {
			if err := exec(ctx, t, migration036); err != nil {
				return err
			}
			v = 36
		}
		if v == 36 {
			if err := exec(ctx, t, migration037); err != nil {
				return err
			}
			v = 37
		}
		if v == 37 {
			if err := exec(ctx, t, migration038); err != nil {
				return err
			}
			v = 38
		}
		if v == 38 {
			if err := exec(ctx, t, migration039); err != nil {
				return err
			}
			v = 39
		}
		if v != 39 {
			return errors.New("unsupported database version")
		}
		if err := exec(ctx, t, trendSchema); err != nil {
			return err
		}
		if err := expireTrend(ctx, t, d.now().Unix()); err != nil {
			return err
		}
		// Older v16 databases may have overlapping schedules. Preserve drafts and the
		// latest active batch per pair, including ties created within the same second.
		return exec(ctx, t, `WITH ranked AS (
            SELECT id,row_number() OVER (PARTITION BY couple ORDER BY created DESC,rowid DESC) AS position
            FROM life_drafts WHERE testing=0 AND feature='daily' AND released_daily>0
        ) UPDATE life_drafts SET released_daily=0 WHERE id IN (SELECT id FROM ranked WHERE position>1)`)
	})
	if e != nil {
		return nil, errors.Join(e, db.Close())
	}
	return d, nil
}
func (d *DB) Close() error {
	d.calls.Range(func(_, v any) bool { v.(context.CancelFunc)(); return true })
	return d.db.Close()
}
func (d *DB) Ping(ctx context.Context) error { return d.db.PingContext(ctx) }

// Backup takes a consistent snapshot including committed WAL frames.
func (d *DB) Backup(ctx context.Context, path string) error {
	_, e := d.db.ExecContext(ctx, "VACUUM main INTO ?", path)
	return e
}
func id() string { return uuid.NewString() }
func (d *DB) tx(ctx context.Context, fn func(*sql.Tx) error) error {
	t, e := d.db.BeginTx(ctx, nil)
	if e != nil {
		return e
	}
	defer t.Rollback()
	if e = fn(t); e == nil {
		return t.Commit()
	}
	var se *sqlite.Error
	if errors.Is(e, sql.ErrNoRows) {
		return store.Missing
	}
	if errors.As(e, &se) && se.Code()&255 == 19 {
		return store.Conflict
	}
	return fmt.Errorf("transaction: %w", e)
}
func exec(ctx context.Context, t *sql.Tx, q string, a ...any) error {
	_, e := t.ExecContext(ctx, q, a...)
	return e
}
func change(ctx context.Context, t *sql.Tx, q string, a ...any) error {
	r, e := t.ExecContext(ctx, q, a...)
	if e != nil {
		return e
	}
	n, e := r.RowsAffected()
	if e == nil && n == 0 {
		return store.Missing
	}
	return e
}

type queryer interface {
	QueryContext(context.Context, string, ...any) (*sql.Rows, error)
}

// list only projects explicitly selected columns, preserving integer cents and sequences.
func list(ctx context.Context, t queryer, q string, args ...any) (store.Rows, error) {
	r, e := t.QueryContext(ctx, q, args...)
	if e != nil {
		return nil, e
	}
	defer r.Close()
	cols, e := r.Columns()
	if e != nil {
		return nil, e
	}
	out := store.Rows{}
	vals := make([]any, len(cols))
	ptr := make([]any, len(cols))
	for i := range vals {
		ptr[i] = &vals[i]
	}
	for r.Next() {
		if e = r.Scan(ptr...); e != nil {
			return nil, e
		}
		row := store.Row{}
		for i, k := range cols {
			v := vals[i]
			switch k {
			case "fuzzy_distance_only", "is_charging", "dnd_enabled", "done", "active", "pinned":
				v = v == int64(1)
			}
			row[k] = v
		}
		out = append(out, row)
	}
	return out, r.Err()
}
func one(rows store.Rows, e error) (store.Row, error) {
	if e != nil {
		return nil, e
	}
	if len(rows) == 0 {
		return nil, store.Missing
	}
	return rows[0], nil
}

// Load reads a fresh snapshot for every provider request.
func (d *DB) Load(ctx context.Context) (config.Settings, error) {
	var data []byte
	var s config.Settings
	e := d.db.QueryRowContext(ctx, "SELECT cipher_value FROM app_settings WHERE key='providers'").Scan(&data)
	if errors.Is(e, sql.ErrNoRows) {
		return d.defaults, nil
	}
	if e != nil {
		return s, e
	}
	raw, e := crypto.Open(d.key, "providers", data)
	if e != nil {
		return s, e
	}
	e = json.Unmarshal(raw, &s)
	return s, e
}
func (d *DB) Save(ctx context.Context, s config.Settings) error {
	if !s.Valid() {
		return store.Bad
	}
	raw, e := json.Marshal(s)
	if e != nil {
		return e
	}
	data, e := crypto.Seal(d.key, "providers", raw)
	if e != nil {
		return e
	}
	return d.tx(ctx, func(t *sql.Tx) error {
		if err := exec(ctx, t, "INSERT OR REPLACE INTO app_settings VALUES('providers',?,?)", data, d.now().Unix()); err != nil {
			return err
		}
		// Invalidate the old approval atomically, including calls waiting for their retry.
		if s.DecisionKey != "" {
			return exec(ctx, t, "UPDATE finance_ai_config SET enabled=0,key_hash='' WHERE id=1 AND key_hash<>?", store.FinanceAIKeyHash(s.DecisionKey))
		}
		return nil
	})
}
