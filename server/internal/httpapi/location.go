package httpapi

import (
	"context"
	"errors"
	"net/http"

	"com.anki.loomi/server/internal/geocode"
	"com.anki.loomi/server/internal/store"
	"github.com/gin-gonic/gin"
)

// locationShare serves the authenticated member's consent, independently of the partner's choice.
func (a *API) locationShare(c *gin.Context) (any, error) {
	ctx, uid := c.Request.Context(), user(c).ID
	if c.Request.Method == http.MethodGet {
		var state store.LocationShare
		err := a.Pairs.Within(ctx, uid, false, func(g store.Group) error {
			var err error
			state, err = g.Location.LocationShare(ctx)
			return err
		})
		return state, err
	}
	var in store.LocationShare
	if err := decode(c, &in); err != nil {
		return nil, err
	}
	pair, state, err := a.Pairs.ChangeLocationShare(ctx, uid, in)
	if err == nil {
		// Presence is materialized from the committed row at socket delivery.
		a.Hub.Publish(pair, uid, "presence.location", nil)
	}
	return state, err
}

// locationFix never holds a database transaction while waiting on an external provider.
func (a *API) locationFix(c *gin.Context) (any, error) {
	ctx, uid := c.Request.Context(), user(c).ID
	var in store.LocationFix
	if err := decode(c, &in); err != nil {
		return nil, err
	}
	var city string
	if a.Geo != nil {
		authorize := func(ctx context.Context) error {
			return a.Pairs.Within(ctx, uid, true, func(g store.Group) error {
				return g.Location.CheckFix(ctx, in)
			})
		}
		if err := authorize(ctx); err != nil {
			return nil, err
		}
		settings, err := a.Settings.Load(ctx)
		if err != nil {
			return nil, err
		}
		city, err = a.Geo.City(ctx, settings, *in.Latitude, *in.Longitude, authorize)
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
		if err != nil {
			if !errors.Is(err, geocode.ErrUnavailable) {
				return nil, err
			}
			// A provider outage must not revive a stale city or prevent an authorized precise update.
			city = ""
		}
	}
	var pair store.Pair
	var result store.Row
	err := a.Pairs.Within(ctx, uid, true, func(g store.Group) error {
		pair = g.Pair
		var err error
		result, err = g.Location.SaveFix(ctx, in, city)
		return err
	})
	if err == nil {
		a.Hub.Publish(pair, uid, "presence.location", nil)
	}
	return result, err
}
