package store

import (
	"errors"
	"testing"
)

// TestLineResult covers edges, both diagonals, overlines and wins on the last cell.
func TestLineResult(t *testing.T) {
	for _, tc := range []struct {
		kind  LineKind
		cells []int
		want  LinePhase
	}{
		{"Three", []int{0, 3, 1, 4, 2}, "FirstWon"},
		{"Three", []int{0, 2, 1, 5, 3, 8}, "SecondWon"},
		{"Three", []int{0, 1, 2, 3, 4, 6, 5, 8, 7}, "Draw"},
		{"Three", []int{0, 1, 2, 3, 4, 5, 7, 6, 8}, "FirstWon"},
		{"Five", []int{12, 0, 13, 1, 14, 2, 15, 3, 16}, "Playing"},
		{"Five", []int{0, 15, 1, 16, 2, 17, 4, 18, 5, 20, 3}, "FirstWon"},
		{"Five", []int{0, 14, 1, 29, 2, 44, 3, 59, 5, 74}, "SecondWon"},
		{"Five", []int{224, 0, 208, 1, 192, 2, 176, 3, 160}, "FirstWon"},
		{"Five", []int{14, 0, 28, 1, 42, 2, 56, 3, 70}, "FirstWon"},
	} {
		got, e := LineResult(tc.kind, tc.cells)
		if e != nil || got != tc.want {
			t.Fatalf("moves %v = %v, %v", tc.cells, got, e)
		}
	}
	for _, cells := range [][]int{{0, 0}, {9}, {-1}, {0, 1, 3, 4, 6, 5}} {
		if _, e := LineResult("Three", cells); !errors.Is(e, Bad) {
			t.Fatal("invalid game accepted")
		}
	}
	// Alternating columns, changing parity every two rows.
	cells := make([]int, 225)
	first, second := 0, 1
	for i := range cells {
		if (i/15+2*(i%15))%4 < 2 {
			cells[first] = i
			first += 2
		} else {
			cells[second] = i
			second += 2
		}
	}
	if phase, e := LineResult("Five", cells); e != nil || phase != "Draw" {
		t.Fatal(phase, e)
	}
}
