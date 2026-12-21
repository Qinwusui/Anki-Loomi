package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"math"
	"strings"
	"unicode"
	"unicode/utf8"

	"com.anki.loomi/server/internal/life"
	"com.anki.loomi/server/internal/store"
	"github.com/google/uuid"
)

// readJars never joins a draft payload. Historical tombstones contain no transfer reference.
func (s *scope) readJars(ctx context.Context) (book store.JarBook, err error) {
	book = store.JarBook{Couple: s.cid, History: []string{}, Items: []store.JarItem{}}
	rows, err := s.t.QueryContext(ctx, `SELECT id,actor,kind,jar,name,currency,amount,monthly,coalesce(wish,''),coalesce(goal,''),coalesce(transfer,'')
 FROM finance_jars WHERE couple=? ORDER BY revision`, s.cid)
	if err != nil {
		return book, fmt.Errorf("read jars: %w", err)
	}
	defer func() { err = errors.Join(err, rows.Close()) }()
	for rows.Next() {
		var item store.JarItem
		if err = rows.Scan(&item.ID, &item.User, &item.Kind, &item.Jar, &item.Name, &item.Currency, &item.Amount, &item.Monthly, &item.Wish, &item.Goal, &item.Transfer); err != nil {
			return book, err
		}
		book.History = append(book.History, item.ID)
		if item.Kind == "Open" || item.Transfer != "" {
			book.Items = append(book.Items, item)
		}
	}
	return book, rows.Err()
}

// checkJarSource verifies the selected snapshot, keeping saved amounts and notes out of the ledger.
func (s *scope) checkJarSource(ctx context.Context, x store.JarItem) error {
	if len(x.Currency) != 3 || x.Goal != "" && x.Currency != "CNY" || x.Name == "" || strings.TrimSpace(x.Name) != x.Name || utf8.RuneCountInString(x.Name) > 64 || strings.IndexFunc(x.Name, unicode.IsControl) >= 0 ||
		x.Amount <= 0 || x.Monthly < 0 || x.Jar != "" || x.Transfer != "" || x.Wish != "" && x.Goal != "" {
		return store.Bad
	}
	if x.Wish != "" {
		var ok bool
		if err := s.t.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1 FROM wish_items WHERE couple_id=? AND id=?)", s.cid, x.Wish).Scan(&ok); err != nil {
			return err
		}
		if !ok {
			return store.Forbidden
		}
	}
	if x.Goal != "" {
		drafts, err := s.db.history(ctx, s.t, lifeSession{uid: s.uid, cid: s.cid}, x.Goal)
		if err != nil {
			return err
		}
		if len(drafts) != 1 || !drafts[0].Owner || drafts[0].Feature != life.Wish {
			return store.Forbidden
		}
		if drafts[0].GoalCents != x.Amount || drafts[0].MonthlyCents != x.Monthly {
			return store.Conflict
		}
	}
	return nil
}

// checkJarTransfer trusts only the paired ledger, including the operator and both currencies.
func (s *scope) checkJarTransfer(ctx context.Context, x store.JarItem, currency string) error {
	var uid, from, to string
	var amount int64
	err := s.t.QueryRowContext(ctx, `SELECT t.operator_id,t.amount_cents,a.currency,b.currency FROM finance_transactions t
 JOIN finance_accounts a ON a.id=t.account_id AND a.couple_id=t.couple_id
 JOIN finance_accounts b ON b.id=t.to_account_id AND b.couple_id=t.couple_id
 WHERE t.couple_id=? AND t.id=? AND t.tx_type='transfer'`, s.cid, x.Transfer).Scan(&uid, &amount, &from, &to)
	if errors.Is(err, sql.ErrNoRows) {
		return store.Conflict
	}
	if err != nil {
		return err
	}
	if uid != s.uid {
		return store.Forbidden
	}
	if from != currency || to != currency || amount != x.Amount {
		return store.Bad
	}
	return nil
}

// jarIndex enforces pair-wide uniqueness even across multiple jars in one migration.
type jarIndex struct {
	ids                   map[string]bool
	jars                  map[string]store.JarItem
	transfers             map[string]store.JarItem
	sources               map[string]bool
	deposits, withdrawals map[string]int64
}

func (i *jarIndex) track(x store.JarItem) error {
	switch x.Kind {
	case "Open":
		if x.Goal != "" && i.sources[x.Goal] || x.Wish != "" && i.sources[x.Wish] {
			return store.Conflict
		}
		i.sources[x.Goal], i.sources[x.Wish] = true, true
		i.jars[x.ID] = x
	case "Deposit", "Withdraw":
		if i.transfers[x.Transfer].ID != "" || i.jars[x.Jar].ID == "" {
			return store.Conflict
		}
		sums := i.deposits
		if x.Kind == "Withdraw" {
			sums = i.withdrawals
		}
		if x.Amount <= 0 || x.Amount > math.MaxInt64-sums[x.Jar] {
			return store.Bad
		}
		sums[x.Jar] += x.Amount
		i.transfers[x.Transfer] = x
	default:
		return store.Bad
	}
	return nil
}

// applyJar validates and applies one item inside the caller's immediate transaction.
func (s *scope) applyJar(ctx context.Context, i *jarIndex, x store.JarItem, revision int) error {
	if x.User != s.uid {
		return store.Forbidden
	}
	if parsed, err := uuid.Parse(x.ID); err != nil || parsed.String() != x.ID {
		return store.Bad
	}
	if i.ids[x.ID] {
		return store.Conflict
	}
	i.ids[x.ID] = true
	if x.Kind != "Open" && (x.Currency != "" || x.Name != "" || x.Goal != "" || x.Wish != "" || x.Monthly != 0 || x.Jar == "") {
		return store.Bad
	}
	switch x.Kind {
	case "Open":
		if err := s.checkJarSource(ctx, x); err != nil {
			return err
		}
		if err := i.track(x); err != nil {
			return err
		}
	case "Deposit", "Withdraw":
		if err := s.checkJarTransfer(ctx, x, i.jars[x.Jar].Currency); err != nil {
			return err
		}
		if err := i.track(x); err != nil {
			return err
		}
	case "Detach":
		jar := i.jars[x.Jar]
		if x.Amount != 0 || x.Transfer != "" || jar.Wish == "" && jar.Goal == "" {
			return store.Bad
		}
		if jar.User != s.uid {
			return store.Forbidden
		}
		if err := change(ctx, s.t, "UPDATE finance_jars SET wish=NULL,goal=NULL WHERE couple=? AND id=?", s.cid, x.Jar); err != nil {
			return err
		}
		delete(i.sources, jar.Wish)
		delete(i.sources, jar.Goal)
		jar.Wish, jar.Goal = "", ""
		i.jars[x.Jar] = jar
	case "Unlink":
		prev := i.transfers[x.Transfer]
		if prev.Jar != x.Jar || x.Amount != 0 {
			return store.Conflict
		}
		if prev.User != s.uid {
			return store.Forbidden
		}
		if prev.Kind == "Deposit" {
			i.deposits[x.Jar] -= prev.Amount
		} else {
			i.withdrawals[x.Jar] -= prev.Amount
		}
		if err := change(ctx, s.t, "UPDATE finance_jars SET transfer=NULL,amount=0 WHERE couple=? AND id=?", s.cid, prev.ID); err != nil {
			return err
		}
		delete(i.transfers, x.Transfer)
		x.Transfer = ""
	default:
		return store.Bad
	}
	if i.withdrawals[x.Jar] > i.deposits[x.Jar] {
		return store.Conflict
	}
	return exec(ctx, s.t, `INSERT INTO finance_jars VALUES(?,?,?,?,?,?,?,?,?,?,nullif(?,''),nullif(?,''),nullif(?,''))`,
		s.cid, revision, x.ID, s.uid, x.Kind, x.Jar, x.Name, x.Currency, x.Amount, x.Monthly, x.Wish, x.Goal, x.Transfer)
}

// Jars uses the pair revision as a compare-and-swap. A stale retry can only refresh, never duplicate.
func (s *scope) Jars(ctx context.Context, patch *store.JarPatch) (store.JarBook, bool, error) {
	book, err := s.readJars(ctx)
	if err != nil || patch == nil {
		return book, false, err
	}
	if !s.write {
		return store.JarBook{}, false, store.Forbidden
	}
	if patch.Couple != s.cid || patch.Revision != len(book.History) {
		return store.JarBook{}, false, store.Conflict
	}
	if len(patch.Items) == 0 {
		return store.JarBook{}, false, store.Bad
	}
	index := jarIndex{ids: map[string]bool{}, jars: map[string]store.JarItem{}, transfers: map[string]store.JarItem{}, sources: map[string]bool{}, deposits: map[string]int64{}, withdrawals: map[string]int64{}}
	for _, id := range book.History {
		index.ids[id] = true
	}
	// Earlier unlinking may change the order of still-active movements. Compare the final balance only.
	for _, item := range book.Items {
		if err = index.track(item); err != nil {
			return store.JarBook{}, false, err
		}
	}
	for n, item := range patch.Items {
		if err = s.applyJar(ctx, &index, item, patch.Revision+n+1); err != nil {
			return store.JarBook{}, false, err
		}
	}
	book, err = s.readJars(ctx)
	return book, err == nil, err
}
