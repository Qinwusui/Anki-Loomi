package sqlite

import (
	"com.anki.loomi/server/internal/crypto"
	"com.anki.loomi/server/internal/store"
	"context"
	"database/sql"
	"errors"
)

// Seed never replaces credentials or promotes an existing regular user.
func (d *DB) Seed(ctx context.Context, email, password string) error {
	if email == "" {
		return nil
	}
	user, _, e := d.Credentials(ctx, email)
	if e == nil {
		if user.Role != "admin" {
			return store.Conflict
		}
		return nil
	}
	if !errors.Is(e, store.Unauthorized) {
		return e
	}
	hash, e := crypto.Password(ctx, password)
	if e != nil {
		return e
	}
	_, e = d.db.ExecContext(ctx, "INSERT INTO users(id,email,password_hash,nickname,role,created_at) VALUES(?,?,?,'Loomi','admin',?)", id(), email, hash, d.now().Unix())
	return e
}
func (d *DB) Credentials(ctx context.Context, email string) (store.User, string, error) {
	var u store.User
	var hash string
	e := d.db.QueryRowContext(ctx, "SELECT id,email,nickname,coalesce(avatar_url,''),role,gender,password_hash FROM users WHERE email=?", email).Scan(&u.ID, &u.Email, &u.Nickname, &u.AvatarURL, &u.Role, &u.Gender, &hash)
	if errors.Is(e, sql.ErrNoRows) {
		e = store.Unauthorized
	}
	return u, hash, e
}
func (d *DB) SaveCode(ctx context.Context, email, purpose, hash string) error {
	return d.tx(ctx, func(t *sql.Tx) error {
		now := d.now().Unix()
		if e := exec(ctx, t, "DELETE FROM email_codes WHERE expires_at<=? OR (email=? AND purpose=?)", now, email, purpose); e != nil {
			return e
		}
		return exec(ctx, t, "INSERT INTO email_codes VALUES(?,?,?,?,?,NULL)", id(), email, purpose, hash, now+600)
	})
}

// Redeem consumes the latest code in the same transaction as the account change.
func (d *DB) Redeem(ctx context.Context, email, purpose, code, hash, nickname string, gender store.Gender) (string, error) {
	if purpose == "register" && !gender.Valid() {
		return "", store.Bad
	}
	uid := id()
	err := d.tx(ctx, func(t *sql.Tx) error {
		now := d.now().Unix()
		e := change(ctx, t, "UPDATE email_codes SET used_at=? WHERE email=? AND purpose=? AND code_hash=? AND expires_at>? AND used_at IS NULL", now, email, purpose, code, now)
		if errors.Is(e, store.Missing) {
			return store.Bad
		}
		if e != nil {
			return e
		}
		if purpose == "register" {
			return exec(ctx, t, "INSERT INTO users(id,email,password_hash,nickname,created_at,gender) VALUES(?,?,?,?,?,?)", uid, email, hash, nickname, now, gender)
		}
		if purpose != "reset" {
			return store.Bad
		}
		if e = t.QueryRowContext(ctx, "UPDATE users SET password_hash=? WHERE email=? RETURNING id", hash, email).Scan(&uid); e != nil {
			return e
		}
		return exec(ctx, t, "UPDATE user_sessions SET revoked_at=? WHERE user_id=? AND revoked_at IS NULL", now, uid)
	})
	return uid, err
}

// Login checks the verified hash again to avoid racing a password reset.
func (d *DB) Login(ctx context.Context, s store.Session, verified string) (string, error) {
	var old string
	err := d.tx(ctx, func(t *sql.Tx) error {
		var ok int
		if e := t.QueryRowContext(ctx, "SELECT count(*) FROM users WHERE id=? AND password_hash=?", s.User.ID, verified).Scan(&ok); e != nil {
			return e
		}
		if ok != 1 {
			return store.Unauthorized
		}
		e := t.QueryRowContext(ctx, "UPDATE user_sessions SET revoked_at=? WHERE user_id=? AND device_id=? AND revoked_at IS NULL RETURNING id", d.now().Unix(), s.User.ID, s.DeviceID).Scan(&old)
		if e != nil && !errors.Is(e, sql.ErrNoRows) {
			return e
		}
		return exec(ctx, t, "INSERT INTO user_sessions VALUES(?,?,?,?,?,?,?,NULL,?)", s.ID, s.User.ID, s.DeviceID, s.DeviceName, s.DeviceOS, s.Hash, s.IP, d.now().Add(crypto.RefreshTTL).Unix())
	})
	return old, err
}

// Rotate commits replay revocation before reporting unauthorized.
func (d *DB) Rotate(ctx context.Context, hash, device, next string) (store.Session, error) {
	var s store.Session
	var replay bool
	err := d.tx(ctx, func(t *sql.Tx) error {
		now := d.now()
		e := t.QueryRowContext(ctx, `SELECT s.id,user_id,device_id,email,role,nickname,coalesce(avatar_url,''),gender FROM user_sessions s JOIN users u ON s.user_id=u.id WHERE refresh_token_hash=? AND revoked_at IS NULL AND expires_at>?`, hash, now.Unix()).Scan(&s.ID, &s.User.ID, &s.DeviceID, &s.Email, &s.Role, &s.Nickname, &s.AvatarURL, &s.Gender)
		if errors.Is(e, sql.ErrNoRows) {
			replay = true
			err := t.QueryRowContext(ctx, "UPDATE user_sessions SET revoked_at=? WHERE revoked_at IS NULL AND id=(SELECT session_id FROM spent_refresh WHERE hash=?) RETURNING id", now.Unix(), hash).Scan(&s.ID)
			if errors.Is(err, sql.ErrNoRows) {
				return nil
			}
			return err
		}
		if e != nil {
			return e
		}
		if device != s.DeviceID {
			return store.Unauthorized
		}
		if e = exec(ctx, t, "INSERT INTO spent_refresh VALUES(?,?)", hash, s.ID); e != nil {
			return e
		}
		return change(ctx, t, "UPDATE user_sessions SET refresh_token_hash=?,expires_at=? WHERE id=?", next, now.Add(crypto.RefreshTTL).Unix(), s.ID)
	})
	if err == nil && replay {
		err = store.Unauthorized
	}
	return s, err
}
func (d *DB) Authenticate(ctx context.Context, uid, sid, device string) (store.User, error) {
	var u store.User
	e := d.db.QueryRowContext(ctx, `SELECT u.id,email,role,nickname,coalesce(avatar_url,''),gender FROM users u JOIN user_sessions s ON u.id=s.user_id WHERE s.id=? AND user_id=? AND device_id=? AND revoked_at IS NULL AND expires_at>?`, sid, uid, device, d.now().Unix()).Scan(&u.ID, &u.Email, &u.Role, &u.Nickname, &u.AvatarURL, &u.Gender)
	if errors.Is(e, sql.ErrNoRows) {
		e = store.Unauthorized
	}
	return u, e
}
func (d *DB) UpdateProfile(ctx context.Context, uid, nickname, avatarURL string) (store.User, error) {
	var u store.User
	err := d.tx(ctx, func(t *sql.Tx) error {
		if e := change(ctx, t, "UPDATE users SET nickname=?,avatar_url=? WHERE id=?", nickname, avatarURL, uid); e != nil {
			return e
		}
		return t.QueryRowContext(ctx, "SELECT id,email,role,nickname,coalesce(avatar_url,''),gender FROM users WHERE id=?", uid).Scan(&u.ID, &u.Email, &u.Role, &u.Nickname, &u.AvatarURL, &u.Gender)
	})
	return u, err
}

// SetGender atomically accepts the first choice and permits retries of that same value.
func (d *DB) SetGender(ctx context.Context, uid string, gender store.Gender) (store.User, error) {
	var u store.User
	if !gender.Valid() {
		return u, store.Bad
	}
	err := d.tx(ctx, func(t *sql.Tx) error {
		err := t.QueryRowContext(ctx, `UPDATE users SET gender=? WHERE id=? AND (gender='' OR gender=?)
 RETURNING id,email,role,nickname,coalesce(avatar_url,''),gender`, gender, uid, gender).Scan(&u.ID, &u.Email, &u.Role, &u.Nickname, &u.AvatarURL, &u.Gender)
		if errors.Is(err, sql.ErrNoRows) {
			return store.Conflict
		}
		return err
	})
	return u, err
}

// Devices takes an empty owner only for the admin view.
func (d *DB) Devices(ctx context.Context, owner string) (store.Rows, error) {
	return list(ctx, d.db, `SELECT s.id,user_id,email,device_id,device_name,device_os,last_ip,expires_at FROM user_sessions s JOIN users u ON s.user_id=u.id WHERE revoked_at IS NULL AND expires_at>? AND (?='' OR user_id=?) ORDER BY expires_at DESC`, d.now().Unix(), owner, owner)
}
func (d *DB) Kick(ctx context.Context, owner, sid string) error {
	return d.tx(ctx, func(t *sql.Tx) error {
		return change(ctx, t, "UPDATE user_sessions SET revoked_at=? WHERE id=? AND revoked_at IS NULL AND (?='' OR user_id=?)", d.now().Unix(), sid, owner, owner)
	})
}
