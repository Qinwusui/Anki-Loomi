// Package store defines transaction-scoped repositories and public projections.
package store

import (
	"com.anki.loomi/server/internal/config"
	"context"
	"errors"
)

var (
	Bad          = errors.New("invalid_request")
	Unauthorized = errors.New("unauthorized")
	Forbidden    = errors.New("forbidden")
	Missing      = errors.New("not_found")
	Conflict     = errors.New("conflict")
	Cooling      = errors.New("cooling_off")
)

// Row is restricted to columns explicitly selected by the repository.
type Row map[string]any
type Rows []Row

// Gender is empty only until a legacy or seeded account completes its profile.
type Gender string

const (
	Male   Gender = "male"
	Female Gender = "female"
)

// Valid reports whether a choice can be persisted during registration or completion.
func (g Gender) Valid() bool { return g == Male || g == Female }

type User struct {
	Gender    Gender `json:"gender"`
	ID        string `json:"id"`
	Email     string `json:"email"`
	Role      string `json:"role"`
	Nickname  string `json:"nickname"`
	AvatarURL string `json:"avatar_url"`
}

type Session struct {
	User
	ID, DeviceID, DeviceName, DeviceOS, IP, Hash string
	Expires                                      int64
}
type Auth interface {
	Credentials(context.Context, string) (User, string, error)
	SaveCode(context.Context, string, string, string) error
	Redeem(context.Context, string, string, string, string, string, Gender) (string, error)
	Login(context.Context, Session, string) (string, error)
	Rotate(context.Context, string, string, string) (Session, error)
	Authenticate(context.Context, string, string, string) (User, error)
	Devices(context.Context, string) (Rows, error)
	Kick(context.Context, string, string) error
	UpdateProfile(context.Context, string, string, string) (User, error)
}
type Settings interface {
	Load(context.Context) (config.Settings, error)
	Save(context.Context, config.Settings) error
}
type Pair struct {
	ID                string `json:"id"`
	A                 string `json:"user_a_id"`
	B                 string `json:"user_b_id"`
	Status            string `json:"status"`
	InviteCode        string `json:"invite_code"`
	LoveStartDate     string `json:"love_start_date"`
	NextMeetingDate   string `json:"next_meeting_date"`
	NextMeetingNote   string `json:"next_meeting_note"`
	SpaceCoverMediaID string `json:"space_cover_media_id"`
	SpaceBio          string `json:"space_bio"`
	PartnerID         string `json:"partner_id"`
	PartnerNickname   string `json:"partner_nickname"`
	PartnerAvatarURL  string `json:"partner_avatar_url"`
	PartnerOnline     bool   `json:"partner_online"`
	CoolingUntil      int64  `json:"cooling_until"`
	CreatedAt         int64  `json:"created_at"`
}

// Couples resolves membership inside the transaction that performs the operation.
type Couples interface {
	Pair(context.Context, string, string, string) (Pair, error)
	ChangeLocationShare(context.Context, string, LocationShare) (Pair, LocationShare, error)
	UpdateMeta(context.Context, string, string, string, string) (Pair, error)
	UpdateSpace(context.Context, string, string, string) (Pair, error)
	Within(context.Context, string, bool, func(Group) error) error
	Ping(context.Context) error
}
type Group struct {
	Drafts      DraftHistory
	Duo         DuoFocus
	Moments     Moments
	Desk        Desk
	Boards      Boards
	Memories    Memories
	Scheduled   Scheduled
	Calendar    Calendar
	Todos       Todos
	Habits      Habits
	Lines       Lines
	Quizzes     Quizzes
	Chores      Chores
	Attachments Attachments
	Pair        Pair
	Chat        Chat
	Social      Social
	Location    Location
	Finance     Finance
}
type Message struct {
	ClientMsgID              string `json:"client_msg_id"`
	MsgType                  string `json:"msg_type"`
	ContentMD                string `json:"content_md"`
	MediaID                  string `json:"media_id"`
	QuoteMsgID               string `json:"quote_msg_id"`
	QuoteQuestionID          string `json:"quote_question_id"`
	QuoteQuestionTitle       string `json:"quote_question_title"`
	QuoteQuestionAnswersJSON string `json:"quote_question_answers_json"`
	QuotePostID              string `json:"quote_post_id"`
	QuotePostAuthorID        string `json:"quote_post_author_id"`
	QuotePostTitle           string `json:"quote_post_title"`
	QuotePostExcerpt         string `json:"quote_post_excerpt"`
	QuotePostMediaID         string `json:"quote_post_media_id"`
	QuoteTxID                string `json:"quote_tx_id"`
	QuoteTxType              string `json:"quote_tx_type"`
	QuoteTxCategory          string `json:"quote_tx_category"`
	QuoteTxAmountCents       int64  `json:"quote_tx_amount_cents"`
	QuoteTxCurrency          string `json:"quote_tx_currency"`
	QuoteTxAccountName       string `json:"quote_tx_account_name"`
	QuoteTxToAccountName     string `json:"quote_tx_to_account_name"`
	QuoteTxOperatorID        string `json:"quote_tx_operator_id"`
	QuoteTxNote              string `json:"quote_tx_note"`
	QuoteTxOccurredAt        int64  `json:"quote_tx_occurred_at"`
	QuoteTxReceiptMediaID    string `json:"quote_tx_receipt_media_id"`
}

type Media struct {
	ID          string `json:"id"`
	MimeType    string `json:"mime_type"`
	SizeBytes   int64  `json:"size_bytes"`
	StoragePath string `json:"storage_path"`
	DurationSec int64  `json:"duration_sec"`
}

type Chat interface {
	History(context.Context, int64) (Rows, error)
	Send(context.Context, Message) (Row, bool, error)
	Recall(context.Context, string) error
	Read(context.Context, int64) error
	Media(context.Context, string) (Media, error)
	Attach(context.Context, Media) error
	MessageReactions(context.Context) (Rows, error)
	ToggleMessageReaction(context.Context, string, string) (Row, error)
	NudgeMessage(context.Context) (Row, error)
}
type Post struct {
	Title        string   `json:"title"`
	ContentMD    string   `json:"content_md"`
	MediaIDs     []string `json:"media_ids"`
	MediaIDsJSON string   `json:"media_ids_json"`
	LocationName string   `json:"location_name"`
	Mood         string   `json:"mood"`
	Weather      string   `json:"weather"`
	Pinned       *bool    `json:"pinned"`
}

type Album struct {
	Name         string `json:"name"`
	Description  string `json:"description"`
	CoverMediaID string `json:"cover_media_id"`
}

type AlbumPhoto struct {
	MediaID string `json:"media_id"`
	Caption string `json:"caption"`
}

type Guestbook struct {
	Content      string `json:"content"`
	ReplyContent string `json:"reply_content"`
}

type Reaction struct {
	ParentID     string `json:"parent_id"`
	ReactionType string `json:"reaction_type"`
	Emoji        string `json:"emoji"`
	Content      string `json:"content"`
}

// Presence accepts legacy location fields for compatibility but never stores them.
type Presence struct {
	Latitude          *float64 `json:"latitude"`
	Longitude         *float64 `json:"longitude"`
	LocationAccuracy  float64  `json:"location_accuracy"`
	City              string   `json:"city"`
	FuzzyDistanceOnly bool     `json:"fuzzy_distance_only"`
	BatteryPct        int      `json:"battery_pct"`
	IsCharging        bool     `json:"is_charging"`
	DndEnabled        bool     `json:"dnd_enabled"`
	WeatherSummary    string   `json:"weather_summary"`
	TempC             float64  `json:"temp_c"`
	GeofenceLabel     string   `json:"geofence_label"`
	GoodnightAt       int64    `json:"goodnight_at"`
}

type Entry struct {
	Title        string  `json:"title"`
	EndsAt       int64   `json:"ends_at"`
	CalendarType string  `json:"calendar_type"`
	DateStr      string  `json:"date_str"`
	LunarMonth   int     `json:"lunar_month"`
	LunarDay     int     `json:"lunar_day"`
	RemindDays   []int   `json:"remind_days"`
	Content      string  `json:"content"`
	UnlockAt     int64   `json:"unlock_at"`
	Latitude     float64 `json:"latitude"`
	Longitude    float64 `json:"longitude"`
	URL          string  `json:"url"`
	QuestionID   string  `json:"question_id"`
	Done         bool    `json:"done"`
}

type Social interface {
	Posts(context.Context, *Post) (Rows, error)
	UpdatePost(context.Context, string, *Post) (Rows, error)
	DeletePost(context.Context, string) error
	Reactions(context.Context, string, *Reaction) (Rows, error)
	Albums(context.Context, *Album) (Rows, error)
	DeleteAlbum(context.Context, string) error
	AlbumPhotos(context.Context, string, *AlbumPhoto) (Rows, error)
	DeleteAlbumPhoto(context.Context, string, string) error
	Guestbook(context.Context, *Guestbook) (Rows, error)
	ReplyGuestbook(context.Context, string, string) (Rows, error)
	DeleteGuestbook(context.Context, string) error
	Presence(context.Context, *Presence) (Row, error)
	OwnPresence(context.Context) (Row, error)
	Entries(context.Context, string, *Entry) (Rows, error)
	UpdateWish(context.Context, string, bool) (Rows, error)
	DeleteWish(context.Context, string) (Rows, error)
	UpdateAnniversary(context.Context, string, *Entry) (Rows, error)
	DeleteAnniversary(context.Context, string) (Rows, error)
	DeleteFootprint(context.Context, string) (Rows, error)
}
type Account struct {
	Name         string `json:"name"`
	PoolType     string `json:"pool_type"`
	OwnerUserID  string `json:"owner_user_id"`
	Currency     string `json:"currency"`
	BalanceCents int64  `json:"balance_cents"`
}

type Transaction struct {
	AccountID      string `json:"account_id"`
	ToAccountID    string `json:"to_account_id"`
	TxType         string `json:"tx_type"`
	AmountCents    int64  `json:"amount_cents"`
	Category       string `json:"category"`
	Note           string `json:"note"`
	ReceiptMediaID string `json:"receipt_media_id"`
	OccurredAt     int64  `json:"occurred_at"`
}

type Finance interface {
	Places(context.Context, *PlaceChange) (PlaceBook, bool, error)
	Jars(context.Context, *JarPatch) (JarBook, bool, error)
	Assets(context.Context, *AssetChange) (AssetBooks, bool, error)
	Accounts(context.Context, *Account) (Rows, error)
	UpdateAccount(context.Context, string, string) (Rows, error)
	DeleteAccount(context.Context, string) error
	Transactions(context.Context, *Transaction) (Rows, error)
	DeleteTransaction(context.Context, string) error
	Summary(context.Context) (Rows, error)
}
