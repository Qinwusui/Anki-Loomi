package store

import "context"

// LocationMode is the maximum detail authorized by this account for the current pair.
type LocationMode string

const (
	LocationOff     LocationMode = "off"
	LocationCity    LocationMode = "city"
	LocationPrecise LocationMode = "precise"
)

// LocationShare binds explicit consent and its monotonic revision to one pair.
type LocationShare struct {
	CoupleID string       `json:"couple_id"`
	Mode     LocationMode `json:"mode"`
	Revision int64        `json:"revision"`
}

// LocationFix carries a device sample in Unix seconds. City names are resolved server-side.
type LocationFix struct {
	CoupleID  string   `json:"couple_id"`
	Revision  int64    `json:"revision"`
	Latitude  *float64 `json:"latitude"`
	Longitude *float64 `json:"longitude"`
	Accuracy  float64  `json:"location_accuracy"`
	SampledAt int64    `json:"sampled_at"`
	Geofence  string   `json:"geofence_label"`
	Weather   string   `json:"weather_summary"`
	TempC     float64  `json:"temp_c"`
}

// Location validates a sample before geocoding and checks it again in the write transaction.
type Location interface {
	Meeting(context.Context, MeetingRequest) (MeetingState, error)
	LocationShare(context.Context) (LocationShare, error)
	CheckFix(context.Context, LocationFix) error
	SaveFix(context.Context, LocationFix, string) (Row, error)
}

// ClientPresence limits legacy clients to fields they can safely retain without an expiry timer.
func ClientPresence(row Row, locationV2 bool) Row {
	if locationV2 {
		return row
	}
	return Row{
		"user_id": row["user_id"], "couple_id": row["couple_id"], "updated_at": row["updated_at"],
		"battery_pct": row["battery_pct"], "is_charging": row["is_charging"], "dnd_enabled": row["dnd_enabled"],
		"goodnight_at": row["goodnight_at"], "fuzzy_distance_only": true,
	}
}
