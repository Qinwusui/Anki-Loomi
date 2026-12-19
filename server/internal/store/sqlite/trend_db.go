package sqlite

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"

	"modernc.org/sqlite"
)

// trendConnector attaches the private, non-backed-up store on every replacement connection.
type trendConnector struct {
	dsn, path string
	sqlite    *sqlite.Driver
}

func (c trendConnector) Driver() driver.Driver { return c.sqlite }

func (c trendConnector) Connect(ctx context.Context) (driver.Conn, error) {
	conn, err := c.sqlite.Open(c.dsn)
	if err != nil {
		return nil, fmt.Errorf("open main: %w", err)
	}
	ex := conn.(driver.ExecerContext)
	_, err = ex.ExecContext(ctx, "ATTACH DATABASE ? AS trend", []driver.NamedValue{{Ordinal: 1, Value: c.path}})
	if err == nil {
		_, err = ex.ExecContext(ctx, "PRAGMA trend.secure_delete=ON", nil)
	}
	if err != nil {
		return nil, errors.Join(fmt.Errorf("attach trend: %w", err), conn.Close())
	}
	return conn, nil
}

// trendPath rejects aliases into data so even whole-directory backups exclude the history.
func trendPath(main, dir string) (string, error) {
	if dir == "" {
		return main + ".trend", nil
	} // Standalone SQLite fixture without process configuration.
	if err := os.MkdirAll(dir, 0700); err != nil {
		return "", fmt.Errorf("create trend directory: %w", err)
	}
	root, err := filepath.EvalSymlinks(filepath.Dir(main))
	if err != nil {
		return "", fmt.Errorf("resolve data: %w", err)
	}
	full, err := filepath.Abs(dir)
	if err != nil {
		return "", fmt.Errorf("resolve trend: %w", err)
	}
	target, err := filepath.EvalSymlinks(full)
	if err != nil {
		return "", fmt.Errorf("resolve trend directory: %w", err)
	}
	info, err := os.Stat(target)
	if err != nil {
		return "", fmt.Errorf("inspect trend directory: %w", err)
	}
	if !info.IsDir() || info.Mode().Perm()&0077 != 0 || target == root || strings.HasPrefix(target, root+string(os.PathSeparator)) {
		return "", errors.New("trend requires a private directory outside data")
	}
	path := filepath.Join(target, "distance.db")
	if fi, e := os.Lstat(path); e == nil && !fi.Mode().IsRegular() {
		return "", errors.New("unsafe trend database")
	} else if e != nil && !errors.Is(e, os.ErrNotExist) {
		return "", fmt.Errorf("inspect trend database: %w", e)
	}
	return path, nil
}

// A generation must match in both files. Losing either side of a WAL commit fails closed.
const trendSchema = `
 CREATE TABLE IF NOT EXISTS trend.consents(
 couple TEXT PRIMARY KEY, generation TEXT UNIQUE NOT NULL, initiator TEXT NOT NULL, started INTEGER NOT NULL, round TEXT NOT NULL
 );
 CREATE TABLE IF NOT EXISTS trend.samples(
 generation TEXT REFERENCES consents(generation) ON DELETE CASCADE,
 at INTEGER NOT NULL, distance BLOB NOT NULL, PRIMARY KEY(generation,at)
 ) WITHOUT ROWID;
 CREATE INDEX IF NOT EXISTS trend.expiry ON samples(at);`

const trendTTL = 7 * 24 * 60 * 60

// expireTrend runs on startup and on the maintenance timer even when the pair never reconnects.
func expireTrend(ctx context.Context, t *sql.Tx, now int64) error {
	if err := exec(ctx, t, `DELETE FROM trend.consents WHERE NOT EXISTS(
 SELECT 1 FROM main.meetings m JOIN main.couples c ON m.couple=c.id
 WHERE c.status='active' AND m.couple=consents.couple AND m.generation=consents.generation)`); err != nil {
		return fmt.Errorf("purge detached trends: %w", err)
	}
	return exec(ctx, t, "DELETE FROM trend.samples WHERE at<=?", now-trendTTL)
}
