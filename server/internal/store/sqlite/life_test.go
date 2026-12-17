package sqlite

import (
	"context"
	"errors"
	"strings"
	"testing"
	"time"

	"com.anki.loomi/server/internal/life"
	"com.anki.loomi/server/internal/store"
)

// lifeProvider stands in for Gemini at the only outbound boundary.
type lifeProvider struct {
	calls  int
	fail   bool
	during func()
	seen   string
}

func (m *lifeProvider) Generate(ctx context.Context, f life.Feature, p string, images []string) (life.Output, error) {
	m.calls++
	m.seen = p
	if m.during != nil {
		cb := m.during
		m.during = nil
		cb()
	}
	if m.fail {
		return life.Output{}, errors.New("upstream unavailable")
	}
	out := life.Output{Title: "约定", Body: "建议草稿", InputTokens: 15, OutputTokens: 23, Items: []life.Item{{Title: "餐饮", Cents: 12341, Kind: "expense", Date: "2026-12-20", Currency: "CNY"}}}
	if f == life.Daily {
		out.Items = make([]life.Item, 30)
		for i := range out.Items {
			out.Items[i].Title = "今日问题"
		}
	}
	return out, ctx.Err()
}

// sessions obtains a fresh authorization for every attempted generation.
func sessions(t *testing.T, d *DB, m *lifeProvider) func(string, life.Request) life.State {
	return func(uid string, q life.Request) life.State {
		t.Helper()
		run := func() life.State { s, e := d.Life(t.Context(), uid, "paid", q, m, nil); must(t, e); return s }
		if q.Action != "generate" {
			return run()
		}
		q.Action = "preview"
		p := run()
		if p.Token == "" {
			t.Fatalf("missing preview: %s", p.Message)
		}
		q.Token = p.Token
		q.Action = "confirm"
		return run()
	}
}

func TestLifeApprovalAndLimits(t *testing.T) {
	d, _ := book(t)
	m := &lifeProvider{}
	run := sessions(t, d, m)
	q := life.Request{Action: "generate", Feature: life.Review, Period: "week"}
	s := run("a", q)
	if len(s.Drafts) != 1 || m.calls != 1 || strings.Contains(m.seen, "secret-note") {
		t.Fatal("review input or output")
	}
	q.Action = "preview"
	if run("b", q).Token == "" || len(run("b", life.Request{}).Drafts) != 0 {
		t.Fatal("repeat preview or draft visibility")
	}
	run("a", life.Request{Action: "share", ID: s.Drafts[0].ID})
	if len(run("b", life.Request{}).Drafts) != 1 {
		t.Fatal("not shared")
	}
	run("a", life.Request{Action: "delete", ID: s.Drafts[0].ID})
	if run("a", q).Token == "" {
		t.Fatal("deleting blocked preview")
	}
	settings, e := d.LifeSettings(t.Context(), "paid", nil)
	must(t, e)
	if settings.Features[0].Used != 1 || settings.Features[0].InputTokens != 15 {
		t.Fatal("usage missing")
	}
	d.now = func() time.Time { return time.Date(2026, 12, 20, 16, 0, 0, 0, time.UTC) }
	if run("a", q).Token == "" {
		t.Fatal("Monday reset")
	}
}

// Chat material needs no consent, but recall invalidates an outstanding preview.
func TestLifeChatRevocationAndDrafts(t *testing.T) {
	d, _ := book(t)
	m := &lifeProvider{}
	run := sessions(t, d, m)
	ctx := t.Context()
	p, e := d.Pair(ctx, "a", "get", "")
	must(t, e)
	_, e = d.db.ExecContext(ctx, "INSERT INTO messages(id,couple_id,sender_id,client_msg_id,seq,msg_type,content_md,created_at) VALUES('m',?,'b','m',1,'text','hello',?)", p.ID, d.now().Unix())
	must(t, e)
	q := life.Request{Action: "preview", Feature: life.Chat, IDs: []string{"m"}}
	preview := run("a", q)
	if preview.Token == "" || !strings.Contains(preview.Preview, "hello") {
		t.Fatal("missing preview")
	}
	_, e = d.db.ExecContext(ctx, "UPDATE messages SET recalled_at=1 WHERE id='m'")
	must(t, e)
	q.Token = preview.Token
	q.Action = "confirm"
	if run("a", q).Message == "" || m.calls != 0 {
		t.Fatal("revoked access")
	}
	daily := run("a", life.Request{Action: "generate", Feature: life.Daily})
	if len(daily.Drafts) != 1 || len(daily.Drafts[0].Items) != 1 {
		t.Fatal("future prompts disclosed")
	}
	then := d.now().Add(24 * time.Hour)
	d.now = func() time.Time { return then }
	if len(run("a", life.Request{}).Drafts[0].Items) != 2 {
		t.Fatal("daily unlock")
	}
	_, e = d.db.ExecContext(ctx, "UPDATE couples SET status='archived' WHERE id=?", p.ID)
	must(t, e)
	var n int
	must(t, d.db.QueryRowContext(ctx, "SELECT count(*) FROM life_drafts").Scan(&n))
	if n != 0 {
		t.Fatal("archive retained drafts")
	}
}

// Receipt confirmation writes all rows or none, including repeated taps.
func TestLifeAtomicEntries(t *testing.T) {
	d, _ := book(t)
	m := &lifeProvider{}
	run := sessions(t, d, m)
	s := run("a", life.Request{Action: "generate", Feature: life.Receipt, Text: "午饭123.41"})
	id := s.Drafts[0].ID
	entries := []store.Transaction{{AccountID: "a", AmountCents: 200, TxType: "expense"}, {AccountID: "b", AmountCents: 400, TxType: "expense"}}
	ctx := t.Context()
	if _, e := d.LifeEntries(ctx, "a", id, entries); e == nil {
		t.Fatal("other personal account writable")
	}
	entries[1].AccountID = "both"
	for range 2 {
		_, e := d.LifeEntries(ctx, "a", id, entries)
		must(t, e)
	}
	var total int
	must(t, d.db.QueryRowContext(ctx, "SELECT count(*) FROM finance_transactions").Scan(&total))
	if total != 5 || !run("a", life.Request{}).Drafts[0].Posted {
		t.Fatal("partial or duplicate posting")
	}
}

// The second phone cannot spend a second shared slot while the first call is still pending.
func TestLifeReservationAndPolicy(t *testing.T) {
	d, _ := book(t)
	m := &lifeProvider{}
	run := sessions(t, d, m)
	ctx := t.Context()
	q := life.Request{Action: "preview", Feature: life.Date, Text: "公园"}
	token := run("a", q).Token
	other := run("b", q).Token
	q.Action = "confirm"
	q.Token = token
	q.Text = "changed"
	if run("a", q).Message == "" || m.calls != 0 {
		t.Fatal("tampered authorization")
	}
	q.Text = "公园"
	if run("b", q).Message == "" || m.calls != 0 {
		t.Fatal("token crossed accounts")
	}
	m.during = func() {
		otherQ := q
		otherQ.Token = other
		if run("b", otherQ).Message == "" {
			t.Fatal("second call accepted")
		}
	}
	if len(run("a", q).Drafts) != 1 || m.calls != 1 {
		t.Fatal("reservation")
	}
	if run("a", q).Message == "" || m.calls != 1 {
		t.Fatal("replay")
	}
	q.Action = "preview"
	q.Token = ""
	_, e := d.LifeSettings(ctx, "paid", &life.Policy{Feature: life.Date, Enabled: true})
	must(t, e)
	if run("b", q).Token == "" {
		t.Fatal("repeat blocked")
	}
	_, e = d.db.ExecContext(ctx, "INSERT INTO finance_ai_test VALUES('b')")
	must(t, e)
	q.Action = "generate"
	for range 3 {
		x := run("b", q)
		if !x.Testing || !x.Features[2].Enabled {
			t.Fatal("testing restriction")
		}
	}
	_, e = d.db.ExecContext(ctx, "DELETE FROM finance_ai_test")
	must(t, e)
	q.Action = "preview"
	if s := run("b", q); s.Token == "" || len(s.Drafts) != 0 {
		t.Fatal("testing leaked")
	}
	_, e = d.LifeSettings(ctx, "paid", &life.Policy{Feature: life.Date, Enabled: false})
	must(t, e)
	if run("a", q).Token != "" {
		t.Fatal("disabled feature")
	}
	s, e := d.Life(ctx, "a", "changed", life.Request{}, m, nil)
	must(t, e)
	if s.Enabled {
		t.Fatal("changed key")
	}
}

func TestLifeExpiryFailureAndRevocation(t *testing.T) {
	d, _ := book(t)
	m := &lifeProvider{fail: true}
	run := sessions(t, d, m)
	q := life.Request{Action: "preview", Feature: life.Wish, Text: "看海"}
	token := run("a", q).Token
	next := d.now().Add(11 * time.Minute)
	d.now = func() time.Time { return next }
	q.Action = "confirm"
	q.Token = token
	if run("a", q).Message == "" || m.calls != 0 {
		t.Fatal("expired authorization")
	}
	q.Action = "generate"
	if s := run("a", q); len(s.Drafts) != 0 || s.Message == "" {
		t.Fatal("failed call saved a draft")
	}
	m.fail = false
	next = next.Add(time.Minute)
	m.during = func() {
		_, e := d.LifeSettings(t.Context(), "paid", &life.Policy{Feature: life.Wish, Enabled: false})
		must(t, e)
	}
	if s := run("a", q); s.Message == "" || len(s.Drafts) != 0 {
		t.Fatal("result saved after permission change")
	}
}

func TestLifeSourcesAndPhotos(t *testing.T) {
	d, _ := book(t)
	m := &lifeProvider{}
	run := sessions(t, d, m)
	ctx := t.Context()
	p, e := d.Pair(ctx, "a", "get", "")
	must(t, e)
	insert := func(query string) { t.Helper(); _, e := d.db.ExecContext(ctx, query, p.ID); must(t, e) }
	insert("INSERT INTO daily_questions VALUES('q',?,'题目',1)")
	insert("INSERT INTO daily_answers VALUES('a1',?,'q','a','甲',1)")
	q := life.Request{Feature: life.Reflect, Action: "preview", IDs: []string{"q"}}
	if run("a", q).Token != "" {
		t.Fatal("single answer leaked")
	}
	insert("INSERT INTO daily_answers VALUES('b1',?,'q','b','乙',1)")
	if !strings.Contains(run("a", q).Preview, "对方：乙") {
		t.Fatal("unlocked answer missing")
	}
	insert("INSERT INTO media_assets(id,couple_id,mime_type,storage_path) VALUES('photo',?,'image/jpeg','photo')")
	q = life.Request{Action: "preview", Feature: life.Memoir, IDs: []string{"photo"}}
	if run("a", q).Token != "" {
		t.Fatal("non-album file")
	}
	insert("INSERT INTO plaza_albums(id,couple_id,name,created_by,created_at) VALUES('album',?,'旅行','a',1)")
	insert("INSERT INTO plaza_album_photos(id,album_id,couple_id,media_id,caption,uploader_id,created_at) VALUES('ph','album',?,'photo','海边','a',1)")
	loaded := 0
	loader := func(ctx context.Context, path string) (string, error) {
		loaded++
		if path != "photo" {
			t.Fatal("unknown asset")
		}
		return "jpeg", ctx.Err()
	}
	if run("a", q).Token != "" {
		t.Fatal("unmasked remote album accepted")
	}
	q.AlbumImages = []string{"masked"}
	x, e := d.Life(ctx, "a", "paid", q, m, loader)
	must(t, e)
	if x.Token == "" || loaded != 0 || !strings.Contains(x.Preview, "海边") {
		t.Fatal("image consent")
	}
	q.Action = "confirm"
	q.Token = x.Token
	x, e = d.Life(ctx, "a", "paid", q, m, loader)
	must(t, e)
	if loaded != 0 || len(x.Drafts) != 1 || x.Drafts[0].Photos[0] != "photo" {
		t.Fatal("image missing")
	}
}

func TestLifePrivateProgress(t *testing.T) {
	d, _ := book(t)
	m := &lifeProvider{}
	run := sessions(t, d, m)
	s := run("a", life.Request{Action: "generate", Feature: life.Wish})
	key := s.Drafts[0].ID
	run("a", life.Request{Action: "save", ID: key, Note: "private", GoalCents: 8000, SavedCents: 500, MonthlyCents: 1000})
	run("a", life.Request{Action: "favorite", ID: key, Agree: true})
	owner := run("a", life.Request{Action: "share", ID: key}).Drafts[0]
	if owner.MonthlyCents != 1000 || !owner.Favorite || owner.Note != "private" {
		t.Fatal("private edits lost")
	}
	partner := run("b", life.Request{}).Drafts[0]
	if partner.Owner || partner.MonthlyCents != 0 || partner.Favorite || partner.Note != "" || partner.GoalCents != 0 {
		t.Fatal("private fields exposed")
	}
	_, e := d.Life(t.Context(), "b", "paid", life.Request{Action: "delete", ID: key}, m, nil)
	if !errors.Is(e, store.Forbidden) {
		t.Fatal("partner modified draft")
	}
	surprise := run("a", life.Request{Action: "generate", Feature: life.Surprise})
	_, e = d.Life(t.Context(), "a", "paid", life.Request{Action: "share", ID: surprise.Drafts[0].ID}, m, nil)
	if !errors.Is(e, store.Forbidden) {
		t.Fatal("secret shared")
	}
}

// TestLifeWithdrawalDuringGeneration covers the interval after preview and confirmation.
func TestLifeWithdrawalDuringGeneration(t *testing.T) {
	d, _ := book(t)
	ctx := t.Context()
	pair, err := d.Pair(ctx, "a", "get", "")
	must(t, err)
	_, err = d.db.ExecContext(ctx, "INSERT INTO messages(id,couple_id,sender_id,client_msg_id,seq,msg_type,content_md,created_at) VALUES('m',?,'b','m',1,'text','hello',?)", pair.ID, d.now().Unix())
	must(t, err)
	provider := &lifeProvider{during: func() {
		must(t, d.Within(ctx, "b", true, func(g store.Group) error { return g.Chat.Recall(ctx, "m") }))
	}}
	run := sessions(t, d, provider)
	state := run("a", life.Request{Action: "generate", Feature: life.Chat, IDs: []string{"m"}})
	var cards int
	must(t, d.db.QueryRowContext(ctx, "SELECT count(*) FROM messages WHERE bot_card IS NOT NULL").Scan(&cards))
	if cards != 0 || len(state.Drafts) != 0 || provider.calls != 1 || state.Message == "" {
		t.Fatalf("after recall: cards=%d drafts=%d calls=%d", cards, len(state.Drafts), provider.calls)
	}
}
