package httpapi

import (
	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/mailer"
	"com.anki.loomi/server/internal/store"
	"errors"
	"github.com/gin-gonic/gin"
	"github.com/google/uuid"
	"net/mail"
	"strings"
	"time"
)

var limited = errors.New("too_many_requests")
var unavailable = errors.New("service_unavailable")
var errRegistrationClosed = errors.New("registration_disabled")

type credentials struct {
	Gender       store.Gender `json:"gender"`
	Email        string       `json:"email"`
	Password     string       `json:"password"`
	Code         string       `json:"code"`
	Purpose      string       `json:"purpose"`
	Nickname     string       `json:"nickname"`
	DeviceID     string       `json:"device_id"`
	DeviceName   string       `json:"device_name"`
	DeviceOS     string       `json:"device_os"`
	RefreshToken string       `json:"refresh_token"`
}

func (a *API) auth(c *gin.Context, action string) (any, error) {
	ctx := c.Request.Context()
	if action == "register" && a.Config.RegistrationDisabled {
		return nil, errRegistrationClosed
	}
	var in credentials
	if e := decode(c, &in); e != nil {
		return nil, e
	}
	in.Email = strings.ToLower(strings.TrimSpace(in.Email))
	if action != "refresh" {
		if m, e := mail.ParseAddress(in.Email); e != nil || m.Address != in.Email || len(in.Email) > 254 || strings.ContainsAny(in.Email, "\r\n") {
			return nil, store.Bad
		}
		if !a.Cache.Allow(action+":"+in.Email, 10, time.Minute) {
			return nil, limited
		}
	}
	if action == "login" || action == "refresh" {
		if in.DeviceID == "" || len(in.DeviceID) > 128 {
			return nil, store.Bad
		}
	}
	if action == "login" || action == "register" || action == "reset-password" {
		if len(in.Password) < 8 || len(in.Password) > 1024 {
			return nil, store.Bad
		}
	}
	digest := func(purpose, code string) string {
		return crypto.Digest(a.Config.JWT, "code:"+purpose, in.Email+"\x00"+code)
	}
	token := crypto.Opaque()
	hash := crypto.Digest(a.Config.JWT, "refresh", token)
	var s store.Session
	switch action {
	case "send-code":
		if in.Purpose != "register" && in.Purpose != "reset" {
			return nil, store.Bad
		}
		if in.Purpose == "register" && a.Config.RegistrationDisabled {
			return nil, errRegistrationClosed
		}
		if !a.Cache.Allow("mail:"+in.Email, 1, time.Minute) {
			return nil, limited
		}
		code, e := crypto.Code()
		if e != nil {
			return nil, e
		}
		if e = a.Mail.Send(ctx, in.Email, code); e != nil {
			if errors.Is(e, mailer.Unconfigured) {
				return nil, e
			}
			return nil, unavailable
		}
		return gin.H{"ok": true}, a.Auth.SaveCode(ctx, in.Email, in.Purpose, digest(in.Purpose, code))
	case "register", "reset-password":
		purpose := "register"
		if action == "reset-password" {
			purpose = "reset"
		}
		if len(in.Code) != 6 || (purpose == "register" && !in.Gender.Valid()) {
			return nil, store.Bad
		}
		ph, e := crypto.Password(ctx, in.Password)
		if e != nil {
			return nil, e
		}
		uid, e := a.Auth.Redeem(ctx, in.Email, purpose, digest(purpose, in.Code), ph, in.Nickname, in.Gender)
		if e == nil && purpose == "reset" {
			a.Hub.Kick("", uid)
		}
		return gin.H{"user_id": uid}, e
	case "login":
		u, ph, e := a.Auth.Credentials(ctx, in.Email)
		if e != nil {
			return nil, e
		}
		ok, e := crypto.Verify(ctx, in.Password, ph)
		if e != nil {
			return nil, e
		}
		if !ok {
			return nil, store.Unauthorized
		}
		s = store.Session{User: u, ID: uuid.NewString(), DeviceID: in.DeviceID, DeviceName: in.DeviceName, DeviceOS: in.DeviceOS, IP: c.RemoteIP(), Hash: hash}
		old, e := a.Auth.Login(ctx, s, ph)
		if e != nil {
			return nil, e
		}
		if old != "" {
			a.Hub.Kick(old, "")
		}
	case "refresh":
		var e error
		s, e = a.Auth.Rotate(ctx, crypto.Digest(a.Config.JWT, "refresh", in.RefreshToken), in.DeviceID, hash)
		if e != nil {
			if errors.Is(e, store.Unauthorized) && s.ID != "" && s.DeviceID == "" {
				a.Hub.Kick(s.ID, "")
			}
			return nil, e
		}
	default:
		return nil, store.Bad
	}
	now := time.Now()
	jwt, e := crypto.Access(a.Config.JWT, s.User.ID, s.ID, s.DeviceID, now)
	return gin.H{"user": s.User, "session_id": s.ID, "access_token": jwt, "refresh_token": token, "expires_at": now.Add(crypto.AccessTTL).Unix()}, e
}
func (a *API) devices(c *gin.Context) (any, error) {
	owner := user(c).ID
	if strings.HasPrefix(c.FullPath(), "/api/v1/admin/") {
		owner = ""
	}
	ctx := c.Request.Context()
	sid := c.Param("id")
	if sid == "" {
		return a.Auth.Devices(ctx, owner)
	}
	if e := a.Auth.Kick(ctx, owner, sid); e != nil {
		return nil, e
	}
	a.Hub.Kick(sid, "")
	return gin.H{"ok": true}, nil
}

// setGender uses the authenticated account only; generic profile updates never include gender.
func (a *API) setGender(c *gin.Context) (any, error) {
	var in struct {
		Gender store.Gender `json:"gender"`
	}
	if err := decode(c, &in); err != nil {
		return nil, err
	}
	return a.Profiles.SetGender(c.Request.Context(), user(c).ID, in.Gender)
}

func (a *API) profile(c *gin.Context) (any, error) {
	u := user(c)
	if c.Request.Method == "GET" {
		return u, nil
	}
	var in struct {
		Nickname  string `json:"nickname"`
		AvatarURL string `json:"avatar_url"`
	}
	if e := decode(c, &in); e != nil {
		return nil, e
	}
	name := strings.TrimSpace(in.Nickname)
	if name == "" || len([]rune(name)) > 32 {
		return nil, store.Bad
	}
	return a.Auth.UpdateProfile(c.Request.Context(), u.ID, name, strings.TrimSpace(in.AvatarURL))
}
