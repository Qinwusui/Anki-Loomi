package sqlite

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"slices"

	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/store"
)

// revokeCycles invalidates both consents, including pending first writes. No key,
// book read or decryption is required to stop sharing during unbind.
func revokeCycles(ctx context.Context, t *sql.Tx, p store.Pair) error {
	return exec(ctx, t, `INSERT INTO cycle_books(owner_id,revision)
 SELECT id,1 FROM users WHERE id IN (?,?) AND gender='female'
 ON CONFLICT(owner_id) DO UPDATE SET grant_cipher=NULL,revision=revision+1`, p.A, p.B)
}

// activeCyclePair treats pending, cooling and expired relationships as unpaired.
func (d *DB) activeCyclePair(ctx context.Context, t *sql.Tx, uid string) (store.Pair, error) {
	p, err := lookup(ctx, t, uid, d.now().Unix())
	if errors.Is(err, sql.ErrNoRows) || (err == nil && p.Status != "active") {
		return store.Pair{}, nil
	}
	return p, err
}

// grantAAD prevents moving a grant to another account or reusing an older
// grant after revocation. The authenticated plaintext is the exact couple ID.
func grantAAD(uid string, revision int64) string {
	return fmt.Sprintf("cycle.grant:%s:%d", uid, revision)
}

// readCycle executes inside the membership transaction. A partner must pass
// grant verification before any private history is decrypted.
func (d *DB) readCycle(ctx context.Context, t *sql.Tx, uid string, p store.Pair, partner bool) (store.CycleBook, error) {
	book := store.CycleBook{CycleData: store.CycleData{Periods: []store.CyclePeriod{}, Days: []store.CycleDay{}}}
	var grant, encrypted []byte
	err := t.QueryRowContext(ctx, `SELECT coalesce(b.revision,0),b.grant_cipher,b.book_cipher
 FROM users u LEFT JOIN cycle_books b ON b.owner_id=u.id
 WHERE u.id=? AND u.gender='female'`, uid).Scan(&book.Revision, &grant, &encrypted)
	if errors.Is(err, sql.ErrNoRows) {
		if partner {
			return book, nil
		}
		return book, store.Forbidden
	}
	if err != nil {
		return book, fmt.Errorf("read cycle: %w", err)
	}
	if grant != nil && p.ID != "" {
		cid, err := crypto.Open(d.key, grantAAD(uid, book.Revision), grant)
		if err != nil {
			return book, fmt.Errorf("open grant: %w", err)
		}
		book.Sharing = string(cid) == p.ID
	}
	if (partner && !book.Sharing) || encrypted == nil {
		return book, nil
	}
	raw, err := crypto.Open(d.key, "cycle.book:"+uid, encrypted)
	if err != nil {
		return book, fmt.Errorf("open cycle: %w", err)
	}
	if err = json.Unmarshal(raw, &book.CycleData); err != nil {
		return book, fmt.Errorf("decode cycle: %w", err)
	}
	return book, nil
}

// Cycle returns the authenticated owner's history even when there is no active pair.
func (d *DB) Cycle(ctx context.Context, uid string) (store.CycleBook, error) {
	var book store.CycleBook
	err := d.tx(ctx, func(t *sql.Tx) error {
		p, err := d.activeCyclePair(ctx, t, uid)
		if err != nil {
			return err
		}
		book, err = d.readCycle(ctx, t, uid, p, false)
		return err
	})
	return book, err
}

// PartnerCycle derives the other user from active membership only.
func (d *DB) PartnerCycle(ctx context.Context, uid string) (store.PartnerCycle, error) {
	view := store.PartnerCycle{Periods: []store.CyclePeriod{}}
	err := d.tx(ctx, func(t *sql.Tx) error {
		p, err := d.activeCyclePair(ctx, t, uid)
		if err != nil || p.PartnerID == "" {
			return err
		}
		// A legacy session remains usable, but cannot see a partner's
		// dates until the viewer has completed the profile.
		var gender store.Gender
		if err := t.QueryRowContext(ctx, "SELECT gender FROM users WHERE id=?", uid).Scan(&gender); err != nil {
			return fmt.Errorf("check cycle viewer: %w", err)
		}
		if !gender.Valid() {
			return nil
		}
		book, err := d.readCycle(ctx, t, p.PartnerID, p, true)
		if err != nil || !book.Sharing {
			return err
		}
		view = store.PartnerCycle{Authorized: true, Periods: book.Periods, PredictionAllowed: !book.Paused}
		return nil
	})
	return view, err
}

// SaveCycle replaces all private entries without altering the consent decision.
func (d *DB) SaveCycle(ctx context.Context, uid string, revision int64, data store.CycleData) (store.CycleBook, store.Pair, error) {
	if err := data.Normalize(d.now()); err != nil {
		return store.CycleBook{}, store.Pair{}, err
	}
	return d.changeCycle(ctx, uid, revision, func(book *store.CycleBook, p store.Pair) (bool, error) {
		// Never reveal a private-only edit through notification timing.
		notify := book.Sharing && (book.Paused != data.Paused || !slices.Equal(book.Periods, data.Periods))
		book.CycleData = data
		return notify, nil
	})
}

// ShareCycle checks both the authenticated owner's revision and current couple.
func (d *DB) ShareCycle(ctx context.Context, uid, coupleID string, revision int64, enabled bool) (store.CycleBook, store.Pair, error) {
	return d.changeCycle(ctx, uid, revision, func(book *store.CycleBook, p store.Pair) (bool, error) {
		if p.ID == "" || p.ID != coupleID {
			return false, store.Conflict
		}
		notify := book.Sharing != enabled
		book.Sharing = enabled
		return notify, nil
	})
}

// changeCycle serializes authorization, compare-and-swap and encryption under
// SQLite's immediate transaction. Only committed, partner-visible changes notify.
func (d *DB) changeCycle(ctx context.Context, uid string, revision int64, apply func(*store.CycleBook, store.Pair) (bool, error)) (store.CycleBook, store.Pair, error) {
	var book store.CycleBook
	var notify store.Pair
	err := d.tx(ctx, func(t *sql.Tx) error {
		p, err := d.activeCyclePair(ctx, t, uid)
		if err != nil {
			return err
		}
		book, err = d.readCycle(ctx, t, uid, p, false)
		if err != nil {
			return err
		}
		if book.Revision != revision {
			return store.Conflict
		}
		changed, err := apply(&book, p)
		if err != nil {
			return err
		}
		book.Revision++
		raw, err := json.Marshal(book.CycleData)
		if err != nil {
			return fmt.Errorf("encode cycle: %w", err)
		}
		encrypted, err := crypto.Seal(d.key, "cycle.book:"+uid, raw)
		if err != nil {
			return fmt.Errorf("seal cycle: %w", err)
		}
		var grant []byte
		if book.Sharing {
			grant, err = crypto.Seal(d.key, grantAAD(uid, book.Revision), []byte(p.ID))
			if err != nil {
				return fmt.Errorf("seal grant: %w", err)
			}
		}
		if changed {
			notify = p
		}
		return exec(ctx, t, `INSERT INTO cycle_books(owner_id,revision,book_cipher,grant_cipher) VALUES(?,?,?,?)
  ON CONFLICT(owner_id) DO UPDATE SET revision=excluded.revision,book_cipher=excluded.book_cipher,grant_cipher=excluded.grant_cipher`, uid, book.Revision, encrypted, grant)
	})
	if err != nil {
		return store.CycleBook{}, store.Pair{}, err
	}
	return book, notify, nil
}
