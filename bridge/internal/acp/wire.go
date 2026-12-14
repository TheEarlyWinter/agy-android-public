package acp

import (
	"encoding/json"
	"strings"

	"agy-android/shared/protocol"
)

// ---------------------------------------------------------------------------
// initialize
// ---------------------------------------------------------------------------

type initializeResult struct {
	ProtocolVersion   int `json:"protocolVersion"`
	AgentCapabilities struct {
		LoadSession        bool `json:"loadSession"`
		PromptCapabilities struct {
			Image           bool `json:"image"`
			Audio           bool `json:"audio"`
			EmbeddedContext bool `json:"embeddedContext"`
		} `json:"promptCapabilities"`
	} `json:"agentCapabilities"`
	AgentInfo struct {
		Name    string `json:"name"`
		Version string `json:"version"`
	} `json:"agentInfo"`
}

// ---------------------------------------------------------------------------
// session/new, session/load
// ---------------------------------------------------------------------------

type modelInfo struct {
	ModelID string `json:"modelId"`
	Name    string `json:"name"`
}

type modelsState struct {
	AvailableModels []modelInfo `json:"availableModels"`
	CurrentModelID  string      `json:"currentModelId"`
}

type modeInfo struct {
	ID          string `json:"id"`
	Name        string `json:"name"`
	Description string `json:"description"`
}

type modesState struct {
	CurrentModeID  string     `json:"currentModeId"`
	AvailableModes []modeInfo `json:"availableModes"`
}

type configOptionValue struct {
	Value       string `json:"value"`
	Name        string `json:"name"`
	Description string `json:"description"`
}

type configOption struct {
	ID           string              `json:"id"`
	Name         string              `json:"name"`
	Category     string              `json:"category"`
	Type         string              `json:"type"`
	CurrentValue string              `json:"currentValue"`
	Options      []configOptionValue `json:"options"`
}

type sessionResult struct {
	SessionID     string         `json:"sessionId"`
	Models        *modelsState   `json:"models"`
	Modes         *modesState    `json:"modes"`
	ConfigOptions []configOption `json:"configOptions"`
}

type sessionListResult struct {
	Sessions []struct {
		SessionID string `json:"sessionId"`
		CWD       string `json:"cwd"`
		Title     string `json:"title"`
		UpdatedAt string `json:"updatedAt"`
	} `json:"sessions"`
}

// ---------------------------------------------------------------------------
// session/update
// ---------------------------------------------------------------------------

type contentBlock struct {
	Type     string `json:"type"`
	Text     string `json:"text,omitempty"`
	MimeType string `json:"mimeType,omitempty"`
	Data     string `json:"data,omitempty"`
	URI      string `json:"uri,omitempty"`
	Name     string `json:"name,omitempty"`
}

type toolContent struct {
	Type    string        `json:"type"`
	Content *contentBlock `json:"content,omitempty"`
	Path    string        `json:"path,omitempty"`
	OldText string        `json:"oldText,omitempty"`
	NewText string        `json:"newText,omitempty"`
}

// location is one file position the agent reports for a tool call.
type location struct {
	Path string `json:"path"`
	Line int    `json:"line,omitempty"`
}

type toolCallShape struct {
	ToolCallID string          `json:"toolCallId"`
	Title      string          `json:"title"`
	Kind       string          `json:"kind"`
	Status     string          `json:"status"`
	Name       string          `json:"name"`
	Args       json.RawMessage `json:"args"`
	RawInput   json.RawMessage `json:"rawInput"`
	Content    []toolContent   `json:"content"`
	Locations  []location      `json:"locations"`
}

// updateEnvelope is the common part of every session/update payload. The
// `content` field is kept raw because ACP uses the same key for two different
// shapes: a content block on message chunks and an array on tool calls.
type updateEnvelope struct {
	SessionUpdate string `json:"sessionUpdate"`

	Content json.RawMessage `json:"content,omitempty"`

	// tool_call / tool_call_update
	ToolCallID string          `json:"toolCallId,omitempty"`
	Title      string          `json:"title,omitempty"`
	Kind       string          `json:"kind,omitempty"`
	Status     string          `json:"status,omitempty"`
	Name       string          `json:"name,omitempty"`
	Args       json.RawMessage `json:"args,omitempty"`
	RawInput   json.RawMessage `json:"rawInput,omitempty"`

	// config_option_update / current_mode_update
	ConfigOptions []configOption `json:"configOptions,omitempty"`
	CurrentModeID string         `json:"currentModeId,omitempty"`

	// plan: the agent's step list as {content, priority, status} entries. Kept
	// raw and decoded by decodePlanEntries, so a shape the bridge does not
	// expect can never fail the whole envelope decode.
	Entries json.RawMessage `json:"entries,omitempty"`

	// usage_update
	Used int64 `json:"used,omitempty"`
	Size int64 `json:"size,omitempty"`
}

// updateEnvelopeFull carries the decoded content in whichever shape it had.
type updateEnvelopeFull struct {
	updateEnvelope
	Text        string        // set when content was a content block
	ToolContent []toolContent // set when content was an array
}

func decodeUpdate(raw json.RawMessage) (updateEnvelopeFull, bool) {
	var full updateEnvelopeFull
	if err := json.Unmarshal(raw, &full.updateEnvelope); err != nil {
		return updateEnvelopeFull{}, false
	}
	if full.SessionUpdate == "" {
		return updateEnvelopeFull{}, false
	}
	content := bytesTrimSpace(full.Content)
	if len(content) > 0 {
		switch content[0] {
		case '{':
			var block contentBlock
			if err := json.Unmarshal(content, &block); err == nil {
				full.Text = block.Text
			}
		case '[':
			var blocks []toolContent
			if err := json.Unmarshal(content, &blocks); err == nil {
				full.ToolContent = blocks
			}
		}
	}
	return full, true
}

func bytesTrimSpace(b []byte) []byte {
	for len(b) > 0 && (b[0] == ' ' || b[0] == '\t' || b[0] == '\r' || b[0] == '\n') {
		b = b[1:]
	}
	for len(b) > 0 {
		c := b[len(b)-1]
		if c != ' ' && c != '\t' && c != '\r' && c != '\n' {
			break
		}
		b = b[:len(b)-1]
	}
	return b
}

// ---------------------------------------------------------------------------
// session/request_permission
// ---------------------------------------------------------------------------

type permissionParams struct {
	SessionID string `json:"sessionId"`
	ToolCall  struct {
		ToolCallID string          `json:"toolCallId"`
		Title      string          `json:"title"`
		Kind       string          `json:"kind"`
		Status     string          `json:"status"`
		Name       string          `json:"name"`
		RawInput   json.RawMessage `json:"rawInput"`
		Args       json.RawMessage `json:"args"`
		Content    []toolContent   `json:"content"`
		Locations  []location      `json:"locations"`
	} `json:"toolCall"`
	Options []struct {
		OptionID string `json:"optionId"`
		Name     string `json:"name"`
		Kind     string `json:"kind"`
	} `json:"options"`
}

// ---------------------------------------------------------------------------
// Gemini-only filtering
// ---------------------------------------------------------------------------

// isGemini reports whether a model id belongs to the only family the bridge is
// allowed to expose. Orchestrator ids also start with "gemini-", so the single
// prefix check covers gemini-pro-orchestrator*.
func isGemini(id string) bool {
	return strings.HasPrefix(strings.ToLower(strings.TrimSpace(id)), "gemini-")
}

// toConfig maps an ACP session result to the phone-facing config, dropping
// non-Gemini models everywhere they appear.
func toConfig(res sessionResult) protocol.SessionConfig {
	cfg := protocol.SessionConfig{
		Models:        []protocol.ModelOption{},
		ThoughtLevels: []protocol.ConfigOption{},
		Modes:         []protocol.ConfigOption{},
	}
	if res.Models != nil {
		for _, m := range res.Models.AvailableModels {
			if !isGemini(m.ModelID) {
				continue
			}
			cfg.Models = append(cfg.Models, protocol.ModelOption{ID: m.ModelID, Name: m.Name})
		}
		if isGemini(res.Models.CurrentModelID) {
			cfg.Model = res.Models.CurrentModelID
		}
	}
	if res.Modes != nil {
		cfg.Mode = res.Modes.CurrentModeID
		for _, m := range res.Modes.AvailableModes {
			cfg.Modes = append(cfg.Modes, protocol.ConfigOption{ID: m.ID, Name: m.Name})
		}
	}
	for _, opt := range res.ConfigOptions {
		switch opt.Category {
		case "model", "model_id":
			cfg.Model = firstNonEmpty(cfg.Model, opt.CurrentValue)
			cfg.Models = cfg.Models[:0]
			for _, v := range opt.Options {
				if !isGemini(v.Value) {
					continue
				}
				cfg.Models = append(cfg.Models, protocol.ModelOption{ID: v.Value, Name: v.Name})
			}
			// currentValue may be the base id while availableModels carry the
			// thought-level suffix; keep the base id the option reports.
			if isGemini(opt.CurrentValue) {
				cfg.Model = opt.CurrentValue
			}
		case "thought_level", "thought":
			cfg.ThoughtLevel = opt.CurrentValue
			cfg.ThoughtLevels = cfg.ThoughtLevels[:0]
			for _, v := range opt.Options {
				cfg.ThoughtLevels = append(cfg.ThoughtLevels, protocol.ConfigOption{ID: v.Value, Name: v.Name})
			}
		case "mode":
			cfg.Mode = firstNonEmpty(opt.CurrentValue, cfg.Mode)
			cfg.Modes = cfg.Modes[:0]
			for _, v := range opt.Options {
				cfg.Modes = append(cfg.Modes, protocol.ConfigOption{ID: v.Value, Name: v.Name})
			}
		}
	}
	if len(cfg.Models) == 0 {
		// Fall back to the raw models list if configOptions was empty.
		if res.Models != nil {
			for _, m := range res.Models.AvailableModels {
				if isGemini(m.ModelID) {
					cfg.Models = append(cfg.Models, protocol.ModelOption{ID: m.ModelID, Name: m.Name})
				}
			}
		}
	}
	return cfg
}

// configAxis maps the phone's axis name to the ACP config id.
func configAxis(axis string) string {
	switch axis {
	case "model":
		return "model"
	case "thoughtLevel", "thought_level":
		return "thought_level"
	case "mode":
		return "mode"
	}
	return axis
}

// argString digs a human-readable string out of an args object. The agent
// sometimes double-encodes values ({"Path":"\"C:\\\\x\""}), so unquote twice.
func argString(raw json.RawMessage, keys ...string) string {
	if len(raw) == 0 {
		return ""
	}
	var m map[string]json.RawMessage
	if json.Unmarshal(raw, &m) != nil {
		return ""
	}
	for _, k := range keys {
		for actual, v := range m {
			if !strings.EqualFold(actual, k) {
				continue
			}
			var s string
			if json.Unmarshal(v, &s) != nil {
				continue
			}
			return unquoteTwice(s)
		}
	}
	return ""
}

func unquoteTwice(s string) string {
	for i := 0; i < 2; i++ {
		if len(s) >= 2 && s[0] == '"' && s[len(s)-1] == '"' {
			var out string
			if json.Unmarshal([]byte(s), &out) == nil {
				s = out
				continue
			}
		}
		break
	}
	return s
}

func firstNonEmpty(vals ...string) string {
	for _, v := range vals {
		if strings.TrimSpace(v) != "" {
			return v
		}
	}
	return ""
}
