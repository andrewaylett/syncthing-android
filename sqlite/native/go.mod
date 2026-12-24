// Nothing here is built with Go. go-sqlite3 carries SQLite's single-file "amalgamation", so
// requiring it gets us the C source pinned and checksummed, with Renovate to keep it up to date.
module uk.aylett.syncthing/sqlite

go 1.26

require github.com/mattn/go-sqlite3 v1.14.55
