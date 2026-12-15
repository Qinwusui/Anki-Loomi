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
	return Forecast{*data.Current.Temp, wmoText(data.Current.Code)}, nil
}

// wmoText maps WMO weather interpretation codes to compact Chinese summaries.
func wmoText(code int) string {
	switch code {
	case 0:
		return "晴"
	case 1:
		return "大部晴朗"
	case 2:
		return "多云"
	case 3:
		return "阴"
	case 45, 48:
		return "雾"
	case 51, 53, 55:
		return "毛毛雨"
	case 56, 57:
		return "冻毛毛雨"
	case 61:
		return "小雨"
	case 63:
		return "中雨"
	case 65:
		return "大雨"
	case 66, 67:
		return "冻雨"
	case 71:
		return "小雪"
	case 73:
		return "中雪"
	case 75:
		return "大雪"
	case 77:
		return "米雪"
	case 80:
		return "阵雨"
	case 81:
		return "强阵雨"
	case 82:
		return "暴雨"
	case 85:
		return "阵雪"
	case 86:
		return "强阵雪"
	case 95:
		return "雷阵雨"
	case 96, 99:
		return "雷暴伴冰雹"
	default:
		return "未知天气"
	}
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
