package sqlite

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"errors"
	"fmt"

	"com.anki.loomi/server/internal/updates"
)

// ReportUpdate keeps a single latest check per installation. Event counts only
// reference existing published identities, including historic rollback reports.
func (d *DB) ReportUpdate(ctx context.Context, e updates.Event) error {
	return d.tx(ctx, func(tx *sql.Tx) error {
		if e.Event == "check" {
			key := sha256.Sum256([]byte(e.InstallID))
			if err := exec(ctx, tx, `INSERT INTO update_installations VALUES(?,?,?,?)
   ON CONFLICT(channel,installation) DO UPDATE SET version=excluded.version,patch=excluded.patch`, e.Channel, key[:], e.Version, e.PatchVersion); err != nil {
				return err
			}
		}
		if e.TargetVersion == 0 {
			e.TargetVersion = e.Version
			e.TargetPatch = e.PatchVersion
		}
		var id int64
		err := tx.QueryRowContext(ctx, `SELECT id FROM update_releases WHERE channel=? AND version=? AND patch=? AND published_once=1`, e.Channel, e.TargetVersion, e.TargetPatch).Scan(&id)
		if errors.Is(err, sql.ErrNoRows) {
			return nil
		}
		if err != nil {
			return fmt.Errorf("find release: %w", err)
		}
		if err := exec(ctx, tx, `INSERT INTO update_counts VALUES(?,?,?,1) ON CONFLICT(release,event,reason) DO UPDATE SET count=count+1`, id, e.Event, e.Reason); err != nil {
			return err
		}
		if e.Failure() {
			return exec(ctx, tx, "UPDATE update_releases SET last_failure=? WHERE id=?", e.Event+":"+e.Reason, id)
		}
		return nil
	})
}

// UpdateDashboard takes one consistent snapshot of releases and event totals.
func (d *DB) UpdateDashboard(ctx context.Context) (updates.Dashboard, error) {
	result := updates.Dashboard{Items: []updates.Item{}, Distribution: []updates.Distribution{}}
	err := d.tx(ctx, func(tx *sql.Tx) error {
		if err := tx.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1 FROM update_token)").Scan(&result.TokenActive); err != nil {
			return err
		}
		rows, err := tx.QueryContext(ctx, `SELECT id,channel,version,patch,base_id,version_name,patch_mode,changelog,size,sha256,status,percent,devices,accounts,created_at,updated_at,cleaned,last_failure FROM update_releases ORDER BY id DESC`)
		if err != nil {
			return err
		}
		defer closeUpdateRows(rows)
		index := map[int64]int{}
		counted := map[string]bool{}
		for rows.Next() {
			item := updates.Item{Events: map[string]int64{}, Failures: map[string]int64{}}
			var devices, accounts string
			if err := rows.Scan(&item.ID, &item.Channel, &item.Version, &item.PatchVersion, &item.PatchBaseID, &item.VersionName, &item.PatchMode, &item.Changelog, &item.Size, &item.SHA256, &item.Status, &item.Percent, &devices, &accounts, &item.CreatedAt, &item.UpdatedAt, &item.Cleaned, &item.LastFailure); err != nil {
				return err
			}
			if err := readRollout(&item.Rollout, devices, accounts); err != nil {
				return err
			}
			if !item.Cleaned && !counted[item.SHA256] {
				result.StorageBytes += item.Size
				counted[item.SHA256] = true
			}
			index[item.ID] = len(result.Items)
			result.Items = append(result.Items, item)
		}
		if err := rows.Err(); err != nil {
			return err
		}
		counts, err := tx.QueryContext(ctx, "SELECT release,event,reason,count FROM update_counts")
		if err != nil {
			return err
		}
		defer closeUpdateRows(counts)
		for counts.Next() {
			var id, n int64
			var e updates.Event
			if err := counts.Scan(&id, &e.Event, &e.Reason, &n); err != nil {
				return err
			}
			item := &result.Items[index[id]]
			item.Events[e.Event] += n
			if e.Failure() {
				item.Failures[e.Event+":"+e.Reason] = n
			}
		}
		if err := counts.Err(); err != nil {
			return err
		}
		dist, err := tx.QueryContext(ctx, "SELECT channel,version,patch,count(*) FROM update_installations GROUP BY channel,version,patch ORDER BY channel,version DESC,patch DESC")
		if err != nil {
			return err
		}
		defer closeUpdateRows(dist)
		for dist.Next() {
			var row updates.Distribution
			if err := dist.Scan(&row.Channel, &row.Version, &row.PatchVersion, &row.Devices); err != nil {
				return err
			}
			result.Distribution = append(result.Distribution, row)
		}
		return dist.Err()
	})
	return result, err
}
