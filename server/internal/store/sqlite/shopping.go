package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"regexp"
	"strings"
	"unicode"
	"unicode/utf16"

	"com.anki.loomi/server/internal/store"
	"github.com/google/uuid"
)

var quantity = regexp.MustCompile(`^[0-9]{1,6}([.][0-9]{1,3})?$`)

const maxPurchase int64 = 99_999_999_999_999

// shoppingLabel matches the Android UTF-16 field lengths.
func shoppingLabel(s string, limit int) bool {
	return s != "" && strings.TrimSpace(s) == s && strings.IndexFunc(s, unicode.IsControl) < 0 && len(utf16.Encode([]rune(s))) <= limit
}

// validProduct rejects zero amounts of merchandise and hidden protocol content.
func validProduct(p *store.Product) bool {
	return shoppingLabel(p.List, 80) && shoppingLabel(p.Unit, 12) && quantity.MatchString(p.Quantity) &&
		strings.Trim(p.Quantity, "0.") != "" && p.Estimate >= 0 && p.Estimate <= maxPurchase
}

// validCheckout limits sums before subtraction so even adversarial requests cannot wrap.
func validCheckout(c *store.Checkout) bool {
	if c == nil || len(c.Items) < 1 || len(c.Items) > 50 || c.Total <= 0 || c.Total > maxPurchase ||
		c.Seconds <= 0 || c.Seconds > 253402300799 || len(c.Parts) < 1 || len(c.Parts) > 20 {
		return false
	}
	order, err := uuid.Parse(c.Order)
	if err != nil || order.String() != c.Order {
		return false
	}
	remaining := c.Total
	for _, part := range c.Parts {
		if !shoppingLabel(part.Category, 100) || part.Amount <= 0 || part.Amount > remaining {
			return false
		}
		remaining -= part.Amount
	}
	return remaining == 0
}

// checkout runs inside Within's pair transaction. Competing buyers and lost replies
// encounter a stale revision before any charge can be repeated.
func (s *scope) checkout(ctx context.Context, in *store.TodoChange) (store.Rows, error) {
	c := in.Checkout
	if !s.write {
		return nil, store.Forbidden
	}
	if in.Couple != s.cid {
		return nil, store.Conflict
	}
	if in.Task != nil || in.ID != "" || in.Revision != 0 || !validCheckout(c) {
		return nil, store.Bad
	}
	_, currency, err := s.writable(ctx, c.Account)
	if err != nil {
		return nil, err
	}
	if currency != "CNY" {
		return nil, store.Bad
	}
	cart := make([]store.TodoItem, 0, len(c.Items))
	seen := map[string]bool{}
	for _, ref := range c.Items {
		if ref.Revision <= 0 || seen[ref.ID] {
			return nil, store.Bad
		}
		seen[ref.ID] = true
		var data []byte
		err = s.t.QueryRowContext(ctx, "SELECT payload FROM todos WHERE couple=? AND id=? AND revision=? AND payload IS NOT NULL", s.cid, ref.ID, ref.Revision).Scan(&data)
		if errors.Is(err, sql.ErrNoRows) {
			return nil, store.Conflict
		}
		if err != nil {
			return nil, fmt.Errorf("read cart: %w", err)
		}
		v, e := s.openTodo(ref.ID, ref.Revision, data)
		if e != nil {
			return nil, e
		}
		if v.Task.Shopping == nil || v.Task.Done || v.Order != "" || len(cart) > 0 && v.Task.Shopping.List != cart[0].Task.Shopping.List {
			return nil, store.Conflict
		}
		if v.Assignee != s.uid || v.RequestedBy != "" {
			return nil, store.Forbidden
		}
		cart = append(cart, v)
	}
	var posted store.Rows
	var ids []string
	for _, part := range c.Parts {
		rows, e := s.Transactions(ctx, &store.Transaction{AccountID: c.Account, TxType: "expense", AmountCents: part.Amount, Category: part.Category, OccurredAt: c.Seconds, Note: "购物"})
		if e != nil {
			return nil, e
		}
		tid, ok := rows[0]["id"].(string)
		if !ok || tid == "" {
			return nil, store.Conflict
		}
		posted = append(posted, rows[0])
		ids = append(ids, tid)
	}
	for _, v := range cart {
		v.Task.Done = true
		v.Order = c.Order
		v.Transactions = ids
		if _, err = s.storeTodo(ctx, v, v.Revision+1, in.Action); err != nil {
			return nil, err
		}
	}
	return posted, nil
}

// filterReceipts hides withdrawn transactions without making a purchased item payable again.
func (s *scope) filterReceipts(ctx context.Context, items []store.TodoItem) error {
	live := map[string]bool{}
	for i, v := range items {
		ids := v.Transactions[:0]
		for _, tid := range v.Transactions {
			ok, checked := live[tid]
			if !checked {
				if err := s.t.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1 FROM finance_transactions WHERE couple_id=? AND id=?)", s.cid, tid).Scan(&ok); err != nil {
					return fmt.Errorf("check purchase: %w", err)
				}
				live[tid] = ok
			}
			if ok {
				ids = append(ids, tid)
			}
		}
		items[i].Transactions = ids
	}
	return nil
}
