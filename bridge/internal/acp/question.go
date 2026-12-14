package acp

// ask_question parameter handling (v1.4.1, fix 4.3).
//
// Gate 0 (agy 1.5.29, measured 2026-12-11) locked the native channel: with
// clientCapabilities.elicitation.form declared, the front process turns an
// ask_question call into an `elicitation/create` request whose
// requestedSchema carries one property per question —
//
//	q1:       {type:"string", title:"<question>", oneOf:[{const:"1",title:"apple"}, …]}
//	q1_other: {type:"string", title:"Other", description:"Optional free-form answer to: …"}
//	q2:       {type:"array",  title:"<question>", items:{anyOf:[{const:"1",…}, …]}}  (multi-select)
//
// and accepts a form reply of {"action":"accept","content":{"q1":"1","q2":["1","2"]}}.
// The args-based parser below covers the session/request_permission shape
// (and transcript history), where the questions arrive as tool args in
// either an array or a stringified-JSON form.

import (
	"bytes"
	"encoding/json"
	"fmt"
	"sort"
	"strconv"
	"strings"

	"agy-android/shared/protocol"
)

// unwrapJSONValue peels one layer of string-quoting: the agent sometimes
// double-encodes a whole JSON document as a JSON string.
func unwrapJSONValue(raw json.RawMessage) json.RawMessage {
	raw = bytes.TrimSpace(raw)
	if len(raw) >= 2 && raw[0] == '"' {
		var s string
		if json.Unmarshal(raw, &s) == nil {
			return bytes.TrimSpace([]byte(s))
		}
	}
	return raw
}

// parseAskQuestions reads the questions of one ask_question call out of its
// args/rawInput (either may carry them; args wins). Accepted shapes:
//
//	{"questions":[{"question":"…","options":["a","b"],"is_multi_select":false}, …]}
//	{"questions":"[{\"question\":…}]"}          (stringified, as in some transcripts)
//	{"question":"…","options":[…]}             (single unwrapped question)
//	[{"question":…}, …]                        (bare array)
//
// Field aliases: question|prompt|text, is_multi_select|isMultiSelect|
// multi_select|multiSelect; options may be strings or {label|title|name,
// description} objects. Every item gets AllowCustom=true (the desktop UI
// always appends an "Other" row) and stable option ids "q<i>_opt<j>".
func parseAskQuestions(args, rawInput json.RawMessage) []protocol.QuestionItem {
	for _, raw := range []json.RawMessage{args, rawInput} {
		if items := askQuestionsFrom(raw); len(items) > 0 {
			return items
		}
	}
	return nil
}

func askQuestionsFrom(raw json.RawMessage) []protocol.QuestionItem {
	raw = unwrapJSONValue(raw)
	if len(raw) == 0 || bytes.Equal(raw, []byte("null")) {
		return nil
	}
	if raw[0] == '[' {
		return decodeAskQuestionItems(raw)
	}
	if raw[0] != '{' {
		return nil
	}
	var obj map[string]json.RawMessage
	if json.Unmarshal(raw, &obj) != nil {
		return nil
	}
	for key, v := range obj {
		if strings.EqualFold(key, "questions") {
			v = unwrapJSONValue(v)
			if len(v) > 0 && v[0] == '[' {
				return decodeAskQuestionItems(v)
			}
			return nil
		}
	}
	// Single unwrapped question object.
	if it, ok := decodeAskQuestionItem(obj, 0); ok {
		return []protocol.QuestionItem{it}
	}
	return nil
}

func decodeAskQuestionItems(raw json.RawMessage) []protocol.QuestionItem {
	var rows []map[string]json.RawMessage
	if json.Unmarshal(raw, &rows) != nil {
		return nil
	}
	var out []protocol.QuestionItem
	for _, row := range rows {
		if it, ok := decodeAskQuestionItem(row, len(out)); ok {
			out = append(out, it)
		}
	}
	return out
}

func decodeAskQuestionItem(row map[string]json.RawMessage, idx int) (protocol.QuestionItem, bool) {
	q := jsonFieldString(row, "question", "prompt", "text", "title")
	if q == "" {
		return protocol.QuestionItem{}, false
	}
	it := protocol.QuestionItem{
		ID:          strconv.Itoa(idx),
		Question:    q,
		MultiSelect: jsonFieldBool(row, "is_multi_select", "isMultiSelect", "multi_select", "multiSelect"),
		AllowCustom: true,
		Options:     []protocol.QuestionOption{},
	}
	for key, v := range row {
		if strings.EqualFold(key, "options") {
			it.Options = decodeAskOptions(unwrapJSONValue(v), idx)
			break
		}
	}
	return it, true
}

func decodeAskOptions(raw json.RawMessage, qIdx int) []protocol.QuestionOption {
	raw = bytes.TrimSpace(raw)
	if len(raw) == 0 || raw[0] != '[' {
		return []protocol.QuestionOption{}
	}
	var elems []json.RawMessage
	if json.Unmarshal(raw, &elems) != nil {
		return []protocol.QuestionOption{}
	}
	out := make([]protocol.QuestionOption, 0, len(elems))
	for _, el := range elems {
		el = unwrapJSONValue(el)
		var label, desc string
		if len(el) > 0 && el[0] == '{' {
			var obj map[string]json.RawMessage
			if json.Unmarshal(el, &obj) == nil {
				label = jsonFieldString(obj, "label", "title", "name", "text", "value")
				desc = jsonFieldString(obj, "description")
			}
		} else if json.Unmarshal(el, &label) != nil {
			label = strings.TrimSpace(string(el))
		}
		label = strings.TrimSpace(label)
		if label == "" {
			continue
		}
		out = append(out, protocol.QuestionOption{
			OptionID:    fmt.Sprintf("q%d_opt%d", qIdx, len(out)),
			Label:       label,
			Description: desc,
		})
	}
	return out
}

// jsonFieldBool reads the first boolean among names (case-insensitive keys);
// a string "true" is accepted because the host occasionally stringifies.
func jsonFieldBool(row map[string]json.RawMessage, names ...string) bool {
	for _, name := range names {
		for actual, v := range row {
			if !strings.EqualFold(actual, name) {
				continue
			}
			var b bool
			if json.Unmarshal(v, &b) == nil {
				return b
			}
			var s string
			if json.Unmarshal(v, &s) == nil {
				return strings.EqualFold(strings.TrimSpace(s), "true")
			}
		}
	}
	return false
}

// formatAskQuestionsSummary renders parsed questions as the readable text
// history cards show instead of the raw (sometimes doubly-escaped) JSON.
func formatAskQuestionsSummary(items []protocol.QuestionItem) string {
	if len(items) == 0 {
		return ""
	}
	var b strings.Builder
	for i, it := range items {
		if i > 0 {
			b.WriteString("\n")
		}
		b.WriteString("问题：")
		b.WriteString(truncate(it.Question, 200))
		if len(it.Options) > 0 {
			labels := make([]string, 0, len(it.Options))
			for _, o := range it.Options {
				labels = append(labels, truncate(o.Label, 100))
			}
			b.WriteString("\n选项：")
			b.WriteString(strings.Join(labels, "、"))
		}
	}
	return b.String()
}

// askQuestionsSummary is the transcript-history convenience: the readable
// rendering of one ask_question call's arguments.
func askQuestionsSummary(args json.RawMessage) string {
	return formatAskQuestionsSummary(parseAskQuestions(args, nil))
}

// matchQuestionOptionIndex finds the option a phone answer refers to, by
// option id first and then by label. -1 means "no such option" (the answer
// may still be an allowed custom text).
func matchQuestionOptionIndex(options []protocol.QuestionOption, val string) int {
	val = strings.TrimSpace(val)
	for i, o := range options {
		if o.OptionID == val {
			return i
		}
	}
	for i, o := range options {
		if o.Label == val {
			return i
		}
	}
	return -1
}

// ---------------------------------------------------------------------------
// elicitation/create (the native channel locked by Gate 0)
// ---------------------------------------------------------------------------

// elicitationConst is one oneOf/anyOf entry of a form property.
type elicitationConst struct {
	Const string
	Title string
}

// elicitationItem is one answered-able property of an elicitation form:
// the question key ("q1"), its free-form sibling ("q1_other", empty when
// the schema has none), whether it takes several values, and the const
// tokens in display order (index-aligned with the QuestionItem options).
type elicitationItem struct {
	Key      string
	OtherKey string
	Multi    bool
	Consts   []elicitationConst
}

type elicitationParams struct {
	SessionID     string
	ToolCallID    string
	Mode          string
	Message       string
	Props         map[string]elicitationProp
	PropertyOrder []string
}

type elicitationProp struct {
	Type        string
	Title       string
	Description string
	Options     []elicitationConst
}

func parseElicitationParams(raw json.RawMessage) (elicitationParams, error) {
	var wire struct {
		SessionID       string                       `json:"sessionId"`
		ToolCallID      string                       `json:"toolCallId"`
		Mode            string                       `json:"mode"`
		Message         string                       `json:"message"`
		RequestedSchema struct {
			Properties map[string]json.RawMessage `json:"properties"`
		} `json:"requestedSchema"`
	}
	var p elicitationParams
	if err := json.Unmarshal(raw, &wire); err != nil {
		return p, err
	}
	p.SessionID = wire.SessionID
	p.ToolCallID = wire.ToolCallID
	p.Mode = wire.Mode
	p.Message = wire.Message
	p.Props = make(map[string]elicitationProp, len(wire.RequestedSchema.Properties))
	for key, rawProp := range wire.RequestedSchema.Properties {
		prop, perr := decodeElicitationProp(rawProp)
		if perr != nil {
			continue
		}
		p.Props[key] = prop
		p.PropertyOrder = append(p.PropertyOrder, key)
	}
	sortElicitationKeys(p.PropertyOrder)
	return p, nil
}

func decodeElicitationProp(raw json.RawMessage) (elicitationProp, error) {
	var w struct {
		Type        string              `json:"type"`
		Title       string              `json:"title"`
		Description string              `json:"description"`
		OneOf       []elicitationConstW `json:"oneOf"`
		Enum        []json.RawMessage   `json:"enum"`
		Items       *struct {
			AnyOf []elicitationConstW `json:"anyOf"`
			OneOf []elicitationConstW `json:"oneOf"`
		} `json:"items"`
	}
	var prop elicitationProp
	if err := json.Unmarshal(raw, &w); err != nil {
		return prop, err
	}
	prop.Type = w.Type
	prop.Title = w.Title
	prop.Description = w.Description
	rawOpts := w.OneOf
	if len(rawOpts) == 0 && w.Items != nil {
		rawOpts = w.Items.AnyOf
		if len(rawOpts) == 0 {
			rawOpts = w.Items.OneOf
		}
	}
	for _, o := range rawOpts {
		c := elicitationConst{Const: constTokenString(o.Const), Title: strings.TrimSpace(o.Title)}
		if c.Title == "" {
			c.Title = c.Const
		}
		if c.Const != "" {
			prop.Options = append(prop.Options, c)
		}
	}
	if len(prop.Options) == 0 {
		for _, e := range w.Enum {
			tok := constTokenString(e)
			if tok != "" {
				prop.Options = append(prop.Options, elicitationConst{Const: tok, Title: tok})
			}
		}
	}
	return prop, nil
}

type elicitationConstW struct {
	Const json.RawMessage `json:"const"`
	Title string          `json:"title"`
}

func constTokenString(raw json.RawMessage) string {
	raw = bytes.TrimSpace(raw)
	if len(raw) == 0 {
		return ""
	}
	var s string
	if json.Unmarshal(raw, &s) == nil {
		return s
	}
	return string(raw)
}

// elicitationQuestionKey splits "q12"/"q12_other" into (12, isOther).
func elicitationQuestionKey(key string) (int, bool, bool) {
	if !strings.HasPrefix(key, "q") {
		return 0, false, false
	}
	rest := key[1:]
	other := false
	if strings.HasSuffix(rest, "_other") {
		other = true
		rest = strings.TrimSuffix(rest, "_other")
	}
	n, err := strconv.Atoi(rest)
	if err != nil || n <= 0 {
		return 0, false, false
	}
	return n, other, true
}

func sortElicitationKeys(keys []string) {
	sort.SliceStable(keys, func(i, j int) bool {
		ni, oi, oki := elicitationQuestionKey(keys[i])
		nj, oj, okj := elicitationQuestionKey(keys[j])
		if oki && okj {
			if ni != nj {
				return ni < nj
			}
			return !oi && oj
		}
		if oki != okj {
			return oki
		}
		return keys[i] < keys[j]
	})
}

// elicitationItems folds a form schema into its answerable items, in
// question order. A qN property with no const options (a free-text field)
// is not a choice item and is skipped — the phone card has nothing to pick.
func elicitationItems(p elicitationParams) []elicitationItem {
	var out []elicitationItem
	for _, key := range p.PropertyOrder {
		n, other, ok := elicitationQuestionKey(key)
		if !ok || other {
			continue
		}
		prop := p.Props[key]
		if len(prop.Options) == 0 {
			continue
		}
		it := elicitationItem{
			Key:    key,
			Multi:  strings.EqualFold(prop.Type, "array"),
			Consts: prop.Options,
		}
		if _, has := p.Props[key+"_other"]; has {
			it.OtherKey = key + "_other"
		}
		_ = n
		out = append(out, it)
	}
	return out
}

// questionFromElicitation builds the phone-facing Question for one
// elicitation form. Option ids are "<key>_opt<1-based index>" ("q1_opt1");
// the const tokens they map to live on the elicitationItems, which the
// caller keeps on the pending item for ResolveQuestion. The top-level
// fields mirror the first item, as with parseAskQuestions cards.
func questionFromElicitation(src protocol.Source, sessionID, requestID, message string, items []elicitationItem, props map[string]elicitationProp, atMs int64) protocol.Question {
	q := protocol.Question{
		ID:        requestID,
		Source:    src,
		SessionID: sessionID,
		Header:    strings.TrimSpace(message),
		AtMs:      atMs,
	}
	for _, it := range items {
		qi := protocol.QuestionItem{
			ID:          it.Key,
			Question:    strings.TrimSpace(props[it.Key].Title),
			MultiSelect: it.Multi,
			AllowCustom: it.OtherKey != "",
			Options:     make([]protocol.QuestionOption, 0, len(it.Consts)),
		}
		for i, c := range it.Consts {
			qi.Options = append(qi.Options, protocol.QuestionOption{
				OptionID: fmt.Sprintf("%s_opt%d", it.Key, i+1),
				Label:    c.Title,
			})
		}
		q.Items = append(q.Items, qi)
	}
	if len(q.Items) > 0 {
		first := q.Items[0]
		q.Question = first.Question
		q.MultiSelect = first.MultiSelect
		q.Options = first.Options
		q.AllowCustom = first.AllowCustom
	}
	if q.Question == "" {
		q.Question = firstNonEmpty(q.Header, "请选择")
	}
	if q.Options == nil {
		q.Options = []protocol.QuestionOption{}
	}
	return q
}
