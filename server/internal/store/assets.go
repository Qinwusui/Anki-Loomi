package store

// AssetEntry records external investments. Amount and fee are total cents and units are ten-thousandths.
type AssetEntry struct {
	ID         string `json:"id"`
	Action     string `json:"action"`
	Kind       string `json:"kind,omitempty"`
	Instrument string `json:"instrument,omitempty"`
	Name       string `json:"name,omitempty"`
	Units      int64  `json:"units,omitempty"`
	Amount     int64  `json:"amount,omitempty"`
	Fee        int64  `json:"fee,omitempty"`
	Date       string `json:"date,omitempty"`
}

// AssetChange appends one operation or a reviewed migration at a specific account revision.
type AssetChange struct {
	Couple   string       `json:"couple"`
	Account  string       `json:"account"`
	Revision int          `json:"revision"`
	Entries  []AssetEntry `json:"entries"`
}

// AssetBooks returns only the active couple's histories, keyed by the existing account ID.
type AssetBooks struct {
	Couple string                  `json:"couple"`
	Books  map[string][]AssetEntry `json:"books"`
}
