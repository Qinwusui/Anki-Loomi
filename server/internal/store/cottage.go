package store

import (
	"slices"
	"time"
)

// CottageAction keeps care independent of spending.
type CottageAction string

const (
	CottageFeed  CottageAction = "Feed"
	CottageWater CottageAction = "Water"
	CottageBuy   CottageAction = "Buy"
)

// CottageOrder binds the confirmed quote to the exact pool and server catalog.
type CottageOrder struct {
	Kind  CottageAction `json:"kind"`
	Day   string        `json:"day,omitempty"`
	Item  string        `json:"item,omitempty"`
	Price int64         `json:"price,omitempty"`
	Pool  int64         `json:"pool,omitempty"`
}

// Decoration is a single permanent placement in the shared garden.
type Decoration struct {
	Item  string `json:"item"`
	Price int64  `json:"price"`
}

// DecorationReceipt is both the delivered item and the only source of its debit.
// Future catalog changes never affect a past purchase.
type DecorationReceipt struct {
	ID    string `json:"id"`
	Actor string `json:"actor"`
	Item  string `json:"item"`
	Price int64  `json:"price"`
	At    int64  `json:"at"`
}

// CottageCare stores one cumulative counter per participant and activity.
type CottageCare struct {
	ID    string        `json:"id"`
	Actor string        `json:"actor"`
	Kind  CottageAction `json:"kind"`
	Day   string        `json:"day"`
	Count int           `json:"count"`
}

// Cottage keeps only facts in the sealed payload. Today and Catalog are response-only.
type Cottage struct {
	Care      []CottageCare       `json:"care,omitempty"`
	Purchases []DecorationReceipt `json:"purchases,omitempty"`
	Today     string              `json:"today,omitempty"`
	Catalog   []Decoration        `json:"catalog,omitempty"`
}

// CottageView quotes the catalog and today's civil day at UTC+8 for both members.
func CottageView(at int64) Cottage {
	return Cottage{Today: time.Unix(at, 0).UTC().Add(8 * time.Hour).Format(time.DateOnly),
		Catalog: []Decoration{{"Lantern", 3}, {"Flowers", 4}, {"Pond", 6}}}
}

// ChangeCottage runs only inside a verified pair's shared points transaction.
func (b *HabitBook) ChangeCottage(uid string, at int64, in *HabitChange) error {
	op := in.Cottage
	if op == nil || in.Coupon != nil || in.Amount != 0 || in.Date != "" {
		return Bad
	}
	room := &b.Cottage
	if in.Revision != b.Revision ||
		slices.ContainsFunc(room.Purchases, func(r DecorationReceipt) bool { return r.ID == in.ID }) ||
		slices.ContainsFunc(room.Care, func(r CottageCare) bool { return r.ID == in.ID }) {
		return Conflict
	}
	view := CottageView(at)
	switch op.Kind {
	case CottageBuy:
		i := slices.IndexFunc(view.Catalog, func(d Decoration) bool { return d.Item == op.Item })
		if i < 0 || op.Day != "" {
			return Bad
		}
		offer := view.Catalog[i]
		if op.Price != offer.Price || op.Pool != b.Pool || b.Pool < offer.Price ||
			slices.ContainsFunc(room.Purchases, func(r DecorationReceipt) bool { return r.Item == offer.Item }) {
			return Conflict
		}
		room.Purchases = append(room.Purchases, DecorationReceipt{ID: in.ID, Actor: uid, Item: offer.Item, Price: offer.Price, At: at})
	case CottageFeed, CottageWater:
		if op.Item != "" || op.Price != 0 || op.Pool != 0 {
			return Bad
		}
		if op.Day != view.Today {
			return Conflict
		}
		i := slices.IndexFunc(room.Care, func(c CottageCare) bool { return c.Actor == uid && c.Kind == op.Kind })
		if i < 0 {
			i = len(room.Care)
			room.Care = append(room.Care, CottageCare{Actor: uid, Kind: op.Kind})
		}
		c := &room.Care[i]
		if c.Day >= op.Day {
			return Conflict
		}
		c.Day, c.ID, c.Count = op.Day, in.ID, c.Count+1
	default:
		return Bad
	}
	return nil
}
