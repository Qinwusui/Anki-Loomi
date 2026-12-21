package sqlite

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"slices"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"

	"com.anki.loomi/server/internal/store"
	"github.com/google/uuid"
)

type security struct{ instrument, name string }
type assetPosition struct {
	units int64
	date  string
}

// validateAssets checks the whole ordered history before any entry is inserted.
func validateAssets(entries []store.AssetEntry) (map[security]assetPosition, error) {
	positions := make(map[security]assetPosition)
	seen := make(map[string]bool, len(entries))
	for _, v := range entries {
		parsed, err := uuid.Parse(v.ID)
		if err != nil || parsed.String() != v.ID || seen[v.ID] || v.Amount < 0 || v.Fee < 0 || v.Units < 0 {
			return nil, store.Bad
		}
		seen[v.ID] = true
		if v.Action == "Classify" {
			switch v.Kind {
			case "Cash", "Bank", "Payment", "Credit", "Debt", "Other":
			default:
				return nil, store.Bad
			}
			if v.Instrument != "" || v.Name != "" || v.Amount != 0 || v.Fee != 0 || v.Units != 0 || v.Date != "" {
				return nil, store.Bad
			}
			continue
		}
		if v.Kind != "" || (v.Instrument != "Stock" && v.Instrument != "Fund") || v.Name == "" || strings.TrimSpace(v.Name) != v.Name || utf8.RuneCountInString(v.Name) > 64 || strings.IndexFunc(v.Name, unicode.IsControl) >= 0 {
			return nil, store.Bad
		}
		key := security{v.Instrument, v.Name}
		p := positions[key]
		date, err := time.Parse(time.DateOnly, v.Date)
		if err != nil || date.Year() < 1970 || v.Date < p.date {
			return nil, store.Bad
		}
		p.date = v.Date
		switch v.Action {
		case "Buy":
			if v.Amount == 0 || v.Units == 0 || v.Units > math.MaxInt64-p.units {
				return nil, store.Bad
			}
			p.units += v.Units
		case "Sell":
			if v.Amount == 0 || v.Units == 0 || v.Units > p.units {
				return nil, store.Bad
			}
			p.units -= v.Units
		case "Dividend":
			if v.Amount == 0 || v.Units != 0 || v.Fee != 0 || p.units == 0 {
				return nil, store.Bad
			}
		case "Value":
			if v.Units != 0 || v.Fee != 0 || p.units == 0 {
				return nil, store.Bad
			}
		default:
			return nil, store.Bad
		}
		positions[key] = p
	}
	return positions, nil
}

// readAssets joins the authoritative account instead of trusting a caller supplied relationship.
func (s *scope) readAssets(ctx context.Context, aid string) (books store.AssetBooks, readErr error) {
	result := store.AssetBooks{Couple: s.cid, Books: make(map[string][]store.AssetEntry)}
	rows, err := s.t.QueryContext(ctx, `SELECT a.account,a.entry FROM finance_assets a
 JOIN finance_accounts f ON f.id=a.account WHERE f.couple_id=? AND (?='' OR a.account=?)
 ORDER BY a.account,a.revision`, s.cid, aid, aid)
	if err != nil {
		return result, fmt.Errorf("query assets: %w", err)
	}
	defer func() { readErr = errors.Join(readErr, rows.Close()) }()
	for rows.Next() {
		var account, raw string
		var entry store.AssetEntry
		if err = rows.Scan(&account, &raw); err != nil {
			return result, fmt.Errorf("read asset: %w", err)
		}
		if err = json.Unmarshal([]byte(raw), &entry); err != nil {
			return result, fmt.Errorf("decode asset: %w", err)
		}
		result.Books[account] = append(result.Books[account], entry)
	}
	return result, rows.Err()
}

// Assets runs within the existing immediate transaction. The revision and IDs make retries idempotent.
func (s *scope) Assets(ctx context.Context, in *store.AssetChange) (store.AssetBooks, bool, error) {
	result, err := s.readAssets(ctx, "")
	if err != nil || in == nil {
		return result, false, err
	}
	if !s.write {
		return store.AssetBooks{}, false, store.Forbidden
	}
	if s.cid != in.Couple {
		return store.AssetBooks{}, false, store.Conflict
	}
	if _, _, err = s.writable(ctx, in.Account); err != nil {
		return store.AssetBooks{}, false, err
	}
	current := result.Books[in.Account]
	start := in.Revision
	if len(in.Entries) == 0 || start < 0 {
		return store.AssetBooks{}, false, store.Bad
	}
	if start != len(current) {
		if start < len(current) && len(in.Entries) <= len(current)-start && slices.Equal(current[start:start+len(in.Entries)], in.Entries) {
			return result, false, nil
		}
		return store.AssetBooks{}, false, store.Conflict
	}
	next := append(current, in.Entries...)
	if _, err = validateAssets(next); err != nil {
		return store.AssetBooks{}, false, err
	}
	for i, entry := range in.Entries {
		raw, e := json.Marshal(entry)
		if e != nil {
			return store.AssetBooks{}, false, fmt.Errorf("encode asset: %w", e)
		}
		if e = exec(ctx, s.t, "INSERT INTO finance_assets(account,revision,entry) VALUES(?,?,?)", in.Account, start+i+1, string(raw)); e != nil {
			return store.AssetBooks{}, false, fmt.Errorf("save asset: %w", e)
		}
	}
	result.Books[in.Account] = next
	return result, true, nil
}
