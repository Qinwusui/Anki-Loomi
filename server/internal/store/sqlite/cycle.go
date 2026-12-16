package sqlite

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"reflect"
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
// grant after revocation, even when only the field selection changes.
func grantAAD(uid string, revision int64) string {
	return fmt.Sprintf("cycle.grant:%s:%d", uid, revision)
}

// cycleGrant replaces the legacy raw pair ID only on an explicit scope save.
// Old binaries compare the entire plaintext to a pair ID and fail closed.
type cycleGrant struct {
	Version  int              `json:"version"`
	CoupleID string           `json:"couple_id"`
	Scope    store.CycleScope `json:"scope"`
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
		raw, err := crypto.Open(d.key, grantAAD(uid, book.Revision), grant)
		if err != nil {
			return book, fmt.Errorf("open grant: %w", err)
		}
		if string(raw) == p.ID {
			book.Sharing = true
		} else if len(raw) > 0 && raw[0] == '{' {
			var saved cycleGrant
			if err := json.Unmarshal(raw, &saved); err != nil {
				return book, fmt.Errorf("decode cycle grant: %w", err)
			}
			if saved.Version != 2 || !saved.Scope.Valid() {
				return book, store.Bad
			}
			if saved.CoupleID == p.ID {
				book.Sharing = true
				book.Scope = &saved.Scope
			}
		}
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

// withPartnerCycle derives the owner only from current membership. Project
// within the transaction to avoid authorizing after a concurrent revocation.
func (d *DB) withPartnerCycle(ctx context.Context, uid string, project func(store.CycleBook)) error {
	return d.tx(ctx, func(t *sql.Tx) error {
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
		project(book)
		return nil
	})
}

// PartnerCycle returns dates only for the legacy grant format.
func (d *DB) PartnerCycle(ctx context.Context, uid string) (store.PartnerCycle, error) {
	view := store.PartnerCycle{Periods: []store.CyclePeriod{}}
	err := d.withPartnerCycle(ctx, uid, func(book store.CycleBook) {
		if book.Scope == nil {
			view = store.PartnerCycle{Authorized: true, Periods: book.Periods, PredictionAllowed: !book.Paused}
		}
	})
	return view, err
}

// SharedCycle projects only fields granted to the authenticated partner.
func (d *DB) SharedCycle(ctx context.Context, uid string) (store.SharedCycle, error) {
	view := store.CycleBook{}.Project(d.now())
	err := d.withPartnerCycle(ctx, uid, func(book store.CycleBook) {
		view = book.Project(d.now())
	})
	return view, err
}

// SaveCycle protects owners using clients unaware of shared daily fields.
func (d *DB) SaveCycle(ctx context.Context, uid string, revision int64, data store.CycleData) (store.CycleBook, store.Pair, error) {
	return d.SaveCycleData(ctx, uid, revision, data, false)
}

// SaveCycleData replaces all private entries without altering the consent decision.
func (d *DB) SaveCycleData(ctx context.Context, uid string, revision int64, data store.CycleData, scoped bool) (store.CycleBook, store.Pair, error) {
	if err := data.Normalize(d.now()); err != nil {
		return store.CycleBook{}, store.Pair{}, err
	}
	return d.changeCycle(ctx, uid, revision, func(book *store.CycleBook, p store.Pair) (bool, error) {
		if !scoped && book.Scope != nil {
			return false, store.Conflict
		}
		before := *book
		book.CycleData = data
		if !book.Sharing {
			return false, nil
		}
		if book.Scope == nil {
			// Legacy viewers consume the pause flag and full periods directly.
			return before.Paused != data.Paused || !slices.Equal(before.Periods, data.Periods), nil
		}
		now := d.now()
		return !reflect.DeepEqual(before.Project(now), book.Project(now)), nil
	})
}

// ShareCycle checks both the authenticated owner's revision and current couple.
func (d *DB) ShareCycle(ctx context.Context, uid, coupleID string, revision int64, enabled bool) (store.CycleBook, store.Pair, error) {
	return d.changeCycle(ctx, uid, revision, func(book *store.CycleBook, p store.Pair) (bool, error) {
		if p.ID == "" || p.ID != coupleID {
			return false, store.Conflict
		}
		if enabled && book.Scope != nil {
			return false, store.Conflict
		}
		notify := book.Sharing != enabled
		book.Sharing = enabled
		book.Scope = nil
		return notify, nil
	})
}

// ShareCycleScope verifies the current grant and confirmation inside the CAS.
func (d *DB) ShareCycleScope(ctx context.Context, uid, coupleID string, revision int64, scope store.CycleScope, notesConfirmed bool) (store.CycleBook, store.Pair, error) {
	return d.changeCycle(ctx, uid, revision, func(book *store.CycleBook, p store.Pair) (bool, error) {
		if p.ID == "" || p.ID != coupleID {
			return false, store.Conflict
		}
		if err := scope.ValidateChange(book.EffectiveScope(), d.now(), notesConfirmed); err != nil {
			return false, err
		}
		changed := !reflect.DeepEqual(book.Scope, &scope)
		book.Sharing = true
		book.Scope = &scope
		return changed, nil
	})
}

// PreviewCycle is owner-only. It neither writes a grant nor publishes events.
func (d *DB) PreviewCycle(ctx context.Context, uid, coupleID string, revision int64, scope store.CycleScope) (store.SharedCycle, error) {
	var view store.SharedCycle
	err := d.tx(ctx, func(t *sql.Tx) error {
		p, err := d.activeCyclePair(ctx, t, uid)
		if err != nil {
			return err
		}
		if p.ID == "" || p.ID != coupleID {
			return store.Conflict
		}
		book, err := d.readCycle(ctx, t, uid, p, false)
		if err != nil {
			return err
		}
		if book.Revision != revision {
			return store.Conflict
		}
		now := d.now()
		if err := scope.ValidateChange(book.EffectiveScope(), now, true); err != nil {
			return err
		}
		book.Sharing = true
		book.Scope = &scope
		view = book.Project(now)
		return nil
	})
	return view, err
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
			consent := []byte(p.ID)
			if book.Scope != nil {
				consent, err = json.Marshal(cycleGrant{Version: 2, CoupleID: p.ID, Scope: *book.Scope})
				if err != nil {
					return fmt.Errorf("encode cycle grant: %w", err)
				}
			}
			grant, err = crypto.Seal(d.key, grantAAD(uid, book.Revision), consent)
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
