//go:build wasip1

/*
 * Copyright 2026 Andrew Aylett
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package hostsqlite

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"fmt"
	"io"
	"net/url"
	"strings"
	"time"
	"unsafe"
)

// DriverName is what to pass to sql.Open. The data source name is a file: URL with an absolute path and
// no options.
const DriverName = "hostsqlite"

// How long to keep trying when another connection has the lock, as SQLite's busy_timeout would.
// It has to be done here: SQLite would sleep in the host, where nothing else could run to
// release the lock.
const (
	busyTimeout  = 10 * time.Second
	busyMaxDelay = 50 * time.Millisecond
)

// Every connection is set up like this, matching what Syncthing asks of its other drivers.
const initialPragmas = "PRAGMA foreign_keys = 1; PRAGMA recursive_triggers = 1; PRAGMA synchronous = 1"

func init() {
	sql.Register(DriverName, hostDriver{})
}

// Error is an error from SQLite.
type Error struct {
	Code    int32
	Message string
}

func (e *Error) Error() string {
	return fmt.Sprintf("%s (%d)", e.Message, e.Code)
}

func (e *Error) busy() bool {
	return e.Code&0xff == sqliteBusy
}

func check(code int32) error {
	if code == sqliteOK {
		return nil
	}
	return &Error{Code: code, Message: string(readBytes(hostErrorMessage))}
}

// retryBusy runs f until it does something other than report a lock.
func retryBusy(ctx context.Context, f func() error) error {
	deadline := time.Now().Add(busyTimeout)
	for delay := time.Millisecond; ; delay = min(2*delay, busyMaxDelay) {
		err := f()
		var sqliteErr *Error
		if !errors.As(err, &sqliteErr) || !sqliteErr.busy() || time.Now().After(deadline) {
			return err
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-time.After(delay):
		}
	}
}

type hostDriver struct{}

func (hostDriver) Open(name string) (driver.Conn, error) {
	u, err := url.Parse(name)
	if err != nil {
		return nil, err
	}
	if u.Scheme != "file" || u.RawQuery != "" {
		return nil, fmt.Errorf("hostsqlite: unsupported data source %q", name)
	}
	path := u.Path
	var handle int32
	if err := check(hostOpen(unsafe.StringData(path), uint32(len(path)), &handle)); err != nil {
		return nil, err
	}
	c := &conn{handle: handle}
	if _, err := c.ExecContext(context.Background(), initialPragmas, nil); err != nil {
		c.Close()
		return nil, err
	}
	return c, nil
}

type conn struct {
	handle int32
}

var (
	_ driver.ConnBeginTx        = (*conn)(nil)
	_ driver.ConnPrepareContext = (*conn)(nil)
	_ driver.ExecerContext      = (*conn)(nil)
)

func (c *conn) Close() error {
	return check(hostClose(c.handle))
}

func (c *conn) Prepare(query string) (driver.Stmt, error) {
	return c.PrepareContext(context.Background(), query)
}

func (c *conn) PrepareContext(ctx context.Context, query string) (driver.Stmt, error) {
	s, rest, err := c.prepare(ctx, query)
	if err != nil {
		return nil, err
	}
	if s == nil {
		return nil, errors.New("hostsqlite: empty statement")
	}
	// Anything after the statement would be silently dropped, so refuse it. ExecContext is the way
	// to run several.
	if extra, _, err := c.prepare(ctx, rest); err != nil || extra != nil {
		s.Close()
		if extra != nil {
			extra.Close()
			err = errors.New("hostsqlite: more than one statement")
		}
		return nil, err
	}
	return s, nil
}

// prepare compiles the first statement in query and returns what follows it. The statement is nil
// if there was nothing but white space and comments.
func (c *conn) prepare(ctx context.Context, query string) (*stmt, string, error) {
	if strings.TrimSpace(query) == "" {
		return nil, "", nil
	}
	var handle int32
	var consumed uint32
	err := retryBusy(ctx, func() error {
		return check(hostPrepare(c.handle, unsafe.StringData(query), uint32(len(query)), &handle, &consumed))
	})
	if err != nil {
		return nil, "", err
	}
	if handle == 0 {
		return nil, "", nil
	}
	return &stmt{conn: c, handle: handle, params: int(hostParameterCount(handle))}, query[consumed:], nil
}

// ExecContext runs every statement in query. As in SQLite's shell, only a single statement can take
// arguments.
func (c *conn) ExecContext(ctx context.Context, query string, args []driver.NamedValue) (driver.Result, error) {
	var res driver.Result = driver.RowsAffected(0)
	for {
		s, rest, err := c.prepare(ctx, query)
		if err != nil {
			return nil, err
		}
		if s == nil {
			return res, nil
		}
		if s.params != len(args) {
			s.Close()
			return nil, fmt.Errorf("hostsqlite: expected %d arguments, got %d", s.params, len(args))
		}
		res, err = s.ExecContext(ctx, args)
		s.Close()
		if err != nil {
			return nil, err
		}
		query = rest
	}
}

func (c *conn) Begin() (driver.Tx, error) {
	return c.BeginTx(context.Background(), driver.TxOptions{})
}

func (c *conn) BeginTx(ctx context.Context, opts driver.TxOptions) (driver.Tx, error) {
	if opts.Isolation != driver.IsolationLevel(sql.LevelDefault) && opts.Isolation != driver.IsolationLevel(sql.LevelSerializable) {
		return nil, errors.New("hostsqlite: unsupported isolation level")
	}
	// Taking the write lock up front means a transaction never fails half-way for want of it.
	begin := "BEGIN IMMEDIATE"
	if opts.ReadOnly {
		begin = "BEGIN"
	}
	if _, err := c.ExecContext(ctx, begin, nil); err != nil {
		return nil, err
	}
	return tx{c}, nil
}

type tx struct {
	conn *conn
}

func (t tx) Commit() error {
	_, err := t.conn.ExecContext(context.Background(), "COMMIT", nil)
	if err != nil {
		// database/sql considers the transaction over whatever we return, and would otherwise put
		// the connection back in its pool with the transaction still open.
		_ = t.Rollback()
	}
	return err
}

func (t tx) Rollback() error {
	_, err := t.conn.ExecContext(context.Background(), "ROLLBACK", nil)
	return err
}

type stmt struct {
	conn   *conn
	handle int32
	params int
}

var (
	_ driver.StmtExecContext  = (*stmt)(nil)
	_ driver.StmtQueryContext = (*stmt)(nil)
)

func (s *stmt) Close() error {
	hostFinalize(s.handle)
	return nil
}

func (s *stmt) NumInput() int {
	return s.params
}

func (s *stmt) Exec(args []driver.Value) (driver.Result, error) {
	return s.ExecContext(context.Background(), named(args))
}

func (s *stmt) Query(args []driver.Value) (driver.Rows, error) {
	return s.QueryContext(context.Background(), named(args))
}

func named(args []driver.Value) []driver.NamedValue {
	res := make([]driver.NamedValue, len(args))
	for i, v := range args {
		res[i] = driver.NamedValue{Ordinal: i + 1, Value: v}
	}
	return res
}

func (s *stmt) ExecContext(ctx context.Context, args []driver.NamedValue) (driver.Result, error) {
	defer hostReset(s.handle)
	if err := s.bind(args); err != nil {
		return nil, err
	}
	more, err := s.firstStep(ctx)
	for more && err == nil {
		if err = ctx.Err(); err == nil {
			more, err = s.step()
		}
	}
	if err != nil {
		return nil, err
	}
	return result{hostLastInsertRowID(s.conn.handle), hostChanges(s.conn.handle)}, nil
}

func (s *stmt) QueryContext(ctx context.Context, args []driver.NamedValue) (driver.Rows, error) {
	if err := s.bind(args); err != nil {
		hostReset(s.handle)
		return nil, err
	}
	// Take the first step now, while waiting for a lock is still possible: once there are rows,
	// starting again would repeat them.
	more, err := s.firstStep(ctx)
	if err != nil {
		hostReset(s.handle)
		return nil, err
	}
	columns := make([]string, hostColumnCount(s.handle))
	for i := range columns {
		columns[i] = string(readBytes(func(buf *byte, bufLen uint32) uint32 {
			return hostColumnName(s.handle, int32(i), buf, bufLen)
		}))
	}
	return &rows{ctx: ctx, stmt: s, columns: columns, ready: more, done: !more}, nil
}

func (s *stmt) bind(args []driver.NamedValue) error {
	for _, arg := range args {
		if arg.Name != "" {
			return errors.New("hostsqlite: named parameters are not supported")
		}
		if err := s.bindOne(int32(arg.Ordinal), arg.Value); err != nil {
			return err
		}
	}
	return nil
}

func (s *stmt) bindOne(i int32, value driver.Value) error {
	// These are the only types that database/sql passes to a driver.
	switch v := value.(type) {
	case nil:
		return check(hostBindNull(s.handle, i))
	case int64:
		return check(hostBindInt64(s.handle, i, v))
	case float64:
		return check(hostBindDouble(s.handle, i, v))
	case bool:
		var n int64
		if v {
			n = 1
		}
		return check(hostBindInt64(s.handle, i, n))
	case string:
		return check(hostBindText(s.handle, i, unsafe.StringData(v), uint32(len(v))))
	case []byte:
		if v == nil {
			return check(hostBindNull(s.handle, i))
		}
		return check(hostBindBlob(s.handle, i, unsafe.SliceData(v), uint32(len(v))))
	default:
		return fmt.Errorf("hostsqlite: cannot bind a %T", value)
	}
}

// firstStep is step, but waits for locks.
func (s *stmt) firstStep(ctx context.Context) (more bool, err error) {
	err = retryBusy(ctx, func() error {
		more, err = s.step()
		return err
	})
	return more, err
}

func (s *stmt) step() (more bool, err error) {
	switch code := hostStep(s.handle); code {
	case sqliteRow:
		return true, nil
	case sqliteDone:
		return false, nil
	default:
		return false, check(code)
	}
}

type result struct {
	lastInsertID, rowsAffected int64
}

func (r result) LastInsertId() (int64, error) { return r.lastInsertID, nil }
func (r result) RowsAffected() (int64, error) { return r.rowsAffected, nil }

type rows struct {
	ctx     context.Context //nolint:containedctx // it is the query's
	stmt    *stmt
	columns []string
	ready   bool // on a row that has not been read
	done    bool
}

func (r *rows) Columns() []string {
	return r.columns
}

func (r *rows) Close() error {
	hostReset(r.stmt.handle)
	return nil
}

func (r *rows) Next(dest []driver.Value) error {
	if !r.ready && !r.done {
		if err := r.ctx.Err(); err != nil {
			return err
		}
		more, err := r.stmt.step()
		if err != nil {
			return err
		}
		r.done = !more
	}
	r.ready = false
	if r.done {
		return io.EOF
	}
	for i := range dest {
		dest[i] = r.column(int32(i))
	}
	return nil
}

func (r *rows) column(i int32) driver.Value {
	read := func() []byte {
		return readBytes(func(buf *byte, bufLen uint32) uint32 {
			return hostColumnBytes(r.stmt.handle, i, buf, bufLen)
		})
	}
	switch hostColumnType(r.stmt.handle, i) {
	case typeInteger:
		return hostColumnInt64(r.stmt.handle, i)
	case typeFloat:
		return hostColumnDouble(r.stmt.handle, i)
	case typeText:
		return string(read())
	case typeBlob:
		return read()
	default:
		return nil
	}
}
