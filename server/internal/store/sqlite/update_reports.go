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
		var rollout updates.Rollout
		var devices, accounts string
		err := tx.QueryRowContext(ctx, `SELECT id,percent,devices,accounts FROM update_releases WHERE channel=? AND version=? AND patch=? AND published_once=1`, e.Channel, e.TargetVersion, e.TargetPatch).Scan(&id, &rollout.Percent, &devices, &accounts)
		if errors.Is(err, sql.ErrNoRows) {
			return nil
		}
		if err != nil {
			return fmt.Errorf("find release: %w", err)
		}
		if e.TargetPatch > 0 && e.Event != "check" {
			if e.Version != e.TargetVersion {
				return nil
			}
			if err := readRollout(&rollout, devices, accounts); err != nil {
				return err
			}
			key := sha256.Sum256([]byte(e.InstallID))
			if !rollout.Includes(e.InstallID, "") {
				var offered bool
				if err := tx.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1 FROM update_patch_reports WHERE release=? AND installation=? AND event='offered')", id, key[:]).Scan(&offered); err != nil {
					return fmt.Errorf("check offer: %w", err)
				}
				if !offered {
					return nil
				}
			}
			if err := d.patchReport(ctx, tx, id, key[:], e); err != nil {
				return err
			}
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
		if err := patchStatistics(ctx, tx, result.Items, index); err != nil {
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

// patchReport deduplicates each device and outcome before changing status. The
// Android boot guard sends both load_failed and rollback for the same incident.
func (d *DB) patchReport(ctx context.Context, tx *sql.Tx, id int64, key []byte, e updates.Event) error {
	event := e.Event
	pause := false
	switch event {
	case "install_failed", "merge_failed":
		pause = true
	case "rollback", "load_failed":
		if e.Reason != "load" {
			return nil
		}
		event = "rollback"
		pause = true
	case "install", "merge", "load":
	case "download", "download_failed", "check":
		return nil
	}
	result, err := tx.ExecContext(ctx, `INSERT INTO update_patch_reports VALUES(?,?,?) ON CONFLICT DO NOTHING`, id, key, event)
	if err != nil {
		return fmt.Errorf("record patch event: %w", err)
	}
	inserted, err := result.RowsAffected()
	if err != nil {
		return fmt.Errorf("count patch event: %w", err)
	}
	if inserted == 0 || !pause {
		return nil
	}
	return exec(ctx, tx, "UPDATE update_releases SET status='paused',updated_at=? WHERE id=? AND status='published'", d.now().UnixMilli(), id)
}

// patchStatistics counts installations once across all stages. Raw legacy
// event totals remain separate because they cannot identify devices.
func patchStatistics(ctx context.Context, tx *sql.Tx, items []updates.Item, index map[int64]int) error {
	rows, err := tx.QueryContext(ctx, `SELECT release,count(*),sum(failed),sum(rolled_back) FROM (
 SELECT release,installation,max(event IN ('install_failed','merge_failed','rollback')) AS failed,
 max(event='rollback') AS rolled_back FROM update_patch_reports WHERE event!='offered'
 GROUP BY release,installation) GROUP BY release`)
	if err != nil {
		return fmt.Errorf("read patch device counts: %w", err)
	}
	defer closeUpdateRows(rows)
	for rows.Next() {
		var id, total, failed, rollback int64
		if err := rows.Scan(&id, &total, &failed, &rollback); err != nil {
			return fmt.Errorf("scan patch device counts: %w", err)
		}
		item := &items[index[id]]
		item.ReportingDevices, item.FailedDevices, item.RollbackDevices = total, failed, rollback
	}
	return rows.Err()
}
