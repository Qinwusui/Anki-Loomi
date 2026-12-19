package store

import (
	"slices"
	"strings"
	"unicode/utf8"
)

// CouponAction separates requests from confirmations. A stale request can never vote twice.
type CouponAction string

const (
	CouponPropose       CouponAction = "Propose"
	CouponApprove       CouponAction = "Approve"
	CouponClose         CouponAction = "Close"
	CouponBuy           CouponAction = "Buy"
	CouponGift          CouponAction = "Gift"
	CouponUse           CouponAction = "Use"
	CouponConfirmUse    CouponAction = "ConfirmUse"
	CouponRefund        CouponAction = "Refund"
	CouponAskRefund     CouponAction = "AskRefund"
	CouponConfirmRefund CouponAction = "ConfirmRefund"
	CouponDismiss       CouponAction = "Dismiss"
)

// CouponOrder takes terms only on proposal. A purchase references an immutable approved rule.
type CouponOrder struct {
	Kind   CouponAction `json:"kind"`
	RuleID string       `json:"ruleId,omitempty"`
	Title  string       `json:"title,omitempty"`
	Cost   int64        `json:"cost,omitempty"`
}

// CouponRule can be closed for future purchases without invalidating outstanding tickets.
type CouponRule struct {
	ID       string `json:"id"`
	Author   string `json:"author"`
	Title    string `json:"title"`
	Cost     int64  `json:"cost"`
	Approved bool   `json:"approved"`
	Closed   bool   `json:"closed"`
}

// CouponState has two terminal outcomes. Only Refunded restores purchasing power.
type CouponState string

const (
	CouponReady     CouponState = "Ready"
	CouponUsing     CouponState = "Using"
	CouponRefunding CouponState = "Refunding"
	CouponUsed      CouponState = "Used"
	CouponRefunded  CouponState = "Refunded"
)

// Coupon records one personal debit. Gifted transfers use to the partner, never the debit.
type Coupon struct {
	ID          string      `json:"id"`
	RuleID      string      `json:"ruleId"`
	Buyer       string      `json:"buyer"`
	Cost        int64       `json:"cost"`
	At          int64       `json:"at"`
	Gifted      bool        `json:"gifted"`
	State       CouponState `json:"state"`
	RequestedBy string      `json:"requestedBy"`
	EndedAt     int64       `json:"endedAt"`
}

// CouponWallet shares the encrypted habit ledger and revision. Viewer is response-only.
type CouponWallet struct {
	Viewer  string       `json:"viewer,omitempty"`
	Rules   []CouponRule `json:"rules,omitempty"`
	Tickets []Coupon     `json:"tickets,omitempty"`
}

// ChangeCoupon mutates a single verified participant's current preview, before the global revision advances.
func (b *HabitBook) ChangeCoupon(uid string, at int64, in *HabitChange) error {
	op := in.Coupon
	if op == nil || (op.Kind != CouponPropose && (op.Title != "" || op.Cost != 0)) || (op.Kind != CouponBuy && op.RuleID != "") {
		return Bad
	}
	if in.Revision != b.Revision {
		return Conflict
	}
	w := &b.Coupons
	r := slices.IndexFunc(w.Rules, func(v CouponRule) bool { return v.ID == in.ID })
	i := slices.IndexFunc(w.Tickets, func(v Coupon) bool { return v.ID == in.ID })
	switch op.Kind {
	case CouponPropose:
		if strings.TrimSpace(op.Title) == "" || utf8.RuneCountInString(op.Title) > 80 || op.Cost <= 0 {
			return Bad
		}
		if r >= 0 || i >= 0 {
			return Conflict
		}
		w.Rules = append(w.Rules, CouponRule{ID: in.ID, Author: uid, Title: strings.TrimSpace(op.Title), Cost: op.Cost})
	case CouponApprove, CouponClose:
		if r < 0 || w.Rules[r].Closed {
			return Conflict
		}
		rule := &w.Rules[r]
		if op.Kind == CouponClose {
			rule.Closed = true
			if !rule.Approved {
				rule.Title = ""
			}
		} else {
			if rule.Author == uid {
				return Forbidden
			}
			if rule.Approved {
				return Conflict
			}
			rule.Approved = true
		}
	case CouponBuy:
		if i >= 0 || r >= 0 {
			return Conflict
		}
		j := slices.IndexFunc(w.Rules, func(v CouponRule) bool { return v.ID == op.RuleID && v.Approved && !v.Closed })
		if j < 0 || w.Rules[j].Cost > b.Available {
			return Conflict
		}
		w.Tickets = append(w.Tickets, Coupon{ID: in.ID, RuleID: op.RuleID, Buyer: uid, Cost: w.Rules[j].Cost, At: at, State: CouponReady})
	case CouponGift, CouponUse, CouponConfirmUse, CouponRefund, CouponAskRefund, CouponConfirmRefund, CouponDismiss:
		if i < 0 {
			return Conflict
		}
		return w.Tickets[i].change(uid, at, op.Kind)
	default:
		return Bad
	}
	return nil
}

// change checks the actual holder and the outstanding request, including after a gift or rejection.
func (c *Coupon) change(uid string, at int64, action CouponAction) error {
	if c.State == CouponRefunded || c.State == CouponUsed {
		return Conflict
	}
	buyer := c.Buyer == uid
	switch action {
	case CouponGift:
		if c.State != CouponReady || c.Gifted {
			return Conflict
		}
		if !buyer {
			return Forbidden
		}
		c.Gifted = true
	case CouponUse:
		if c.State != CouponReady {
			return Conflict
		}
		if buyer == c.Gifted {
			return Forbidden
		}
		c.State, c.RequestedBy = CouponUsing, uid
	case CouponRefund:
		if c.Gifted {
			return Conflict
		}
		if !buyer {
			return Forbidden
		}
		c.State, c.EndedAt = CouponRefunded, at
	case CouponAskRefund:
		if !c.Gifted || c.State != CouponReady {
			return Conflict
		}
		c.State, c.RequestedBy = CouponRefunding, uid
	case CouponConfirmUse, CouponConfirmRefund:
		if (action == CouponConfirmUse && c.State != CouponUsing) || (action == CouponConfirmRefund && c.State != CouponRefunding) {
			return Conflict
		}
		if uid == c.RequestedBy {
			return Forbidden
		}
		c.State, c.EndedAt = CouponUsed, at
		if action == CouponConfirmRefund {
			c.State = CouponRefunded
		}
	case CouponDismiss:
		if c.State != CouponUsing && c.State != CouponRefunding {
			return Conflict
		}
		c.State, c.RequestedBy = CouponReady, ""
	default:
		return Bad
	}
	return nil
}
