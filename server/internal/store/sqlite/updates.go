package sqlite

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"os"
	"path/filepath"
	"slices"

	"com.anki.loomi/server/internal/store"
	"com.anki.loomi/server/internal/updates"
	"google.golang.org/protobuf/encoding/protowire"
)

// SetUploadToken stores only the digest. Rotation immediately invalidates old tokens.
func (d *DB) SetUploadToken(ctx context.Context, token string) error {
	if token == "" {
		_, err := d.db.ExecContext(ctx, "DELETE FROM update_token")
		return err
	}
	digest := sha256.Sum256([]byte(token))
	_, err := d.db.ExecContext(ctx, "INSERT OR REPLACE INTO update_token VALUES(1,?)", digest[:])
	return err
}

// checkToken runs both before streaming a request and inside the draft transaction.
func checkToken(ctx context.Context, db interface {
	QueryRowContext(context.Context, string, ...any) *sql.Row
}, token string) error {
	digest := sha256.Sum256([]byte(token))
	var valid bool
	err := db.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1 FROM update_token WHERE digest=?)", digest[:]).Scan(&valid)
	if err != nil {
		return fmt.Errorf("read upload credential: %w", err)
	}
	if !valid {
		return store.Unauthorized
	}
	return nil
}

// CheckUploadToken authorizes the draft endpoint only.
func (d *DB) CheckUploadToken(ctx context.Context, token string) error {
	return checkToken(ctx, d.db, token)
}

// SaveDraft creates the permanent identity before atomically moving verified
// content into place. Shared hashes are safe because the bytes are identical.
func (d *DB) SaveDraft(ctx context.Context, item updates.Item, stage, token string) (int64, error) {
	var id int64
	err := d.tx(ctx, func(tx *sql.Tx) error {
		if token != "" {
			if err := checkToken(ctx, tx, token); err != nil {
				return err
			}
		}
		now := d.now().UnixMilli()
		r, err := tx.ExecContext(ctx, `INSERT INTO update_releases(channel,version,patch,base_id,version_name,patch_mode,changelog,size,sha256,pin,config,withdrawal,created_at,updated_at)
  VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)`, item.Channel, item.Version, item.PatchVersion, item.PatchBaseID, item.VersionName, item.PatchMode, item.Changelog, item.Size, item.SHA256, item.Pin, item.Config, item.Withdrawal, now, now)
		if err != nil {
			return fmt.Errorf("insert draft: %w", err)
		}
		id, err = r.LastInsertId()
		if err != nil {
			return fmt.Errorf("read draft ID: %w", err)
		}
		return os.Rename(stage, filepath.Join(filepath.Dir(stage), item.SHA256))
	})
	return id, err
}

// ChangeRelease serializes all states against cleanup. A draft discarded before
// first publication never creates a client-visible patch rollback.
func (d *DB) ChangeRelease(ctx context.Context, id int64, action string, r updates.Rollout, pins updates.Pins, dir string) error {
	return d.tx(ctx, func(tx *sql.Tx) error {
		var status updates.Status
		var channel, pin, digest string
		var cleaned bool
		var patch int64
		var previous updates.Rollout
		var devicesJSON, accountsJSON string
		var signed, withdrawal []byte
		var size int64
		if err := tx.QueryRowContext(ctx, "SELECT status,channel,pin,sha256,cleaned,patch,percent,devices,accounts,config,withdrawal,size FROM update_releases WHERE id=?", id).Scan(&status, &channel, &pin, &digest, &cleaned, &patch, &previous.Percent, &devicesJSON, &accountsJSON, &signed, &withdrawal, &size); err != nil {
			return err
		}
		now := d.now().UnixMilli()
		switch action {
		case "publish":
			if status == updates.Withdrawn {
				return store.Conflict
			}
			if pins[channel] != pin {
				return updates.ErrUnconfigured
			}
			if !r.Valid() {
				return store.Bad
			}
			if patch > 0 {
				if err := readRollout(&previous, devicesJSON, accountsJSON); err != nil {
					return err
				}
				if status == updates.Draft {
					// Pre-migration drafts also need a signed verification record.
					if _, err := updates.Verify(signed, withdrawal, pins, channel, digest, size); err != nil {
						return err
					}
					if len(r.Devices) == 0 || len(r.Accounts) != 0 || r.Percent != 0 {
						return store.Conflict
					}
				} else if (status == updates.Paused) != r.Resume || !r.Expand && expanded(previous, r) {
					return store.Conflict
				}
			}
			if _, err := os.Stat(filepath.Join(dir, digest)); err != nil {
				return fmt.Errorf("find draft: %w", err)
			}
			devices, err := json.Marshal(append([]string{}, r.Devices...))
			if err != nil {
				return err
			}
			accounts, err := json.Marshal(append([]string{}, r.Accounts...))
			if err != nil {
				return err
			}
			return exec(ctx, tx, `UPDATE update_releases SET status='published',published_once=1,updated_at=?,percent=?,devices=?,accounts=? WHERE id=?`, now, r.Percent, string(devices), string(accounts), id)
		case "pause":
			if status != updates.Published {
				return store.Conflict
			}
			return exec(ctx, tx, "UPDATE update_releases SET status='paused',updated_at=? WHERE id=?", now, id)
		case "withdraw":
			if status == updates.Withdrawn {
				return store.Conflict
			}
			return exec(ctx, tx, "UPDATE update_releases SET status='withdrawn',updated_at=? WHERE id=?", now, id)
		case "cleanup":
			if status != updates.Withdrawn || cleaned {
				return store.Conflict
			}
			if err := exec(ctx, tx, "UPDATE update_releases SET cleaned=1,updated_at=? WHERE id=?", now, id); err != nil {
				return err
			}
			var shared bool
			if err := tx.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1 FROM update_releases WHERE sha256=? AND cleaned=0)", digest).Scan(&shared); err != nil {
				return err
			}
			if !shared {
				if err := os.Remove(filepath.Join(dir, digest)); err != nil && !errors.Is(err, os.ErrNotExist) {
					return fmt.Errorf("remove artifact: %w", err)
				}
			}
			return nil
		}
		return store.Bad
	})
}

// DownloadAllowed keeps paused artifacts available to already prompted clients.
func (d *DB) DownloadAllowed(ctx context.Context, digest string, pins updates.Pins) error {
	var found bool
	err := d.db.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM update_releases WHERE sha256=? AND cleaned=0 AND status IN ('published','paused')
 AND ((channel='release' AND pin=?) OR (channel='debug' AND pin=?)))`, digest, pins["release"], pins["debug"]).Scan(&found)
	if err != nil {
		return fmt.Errorf("check artifact: %w", err)
	}
	if !found {
		return store.Missing
	}
	return nil
}

// readRollout decodes the two bounded lists persisted by ChangeRelease.
func readRollout(r *updates.Rollout, devices, accounts string) error {
	if err := json.Unmarshal([]byte(devices), &r.Devices); err != nil {
		return fmt.Errorf("read devices: %w", err)
	}
	return json.Unmarshal([]byte(accounts), &r.Accounts)
}

// UpdateConfig preserves signed wire bytes. Highest eligible full and cumulative
// patch are selected independently. A withdrawn patch bars every older patch.
func (d *DB) UpdateConfig(ctx context.Context, q updates.Query) ([]byte, error) {
	rows, err := d.db.QueryContext(ctx, `SELECT id,version,patch,status,percent,devices,accounts,updated_at,
 CASE status WHEN 'withdrawn' THEN withdrawal ELSE config END
 FROM update_releases WHERE channel=? AND pin=? AND published_once=1 AND status IN ('published','withdrawn')
 AND ((patch=0 AND version>?) OR (version=? AND base_id=? AND (patch>0 OR status='withdrawn')))
 ORDER BY version DESC,(patch=0) DESC,patch DESC`, q.Channel, q.Pin, q.Version, q.Version, q.BaseID)
	if err != nil {
		return nil, fmt.Errorf("read releases: %w", err)
	}
	defer closeUpdateRows(rows)
	var out []byte
	var full, patch, withdrawalSent bool
	var offer patchOffer
	var start, end int
	for rows.Next() {
		var id, version, number, stamp int64
		var state updates.Status
		var r updates.Rollout
		var devices, accounts string
		var envelope []byte
		if err := rows.Scan(&id, &version, &number, &state, &r.Percent, &devices, &accounts, &stamp, &envelope); err != nil {
			return nil, fmt.Errorf("read config: %w", err)
		}
		selected := &full
		if number > 0 {
			selected = &patch
		}
		if state == updates.Withdrawn {
			// Clients need the highest revoked patch as a replay floor, plus
			// explicit revocations of their installed and staged patches.
			if number > 0 && q.Compact {
				if withdrawalSent && number != q.RunningPatch && number != q.StagedPatch {
					continue
				}
				withdrawalSent = true
			}
			// A matching withdrawn base precedes its patches and blocks the whole series.
			if version == q.Version {
				patch = true
			}
		} else {
			if *selected {
				continue
			}
			if err := readRollout(&r, devices, accounts); err != nil {
				return nil, err
			}
			if !r.Includes(q.Device, q.Account) {
				continue
			}
			*selected = true
			if number > 0 {
				offer = patchOffer{id: id, updated: stamp, percent: r.Percent, devices: devices, accounts: accounts}
				start = len(out)
			}
		}
		out = protowire.AppendBytes(protowire.AppendTag(out, 1, protowire.BytesType), envelope)
		if number > 0 && state == updates.Published {
			end = len(out)
		}
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	// Recheck the selected release atomically when recording delivery. A
	// concurrent pause, withdrawal or scope change must not hand out old bytes.
	// The common no-patch path stays read-only. Duplicate offers are idempotent.
	if offer.id != 0 {
		allowed, err := d.recordPatchOffer(ctx, offer, q.Device)
		if !allowed {
			out = append(out[:start], out[end:]...)
		}
		if err != nil {
			if len(out) == 0 || ctx.Err() != nil {
				return nil, err
			}
			slog.Warn("patch offer unavailable, retaining signed updates")
		}
	}
	return out, nil
}

// patchOffer keeps the exact scope used by Includes, including both ID lists.
type patchOffer struct {
	id, updated       int64
	percent           int
	devices, accounts string
}

// recordPatchOffer returns false for stale selections. It never records an
// install ID when a release is paused or its rollout narrowed during selection.
func (d *DB) recordPatchOffer(ctx context.Context, offer patchOffer, installation string) (bool, error) {
	device := sha256.Sum256([]byte(installation))
	result, err := d.db.ExecContext(ctx, `INSERT INTO update_patch_reports(release,installation,event)
 SELECT id,?,'offered' FROM update_releases WHERE id=? AND status='published' AND updated_at=?
 AND percent=? AND devices=? AND accounts=?
 ON CONFLICT DO UPDATE SET event=excluded.event`, device[:], offer.id, offer.updated, offer.percent, offer.devices, offer.accounts)
	if err != nil {
		return false, fmt.Errorf("record patch offer: %w", err)
	}
	count, err := result.RowsAffected()
	if err != nil {
		return false, fmt.Errorf("check patch offer: %w", err)
	}
	return count == 1, nil
}

// closeUpdateRows covers early returns; successful iteration already checks Rows.Err.
func closeUpdateRows(rows *sql.Rows) {
	if err := rows.Close(); err != nil {
		slog.Warn("close update query failed")
	}
}

// expanded includes new explicit exceptions even when the percentage decreases.
func expanded(old, next updates.Rollout) bool {
	if next.Percent > old.Percent {
		return true
	}
	for _, id := range next.Accounts {
		if !slices.Contains(old.Accounts, id) {
			return true
		}
	}
	for _, id := range next.Devices {
		if !slices.Contains(old.Devices, id) {
			return true
		}
	}
	return false
}
