package store

// PlaceChange applies a single reviewed label, with an empty label requesting removal.
type PlaceChange struct {
	Couple      string `json:"couple"`
	Transaction string `json:"transaction"`
	Revision    int64  `json:"revision"`
	Label       string `json:"label"`
}

// PlaceBook is read only by members of the current pair.
type PlaceBook struct {
	Couple string        `json:"couple"`
	Items  []PlaceChange `json:"items"`
}
