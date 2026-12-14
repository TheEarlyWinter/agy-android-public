package server

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"mime"
	"mime/multipart"
	"net/http"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"time"

	"agy-android/bridge/internal/acp"
	"agy-android/bridge/internal/artifacts"
	"agy-android/bridge/internal/auth"
	"agy-android/shared/protocol"
)

// ProtocolMajor is the wire version the phone checks.
const ProtocolMajor = 1

func (s *Server) handleHealth(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, map[string]bool{"ok": true})
}

func (s *Server) handlePair(w http.ResponseWriter, r *http.Request) {
	var req protocol.PairRequest
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4<<10)).Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, "bad_json", "配对请求格式不正确")
		return
	}
	resp, err := s.cfg.Auth.Pair(req)
	if err != nil {
		status := http.StatusUnauthorized
		if errors.Is(err, auth.ErrNoWindow) {
			status = http.StatusForbidden
		}
		writeError(w, status, "pair_failed", err.Error())
		return
	}
	s.log.Printf("paired device %s (%s)", resp.DeviceID, req.DeviceName)
	writeJSON(w, http.StatusOK, resp)
}

func (s *Server) handleMeta(w http.ResponseWriter, r *http.Request) {
	ctx, cancel := context.WithTimeout(r.Context(), 60*time.Second)
	defer cancel()
	models, levels, modes := s.cfg.Engine.Catalog(ctx)
	if len(levels) == 0 {
		levels = defaultThoughtLevels()
	}
	if len(modes) == 0 {
		modes = defaultModes()
	}
	meta := protocol.Meta{
		Sources:       s.cfg.Engine.Availability(ctx),
		AppName:       s.cfg.AppName,
		Hostname:      s.cfg.HostName,
		ProtocolMajor: ProtocolMajor,
		Models:        models,
		ThoughtLevels: levels,
		Modes:         modes,
	}
	if s.cfg.ApprovalPolicy != nil {
		meta.ApprovalPolicy = s.cfg.ApprovalPolicy()
	}
	if len(models) > 0 {
		meta.DefaultModel = models[0].ID
	}
	meta.DefaultCWD, meta.RecentCWDs = s.metaCWDs(ctx)
	writeJSON(w, http.StatusOK, meta)
}

// recentCwdsMax caps the phone's suggestion row: long enough to cover a
// week of projects, short enough to stay one scroll row on a phone.
const recentCwdsMax = 12

// metaCWDs answers the new-session sheet's shortcut question: which folder
// would the host pick by itself, and which ones has it used lately.
//
// The session list is the only authoritative source of "a directory the
// host actually worked in" — every row carries its CWD and its UpdatedMs —
// so it is read newest-first. Anything that goes wrong (no agent, a slow
// RPC, an old bridge that reports no CWD) degrades to "no suggestions":
// the sheet keeps its editable field, and /meta never fails because of a
// nicety. Availability() has already warmed the agent by this point, so
// session/list is a cheap RPC rather than a spawn.
func (s *Server) metaCWDs(parent context.Context) (defaultCWD string, recent []string) {
	if s.cfg.Engine == nil {
		return "", nil
	}
	ctx, cancel := context.WithTimeout(parent, 10*time.Second)
	defer cancel()
	list, err := s.cfg.Engine.List(ctx, protocol.SourceDesktop)
	if err == nil {
		recent = mergeRecentCWDs(list, recentCwdsMax)
	}
	if len(recent) > 0 {
		// The newest real folder is a better default than wherever the
		// daemon happens to be running from.
		return recent[0], recent
	}
	if wd, err := os.Getwd(); err == nil && usableCWD(wd) {
		return acp.NormalizeHostCWD(wd), nil
	}
	return "", nil
}

// mergeRecentCWDs is the pure half of metaCWDs: newest session first,
// duplicates collapsed to their newest use (case-folded, because the same
// Windows folder can be reported with either case), unusable entries
// dropped, capped at limit.
func mergeRecentCWDs(list []protocol.SessionSummary, limit int) []string {
	if limit <= 0 {
		return nil
	}
	sorted := make([]protocol.SessionSummary, len(list))
	copy(sorted, list)
	sort.SliceStable(sorted, func(i, j int) bool {
		return sorted[i].UpdatedMs > sorted[j].UpdatedMs
	})
	out := make([]string, 0, limit)
	seen := make(map[string]struct{}, limit)
	for _, row := range sorted {
		dir := acp.NormalizeHostCWD(row.CWD)
		if !usableCWD(dir) {
			continue
		}
		key := strings.ToLower(dir)
		if _, dup := seen[key]; dup {
			continue
		}
		seen[key] = struct{}{}
		out = append(out, dir)
		if len(out) >= limit {
			break
		}
	}
	if len(out) == 0 {
		return nil
	}
	return out
}

// usableCWD rejects the directories that are noise in a shortcut row:
// empty strings, filesystem roots, and the throwaway trees (the OS temp
// dir, Go's build/test scratch dirs) where probe sessions live. The check
// is lexical on purpose — stat()ing a dead network share would stall the
// whole /meta response.
func usableCWD(dir string) bool {
	clean := acp.NormalizeHostCWD(dir)
	if clean == "" {
		return false
	}
	if clean == "." || clean == string(filepath.Separator) || clean == `\` || clean == "/" {
		return false
	}
	if vol := filepath.VolumeName(clean); vol != "" && clean == vol+string(filepath.Separator) {
		return false
	}
	lower := strings.ToLower(clean)
	if tmp := strings.ToLower(strings.TrimSpace(filepath.Clean(os.TempDir()))); tmp != "" && tmp != "." {
		if lower == tmp || strings.HasPrefix(lower, tmp+string(filepath.Separator)) {
			return false
		}
	}
	for _, seg := range strings.Split(lower, string(filepath.Separator)) {
		// Go's test scratch dirs (…/go-build…/b001) and the bridge's own
		// one-off probe folders.
		if strings.Contains(seg, "go-build") || strings.HasPrefix(seg, "tmp.") || seg == "temp" || seg == "tmp" {
			return false
		}
	}
	return true
}

func defaultThoughtLevels() []protocol.ConfigOption {
	return []protocol.ConfigOption{
		{ID: "low", Name: "Low"},
		{ID: "medium", Name: "Medium"},
		{ID: "high", Name: "High"},
		{ID: "xhigh", Name: "Extra"},
	}
}

func defaultModes() []protocol.ConfigOption {
	return []protocol.ConfigOption{
		{ID: "default", Name: "Default"},
		{ID: "accept-edits", Name: "Accept edits"},
		{ID: "plan", Name: "Plan"},
	}
}

// handleActivity is the phone home screen's one-shot inbox (phase 10, step
// 10.1): every outstanding approval/question, every running turn, and the
// bridge's clock. It reads the manager's in-memory pending set and turn
// registry only — no session is opened and no agent call is made — so the
// phone can refresh its badges and "today" list as often as it likes.
func (s *Server) handleActivity(w http.ResponseWriter, r *http.Request) {
	perms, questions := s.cfg.Engine.AllPending()
	running := s.cfg.Engine.RunningSessions()
	resp := protocol.ActivityResponse{
		Permissions: perms,
		Questions:   questions,
		Running:     running,
		ServerNowMs: time.Now().UnixMilli(),
	}
	writeJSON(w, http.StatusOK, resp.Normalize())
}

func (s *Server) handleSessions(w http.ResponseWriter, r *http.Request) {
	src, ok := sourceOf(r)
	if !ok {
		writeError(w, http.StatusBadRequest, "bad_source", "source 只能是 desktop")
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 90*time.Second)
	defer cancel()
	list, err := s.cfg.Engine.List(ctx, src)
	if err != nil {
		writeError(w, http.StatusBadGateway, "list_failed", err.Error())
		return
	}
	writeJSON(w, http.StatusOK, list)
}

// handleSessionMeta is the phone's pin / rename / archive write (v1.5.0, F5):
// PATCH /api/v1/sessions/{cid}/meta with a three-state body. It changes
// presentation metadata only — nothing under brain/<cid> is ever touched, so
// an archived conversation is always one PATCH away from coming back.
func (s *Server) handleSessionMeta(w http.ResponseWriter, r *http.Request) {
	if _, ok := sourceOf(r); !ok {
		writeError(w, http.StatusBadRequest, "bad_source", "source 只能是 desktop")
		return
	}
	cid := r.PathValue("cid")
	if !artifacts.ValidCID(cid) {
		writeError(w, http.StatusBadRequest, "bad_cid", "会话 id 必须是 UUID")
		return
	}
	eng, ok := s.cfg.Engine.(sessionMetaEngine)
	if !ok {
		writeError(w, http.StatusNotImplemented, "meta_unsupported", "当前引擎不支持会话元数据")
		return
	}
	var patch acp.SessionMetaPatch
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 8<<10)).Decode(&patch); err != nil {
		writeError(w, http.StatusBadRequest, "bad_json", "会话设置请求格式不正确")
		return
	}
	meta, err := eng.PatchSessionMeta(protocol.SourceDesktop, cid, patch)
	if err != nil {
		writeError(w, http.StatusInternalServerError, "meta_failed", err.Error())
		return
	}
	writeJSON(w, http.StatusOK, meta)
}

func (s *Server) handleCreateSession(w http.ResponseWriter, r *http.Request) {
	var req protocol.CreateSessionRequest
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, s.cfg.MaxBody)).Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, "bad_json", "新建会话请求格式不正确")
		return
	}
	if !req.Source.Valid() {
		writeError(w, http.StatusBadRequest, "bad_source", "source 只能是 desktop")
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 90*time.Second)
	defer cancel()
	resp, err := s.cfg.Engine.New(ctx, req.Source, req.CWD, req.Model)
	if err != nil {
		writeError(w, http.StatusBadGateway, "new_session_failed", err.Error())
		return
	}
	writeJSON(w, http.StatusOK, resp)
}

func (s *Server) handleHistory(w http.ResponseWriter, r *http.Request) {
	src, ok := sourceOf(r)
	if !ok {
		writeError(w, http.StatusBadRequest, "bad_source", "source 只能是 desktop")
		return
	}
	cid := r.PathValue("cid")
	if !artifacts.ValidCID(cid) {
		writeError(w, http.StatusBadRequest, "bad_cid", "会话 id 必须是 UUID")
		return
	}
	q, err := parseHistoryQuery(r)
	if err != nil {
		writeError(w, http.StatusBadRequest, "bad_history_query", err.Error())
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 180*time.Second)
	defer cancel()
	hist, err := s.cfg.Engine.HistoryQuery(ctx, src, cid, q)
	if err != nil {
		writeError(w, http.StatusBadGateway, "history_failed", err.Error())
		return
	}
	writeJSON(w, http.StatusOK, hist)
}

// parseHistoryQuery reads the paging parameters of the history endpoint:
// since_seq (incremental cursor), before_seq (page ending before it) and
// limit (tail page size). All optional; absent means the legacy fetch.
func parseHistoryQuery(r *http.Request) (acp.HistoryQuery, error) {
	var q acp.HistoryQuery
	for _, p := range []struct {
		name string
		set  func(int64)
	}{
		{"since_seq", func(v int64) { q.SinceSeq = v }},
		{"before_seq", func(v int64) { q.BeforeSeq = v }},
	} {
		if v := r.URL.Query().Get(p.name); v != "" {
			n, err := strconv.ParseInt(v, 10, 64)
			if err != nil || n < 0 {
				return q, fmt.Errorf("%s 必须是 >=0 的整数", p.name)
			}
			p.set(n)
		}
	}
	if v := r.URL.Query().Get("limit"); v != "" {
		n, err := strconv.Atoi(v)
		if err != nil || n <= 0 || n > 5000 {
			return q, fmt.Errorf("limit 必须是 1..5000 的整数")
		}
		q.Limit = n
	}
	return q, nil
}

func (s *Server) handleConfig(w http.ResponseWriter, r *http.Request) {
	src, ok := sourceOf(r)
	if !ok {
		writeError(w, http.StatusBadRequest, "bad_source", "source 只能是 desktop")
		return
	}
	cid := r.PathValue("cid")
	if !artifacts.ValidCID(cid) {
		writeError(w, http.StatusBadRequest, "bad_cid", "会话 id 必须是 UUID")
		return
	}
	var req protocol.SessionConfigRequest
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, s.cfg.MaxBody)).Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, "bad_json", "配置请求格式不正确")
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 60*time.Second)
	defer cancel()
	cfg, err := s.cfg.Engine.Config(ctx, src, cid, req)
	if err != nil {
		writeError(w, http.StatusBadGateway, "config_failed", err.Error())
		return
	}
	writeJSON(w, http.StatusOK, cfg)
}

// permissionResolveRequest is the body of
// POST /api/v1/sessions/{cid}/permissions/{requestId}/resolve (v1.5.0 F6).
// It exists so the phone's notification buttons can answer a card without
// opening the app: the same ResolvePermission the WebSocket path calls, so
// the resolved frame still fans out to every other client from the manager.
type permissionResolveRequest struct {
	Source   string `json:"source,omitempty"`
	OptionID string `json:"optionId"`
}

func (s *Server) handleResolvePermission(w http.ResponseWriter, r *http.Request) {
	cid := r.PathValue("cid")
	if !artifacts.ValidCID(cid) {
		writeError(w, http.StatusBadRequest, "bad_cid", "会话 id 必须是 UUID")
		return
	}
	requestID := strings.TrimSpace(r.PathValue("requestId"))
	if requestID == "" || len(requestID) > 200 {
		writeError(w, http.StatusBadRequest, "bad_request", "审批 id 不能为空")
		return
	}
	var req permissionResolveRequest
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, s.cfg.MaxBody)).Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, "bad_json", "审批请求格式不正确")
		return
	}
	optionID := strings.TrimSpace(req.OptionID)
	if optionID == "" {
		writeError(w, http.StatusBadRequest, "bad_option", "optionId 不能为空")
		return
	}
	src := protocol.SourceDesktop
	if q := strings.TrimSpace(req.Source); q != "" {
		src = protocol.Source(q)
		if !src.Valid() {
			writeError(w, http.StatusBadRequest, "bad_source", "source 只能是 desktop")
			return
		}
	}
	if err := s.cfg.Engine.ResolvePermission(src, cid, requestID, optionID); err != nil {
		// A card that is already answered, expired with its turn, or gone
		// with a restarted agent is terminal for this call: the phone's
		// notification must not keep offering buttons for it.
		if errors.Is(err, acp.ErrPendingExpired) {
			writeError(w, http.StatusConflict, "already_resolved", "该审批已失效或已处理")
			return
		}
		writeError(w, http.StatusBadRequest, "bad_option", err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]bool{"ok": true, "resolved": true})
}

func (s *Server) handleUpload(w http.ResponseWriter, r *http.Request) {
	cid := r.PathValue("cid")
	if !artifacts.ValidCID(cid) {
		writeError(w, http.StatusBadRequest, "bad_cid", "会话 id 必须是 UUID")
		return
	}
	// The auth middleware already capped the whole body at
	// s.cfg.Uploads + uploadEnvelopeSlack. readUploadPayload turns either wire
	// shape into the image bytes plus the Content-Type that described them.
	payload, err := readUploadPayload(r, s.cfg.Uploads)
	if err != nil {
		// A broken envelope gets a precise message; a read failure keeps the
		// historical one. Both are the same 400 bad_body the route always sent.
		// An oversized multipart part is the one exception: it is 413, exactly
		// like an oversized raw body.
		switch {
		case errors.Is(err, errUploadTooLarge):
			writeError(w, http.StatusRequestEntityTooLarge, "too_large", "附件超过 15MB 上限")
		case errors.Is(err, errUploadMalformed) || errors.Is(err, errUploadNoFile):
			writeError(w, http.StatusBadRequest, "bad_body", err.Error())
		default:
			writeError(w, http.StatusBadRequest, "bad_body", "读取图片失败")
		}
		return
	}
	data, dataCT := payload.Data, payload.ContentType
	if len(data) == 0 {
		writeError(w, http.StatusBadRequest, "empty", "请求体为空")
		return
	}
	if int64(len(data)) > s.cfg.Uploads {
		writeError(w, http.StatusRequestEntityTooLarge, "too_large", "附件超过 15MB 上限")
		return
	}
	// Pictures keep the exact pre-1.5.0 gate. A payload that is not a picture
	// may still be a document, but only when the multipart part carried a
	// name on the extension allowlist with honest bytes behind it (v1.5.0).
	kind := acp.KindImage
	mimeType := normalizeImageMIME(dataCT, data)
	name := acp.SanitizeFileName(payload.Filename)
	ext := ""
	if mimeType == "" {
		doc, ok := acp.ClassifyDocument(payload.Filename, dataCT, data)
		if !ok {
			writeError(w, http.StatusUnsupportedMediaType, "bad_mime",
				"只支持图片或 PDF / 文本 / 代码文件")
			return
		}
		kind, mimeType, name, ext = acp.KindFile, doc.MIME, doc.Name, doc.Ext
	}

	id := "att_" + randomHex(12)
	if err := os.MkdirAll(s.uploadsDir(), 0o700); err != nil {
		writeError(w, http.StatusInternalServerError, "store_failed", err.Error())
		return
	}
	base := filepath.Join(s.uploadsDir(), id)
	if err := os.WriteFile(base+".bin", data, 0o600); err != nil {
		writeError(w, http.StatusInternalServerError, "store_failed", err.Error())
		return
	}
	meta, err := json.Marshal(storedUpload{
		MIME: mimeType, Bytes: int64(len(data)), CID: cid,
		CreatedAtMs: time.Now().UnixMilli(),
		Name:        name, Kind: kind, Ext: ext,
	})
	if err != nil {
		writeError(w, http.StatusInternalServerError, "store_failed", err.Error())
		return
	}
	if err := os.WriteFile(base+".json", meta, 0o600); err != nil {
		writeError(w, http.StatusInternalServerError, "store_failed", err.Error())
		return
	}
	writeJSON(w, http.StatusOK, protocol.UploadResponse{
		AttachmentID: id, MIME: mimeType, Bytes: int64(len(data)), Name: name, Kind: kind,
	})
}

// storedUpload is one attachment's .json sidecar. It is a pure superset of the
// pre-1.5.0 shape ({mime, bytes, cid, createdAtMs}): older readers ignore the
// new keys, and a picture simply leaves name/kind/ext empty or "image"/"".
type storedUpload struct {
	MIME        string `json:"mime"`
	Bytes       int64  `json:"bytes"`
	CID         string `json:"cid"`
	CreatedAtMs int64  `json:"createdAtMs"`
	Name        string `json:"name,omitempty"`
	Kind        string `json:"kind,omitempty"`
	Ext         string `json:"ext,omitempty"`
}

func (s *Server) handleMonitor(w http.ResponseWriter, r *http.Request) {
	src, ok := sourceOf(r)
	if !ok {
		writeError(w, http.StatusBadRequest, "bad_source", "source 只能是 desktop")
		return
	}
	cid := strings.TrimSpace(r.URL.Query().Get("cid"))
	if cid != "" && !artifacts.ValidCID(cid) {
		writeError(w, http.StatusBadRequest, "bad_cid", "会话 id 必须是 UUID")
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 60*time.Second)
	defer cancel()
	status := s.cfg.Monitor.Status(ctx, src, cid)
	writeJSON(w, http.StatusOK, status)
}

func (s *Server) handleArtifacts(w http.ResponseWriter, r *http.Request) {
	src, ok := sourceOf(r)
	if !ok {
		writeError(w, http.StatusBadRequest, "bad_source", "source 只能是 desktop")
		return
	}
	cid := strings.TrimSpace(r.URL.Query().Get("cid"))
	if !artifacts.ValidCID(cid) {
		writeError(w, http.StatusBadRequest, "bad_cid", "会话 id 必须是 UUID")
		return
	}
	list, err := s.cfg.Artifacts.List(src, cid)
	if err != nil {
		status := http.StatusBadGateway
		if errors.Is(err, artifacts.ErrNotFound) || errors.Is(err, artifacts.ErrUnsafePath) {
			status = http.StatusNotFound
		}
		writeError(w, status, "artifacts_failed", err.Error())
		return
	}
	body, err := json.Marshal(list)
	if err != nil {
		writeError(w, http.StatusInternalServerError, "artifacts_failed", err.Error())
		return
	}
	etag := etagFor(string(body))
	if matchesETag(r, etag) {
		w.WriteHeader(http.StatusNotModified)
		return
	}
	w.Header().Set("ETag", etag)
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Content-Length", strconv.Itoa(len(body)))
	_, _ = w.Write(body)
}

func (s *Server) handleArtifactFile(w http.ResponseWriter, r *http.Request) {
	src, ok := sourceOf(r)
	if !ok {
		writeError(w, http.StatusBadRequest, "bad_source", "source 只能是 desktop")
		return
	}
	cid := r.PathValue("cid")
	rel := strings.TrimPrefix(r.PathValue("relpath"), "/")
	if rel == "" {
		writeError(w, http.StatusBadRequest, "bad_path", "缺少产物路径")
		return
	}
	if !artifacts.ValidCID(cid) {
		writeError(w, http.StatusBadRequest, "bad_cid", "会话 id 必须是 UUID")
		return
	}

	width := 0
	if v := r.URL.Query().Get("thumb"); v != "" {
		n, err := strconv.Atoi(v)
		if err != nil || n <= 0 || n > 2048 {
			writeError(w, http.StatusBadRequest, "bad_thumb", "thumb 必须是 1..2048")
			return
		}
		width = n
	}

	if width > 0 {
		data, mimeType, err := s.cfg.Artifacts.Thumb(src, cid, rel, width)
		if err == nil {
			// Strong validator from the source file itself: same name,
			// same width, new contents => new tag.
			etag := etagFor(cid, rel, strconv.Itoa(width), strconv.Itoa(len(data)))
			if _, info, rerr := s.cfg.Artifacts.Resolve(src, cid, rel); rerr == nil && info != nil {
				etag = etagFor(cid, rel, strconv.Itoa(width), info.ModTime().UTC().Format(time.RFC3339Nano), strconv.FormatInt(info.Size(), 10))
			}
			if matchesETag(r, etag) {
				w.WriteHeader(http.StatusNotModified)
				return
			}
			w.Header().Set("ETag", etag)
			w.Header().Set("Content-Type", mimeType)
			w.Header().Set("Cache-Control", "private, max-age=60")
			w.Header().Set("X-Content-Type-Options", "nosniff")
			w.Header().Set("Content-Length", strconv.Itoa(len(data)))
			if r.Method != http.MethodHead {
				_, _ = w.Write(data)
			}
			return
		}
		if !errors.Is(err, artifacts.ErrNoThumb) {
			status := http.StatusNotFound
			if errors.Is(err, artifacts.ErrUnsafePath) {
				status = http.StatusForbidden
			}
			writeError(w, status, "artifact_failed", err.Error())
			return
		}
		// fall through: serve the original file
	}

	path, info, err := s.cfg.Artifacts.Resolve(src, cid, rel)
	if err != nil {
		status := http.StatusNotFound
		if errors.Is(err, artifacts.ErrUnsafePath) {
			status = http.StatusForbidden
		}
		writeError(w, status, "artifact_failed", err.Error())
		return
	}
	etag := etagFor(cid, rel, strconv.FormatInt(info.ModTime().UnixNano(), 10), strconv.FormatInt(info.Size(), 10))
	if matchesETag(r, etag) {
		w.WriteHeader(http.StatusNotModified)
		return
	}
	f, err := os.Open(path)
	if err != nil {
		writeError(w, http.StatusInternalServerError, "open_failed", err.Error())
		return
	}
	defer f.Close()

	w.Header().Set("ETag", etag)
	w.Header().Set("X-Content-Type-Options", "nosniff")
	if ct := contentTypeFor(path); ct != "" {
		w.Header().Set("Content-Type", ct)
	}
	// http.ServeContent implements Range, If-Range and If-Modified-Since.
	http.ServeContent(w, r, filepath.Base(path), info.ModTime(), f)
}

// ---------------------------------------------------------------------------
// small helpers
// ---------------------------------------------------------------------------

func etagFor(parts ...string) string {
	sum := sha256.Sum256([]byte(strings.Join(parts, "|")))
	return `"` + hex.EncodeToString(sum[:8]) + `"`
}

func matchesETag(r *http.Request, etag string) bool {
	for _, candidate := range strings.Split(r.Header.Get("If-None-Match"), ",") {
		if strings.TrimSpace(candidate) == etag {
			return true
		}
	}
	return false
}

func contentTypeFor(path string) string {
	switch strings.ToLower(filepath.Ext(path)) {
	case ".md", ".txt":
		return "text/plain; charset=utf-8"
	case ".json":
		return "application/json; charset=utf-8"
	case ".html":
		return "text/html; charset=utf-8"
	case ".svg":
		return "image/svg+xml"
	case ".png":
		return "image/png"
	case ".jpg", ".jpeg":
		return "image/jpeg"
	case ".webp":
		return "image/webp"
	case ".gif":
		return "image/gif"
	case ".pdf":
		return "application/pdf"
	}
	if ct := mime.TypeByExtension(filepath.Ext(path)); ct != "" {
		return ct
	}
	return "application/octet-stream"
}

// errUploadMalformed / errUploadNoFile are the two ways a multipart upload can
// be unusable before any content check runs. Both map to 400 bad_body, never to
// 415: a broken envelope is not a wrong image type.
var (
	errUploadMalformed = errors.New("multipart 请求格式不正确")
	errUploadNoFile    = errors.New("multipart 请求缺少文件分段")
	// errUploadTooLarge is the multipart counterpart of the payload-size check:
	// the envelope parsed fine, the file inside it is simply bigger than the
	// route allows. It maps to 413 too_large, never to the 400 bad_body the
	// other two produce — same answer the raw-body path has always given.
	errUploadTooLarge = errors.New("multipart 文件分段超过大小上限")
)

// isMultipartUpload reports whether this request carries a
// multipart/form-data body — the shape the Compose client posts. The auth
// middleware uses it to decide whether the /upload read cap may carry the
// envelope slack; a bare binary upload never does.
func isMultipartUpload(r *http.Request) bool {
	mediaType, _, err := mime.ParseMediaType(r.Header.Get("Content-Type"))
	return err == nil && mediaType == "multipart/form-data"
}

// uploadPayload is what one /upload request carried: the payload bytes, the
// Content-Type that described exactly those bytes (so the MIME gate keeps
// sniffing the payload instead of the envelope), and the client's file name —
// multipart only. The legacy raw-body shape simply has no name, which is what
// keeps it on the picture-only path.
type uploadPayload struct {
	Data        []byte
	ContentType string
	Filename    string
}

// readUploadPayload returns the raw bytes of an upload request together with
// the Content-Type that described exactly those bytes, so the MIME gate can
// keep sniffing the payload instead of the envelope.
//
// Two wire shapes are accepted:
//
//   - multipart/form-data — what the Compose client sends (OkHttp
//     MultipartBody.FORM). The part's own Content-Type wins over the request
//     header, because the request header only says
//     "multipart/form-data; boundary=…".
//   - anything else — the legacy raw binary body, handled byte for byte as
//     before: same reader, same limit, same declared Content-Type.
//
// limit applies to the payload only; the multipart wrapper is not charged
// against it, but nothing larger than limit+1 is ever buffered from a part.
//
// Two contracts this function owns, both spelled out here because neither is
// visible from the wire alone:
//
//  1. Field name. The client contract is field name "file" — what
//     OkHttp's addFormDataPart("file", filename, part) emits. That part is
//     used whenever it exists. If no part is named "file", the fallback is the
//     FIRST part that is both non-empty and carries a filename; parts without
//     a filename (plain form fields) never qualify.
//  2. No file part at all. A well-formed multipart body that holds only
//     non-file fields is 400 bad_body ("multipart 请求缺少文件分段"), not
//     415 bad_mime: the envelope was fine, there was simply no image in it.
//     The pre-multipart code answered 415 here because it sniffed the
//     boundary lines as text/plain — that misdiagnosis is what this fix
//     retires.
//  3. Oversized payload. A file part bigger than limit is errUploadTooLarge,
//     which every caller maps to 413 too_large — the same answer the raw-body
//     path gives. It is decided here, where the bytes are capped, so no
//     handler has to re-derive it from len(data). A part that is not payload
//     (no filename, not named "file") is never size-checked; it is skipped.
func readUploadPayload(r *http.Request, limit int64) (uploadPayload, error) {
	header := r.Header.Get("Content-Type")
	if mediaType, params, err := mime.ParseMediaType(header); err == nil && mediaType == "multipart/form-data" {
		return readMultipartPayload(r.Body, params["boundary"], limit)
	}
	data, err := io.ReadAll(io.LimitReader(r.Body, limit+1))
	return uploadPayload{Data: data, ContentType: header}, err
}

// readMultipartPayload picks the image out of a multipart body: the first part
// named "file", else the first non-empty part that carries a filename. Extra
// form fields (and parts without a filename) are skipped, which is what makes
// an unknown leading field harmless.
func readMultipartPayload(body io.Reader, boundary string, limit int64) (uploadPayload, error) {
	if boundary == "" {
		return uploadPayload{}, errUploadMalformed
	}
	mr := multipart.NewReader(body, boundary)
	var fallback *uploadPayload
	for {
		part, err := mr.NextPart()
		if errors.Is(err, io.EOF) {
			break
		}
		if err != nil {
			return uploadPayload{}, errUploadMalformed
		}
		partCT := part.Header.Get("Content-Type")
		partName := part.FileName()
		// One byte over the limit is enough to answer "too large" without
		// buffering a whole oversized body; the file itself is never written
		// until every check below has passed.
		data, err := io.ReadAll(io.LimitReader(part, limit+1))
		_ = part.Close()
		if err != nil {
			return uploadPayload{}, errUploadMalformed
		}
		// Only the payload part is size-checked: a stray long form field is
		// skipped exactly as before, so an unknown leading field with a big
		// value cannot turn into a 413.
		isFile := part.FormName() == "file"
		hasPayloadShape := isFile || partName != ""
		if !hasPayloadShape {
			continue
		}
		if int64(len(data)) > limit {
			// The oversize verdict belongs here, where the bytes were capped,
			// not to whichever handler happens to check len() afterwards: the
			// route maps this to 413 (never 400), the same answer a raw body
			// bigger than the limit has always produced.
			return uploadPayload{}, errUploadTooLarge
		}
		if isFile {
			return uploadPayload{Data: data, ContentType: partCT, Filename: partName}, nil
		}
		if fallback == nil && len(data) > 0 {
			fallback = &uploadPayload{Data: data, ContentType: partCT, Filename: partName}
		}
	}
	if fallback == nil {
		return uploadPayload{}, errUploadNoFile
	}
	return *fallback, nil
}

func normalizeImageMIME(declared string, data []byte) string {
	declared = strings.ToLower(strings.TrimSpace(strings.Split(declared, ";")[0]))
	sniffed := strings.ToLower(http.DetectContentType(data))
	ok := func(m string) bool {
		switch m {
		case "image/png", "image/jpeg", "image/webp", "image/gif":
			return true
		}
		return false
	}
	if ok(declared) && ok(sniffed) {
		// jpeg and png are detected reliably; trust the sniffer when they
		// disagree on the exact subtype.
		if declared == sniffed || (strings.HasPrefix(declared, "image/") && strings.HasPrefix(sniffed, "image/")) {
			return sniffed
		}
	}
	if ok(sniffed) {
		return sniffed
	}
	return ""
}

func randomHex(n int) string {
	b := make([]byte, n)
	if _, err := rand.Read(b); err != nil {
		return strconv.FormatInt(time.Now().UnixNano(), 16)
	}
	return hex.EncodeToString(b)
}
