package server

import (
	"context"
	"encoding/json"
	"net/http"
	"os"
	"path/filepath"
	"sync/atomic"
	"testing"

	"agy-android/shared/protocol"
)

func TestSkillsCatalog(t *testing.T) {
	home, project := t.TempDir(), t.TempDir()
	put := func(root, relDir, folder, body string) {
		dir := filepath.Join(root, relDir, folder)
		if err := os.MkdirAll(dir, 0700); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(dir, "SKILL.md"), []byte(body), 0600); err != nil {
			t.Fatal(err)
		}
	}
	put(home, filepath.Join(".agents", "skills"), "a", "---\nname: test\ndescription: personal\n---\nsecret")
	put(project, filepath.Join(".agents", "skills"), "a", "---\nname: 'test'\ndescription: >-\n  写作\n  润色\n---   \nsecret")
	put(project, filepath.Join(".agent", "skills"), "alt", "---\nname: Alpha-Tool\ndescription: legacy project folder\n---\nbody")
	put(home, filepath.Join(".agents", "skills"), "b", "---\nname: incomplete\ndescription: bad")
	put(home, filepath.Join(".agents", "skills"), "c", "---\nname: bad id!\ndescription: rejected\n---\nbody")

	got := catalog(home, project)
	if len(got) != 2 {
		t.Fatalf("expected 2 skills, got %+v", got)
	}
	// Case-insensitive sort: Alpha-Tool before test.
	if got[0].Name != "Alpha-Tool" || got[0].Origin != "项目" {
		t.Fatalf("unexpected first skill: %+v", got[0])
	}
	if got[1].Name != "test" || got[1].Origin != "项目" || got[1].Description != "写作 润色" {
		t.Fatalf("unexpected second skill: %+v", got[1])
	}
	personal := catalog(home, "")
	if len(personal) != 1 || personal[0].Description != "personal" {
		t.Fatalf("project leaked or personal missing: %+v", personal)
	}
}

type countingSkillsEngine struct {
	*stubEngine
	cwd   string
	lists atomic.Int32
}

func (c *countingSkillsEngine) List(ctx context.Context, src protocol.Source) ([]protocol.SessionSummary, error) {
	c.lists.Add(1)
	return []protocol.SessionSummary{{CID: srvCID, Source: src, Title: "技能测试", CWD: c.cwd, UpdatedMs: 1}}, nil
}

func TestSkillsHandlersAndCache(t *testing.T) {
	ts := newTestServer(t)
	project := t.TempDir()
	skillDir := filepath.Join(project, ".agents", "skills", "proj-helper")
	if err := os.MkdirAll(skillDir, 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(skillDir, "SKILL.md"), []byte("---\nname: proj-helper\ndescription: project local skill\n---\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	eng := &countingSkillsEngine{stubEngine: ts.engine, cwd: project}
	ts.srv.cfg.Engine = eng

	// Unauthenticated request is rejected.
	rawResp, err := http.Get(ts.ts.URL + "/api/v1/skills?source=desktop")
	if err != nil {
		t.Fatal(err)
	}
	rawResp.Body.Close()
	if rawResp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("unauthenticated /api/v1/skills status = %d, want 401", rawResp.StatusCode)
	}

	// Bad source rejected on global endpoint; bad cid rejected on session endpoint.
	r := ts.do("GET", "/api/v1/skills?source=cli", nil, nil)
	r.Body.Close()
	if r.StatusCode != http.StatusBadRequest {
		t.Fatalf("bad source status = %d, want 400", r.StatusCode)
	}
	r = ts.do("GET", "/api/v1/sessions/not-a-uuid/skills?source=desktop", nil, nil)
	r.Body.Close()
	if r.StatusCode != http.StatusBadRequest {
		t.Fatalf("bad cid status = %d, want 400", r.StatusCode)
	}

	// Global endpoint returns 200 JSON array without requiring a session cid.
	r = ts.do("GET", "/api/v1/skills?source=desktop", nil, nil)
	if r.StatusCode != http.StatusOK {
		t.Fatalf("global skills status = %d, want 200", r.StatusCode)
	}
	var globalList []skillSummary
	if err := json.NewDecoder(r.Body).Decode(&globalList); err != nil {
		t.Fatal(err)
	}
	r.Body.Close()
	for _, s := range globalList {
		if s.Name == "proj-helper" {
			t.Fatalf("global skills leaked project skill: %+v", s)
		}
	}

	// Session endpoint includes project-local skill and caches Engine.List calls.
	r = ts.do("GET", "/api/v1/sessions/"+srvCID+"/skills?source=desktop", nil, nil)
	if r.StatusCode != http.StatusOK {
		t.Fatalf("session skills status = %d, want 200", r.StatusCode)
	}
	var sessList []skillSummary
	if err := json.NewDecoder(r.Body).Decode(&sessList); err != nil {
		t.Fatal(err)
	}
	r.Body.Close()
	found := false
	for _, s := range sessList {
		if s.Name == "proj-helper" && s.Origin == "项目" {
			found = true
		}
	}
	if !found {
		t.Fatalf("project skill missing from session skills: %+v", sessList)
	}
	if got := eng.lists.Load(); got != 1 {
		t.Fatalf("expected 1 Engine.List call, got %d", got)
	}

	// Second call within TTL hits cache without calling Engine.List again.
	r = ts.do("GET", "/api/v1/sessions/"+srvCID+"/skills?source=desktop", nil, nil)
	r.Body.Close()
	if r.StatusCode != http.StatusOK {
		t.Fatalf("cached session skills status = %d, want 200", r.StatusCode)
	}
	if got := eng.lists.Load(); got != 1 {
		t.Fatalf("cache miss: Engine.List called %d times, want 1", got)
	}

	// Explicit refresh=1 bypasses cache and invokes Engine.List again.
	r = ts.do("GET", "/api/v1/sessions/"+srvCID+"/skills?source=desktop&refresh=1", nil, nil)
	r.Body.Close()
	if r.StatusCode != http.StatusOK {
		t.Fatalf("refresh session skills status = %d, want 200", r.StatusCode)
	}
	if got := eng.lists.Load(); got != 2 {
		t.Fatalf("refresh=1 did not bypass cache: Engine.List called %d times, want 2", got)
	}
}
