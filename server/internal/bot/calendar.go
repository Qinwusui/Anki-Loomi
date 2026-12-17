package bot

import "time"

// lunarYears contains calendrical facts for 2020–2100 computed from the Android
// client's cn.6tail:lunar 1.7.9. Bits 0–5 store days from January 1 to lunar new year,
// 6–9 the repeated month, 10 its length flag, 11–22 the ordinary months' 30-day flags.
// This keeps the server and client on the same calendar without an external date service.
var lunarYears = [...]int{
	0x54f118, 0x2ab02a, 0x55a81f, 0x56d095, 0x369028, 0x3b299c, 0x39282f, 0x325824, 0x32b959,
	0x65582b, 0x2ad021, 0x2b70d6, 0x5b4829, 0x7a901e, 0x5a9031, 0x592826, 0x685d9b, 0x52582d,
	0x255822, 0x15d957, 0x2d682a, 0x5b501f, 0x6d5095, 0x6c9028, 0x7529dd, 0x69282f, 0x52a824,
	0x526d59, 0x25b02c, 0x2da820, 0x3694d6, 0x764829, 0x7c921f, 0x749031, 0x693026, 0x28b59b,
	0x52b82d, 0x26b022, 0x1b2d17, 0x3aa82a, 0x3a4820, 0x3a58d4, 0x349827, 0x5559dc, 0x29582f,
	0x52d823, 0x55d159, 0x2b502c, 0x5b2821, 0x5d5116, 0x5a5029, 0x6caa1e, 0x54a831, 0x296825,
	0x2b699a, 0x55a82d, 0x2d5023, 0x2ea917, 0x6d282a, 0x6a5020, 0x7268d5, 0x64b027, 0x6671dc,
	0x2ab02f, 0x55a824, 0x569559, 0x36902c, 0x752821, 0x395117, 0x345828, 0x34ba1d, 0x255830,
	0x2ad825, 0x2ab59a, 0x5b502d, 0x3a9023, 0x5ca918, 0x5a282a, 0x54581f, 0x527894, 0x255827,
}

// NextDate returns the next valid annual date on or after local midnight.
// Repeated lunar months are skipped to match the Android reminders.
func NextDate(today time.Time, lunar bool, date string, month, day int) time.Time {
	if !lunar {
		start, err := time.ParseInLocation(time.DateOnly, date, today.Location())
		if err != nil {
			return time.Time{}
		}
		for year := max(today.Year(), start.Year()); year <= 9999; year++ {
			next := time.Date(year, start.Month(), start.Day(), 0, 0, 0, 0, today.Location())
			if !next.Before(today) && next.Day() == start.Day() {
				return next
			}
		}
		return time.Time{}
	}
	if month < 1 || month > 12 || day < 1 || day > 30 {
		return time.Time{}
	}
	for year := max(2020, today.Year()-1); year < 2020+len(lunarYears); year++ {
		bits := lunarYears[year-2020]
		if day > 29+((bits>>(month+10))&1) {
			continue
		}
		offset := bits & 63
		for m := 1; m < month; m++ {
			offset += 29 + ((bits >> (m + 10)) & 1)
			if (bits>>6)&15 == m {
				offset += 29 + ((bits >> 10) & 1)
			}
		}
		next := time.Date(year, time.January, day+offset, 0, 0, 0, 0, today.Location())
		if !next.Before(today) {
			return next
		}
	}
	return time.Time{}
}
