package geocode

import (
	"com.anki.loomi/server/internal/config"
	"context"
	"io"
	"net/http"
	"strings"
	"testing"
)

type roundTrip func(*http.Request) (*http.Response, error)

func (f roundTrip) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func jsonResponse(body string) *http.Response {
	return &http.Response{StatusCode: http.StatusOK, Body: io.NopCloser(strings.NewReader(body)), Header: make(http.Header)}
}

func TestNominatimResolvesAndCachesCity(t *testing.T) {
	calls := 0
	service := New()
	service.client = &http.Client{Transport: roundTrip(func(r *http.Request) (*http.Response, error) {
		calls++
		if r.URL.Host != "nominatim.openstreetmap.org" || r.URL.Query().Get("accept-language") != "zh-CN" {
			t.Fatalf("unexpected request: %s headers=%v", r.URL, r.Header)
		}
		return jsonResponse(`{"address":{"city":"杭州市","town":"西湖区"}}`), nil
	})}
	settings := config.Settings{Weather: "open-meteo"}
	city, e := service.City(context.Background(), settings, 30.25, 120.16)
	if e != nil || city != "杭州" {
		t.Fatalf("city=%q error=%v", city, e)
	}
	if _, e = service.City(context.Background(), settings, 30.2501, 120.1601); e != nil {
		t.Fatal(e)
	}
	if calls != 1 {
		t.Fatalf("expected one external lookup, got %d", calls)
	}
}

func TestQWeatherResolvesShortCity(t *testing.T) {
	service := New()
	service.client = &http.Client{Transport: roundTrip(func(r *http.Request) (*http.Response, error) {
		if r.URL.Host != "abc.qweatherapi.com" || r.URL.Path != "/geo/v2/city/lookup" {
			t.Fatalf("unexpected endpoint: %s", r.URL)
		}
		if r.URL.Query().Get("location") != "121.47,31.23" || r.Header.Get("X-QW-Api-Key") != "secret" {
			t.Fatalf("unexpected query/header: %s %v", r.URL.RawQuery, r.Header)
		}
		return jsonResponse(`{"code":"200","location":[{"name":"上海市"}]}`), nil
	})}
	settings := config.Settings{Weather: "qweather", WeatherHost: "abc.qweatherapi.com", WeatherKey: "secret"}
	city, e := service.City(context.Background(), settings, 31.23, 121.47)
	if e != nil || city != "上海" {
		t.Fatalf("city=%q error=%v", city, e)
	}
}

func TestEmptyAddressIsUnavailable(t *testing.T) {
	service := New()
	service.client = &http.Client{Transport: roundTrip(func(*http.Request) (*http.Response, error) {
		return jsonResponse(`{"address":{}}`), nil
	})}
	if _, e := service.City(context.Background(), config.Settings{Weather: "open-meteo"}, 1, 2); e != ErrUnavailable {
		t.Fatalf("expected ErrUnavailable, got %v", e)
	}
}
