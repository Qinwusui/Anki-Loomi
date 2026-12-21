package sqlite

import (
	"com.anki.loomi/server/internal/store"
	"context"
)

const accounts = "SELECT id,couple_id,owner_user_id,pool_type,name,balance_cents,currency,updated_at,created_by FROM finance_accounts WHERE couple_id=?"

// Accounts derives personal ownership from the caller. Opening balances are audited.
func (s *scope) Accounts(ctx context.Context, a *store.Account) (store.Rows, error) {
	if a == nil {
		return list(ctx, s.t, accounts+" ORDER BY rowid", s.cid)
	}
	if !s.write {
		return nil, store.Forbidden
	}
	if a.Name == "" || a.BalanceCents < 0 {
		return nil, store.Bad
	}
	if a.Currency == "" {
		a.Currency = "CNY"
	}
	if len(a.Currency) != 3 {
		return nil, store.Bad
	}
	switch a.PoolType {
	case "personal":
		if a.OwnerUserID != "" && a.OwnerUserID != s.uid {
			return nil, store.Forbidden
		}
		a.OwnerUserID = s.uid
	case "shared":
		if a.OwnerUserID != "" {
			return nil, store.Bad
		}
	default:
		return nil, store.Bad
	}
	aid := id()
	if e := exec(ctx, s.t, "INSERT INTO finance_accounts VALUES(?,?,nullif(?,''),?,?,0,?,?,?)", aid, s.cid, a.OwnerUserID, a.PoolType, a.Name, a.Currency, s.now, s.uid); e != nil {
		return nil, e
	}
	if a.BalanceCents > 0 {
		if _, e := s.Transactions(ctx, &store.Transaction{AccountID: aid, TxType: "income", AmountCents: a.BalanceCents, Category: "opening"}); e != nil {
			return nil, e
		}
	}
	return list(ctx, s.t, accounts+" AND id=?", s.cid, aid)
}

// writable checks both sides of a transfer before changing either balance.
func (s *scope) writable(ctx context.Context, aid string) (string, string, error) {
	var owner, pool, currency string
	e := s.t.QueryRowContext(ctx, "SELECT coalesce(owner_user_id,''),pool_type,currency FROM finance_accounts WHERE couple_id=? AND id=?", s.cid, aid).Scan(&owner, &pool, &currency)
	if e == nil && owner != "" && owner != s.uid {
		e = store.Forbidden
	}
	return pool, currency, e
}

const ledger = "SELECT id,couple_id,account_id,to_account_id,pool_type,operator_id,tx_type,amount_cents,category,note,receipt_media_id,occurred_at,created_at FROM finance_transactions WHERE couple_id=?"

func (s *scope) Transactions(ctx context.Context, x *store.Transaction) (store.Rows, error) {
	if x == nil {
		return list(ctx, s.t, ledger+" ORDER BY occurred_at DESC,rowid DESC", s.cid)
	}
	if !s.write {
		return nil, store.Forbidden
	}
	if x.AmountCents <= 0 || x.ToAccountID == x.AccountID || (x.TxType != "transfer" && x.ToAccountID != "") {
		return nil, store.Bad
	}
	pool, currency, e := s.writable(ctx, x.AccountID)
	if e != nil {
		return nil, e
	}
	if x.ReceiptMediaID != "" {
		if _, e = s.Media(ctx, x.ReceiptMediaID); e != nil {
			return nil, e
		}
	}
	delta := x.AmountCents
	const update = "UPDATE finance_accounts SET balance_cents=balance_cents+?,updated_at=? WHERE couple_id=? AND id=?"
	switch x.TxType {
	case "transfer":
		_, toCurrency, e := s.writable(ctx, x.ToAccountID)
		if e != nil {
			return nil, e
		}
		if currency != toCurrency {
			return nil, store.Bad
		}
		if e = change(ctx, s.t, update, delta, s.now, s.cid, x.ToAccountID); e != nil {
			return nil, e
		}
		delta = -delta
	case "expense":
		delta = -delta
	case "income":
	default:
		return nil, store.Bad
	}
	if e = change(ctx, s.t, update, delta, s.now, s.cid, x.AccountID); e != nil {
		return nil, e
	}
	if x.OccurredAt == 0 {
		x.OccurredAt = s.now
	}
	tid := id()
	e = exec(ctx, s.t, "INSERT INTO finance_transactions VALUES(?,?,?,nullif(?,''),?,?,?,?,?,?,nullif(?,''),?,?)", tid, s.cid, x.AccountID, x.ToAccountID, pool, s.uid, x.TxType, x.AmountCents, x.Category, x.Note, x.ReceiptMediaID, x.OccurredAt, s.now)
	if e != nil {
		return nil, e
	}
	return list(ctx, s.t, ledger+" AND id=?", s.cid, tid)
}
func (s *scope) Summary(ctx context.Context) (store.Rows, error) {
	return list(ctx, s.t, "SELECT pool_type,owner_user_id,currency,sum(balance_cents) AS balance_cents FROM finance_accounts WHERE couple_id=? GROUP BY pool_type,owner_user_id,currency", s.cid)
}

func (s *scope) UpdateAccount(ctx context.Context, aid, name string) (store.Rows, error) {
	if !s.write {
		return nil, store.Forbidden
	}
	if name == "" {
		return nil, store.Bad
	}
	if _, _, e := s.writable(ctx, aid); e != nil {
		return nil, e
	}
	if e := change(ctx, s.t, "UPDATE finance_accounts SET name=?,updated_at=? WHERE couple_id=? AND id=?", name, s.now, s.cid, aid); e != nil {
		return nil, e
	}
	return list(ctx, s.t, accounts+" AND id=?", s.cid, aid)
}

func (s *scope) DeleteAccount(ctx context.Context, aid string) error {
	if !s.write {
		return store.Forbidden
	}
	if _, _, e := s.writable(ctx, aid); e != nil {
		return e
	}
	var cnt int
	if e := s.t.QueryRowContext(ctx, "SELECT count(*) FROM finance_transactions WHERE couple_id=? AND (account_id=? OR to_account_id=?)", s.cid, aid, aid).Scan(&cnt); e != nil {
		return e
	}
	if cnt > 0 {
		return store.Conflict
	}
	// An empty ledger may still carry investments. Never cascade an open position.
	books, err := s.readAssets(ctx, aid)
	if err != nil {
		return err
	}
	positions, err := validateAssets(books.Books[aid])
	if err != nil {
		return err
	}
	for _, p := range positions {
		if p.units != 0 {
			return store.Conflict
		}
	}
	return change(ctx, s.t, "DELETE FROM finance_accounts WHERE couple_id=? AND id=?", s.cid, aid)
}

func (s *scope) DeleteTransaction(ctx context.Context, tid string) error {
	if !s.write {
		return store.Forbidden
	}
	// A linked transfer must be explicitly unlinked before rolling back either balance.
	var linked bool
	if e := s.t.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1 FROM finance_jars WHERE couple=? AND transfer=?)", s.cid, tid).Scan(&linked); e != nil {
		return e
	}
	if linked {
		return store.Conflict
	}
	var aid, toID, txType, opID string
	var amount int64
	if e := s.t.QueryRowContext(ctx, "SELECT account_id,coalesce(to_account_id,''),tx_type,amount_cents,operator_id FROM finance_transactions WHERE couple_id=? AND id=?", s.cid, tid).Scan(&aid, &toID, &txType, &amount, &opID); e != nil {
		return e
	}
	if _, _, e := s.writable(ctx, aid); e != nil {
		return e
	}
	const update = "UPDATE finance_accounts SET balance_cents=balance_cents+?,updated_at=? WHERE couple_id=? AND id=?"
	switch txType {
	case "income":
		if e := change(ctx, s.t, update, -amount, s.now, s.cid, aid); e != nil {
			return e
		}
	case "expense":
		if e := change(ctx, s.t, update, amount, s.now, s.cid, aid); e != nil {
			return e
		}
	case "transfer":
		if _, _, e := s.writable(ctx, toID); e != nil {
			return e
		}
		if e := change(ctx, s.t, update, amount, s.now, s.cid, aid); e != nil {
			return e
		}
		if e := change(ctx, s.t, update, -amount, s.now, s.cid, toID); e != nil {
			return e
		}
	}
	return change(ctx, s.t, "DELETE FROM finance_transactions WHERE couple_id=? AND id=?", s.cid, tid)
}
