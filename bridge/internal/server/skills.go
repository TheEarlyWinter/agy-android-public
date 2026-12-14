package server

import (
	"agy-android/bridge/internal/artifacts"
	"bufio"
	"context"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
	"time"
)

type skillSummary struct {
	Name        string `json:"name"`
	Description string `json:"description"`
	Origin      string `json:"origin"`
}

type skillCacheEntry struct {
	items   []skillSummary
	expires time.Time
}

const (
	skillCacheTTL   = 15 * time.Second
	skillCacheLimit = 32
)

var skillID = regexp.MustCompile(`^[a-zA-Z0-9_][a-zA-Z0-9_.-]{0,95}$`)

// Read only bounded front matter. os.Root confines nested links to the catalog.
func readSkill(r *os.Root, file, origin string) (skillSummary, bool) {
	var out skillSummary
	f, err := r.Open(file)
	if err != nil {
		return out, false
	}
	defer f.Close()
	st, err := f.Stat()
	if err != nil || !st.Mode().IsRegular() {
		return out, false
	}
	sc := bufio.NewScanner(io.LimitReader(f, 32768))
	if !sc.Scan() || strings.TrimSpace(strings.TrimPrefix(sc.Text(), "\ufeff")) != "---" {
		return out, false
	}
	out.Origin = origin
	multi := false
	for sc.Scan() {
		line := sc.Text()
		trimmed := strings.TrimSpace(line)
		if trimmed == "---" || trimmed == "..." {
			out.Description = strings.Join(strings.Fields(out.Description), " ")
			if len([]rune(out.Description)) > 600 {
				out.Description = string([]rune(out.Description)[:600])
			}
			return out, skillID.MatchString(out.Name) && out.Description != ""
		}
		if strings.HasPrefix(line, " ") || strings.HasPrefix(line, "\t") {
			if multi {
				out.Description += " " + strings.TrimSpace(line)
			}
			continue
		}
		multi = false
		key, v, ok := strings.Cut(line, ":")
		if !ok {
			continue
		}
		key = strings.TrimSpace(key)
		v = strings.TrimSpace(v)
		switch key {
		case "name":
			out.Name = strings.Trim(v, "'\"")
		case "description":
			multi = true
			if strings.HasPrefix(v, "|") || strings.HasPrefix(v, ">") {
				v = ""
			}
			out.Description = strings.Trim(v, "'\"")
		}
	}
	return out, false
}

func catalog(home, cwd string) []skillSummary {
	type root struct {
		path, label string
		project     bool
	}
	roots := []root{}
	if filepath.IsAbs(cwd) && !strings.HasPrefix(cwd, `\\`) {
		roots = append(roots,
			root{filepath.Join(cwd, ".agents", "skills"), "项目", true},
			root{filepath.Join(cwd, ".agent", "skills"), "项目", true},
		)
	}
	if home != "" {
		roots = append(roots,
			root{filepath.Join(home, ".agents", "skills"), "个人", false},
			root{filepath.Join(home, ".gemini", "config", "skills"), "Gemini", false},
			root{filepath.Join(home, ".gemini", "antigravity", "builtin", "skills"), "内置", false},
		)
	}
	out := []skillSummary{}
	seen := map[string]bool{}
	for _, dir := range roots {
		entries, err := os.ReadDir(dir.path)
		if err != nil {
			continue
		}
		var projectRoot *os.Root
		if dir.project {
			projectRoot, err = os.OpenRoot(dir.path)
			if err != nil {
				continue
			}
		}
		for _, entry := range entries {
			if len(out) >= 512 {
				break
			}
			var item skillSummary
			var ok bool
			if dir.project {
				if !entry.IsDir() {
					continue
				}
				item, ok = readSkill(projectRoot, filepath.Join(entry.Name(), "SKILL.md"), dir.label)
			} else {
				// User-installed catalogs may use directory junctions. Confine each
				// manifest to its resolved skill folder, never follow a project link.
				path, err := filepath.EvalSymlinks(filepath.Join(dir.path, entry.Name()))
				if err != nil || strings.HasPrefix(path, `\\`) {
					continue
				}
				rel, err := filepath.Rel(home, path)
				if err != nil || !filepath.IsLocal(rel) {
					continue
				}
				leaf, err := os.OpenRoot(path)
				if err != nil {
					continue
				}
				item, ok = readSkill(leaf, "SKILL.md", dir.label)
				leaf.Close()
			}
			k := strings.ToLower(item.Name)
			if ok && !seen[k] {
				seen[k] = true
				out = append(out, item)
			}
		}
		if projectRoot != nil {
			projectRoot.Close()
		}
	}
	sort.Slice(out, func(i, j int) bool {
		li, lj := strings.ToLower(out[i].Name), strings.ToLower(out[j].Name)
		if li != lj {
			return li < lj
		}
		return out[i].Name < out[j].Name
	})
	return out
}

func (s *Server) cachedSkills(key string, force bool, build func() []skillSummary) []skillSummary {
	now := time.Now()
	if !force {
		s.skillMu.Lock()
		if ent, ok := s.skillCache[key]; ok && now.Before(ent.expires) {
			cp := append([]skillSummary(nil), ent.items...)
			s.skillMu.Unlock()
			return cp
		}
		s.skillMu.Unlock()
	}
	items := build()
	s.skillMu.Lock()
	if s.skillCache == nil {
		s.skillCache = map[string]skillCacheEntry{}
	}
	if len(s.skillCache) >= skillCacheLimit {
		for k, ent := range s.skillCache {
			if !now.Before(ent.expires) {
				delete(s.skillCache, k)
			}
		}
		if len(s.skillCache) >= skillCacheLimit {
			clear(s.skillCache)
		}
	}
	s.skillCache[key] = skillCacheEntry{
		items:   append([]skillSummary(nil), items...),
		expires: now.Add(skillCacheTTL),
	}
	s.skillMu.Unlock()
	return items
}

func wantsSkillRefresh(r *http.Request) bool {
	v := strings.TrimSpace(r.URL.Query().Get("refresh"))
	return v == "1" || strings.EqualFold(v, "true")
}

func (s *Server) handleGlobalSkills(w http.ResponseWriter, r *http.Request) {
	if _, ok := sourceOf(r); !ok {
		writeError(w, http.StatusBadRequest, "bad_source", "source 只能是 desktop")
		return
	}
	home, _ := os.UserHomeDir()
	items := s.cachedSkills("global:"+home, wantsSkillRefresh(r), func() []skillSummary {
		return catalog(home, "")
	})
	writeJSON(w, http.StatusOK, items)
}

func (s *Server) handleSkills(w http.ResponseWriter, r *http.Request) {
	src, ok := sourceOf(r)
	cid := r.PathValue("cid")
	if !ok || !artifacts.ValidCID(cid) {
		writeError(w, http.StatusBadRequest, "bad_session", "会话无效")
		return
	}
	home, _ := os.UserHomeDir()
	items := s.cachedSkills("session:"+string(src)+":"+cid+":"+home, wantsSkillRefresh(r), func() []skillSummary {
		ctx, cancel := context.WithTimeout(r.Context(), 15*time.Second)
		defer cancel()
		cwd := ""
		if s.cfg.Engine != nil {
			rows, err := s.cfg.Engine.List(ctx, src)
			if err == nil {
				for _, row := range rows {
					if row.CID == cid {
						cwd = row.CWD
						break
					}
				}
			}
		}
		return catalog(home, cwd)
	})
	writeJSON(w, http.StatusOK, items)
}
