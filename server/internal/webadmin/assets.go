// Package webadmin embeds all console resources into the static server binary.
package webadmin

import _ "embed"

//go:embed index.html
var HTML []byte

//go:embed console.js
var JS []byte

//go:embed console.css
var CSS []byte
