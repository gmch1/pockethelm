package host

import (
	"context"
	"errors"
	"strings"
	"time"
)

// Older engines may acknowledge a duplicate using only the queue ID.
// A supplied object must identify this message and agree with the outer ID.
func matchesQueueReceipt(result Object, client string) bool {
	outer, hasOuter := result["queuedSubmissionId"]
	raw, hasRow := result["queuedSubmission"]
	if !hasRow {
		return strings.TrimSpace(str(outer)) != ""
	}
	row := object(raw)
	id := str(row["id"])
	return strings.TrimSpace(id) != "" && str(row["clientUserMessageId"]) == client &&
		(!hasOuter || outer == id)
}

func (s *Server) dispatch(ctx context.Context, t string, p Object) (Object, error) {
	row, err := s.db.claim(t, p)
	if err != nil {
		return nil, err
	}
	s.queueChanged(t)
	method := "thread/queue/add"
	args := row.payload
	if p != nil {
		method = "turn/steer"
		args = Object{"threadId": t, "input": row.payload["input"], "clientUserMessageId": row.client, "expectedTurnId": p["expectedTurnId"]}
	}
	var result Object
	if !s.db.renewDocuments(row.payload) {
		err = reject("上传文件已过期，请重新上传并修改排队消息")
	} else {
		result, err = s.engine.Call(ctx, method, args)
	}
	next := "unknown"
	if err == nil {
		if p != nil && str(result["turnId"]) == str(p["expectedTurnId"]) ||
			p == nil && matchesQueueReceipt(result, row.client) {
			next = "done"
		} else {
			err = errLost
		}
	} else {
		var refused *Rejection
		if errors.As(err, &refused) {
			next = "paused"
		}
	}
	if e := finish(s.db.db, row.id, "dispatching", next); e != nil {
		s.settlements.Store(t, settlement{row.id, next})
		return nil, e
	}
	s.queueChanged(t)
	return result, err
}

func (s *Server) confirmUncertain(ctx context.Context, t string, head Object, uncertain []entry) map[string]bool {
	needed := map[string]bool{}
	for _, row := range uncertain {
		needed[row.client] = true
	}
	confirmed := map[string]bool{}
	collectItems := func(page Object) {
		for _, v := range array(page["data"]) {
			item := object(object(v)["item"])
			if str(item["type"]) == "userMessage" {
				if cid := str(item["clientId"]); needed[cid] {
					confirmed[cid] = true
				}
			}
		}
	}
	collectItems(head)
	if len(confirmed) < len(needed) {
		if queue, e := s.engine.Call(ctx, "thread/queue/list", Object{"threadId": t, "limit": 100}); e == nil {
			for _, v := range array(queue["data"]) {
				if cid := str(object(v)["clientUserMessageId"]); needed[cid] {
					confirmed[cid] = true
				}
			}
		}
	}
	// If fast replies pushed the user message past the latest 8 items, scan up to 4 pages.
	cursor := str(head["nextCursor"])
	seenCursors := map[string]bool{}
	for page := 0; page < 4 && len(confirmed) < len(needed) && cursor != "" && !seenCursors[cursor] && ctx.Err() == nil; page++ {
		seenCursors[cursor] = true
		nextPage, err := s.engine.Call(ctx, "thread/items/list", Object{"threadId": t, "limit": 100, "sortDirection": "desc", "cursor": cursor})
		if err != nil {
			break
		}
		collectItems(nextPage)
		cursor = str(nextPage["nextCursor"])
	}
	return confirmed
}

func (s *Server) poll(ctx context.Context, t string, watch bool) {
	// Never block an interactive write behind a read-only refresh or status probes.
	if !s.settlePending(ctx, t) {
		return
	}
	rows, err := load(s.db.db, t)
	if err != nil {
		return
	}
	var uncertain []entry
	for _, row := range rows {
		if row.state == "unknown" {
			uncertain = append(uncertain, row)
		}
	}
	var head Object
	if watch || len(uncertain) > 0 {
		head, err = s.engine.Call(ctx, "thread/items/list", Object{"threadId": t, "limit": 8, "sortDirection": "desc"})
		if err == nil {
			head = stripListMedia(head)
		}
		if err == nil && watch {
			seq, changed := s.observeHead(t, Object{"data": head["data"]})
			if changed {
				s.Notify(Object{"method": "host/changed", "params": Object{"threadId": t, "seq": seq}})
			}
		}
	}
	if len(rows) == 0 || ctx.Err() != nil {
		return
	}
	if len(uncertain) > 0 {
		confirmed := s.confirmUncertain(ctx, t, head, uncertain)
		if len(confirmed) == 0 || ctx.Err() != nil {
			return
		}
		unlock, lockErr := s.locks.acquire(ctx, t)
		if lockErr != nil {
			return
		}
		defer unlock()
		for _, row := range uncertain {
			if confirmed[row.client] && finish(s.db.db, row.id, "unknown", "done") == nil {
				s.queueChanged(t)
			}
		}
		return
	}
	if rows[0].state != "waiting" {
		return
	}
	firstId := rows[0].id
	epochBefore := s.getThreadEpoch(t)
	// Run read-only thread/queue probes outside the conversation lock so user interrupt/steer are never blocked.
	meta, err := s.engine.Call(ctx, "thread/read", Object{"threadId": t, "includeTurns": false})
	if err != nil {
		return
	}
	thread := object(meta["thread"])
	if str(thread["id"]) != t || thread["archived"] == true {
		return
	}
	status := str(object(thread["status"])["type"])
	if status != "idle" && status != "notLoaded" {
		return
	}
	if status == "idle" {
		q, err := s.engine.Call(ctx, "thread/queue/list", Object{"threadId": t, "limit": 1})
		external, valid := q["data"].([]any)
		if err != nil || !valid || len(external) != 0 || str(q["nextCursor"]) != "" || ctx.Err() != nil {
			return
		}
	}
	unlock, lockErr := s.locks.acquire(ctx, t)
	if lockErr != nil {
		return
	}
	defer unlock()
	if ctx.Err() != nil || s.getThreadEpoch(t) != epochBefore {
		return
	}
	fresh, err := load(s.db.db, t)
	if err != nil || len(fresh) == 0 || fresh[0].id != firstId || fresh[0].state != "waiting" {
		return
	}
	if status == "notLoaded" {
		meta, err = s.engine.Call(ctx, "thread/resume", Object{"threadId": t, "excludeTurns": true})
		if err != nil {
			return
		}
		thread = object(meta["thread"])
		if str(thread["id"]) != t || thread["archived"] == true || str(object(thread["status"])["type"]) != "idle" {
			return
		}
		q, err := s.engine.Call(ctx, "thread/queue/list", Object{"threadId": t, "limit": 1})
		external, valid := q["data"].([]any)
		if err != nil || !valid || len(external) != 0 || str(q["nextCursor"]) != "" || ctx.Err() != nil {
			return
		}
	}
	_, _ = s.dispatch(ctx, t, nil)
}

func (s *Server) bumpThreadEpoch(t string) {
	s.mu.Lock()
	s.threadEpoch[t]++
	s.mu.Unlock()
}

func (s *Server) getThreadEpoch(t string) uint64 {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.threadEpoch[t]
}

// Watch the tail, not only the turn ID. A dropped final delta can otherwise
// leave an unchanged turn permanently stale. No phone is needed to drain queues.
func (s *Server) Work(ctx context.Context) {
	ticker := time.NewTicker(3 * time.Second)
	defer ticker.Stop()
	ticks := 0
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
		ticks++
		if ticks%200 == 0 {
			s.db.Prune()
			s.db.pruneDocuments()
		}
		queued, err := s.db.pendingThreads()
		if err != nil {
			continue
		}
		targets := map[string]bool{}
		for _, t := range queued {
			targets[t] = false
		}
		s.mu.Lock()
		for _, st := range s.peers {
			if st.thread != "" {
				targets[st.thread] = true
			}
		}
		for t, watch := range targets {
			if s.active[t] || len(s.active) >= 12 {
				continue
			}
			s.active[t] = true
			go func() {
				deadline, cancel := context.WithTimeout(ctx, 15*time.Second)
				defer cancel()
				s.poll(deadline, t, watch)
				s.mu.Lock()
				delete(s.active, t)
				s.mu.Unlock()
			}()
		}
		s.mu.Unlock()
	}
}
