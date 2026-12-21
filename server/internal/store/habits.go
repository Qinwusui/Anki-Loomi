package store

import "context"

// Habits is scoped to the current couple transaction. A nil change only reads.
type Habits interface {
	Habits(context.Context, *HabitChange) (HabitBook, bool, error)
}

// HabitChange never grants an actor or balance. A quoted pool only guards against a stale purchase.
type HabitChange struct {
	Cottage  *CottageOrder `json:"cottage,omitempty"`
	Coupon   *CouponOrder  `json:"coupon,omitempty"`
	ID       string        `json:"id"`
	Couple   string        `json:"couple"`
	Revision int64         `json:"revision"`
	Action   string        `json:"action"`
	Rule     HabitRule     `json:"rule"`
	Date     string        `json:"date"`
	Amount   int64         `json:"amount"`
}

// HabitRule fixes the civil zone and exactly one schedule for both participants.
type HabitRule struct {
	Title    string   `json:"title"`
	Reward   string   `json:"reward"`
	Zone     string   `json:"zone"`
	Weekdays []int    `json:"weekdays,omitempty"`
	Dates    []string `json:"dates,omitempty"`
	Weekly   int      `json:"weekly"`
	Points   int      `json:"points"`
}

// HabitPause covers [From,Until). An empty end is still open.
type HabitPause struct {
	Actor string `json:"actor"`
	From  string `json:"from"`
	Until string `json:"until"`
}

// HabitMark pins the original date, recording time and points for the period.
type HabitMark struct {
	Actor string `json:"actor"`
	Date  string `json:"date"`
	At    int64  `json:"at"`
	Delta int    `json:"delta"`
}

// Habit starts when the second participant explicitly accepts its immutable rule.
type Habit struct {
	ID       string       `json:"id"`
	Owner    string       `json:"owner"`
	Revision int64        `json:"revision"`
	Rule     HabitRule    `json:"rule"`
	Start    string       `json:"start"`
	Pauses   []HabitPause `json:"pauses,omitempty"`
	Marks    []HabitMark  `json:"marks,omitempty"`
}

// HabitGift is one atomic personal debit and matching credit to the shared pool.
type HabitGift struct {
	ID     string `json:"id"`
	Actor  string `json:"actor"`
	At     int64  `json:"at"`
	Amount int64  `json:"amount"`
}

// HabitBook reports the caller's available points only. Totals are projections, never persisted.
type HabitBook struct {
	Cottage     Cottage      `json:"cottage"`
	Coupons     CouponWallet `json:"coupons"`
	Couple      string       `json:"couple"`
	Revision    int64        `json:"revision"`
	Items       []Habit      `json:"items"`
	Gifts       []HabitGift  `json:"gifts,omitempty"`
	ChorePoints int64        `json:"chorePoints"`
	HabitPoints int64        `json:"habitPoints"`
	Available   int64        `json:"available"`
	Pool        int64        `json:"pool"`
}

// Balance projects signed chores, accepted habit rewards and personal debits together.
func (b *HabitBook) Balance(uid string, chores ChoreBook) {
	b.ChorePoints, b.HabitPoints, b.Pool = chores.Earned(uid), 0, 0
	for _, item := range b.Items {
		for _, mark := range item.Marks {
			if mark.Actor == uid {
				b.HabitPoints += int64(mark.Delta)
			}
		}
	}
	b.Available = b.ChorePoints + b.HabitPoints
	// One ticket is one debit until its sole refund. The shared pool is unaffected.
	for _, ticket := range b.Coupons.Tickets {
		if ticket.Buyer == uid && ticket.State != CouponRefunded {
			b.Available -= ticket.Cost
		}
	}
	for _, purchase := range b.Cottage.Purchases {
		b.Pool -= purchase.Price
	}
	for _, gift := range b.Gifts {
		b.Pool += gift.Amount
		if gift.Actor == uid {
			b.Available -= gift.Amount
		}
	}
}
