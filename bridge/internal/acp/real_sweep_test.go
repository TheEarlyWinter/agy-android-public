package acp

// The whole-machine replay sweep: every session on this computer's disk, read
// through the real reader, counted. Read-only by construction — the reader only
// ever opens transcripts for reading, and this test writes nothing anywhere
// (the fixtures other tests need live in t.TempDir()).
//
// It is skipped unless AGY_REAL_SWEEP=1 so `go test ./...` stays offline:
//
//	AGY_REAL_SWEEP=1 go test -run TestRealTranscriptSweep -v ./bridge/internal/acp
//
// What it measures is exactly what an audit can see: how many tool cards are
// still "running" once the whole file has been consumed (a card that never got
// its result row), and how many lines fell through `ignored`. Those are the two
// numbers the phase-11 rework had to move.

import (
	"os"
	"path/filepath"
	"sort"
	"strings"
	"testing"

	"agy-android/shared/protocol"
)

type sweepTally struct {
	Sessions    int
	Lines       int
	Messages    int
	ToolCards   int
	Running     int
	Ignored     int
	RunningByTool map[string]int
}

func TestRealTranscriptSweep(t *testing.T) {
	if os.Getenv("AGY_REAL_SWEEP") != "1" {
		t.Skip("set AGY_REAL_SWEEP=1 to replay this machine's transcripts")
	}
	home, err := os.UserHomeDir()
	if err != nil {
		t.Fatal(err)
	}
	gen := filepath.Join(home, ".gemini")
	sources := []protocol.Source{protocol.SourceDesktop}

	var total sweepTally
	total.RunningByTool = map[string]int{}
	perSource := map[protocol.Source]*sweepTally{}

	for _, src := range sources {
		root := filepath.Join(gen, src.DirName(), "brain")
		cids, err := os.ReadDir(root)
		if err != nil {
			t.Logf("%s: %v", src, err)
			continue
		}
		tally := &sweepTally{RunningByTool: map[string]int{}}
		perSource[src] = tally
		st := NewTranscriptStore()
		for _, cid := range cids {
			if !cid.IsDir() {
				continue
			}
			brain := filepath.Join(root, cid.Name())
			dir := filepath.Join(brain, ".system_generated", "logs")
			full := filepath.Join(dir, transcriptFullFile)
			compact := filepath.Join(dir, transcriptCompactFile)
			path := ""
			if fi, err := os.Stat(full); err == nil && fi.Mode().IsRegular() {
				path = full
			} else if fi, err := os.Stat(compact); err == nil && fi.Mode().IsRegular() {
				path = compact
			}
			if path == "" {
				continue
			}
			if b, err := os.ReadFile(path); err == nil {
				tally.Lines += strings.Count(string(b), "\n")
			}
			r := st.get(src, cid.Name(), dir, brain)
			tl, err := r.timeline()
			if err != nil {
				t.Logf("%s/%s: %v", src, cid.Name(), err)
				continue
			}
			tally.Sessions++
			tally.Messages += len(tl.Messages)
			tally.Ignored += tl.Ignored
			for _, m := range tl.Messages {
				if m.Tool == nil {
					continue
				}
				tally.ToolCards++
				if m.Tool.Status != "running" {
					continue
				}
				tally.Running++
				name := m.Tool.Title
				if name == "" {
					name = "(untitled)"
				}
				tally.RunningByTool[name]++
			}
		}
	}

	for _, src := range sources {
		tally := perSource[src]
		if tally == nil {
			continue
		}
		t.Logf("%-6s sessions=%d lines=%d messages=%d tools=%d running=%d ignored=%d",
			src, tally.Sessions, tally.Lines, tally.Messages, tally.ToolCards, tally.Running, tally.Ignored)
		total.Sessions += tally.Sessions
		total.Lines += tally.Lines
		total.Messages += tally.Messages
		total.ToolCards += tally.ToolCards
		total.Running += tally.Running
		total.Ignored += tally.Ignored
		for k, v := range tally.RunningByTool {
			total.RunningByTool[k] += v
		}
	}
	t.Logf("TOTAL  sessions=%d lines=%d messages=%d tools=%d running=%d ignored=%d",
		total.Sessions, total.Lines, total.Messages, total.ToolCards, total.Running, total.Ignored)

	titles := make([]string, 0, len(total.RunningByTool))
	for k := range total.RunningByTool {
		titles = append(titles, k)
	}
	sort.Slice(titles, func(i, j int) bool { return total.RunningByTool[titles[i]] > total.RunningByTool[titles[j]] })
	for _, k := range titles {
		t.Logf("running card: %-40s x%d", k, total.RunningByTool[k])
	}
}
