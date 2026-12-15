// Package mailer sends verification messages over authenticated TLS.
package mailer

import (
	"com.anki.loomi/server/internal/store"
	"context"
	"crypto/tls"
	"errors"
	"io"
	"net"
	"net/smtp"
	"strconv"
	"time"
)

var Unconfigured = errors.New("smtp_unconfigured")

type Sender struct{ Settings store.Settings }

// Send reloads encrypted configuration per delivery and interrupts network I/O on cancellation.
func (s Sender) Send(ctx context.Context, to, code string) error {
	cfg, e := s.Settings.Load(ctx)
	if e != nil {
		return e
	}
	if cfg.SMTPHost == "" || cfg.From == "" {
		return Unconfigured
	}
	ctx, cancel := context.WithTimeout(ctx, 12*time.Second)
	defer cancel()
	conn, e := new(net.Dialer).DialContext(ctx, "tcp", net.JoinHostPort(cfg.SMTPHost, strconv.Itoa(cfg.SMTPPort)))
	if e != nil {
		return e
	}
	defer conn.Close()
	stop := context.AfterFunc(ctx, func() { conn.Close() })
	defer stop()
	tc := &tls.Config{ServerName: cfg.SMTPHost, MinVersion: tls.VersionTLS12}
	var wire net.Conn = conn
	if cfg.SMTPPort == 465 {
		wire = tls.Client(conn, tc)
	}
	c, e := smtp.NewClient(wire, cfg.SMTPHost)
	if e != nil {
		return e
	}
	defer c.Close()
	if cfg.SMTPPort != 465 {
		if e = c.StartTLS(tc); e != nil {
			return e
		}
	}
	if cfg.SMTPUser != "" {
		if e = c.Auth(smtp.PlainAuth("", cfg.SMTPUser, cfg.SMTPPassword, cfg.SMTPHost)); e != nil {
			return e
		}
	}
	if e = c.Mail(cfg.From); e != nil {
		return e
	}
	if e = c.Rcpt(to); e != nil {
		return e
	}
	w, e := c.Data()
	if e != nil {
		return e
	}
	if _, e = io.WriteString(w, "From: "+cfg.From+"\r\nTo: "+to+"\r\nSubject: Loomi verification\r\n\r\n"+code+" (10 minutes)\r\n"); e != nil {
		return e
	}
	if e = w.Close(); e != nil {
		return e
	}
	return c.Quit()
}
