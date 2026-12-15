// Package weather adapts both providers to one current conditions response.
package weather

import (
	"com.anki.loomi/server/internal/config"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strconv"
	"time"
)

type Forecast struct {
	Temp    float64 `json:"temp_c"`
	Summary string  `json:"weather_summary"`
}
type Provider interface {
	Current(context.Context, float64, float64) (Forecast, error)
}
type OpenMeteo struct{}
type QWeather struct{ Host, Key string }

func New(s config.Settings) Provider {
	if s.Weather == "qweather" {
		return QWeather{s.WeatherHost, s.WeatherKey}
	}
	return OpenMeteo{}
}

var unavailable = errors.New("weather unavailable")

func get(ctx context.Context, url, key string, out any) error {
	r, e := http.NewRequestWithContext(ctx, "GET", url, nil)
	if e != nil {
		return e
	}
	if key != "" {
		r.Header.Set("X-QW-Api-Key", key)
	}
	client := http.Client{Timeout: 6 * time.Second, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	resp, e := client.Do(r)
	if e != nil {
		return e
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		return unavailable
	}
	return json.NewDecoder(io.LimitReader(resp.Body, 65536)).Decode(out)
}
func (OpenMeteo) Current(ctx context.Context, lat, lon float64) (Forecast, error) {
	var data struct {
		Current struct {
			Temp *float64 `json:"temperature_2m"`
			Code int      `json:"weather_code"`
		} `json:"current"`
	}
	e := get(ctx, fmt.Sprintf("https://api.open-meteo.com/v1/forecast?latitude=%.4f&longitude=%.4f&current=temperature_2m,weather_code", lat, lon), "", &data)
	if e != nil {
		return Forecast{}, e
	}
	if data.Current.Temp == nil {
		return Forecast{}, unavailable
	}
	return Forecast{*data.Current.Temp, "WMO " + strconv.Itoa(data.Current.Code)}, nil
}
func (q QWeather) Current(ctx context.Context, lat, lon float64) (Forecast, error) {
	var data struct {
		Code string
		Now  struct{ Temp, Text string }
	}
	e := get(ctx, fmt.Sprintf("https://%s/v7/weather/now?location=%.2f,%.2f", q.Host, lon, lat), q.Key, &data)
	if e != nil {
		return Forecast{}, e
	}
	if data.Code != "200" {
		return Forecast{}, unavailable
	}
	t, e := strconv.ParseFloat(data.Now.Temp, 64)
	return Forecast{t, data.Now.Text}, e
}
