package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"fmt"

	"com.anki.loomi/server/internal/store"
)

// FinanceAIAdmin lists registered users independently of device activity.
// A replaced key requires fresh confirmation before it can be used.
func (d *DB) FinanceAIAdmin(ctx context.Context, keyHash string) (out store.FinanceAIAdmin, err error) {
	out = store.FinanceAIAdmin{KeyConfigured: keyHash != "", Accounts: []store.FinanceAIAccount{}}
	err = d.db.QueryRowContext(ctx, `SELECT enabled = 1 AND key_hash <> '' AND key_hash = ?
		FROM finance_ai_config WHERE id = 1`, keyHash).Scan(&out.Enabled)
	if err != nil {
		return out, fmt.Errorf("read finance AI approval: %w", err)
	}
	rows, err := d.db.QueryContext(ctx, `SELECT u.id, u.email, t.user_id IS NOT NULL
		FROM users u LEFT JOIN finance_ai_test t ON u.id = t.user_id ORDER BY u.email`)
	if err != nil {
		return out, fmt.Errorf("list finance AI accounts: %w", err)
	}
	defer func() {
		if closeErr := rows.Close(); closeErr != nil {
			err = errors.Join(err, fmt.Errorf("close finance AI account rows: %w", closeErr))
		}
	}()
	for rows.Next() {
		var account store.FinanceAIAccount
		if err := rows.Scan(&account.UserID, &account.Email, &account.TestMode); err != nil {
			return out, fmt.Errorf("read finance AI account: %w", err)
		}
		out.Accounts = append(out.Accounts, account)
	}
	if err := rows.Err(); err != nil {
		return out, fmt.Errorf("iterate finance AI accounts: %w", err)
	}
	return out, nil
}

// ApproveFinanceAI saves the confirmed key hash, or revokes approval when empty.
func (d *DB) ApproveFinanceAI(ctx context.Context, keyHash string) error {
	return d.tx(ctx, func(tx *sql.Tx) error {
		return change(ctx, tx, "UPDATE finance_ai_config SET enabled=?, key_hash=? WHERE id=1", keyHash != "", keyHash)
	})
}

// SetFinanceAITest changes only the requested user's mode. Neither switching
// direction touches generated reports or restores a spent production quota.
func (d *DB) SetFinanceAITest(ctx context.Context, userID string, enabled bool) error {
	return d.tx(ctx, func(tx *sql.Tx) error {
		var exists bool
		if err := tx.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1 FROM users WHERE id=?)", userID).Scan(&exists); err != nil {
			return fmt.Errorf("check finance AI account: %w", err)
		}
		if !exists {
			return store.Missing
		}
		if enabled {
			return exec(ctx, tx, "INSERT INTO finance_ai_test(user_id) VALUES(?) ON CONFLICT(user_id) DO NOTHING", userID)
		}
		return exec(ctx, tx, "DELETE FROM finance_ai_test WHERE user_id=?", userID)
	})
}
