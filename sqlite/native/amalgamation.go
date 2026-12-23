//go:build never

// Package sqlite exists to stop `go mod tidy` from removing the requirement.
package sqlite

import _ "github.com/mattn/go-sqlite3"
