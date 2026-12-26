package host

import (
	"bytes"
	"crypto/sha256"
	"database/sql"
	"errors"
	"fmt"
	"strings"
	"sync"
	"time"

	"github.com/google/uuid"
	_ "modernc.org/sqlite"
)

// Writes are serialized by the single database connection. No transaction
// includes a network call. A lost reply leaves a durable, non-retryable claim.
type Store struct {
	db        *sql.DB
	documents sync.RWMutex
}

func OpenStore(path string) (*Store, error) {
	db, err := sql.Open("sqlite", path)
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(1)
	_, err = db.Exec(`
 PRAGMA journal_mode=WAL;
 PRAGMA synchronous=FULL;
 PRAGMA busy_timeout=5000;
 CREATE TABLE IF NOT EXISTS inbox(
   id TEXT PRIMARY KEY, thread TEXT NOT NULL, client TEXT NOT NULL, hash BLOB NOT NULL, payload BLOB NOT NULL,
   pos INTEGER NOT NULL, rev INTEGER NOT NULL DEFAULT 1, state TEXT NOT NULL DEFAULT 'waiting',
   done_at INTEGER NOT NULL DEFAULT 0,
   UNIQUE(thread,client)
 );
 CREATE INDEX IF NOT EXISTS by_thread ON inbox(thread,pos);
 CREATE TABLE IF NOT EXISTS heads(thread TEXT PRIMARY KEY,seq INTEGER NOT NULL,stamp BLOB NOT NULL);
 CREATE TABLE IF NOT EXISTS receipts(thread TEXT NOT NULL,client TEXT NOT NULL,hash BLOB NOT NULL,result BLOB,
   done_at INTEGER NOT NULL DEFAULT 0,
   PRIMARY KEY(thread,client));
 UPDATE inbox SET state='unknown',rev=rev+1 WHERE state='dispatching';
 `)
	if err != nil {
		db.Close()
		return nil, err
	}
	// Migrate pre-existing databases safely.
	_, _ = db.Exec(`ALTER TABLE inbox ADD COLUMN done_at INTEGER NOT NULL DEFAULT 0`)
	_, _ = db.Exec(`ALTER TABLE receipts ADD COLUMN done_at INTEGER NOT NULL DEFAULT 0`)
	store := &Store{db: db}
	store.Prune()
	return store, nil
}

// Prune bounds historical completed rows older than 7 days so SQLite does not
// grow without limit while preserving idempotency for recent retries.
func (s *Store) Prune() {
	const keep = 500
	cutoff := time.Now().Unix() - 7*86400
	_, _ = s.db.Exec(`DELETE FROM inbox WHERE state='done' AND done_at > 0 AND done_at < ? AND rowid NOT IN (
		SELECT rowid FROM inbox WHERE state='done' ORDER BY done_at DESC, rowid DESC LIMIT ?
	)`, cutoff, keep)
	_, _ = s.db.Exec(`DELETE FROM receipts WHERE result IS NOT NULL AND done_at > 0 AND done_at < ? AND rowid NOT IN (
		SELECT rowid FROM receipts WHERE result IS NOT NULL ORDER BY done_at DESC, rowid DESC LIMIT ?
	)`, cutoff, keep)
}
func (s *Store) Close() error { return s.db.Close() }

type entry struct {
	id, thread, client, state string
	payload                   Object
	rev                       int
}

func (e entry) row() Object {
	return Object{"id": e.id, "clientUserMessageId": e.client, "input": e.payload["input"], "hostRevision": e.rev, "hostState": e.state}
}

type querier interface {
	Query(string, ...any) (*sql.Rows, error)
}

func load(q querier, thread string) ([]entry, error) {
	rows, err := q.Query("SELECT id,client,payload,rev,state FROM inbox WHERE thread=? AND state!='done' ORDER BY pos", thread)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var result []entry
	for rows.Next() {
		item := entry{thread: thread}
		var raw []byte
		if err := rows.Scan(&item.id, &item.client, &raw, &item.rev, &item.state); err != nil {
			return nil, err
		}
		if item.payload, err = decode(raw); err != nil {
			return nil, err
		}
		result = append(result, item)
	}
	return result, rows.Err()
}
func (s *Store) change(f func(*sql.Tx) error) error {
	tx, err := s.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if err = f(tx); err != nil {
		return err
	}
	return tx.Commit()
}
func signature(method string, p Object) []byte {
	h := sha256.Sum256(encode([]any{method, p}))
	return h[:]
}

var conflict = reject("消息已变化，请刷新后再试")

func (s *Store) enqueue(p Object) (result Object, err error) {
	t, c := str(p["threadId"]), str(p["clientUserMessageId"])
	if t == "" || c == "" || len(array(p["input"])) == 0 {
		return nil, reject("请先输入消息或添加图片")
	}
	s.documents.RLock()
	defer s.documents.RUnlock()
	hash := signature("queue", p)
	err = s.change(func(tx *sql.Tx) error {
		var direct bool
		if e := tx.QueryRow("SELECT EXISTS(SELECT 1 FROM receipts WHERE thread=? AND client=?)", t, c).Scan(&direct); e != nil {
			return e
		}
		if direct {
			return conflict
		}
		var prev, data []byte
		var row entry
		e := tx.QueryRow("SELECT hash,id,payload,rev,state FROM inbox WHERE thread=? AND client=?", t, c).Scan(&prev, &row.id, &data, &row.rev, &row.state)
		if e == nil {
			if !bytes.Equal(prev, hash) {
				return conflict
			}
			result = Object{"queuedSubmissionId": row.id}
			if row.state != "done" {
				row.client = c
				if row.payload, e = decode(data); e != nil {
					return e
				}
				result["queuedSubmission"] = row.row()
			}
			return nil
		}
		if !errors.Is(e, sql.ErrNoRows) {
			return e
		}
		if !checkDocuments(p, false) {
			return reject("引用文件不可用，请重新上传")
		}
		var n int
		if e = tx.QueryRow("SELECT count(*) FROM inbox WHERE thread=? AND state!='done'", t).Scan(&n); e != nil {
			return e
		}
		if n >= 100 {
			return reject("最多可排队 100 条消息")
		}
		row = entry{id: "ph-" + uuid.NewString(), client: c, payload: p, state: "waiting", rev: 1}
		_, e = tx.Exec("INSERT INTO inbox(id,thread,client,hash,payload,pos) VALUES(?,?,?,?,?,(SELECT coalesce(max(pos),0)+1 FROM inbox WHERE thread=?))", row.id, t, c, hash, encode(p), t)
		result = Object{"queuedSubmissionId": row.id, "queuedSubmission": row.row()}
		return e
	})
	return
}

func (s *Store) pendingThreads() ([]string, error) {
	return s.threads("SELECT DISTINCT thread FROM inbox WHERE state IN ('waiting','unknown','dispatching')")
}
func (s *Store) threads(query string) ([]string, error) {
	rows, err := s.db.Query(query)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var ids []string
	for rows.Next() {
		var id string
		if err := rows.Scan(&id); err != nil {
			return nil, err
		}
		ids = append(ids, id)
	}
	return ids, rows.Err()
}

func (s *Store) mutate(method string, p Object) (out Object, err error) {
	t := str(p["threadId"])
	if method == "thread/queue/update" {
		s.documents.RLock()
		defer s.documents.RUnlock()
	}
	err = s.change(func(tx *sql.Tx) error {
		rows, e := load(tx, t)
		if e != nil {
			return e
		}
		if method == "thread/queue/reorder" {
			ids := array(p["queuedSubmissionIds"])
			versions := object(p["hostRevisions"])
			if len(ids) != len(rows) {
				return conflict
			}
			valid := map[string]int{}
			for _, row := range rows {
				if row.state != "waiting" {
					return conflict
				}
				valid[row.id] = row.rev
			}
			for i, id := range ids {
				key := str(id)
				if valid[key] == 0 || fmt.Sprint(versions[key]) != fmt.Sprint(valid[key]) {
					return conflict
				}
				delete(valid, key)
				if _, e = tx.Exec("UPDATE inbox SET pos=?,rev=rev+1 WHERE id=?", i+1, key); e != nil {
					return e
				}
			}
			out = Object{}
			return nil
		}
		for _, row := range rows {
			if row.id != str(p["queuedSubmissionId"]) || fmt.Sprint(row.rev) != fmt.Sprint(p["hostRevision"]) {
				continue
			}
			if row.state == "unknown" && method == "queue.dismiss" {
				return finish(tx, row.id, "unknown", "done")
			}
			if row.state != "waiting" && row.state != "paused" {
				return conflict
			}
			switch method {
			case "thread/queue/delete":
				out = Object{"deleted": true}
				return finish(tx, row.id, row.state, "done")
			case "thread/queue/update":
				if len(array(p["input"])) == 0 {
					return reject("请先输入消息")
				}
				if !checkDocuments(p, false) {
					return reject("引用文件不可用，请重新上传")
				}
				row.payload["input"] = p["input"]
				row.rev++
				_, e = tx.Exec("UPDATE inbox SET payload=?,rev=rev+1 WHERE id=?", encode(row.payload), row.id)
				out = Object{"queuedSubmission": row.row()}
				return e
			case "queue.resume":
				if row.state != "paused" {
					return conflict
				}
				return finish(tx, row.id, "paused", "waiting")
			}
		}
		return conflict
	})
	return
}

type execer interface {
	Exec(string, ...any) (sql.Result, error)
}

func finish(q execer, id, from, to string) error {
	now := int64(0)
	if to == "done" {
		now = time.Now().Unix()
	}
	result, err := q.Exec("UPDATE inbox SET state=?,rev=rev+1,done_at=CASE WHEN ?='done' THEN ? ELSE done_at END,payload=CASE WHEN ?='done' THEN '{}' ELSE payload END WHERE id=? AND state=?", to, to, now, to, id, from)
	if err != nil {
		return err
	}
	if n, _ := result.RowsAffected(); n != 1 {
		return conflict
	}
	return nil
}

func (s *Store) claim(t string, p Object) (picked entry, err error) {
	err = s.change(func(tx *sql.Tx) error {
		rows, e := load(tx, t)
		if e != nil {
			return e
		}
		for _, row := range rows {
			if row.state == "dispatching" || row.state == "unknown" {
				return conflict
			}
		}
		for i, row := range rows {
			if p == nil && i != 0 {
				break
			}
			if p != nil && (row.id != str(p["queuedSubmissionId"]) || fmt.Sprint(row.rev) != fmt.Sprint(p["hostRevision"])) {
				continue
			}
			if row.state != "waiting" {
				return conflict
			}
			picked = row
			return finish(tx, row.id, "waiting", "dispatching")
		}
		return conflict
	})
	return
}

// Ambiguous direct writes retain a receipt with no result. A retry is a read.
func (s *Store) once(method string, p Object, send func() (Object, error)) (Object, error) {
	t, c := str(p["threadId"]), str(p["clientUserMessageId"])
	if t == "" || strings.TrimSpace(c) == "" {
		return nil, reject("缺少消息编号，请更新客户端")
	}
	hash := signature(method, p)
	res, err := s.db.Exec(`INSERT OR IGNORE INTO receipts(thread,client,hash)
        SELECT ?,?,? WHERE NOT EXISTS (SELECT 1 FROM inbox WHERE thread=? AND client=?)`, t, c, hash, t, c)
	if err != nil {
		return nil, err
	}
	if n, _ := res.RowsAffected(); n != 1 {
		var h, data []byte
		if err := s.db.QueryRow("SELECT hash,result FROM receipts WHERE thread=? AND client=?", t, c).Scan(&h, &data); err != nil {
			if errors.Is(err, sql.ErrNoRows) {
				return nil, conflict
			}
			return nil, err
		}
		if !bytes.Equal(h, hash) {
			return nil, conflict
		}
		if data == nil {
			return nil, errLost
		}
		return decode(data)
	}
	result, err := send()
	if err != nil {
		var refused *Rejection
		if errors.As(err, &refused) {
			_, _ = s.db.Exec("DELETE FROM receipts WHERE thread=? AND client=?", t, c)
		}
		return nil, err
	}
	_, err = s.db.Exec("UPDATE receipts SET result=?,done_at=? WHERE thread=? AND client=?", encode(result), time.Now().Unix(), t, c)
	return result, err
}

func (s *Store) pauseWaiting(thread string) (paused []entry, err error) {
	err = s.change(func(tx *sql.Tx) error {
		rows, e := load(tx, thread)
		if e != nil {
			return e
		}
		for _, row := range rows {
			if row.state == "waiting" {
				paused = append(paused, row)
			}
		}
		_, e = tx.Exec("UPDATE inbox SET state='paused',rev=rev+1 WHERE thread=? AND state='waiting'", thread)
		return e
	})
	return
}
func (s *Store) restoreWaiting(paused []entry) error {
	return s.change(func(tx *sql.Tx) error {
		for _, row := range paused {
			if _, err := tx.Exec("UPDATE inbox SET state='waiting',rev=rev+1 WHERE id=? AND state='paused' AND rev=?", row.id, row.rev+1); err != nil {
				return err
			}
		}
		return nil
	})
}
