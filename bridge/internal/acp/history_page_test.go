package acp

import (
	"sync"
	"testing"

	"agy-android/shared/protocol"
)

func seqMessages(seqs ...int64) []protocol.Message {
	out := make([]protocol.Message, 0, len(seqs))
	for _, s := range seqs {
		out = append(out, protocol.Message{ID: string(rune('a' + s)), Role: protocol.RoleAssistant, Seq: s})
	}
	return out
}

func seqsOf(msgs []protocol.Message) []int64 {
	out := make([]int64, 0, len(msgs))
	for _, m := range msgs {
		out = append(out, m.Seq)
	}
	return out
}

func equalSeqs(a, b []int64) bool {
	if len(a) != len(b) {
		return false
	}
	for i := range a {
		if a[i] != b[i] {
			return false
		}
	}
	return true
}

// A02: paging a cold-loaded timeline must never rewrite the cached
// snapshot's backing array. Cold HistoryQuery commits the replay and then
// pages the very same slice; since/before filtering used to compact it in
// place (msgs[:0]), so a since=2 query permanently overwrote seq 1 and 2.
func TestPageHistoryDoesNotCorruptCommittedCache(t *testing.T) {
	s := &sessionState{source: protocol.SourceDesktop, cid: fakeCID}
	msgs := seqMessages(1, 2, 3, 4)
	s.commitHistory(msgs)

	out := protocol.HistoryResponse{Messages: msgs}
	pageHistory(&out, HistoryQuery{SinceSeq: 2})
	if got := seqsOf(out.Messages); !equalSeqs(got, []int64{3, 4}) {
		t.Fatalf("since=2 page = %v, want [3 4]", got)
	}
	if out.TotalSeq != 4 {
		t.Fatalf("TotalSeq = %d, want 4 (from unfiltered history)", out.TotalSeq)
	}

	// The cold path hands pageHistory the committed slice itself; the
	// cache must still hold the full timeline afterwards.
	if got := seqsOf(s.snapshot()); !equalSeqs(got, []int64{1, 2, 3, 4}) {
		t.Fatalf("cache after since=2 query = %v, want [1 2 3 4]", got)
	}

	// A following unfiltered query still sees everything.
	out2 := protocol.HistoryResponse{Messages: s.snapshot()}
	pageHistory(&out2, HistoryQuery{})
	if got := seqsOf(out2.Messages); !equalSeqs(got, []int64{1, 2, 3, 4}) {
		t.Fatalf("unfiltered page after since query = %v, want [1 2 3 4]", got)
	}

	// before/limit combinations in several orders must not pollute either.
	for _, tc := range []struct {
		q    HistoryQuery
		want []int64
	}{
		{HistoryQuery{BeforeSeq: 4}, []int64{1, 2, 3}},
		{HistoryQuery{BeforeSeq: 4, Limit: 2}, []int64{2, 3}},
		{HistoryQuery{Limit: 2}, []int64{3, 4}},
		{HistoryQuery{SinceSeq: 1, Limit: 1}, []int64{4}},
	} {
		o := protocol.HistoryResponse{Messages: s.snapshot()}
		pageHistory(&o, tc.q)
		if got := seqsOf(o.Messages); !equalSeqs(got, tc.want) {
			t.Fatalf("query %+v = %v, want %v", tc.q, got, tc.want)
		}
		if o.TotalSeq != 4 {
			t.Fatalf("query %+v TotalSeq = %d, want 4", tc.q, o.TotalSeq)
		}
	}
	if got := seqsOf(s.snapshot()); !equalSeqs(got, []int64{1, 2, 3, 4}) {
		t.Fatalf("cache after all queries = %v, want [1 2 3 4]", got)
	}

	// Mutating the caller's slice after commit must not reach the cache.
	msgs[0].Seq = 99
	if got := seqsOf(s.snapshot()); !equalSeqs(got, []int64{1, 2, 3, 4}) {
		t.Fatalf("cache aliased caller slice: %v", got)
	}
}

func TestPageHistoryConcurrentQueriesDoNotPollute(t *testing.T) {
	s := &sessionState{source: protocol.SourceDesktop, cid: fakeCID}
	s.commitHistory(seqMessages(1, 2, 3, 4))

	var wg sync.WaitGroup
	for i := 0; i < 16; i++ {
		wg.Add(1)
		go func(n int) {
			defer wg.Done()
			for j := 0; j < 25; j++ {
				o := protocol.HistoryResponse{Messages: s.snapshot()}
				if n%2 == 0 {
					pageHistory(&o, HistoryQuery{SinceSeq: 2})
					if !equalSeqs(seqsOf(o.Messages), []int64{3, 4}) {
						t.Errorf("concurrent since page = %v", seqsOf(o.Messages))
						return
					}
				} else {
					pageHistory(&o, HistoryQuery{BeforeSeq: 3})
					if !equalSeqs(seqsOf(o.Messages), []int64{1, 2}) {
						t.Errorf("concurrent before page = %v", seqsOf(o.Messages))
						return
					}
				}
			}
		}(i)
	}
	wg.Wait()
}
