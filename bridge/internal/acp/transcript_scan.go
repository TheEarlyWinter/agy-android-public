package acp

// A byte-level scanner for one transcript line.
//
// Why not encoding/json: measured on this machine, `json.Unmarshal` into even
// a four-field struct runs at ~20 MB/s on these records, which is 362 ms for
// the 17,711-line real session — six times over the phase's 60 ms red line.
// The records are flat objects whose values are strings, one small integer and
// two optional arrays, so a scanner that slices instead of reflecting is worth
// writing: it produces the same values (proved by a test that decodes the
// whole real session both ways and compares) at a fraction of the cost.
//
// Rules that keep it safe:
//   - every value it does not recognise makes it give up on the line, and the
//     caller falls back to encoding/json;
//   - keys are matched by exact bytes, so an unknown field is skipped by
//     scanning to the end of its value, never guessed at;
//   - a string is returned as its raw bytes when it holds no escape at all
//     (the common case for paths and short text) and unescaped otherwise;
//   - content that the chat never renders in full (a tool's output, a system
//     row) is only unescaped up to a cap, which is where most of the time
//     goes on a real session.

import (
	"bytes"
	"encoding/json"
	"unicode/utf16"
	"unicode/utf8"

	"agy-android/shared/protocol"
)

// Content caps, by record type: what the timeline can actually show.
const (
	contentCapTool     = 8 << 10  // a tool card shows at most 4 KiB of output
	contentCapSystem   = 16 << 10 // only a "Task id ..." marker is looked for
	contentCapUser     = 256 << 10
	contentCapModel    = 1 << 20
	contentCapThinking = 1 << 20
)

// transcriptRow is one decoded record in plain Go values: what apply() needs,
// produced either by the scanner or by the encoding/json fallback.
type transcriptRow struct {
	Type      string
	Source    string
	Status    string
	StepIndex int
	CreatedAt string
	// Model is the record's top-level model id (PLANNER_RESPONSE rows
	// carry e.g. "gemini-4-neon-high"); the newest one backfills a cold
	// bridge's session config (v1.4.1, fix 6.2).
	Model     string
	Content   string
	Thinking  string
	Error     string
	ToolCalls []transcriptToolCall
	Media     []transcriptReaderMedia
}

// transcriptWire is the tolerant decoder's shape: Content stays raw so an
// unexpected type cannot fail the whole record.
type transcriptWire struct {
	Type      string                  `json:"type"`
	Source    string                  `json:"source"`
	Status    string                  `json:"status"`
	StepIndex int                     `json:"step_index"`
	CreatedAt string                  `json:"created_at"`
	Model     string                  `json:"model"`
	Content   json.RawMessage         `json:"content"`
	Thinking  string                  `json:"thinking"`
	Error     string                  `json:"error"`
	ToolCalls []transcriptToolCall    `json:"tool_calls"`
	Media     []transcriptReaderMedia `json:"media"`
}

// decodeTranscriptRow is the slow, always-correct path.
func decodeTranscriptRow(line []byte) (transcriptRow, error) {
	var w transcriptWire
	if err := json.Unmarshal(line, &w); err != nil {
		return transcriptRow{}, err
	}
	return transcriptRow{
		Type: w.Type, Source: w.Source, Status: w.Status, StepIndex: w.StepIndex,
		CreatedAt: w.CreatedAt, Model: w.Model, Content: recordText(w.Content), Thinking: w.Thinking,
		Error: w.Error, ToolCalls: w.ToolCalls, Media: w.Media,
	}, nil
}

func skipSpace(b []byte, i int) int {
	for i < len(b) {
		switch b[i] {
		case ' ', '\t', '\r', '\n':
			i++
		default:
			return i
		}
	}
	return i
}

// scanTranscriptRow parses one line. ok is false for anything it is not sure
// about (unknown shape, malformed bytes, a duplicate key it cannot order), and
// the caller then decodes with encoding/json instead.
func scanTranscriptRow(line []byte) (transcriptRow, bool) {
	var row transcriptRow
	i := skipSpace(line, 0)
	if i >= len(line) || line[i] != '{' {
		return row, false
	}
	i++
	sawType := false
	for {
		i = skipSpace(line, i)
		if i >= len(line) {
			return row, false
		}
		if line[i] == '}' {
			i++
			break
		}
		if line[i] == ',' {
			i++
			continue
		}
		if line[i] != '"' {
			return row, false
		}
		key, next, ok := scanRawString(line, i)
		if !ok {
			return row, false
		}
		i = skipSpace(line, next)
		if i >= len(line) || line[i] != ':' {
			return row, false
		}
		i = skipSpace(line, i+1)

		switch {
		case bytes.Equal(key, []byte("type")):
			v, next, ok := scanStringValue(line, i, len(line))
			if !ok {
				return row, false
			}
			row.Type = v
			sawType = true
			i = next
		case bytes.Equal(key, []byte("status")):
			v, next, ok := scanStringValue(line, i, 256)
			if !ok {
				return row, false
			}
			row.Status = v
			i = next
		case bytes.Equal(key, []byte("source")):
			v, next, ok := scanStringValue(line, i, 256)
			if !ok {
				return row, false
			}
			row.Source = v
			i = next
		case bytes.Equal(key, []byte("created_at")):
			v, next, ok := scanStringValue(line, i, 128)
			if !ok {
				return row, false
			}
			row.CreatedAt = v
			i = next
		case bytes.Equal(key, []byte("model")):
			v, next, ok := scanStringValue(line, i, 128)
			if !ok {
				return row, false
			}
			row.Model = v
			i = next
		case bytes.Equal(key, []byte("step_index")):
			v, next, ok := scanInt(line, i)
			if !ok {
				return row, false
			}
			row.StepIndex = v
			i = next
		case bytes.Equal(key, []byte("content")):
			cap := contentCapFor(row.Type, sawType)
			v, next, ok := scanStringValue(line, i, cap)
			if !ok {
				return row, false
			}
			row.Content = v
			i = next
		case bytes.Equal(key, []byte("thinking")):
			v, next, ok := scanStringValue(line, i, contentCapThinking)
			if !ok {
				return row, false
			}
			row.Thinking = v
			i = next
		case bytes.Equal(key, []byte("error")):
			v, next, ok := scanStringValue(line, i, 4<<10)
			if !ok {
				return row, false
			}
			row.Error = v
			i = next
		case bytes.Equal(key, []byte("tool_calls")):
			calls, next, ok := scanToolCalls(line, i)
			if !ok {
				return row, false
			}
			row.ToolCalls = calls
			i = next
		case bytes.Equal(key, []byte("media")):
			start := i
			next, ok := skipJSONValue(line, i)
			if !ok {
				return row, false
			}
			if err := json.Unmarshal(line[start:next], &row.Media); err != nil {
				return row, false
			}
			i = next
		default:
			next, ok := skipJSONValue(line, i)
			if !ok {
				return row, false
			}
			i = next
		}
	}
	if skipSpace(line, i) != len(line) {
		return row, false // trailing garbage
	}
	return row, true
}

// contentCapFor picks the unescape budget for a `content` value. When the type
// has not been seen yet the full budget is used: the field order is stable in
// real data, but a reordered line must decode correctly, not quickly.
func contentCapFor(typ string, known bool) int {
	if !known {
		return contentCapModel
	}
	switch typ {
	case "GENERIC", "VIEW_FILE", "LIST_DIRECTORY":
		// A tool result, whatever the host called the row: the card shows at
		// most 4 KiB of it, so unescaping more is pure waste (a VIEW_FILE row
		// carries a whole source file).
		return contentCapTool
	case "SYSTEM_MESSAGE":
		return contentCapSystem
	case "CHECKPOINT":
		return 4 << 10 // never rendered
	case "USER_INPUT":
		return contentCapUser
	default:
		return contentCapModel
	}
}

// scanRawString returns the RAW bytes between the quotes (escapes intact) and
// the index just past the closing quote.
func scanRawString(b []byte, i int) ([]byte, int, bool) {
	if i >= len(b) || b[i] != '"' {
		return nil, i, false
	}
	start := i + 1
	for j := start; j < len(b); j++ {
		switch b[j] {
		case '\\':
			j++
		case '"':
			return b[start:j], j + 1, true
		}
	}
	return nil, i, false
}

// scanStringValue returns the decoded string (unescaped) and the index past
// the closing quote. limit caps how many raw bytes are unescaped; the rest of
// the value is skipped.
func scanStringValue(b []byte, i, limit int) (string, int, bool) {
	raw, next, ok := scanRawString(b, i)
	if !ok {
		return "", i, false
	}
	if bytes.IndexByte(raw, '\\') < 0 {
		// No escapes at all: the slice IS the value, no copy. Trim at a UTF-8
		// rune boundary so capping a CJK string never splits a multibyte rune.
		if limit > 0 && len(raw) > limit {
			raw = trimUTF8Bytes(raw, limit)
		}
		return string(raw), next, true
	}
	out, ok := unescapeLimited(raw, limit)
	if !ok {
		return "", i, false
	}
	return out, next, true
}

// trimUTF8Bytes returns the longest prefix of b of at most limit bytes that
// does not end in the middle of a multibyte UTF-8 rune.
func trimUTF8Bytes(b []byte, limit int) []byte {
	if limit <= 0 || len(b) <= limit {
		return b
	}
	n := limit
	for n > 0 && !utf8.RuneStart(b[n]) {
		n--
	}
	return b[:n]
}

// scanInt parses a small non-negative integer at i.
func scanInt(b []byte, i int) (int, int, bool) {
	start := i
	val := 0
	for i < len(b) && b[i] >= '0' && b[i] <= '9' {
		val = val*10 + int(b[i]-'0')
		if val > 1<<30 {
			return 0, start, false
		}
		i++
	}
	if i == start {
		return 0, start, false
	}
	return val, i, true
}

// skipJSONValue advances past one JSON value of any shape.
func skipJSONValue(b []byte, i int) (int, bool) {
	i = skipSpace(b, i)
	if i >= len(b) {
		return i, false
	}
	switch b[i] {
	case '"':
		_, next, ok := scanRawString(b, i)
		return next, ok
	case '{', '[':
		depth := 0
		for i < len(b) {
			switch b[i] {
			case '"':
				_, next, ok := scanRawString(b, i)
				if !ok {
					return i, false
				}
				i = next
				continue
			case '{', '[':
				depth++
			case '}', ']':
				depth--
				if depth == 0 {
					return i + 1, true
				}
			}
			i++
		}
		return i, false
	default:
		start := i
		for i < len(b) {
			c := b[i]
			if c == ',' || c == '}' || c == ']' || c == ' ' || c == '\t' || c == '\r' || c == '\n' {
				break
			}
			i++
		}
		if i == start {
			return start, false
		}
		return i, true
	}
}

// unescapeLimited decodes JSON escapes, stopping after limit bytes of output.
// A truncated result is still valid text (the caller only ever wants a prefix
// of these values), so hitting the limit is not an error.
func unescapeLimited(raw []byte, limit int) (string, bool) {
	if limit <= 0 {
		limit = len(raw)
	}
	out := make([]byte, 0, len(raw))
	for i := 0; i < len(raw); {
		if len(out) >= limit {
			break
		}
		// Copy the escape-free run in one append: real content is long plain
		// text between a few \n and \" escapes, so per-byte copies spend most
		// of the time on the part that needs no work at all.
		if j := bytes.IndexByte(raw[i:], '\\'); j > 0 {
			out = append(out, raw[i:i+j]...)
			i += j
			continue
		} else if j < 0 {
			out = append(out, raw[i:]...)
			break
		}
		if i+1 >= len(raw) {
			return "", false
		}
		switch raw[i+1] {
		case '"':
			out = append(out, '"')
			i += 2
		case '\\':
			out = append(out, '\\')
			i += 2
		case '/':
			out = append(out, '/')
			i += 2
		case 'b':
			out = append(out, '\b')
			i += 2
		case 'f':
			out = append(out, '\f')
			i += 2
		case 'n':
			out = append(out, '\n')
			i += 2
		case 'r':
			out = append(out, '\r')
			i += 2
		case 't':
			out = append(out, '\t')
			i += 2
		case 'u':
			r, next, ok := decodeUnicodeEscape(raw, i)
			if !ok {
				return "", false
			}
			out = utf8.AppendRune(out, r)
			i = next
		default:
			return "", false
		}
	}
	return string(out), true
}

// decodeUnicodeEscape decodes \uXXXX at i, joining a surrogate pair when the
// next escape is its low half.
func decodeUnicodeEscape(raw []byte, i int) (rune, int, bool) {
	if i+6 > len(raw) || raw[i] != '\\' || raw[i+1] != 'u' {
		return 0, i, false
	}
	hi, ok := hex4(raw[i+2 : i+6])
	if !ok {
		return 0, i, false
	}
	r := rune(hi)
	next := i + 6
	if utf16.IsSurrogate(r) {
		if next+6 <= len(raw) && raw[next] == '\\' && raw[next+1] == 'u' {
			if lo, ok := hex4(raw[next+2 : next+6]); ok {
				if combined := utf16.DecodeRune(r, rune(lo)); combined != utf8.RuneError {
					return combined, next + 6, true
				}
			}
		}
		return utf8.RuneError, next, true
	}
	return r, next, true
}

func hex4(b []byte) (int, bool) {
	v := 0
	for _, c := range b {
		v <<= 4
		switch {
		case c >= '0' && c <= '9':
			v |= int(c - '0')
		case c >= 'a' && c <= 'f':
			v |= int(c-'a') + 10
		case c >= 'A' && c <= 'F':
			v |= int(c-'A') + 10
		default:
			return 0, false
		}
	}
	return v, true
}

// ---------------------------------------------------------------------------
// tool calls and their arguments
// ---------------------------------------------------------------------------

// transcriptToolCall is one tool_calls[] element. Only the name and the
// arguments the phone renders are kept: decoding the args object generically
// costs ~230ms on the benchmark session, and it is decoded once per call
// either way.
type transcriptToolCall struct {
	Name string
	Args transcriptArgs
}

// transcriptArgs is the fixed set of tool arguments that reach the UI.
// Target/Replacement keep only a prefix (a whole-file replacement is hundreds
// of kilobytes while the diff card shows 8 KiB), which is where the rest of the
// savings come from.
type transcriptArgs struct {
	Path        string
	Command     string
	Target      string
	Replacement string
	Edits       []transcriptEdit
	HasEdits    bool
	// Steps is the update_steps checklist (see steps.go), already folded into
	// the wire shape. nil for every other tool call.
	Steps []protocol.TodoStep
	// Questions is the readable rendering of an ask_question call's
	// questions (v1.4.1): history cards show this instead of the raw,
	// sometimes doubly-escaped args JSON. Empty for every other tool.
	Questions string
	// stepsRaw is the undecoded `steps` value the scanner keeps so the two
	// parse paths (scanner and encoding/json) share one decoder.
	stepsRaw []byte
}

type transcriptEdit struct {
	Target      string
	Replacement string
}

const (
	argCapPath  = 4 << 10
	argCapText  = 16 << 10 // diff previews are capped at 8 KiB per side
	argCapEdits = 32
)

// UnmarshalJSON keeps the slow path and the scanner producing the same type:
// encoding/json fills Name and delegates Args to the same parser.
func (tc *transcriptToolCall) UnmarshalJSON(b []byte) error {
	var w struct {
		Name string          `json:"name"`
		Args json.RawMessage `json:"args"`
	}
	if err := json.Unmarshal(b, &w); err != nil {
		return err
	}
	tc.Name = w.Name
	tc.Args = parseTranscriptArgs(w.Args)
	return nil
}

// parseTranscriptArgs reads the args object, falling back to a generic decode
// for anything the scanner refuses.
func parseTranscriptArgs(raw []byte) transcriptArgs {
	if len(raw) == 0 {
		return transcriptArgs{}
	}
	// ask_question arguments: render the questions readably for the
	// history card (v1.4.1). The "uestion" probe covers both the
	// "questions" and "Questions" spellings without a full decode on
	// every other tool call.
	var questionSummary string
	if bytes.Contains(raw, []byte("uestion")) {
		questionSummary = askQuestionsSummary(raw)
	}
	if args, ok := scanArgsObject(raw); ok {
		args.Steps = decodeTodoSteps(args.stepsRaw)
		args.Questions = questionSummary
		return args
	}
	// A whole-object string encoding ({"Path":...} as a JSON string) is the
	// shape the plan described; unwrap it once and try again.
	trimmed := bytes.TrimSpace(raw)
	if len(trimmed) > 1 && trimmed[0] == '"' {
		if s, ok := unescapeLimited(trimmed[1:len(trimmed)-1], 0); ok {
			if args, ok := scanArgsObject([]byte(s)); ok {
				args.Questions = questionSummary
				return args
			}
		}
	}
	var m map[string]json.RawMessage
	if json.Unmarshal(raw, &m) != nil {
		return transcriptArgs{}
	}
	var args transcriptArgs
	pick := func(keys ...string) string {
		for _, k := range keys {
			for actual, v := range m {
				if bytes.EqualFold([]byte(actual), []byte(k)) {
					if s := unquoteToolArg(v); s != "" {
						return s
					}
				}
			}
		}
		return ""
	}
	args.Path = pick("Path", "path", "TargetFile", "targetFile", "AbsolutePath", "File", "file")
	args.Command = pick("CommandLine", "Command", "Cmd", "command")
	args.Target = pick("Target", "target")
	args.Replacement = pick("Replacement", "replacement")
	for key, v := range m {
		if bytes.EqualFold([]byte(key), []byte("steps")) {
			args.Steps = decodeTodoSteps(v)
			break
		}
	}
	args.Questions = questionSummary
	return args
}

// scanArgsObject walks one flat args object and keeps the fields the UI shows.
func scanArgsObject(b []byte) (transcriptArgs, bool) {
	var args transcriptArgs
	i := skipSpace(b, 0)
	if i >= len(b) || b[i] != '{' {
		return args, false
	}
	i++
	for {
		i = skipSpace(b, i)
		if i >= len(b) {
			return args, false
		}
		if b[i] == '}' {
			i++
			break
		}
		if b[i] == ',' {
			i++
			continue
		}
		if b[i] != '"' {
			return args, false
		}
		key, next, ok := scanRawString(b, i)
		if !ok {
			return args, false
		}
		i = skipSpace(b, next)
		if i >= len(b) || b[i] != ':' {
			return args, false
		}
		i = skipSpace(b, i+1)

		switch {
		case equalKey(key, "Path", "path", "TargetFile", "targetFile", "AbsolutePath", "File", "file"):
			v, next, ok := scanStringValue(b, i, argCapPath)
			if !ok {
				return args, false
			}
			args.Path = unwrapQuoted(v)
			i = next
		case equalKey(key, "CommandLine", "Command", "Cmd", "commandLine", "command"):
			v, next, ok := scanStringValue(b, i, argCapText)
			if !ok {
				return args, false
			}
			args.Command = unwrapQuoted(v)
			i = next
		case equalKey(key, "Target", "target"):
			v, next, ok := scanStringValue(b, i, argCapText)
			if !ok {
				return args, false
			}
			args.Target = unwrapQuoted(v)
			i = next
		case equalKey(key, "Replacement", "replacement"):
			v, next, ok := scanStringValue(b, i, argCapText)
			if !ok {
				return args, false
			}
			args.Replacement = unwrapQuoted(v)
			i = next
		case equalKey(key, "Edits", "edits"):
			edits, next, ok := scanEdits(b, i)
			if !ok {
				return args, false
			}
			args.Edits = edits
			args.HasEdits = true
			i = next
		case equalKey(key, "Steps", "steps"):
			// Keep the raw value (an array, or a JSON string holding one) and
			// let decodeTodoSteps fold it into the wire shape: the checklist
			// is small, so the extra copy costs nothing and one decoder
			// serves both parse paths.
			start := i
			next, ok := skipJSONValue(b, i)
			if !ok {
				return args, false
			}
			args.stepsRaw = append([]byte(nil), b[start:next]...)
			i = next
		default:
			next, ok := skipJSONValue(b, i)
			if !ok {
				return args, false
			}
			i = next
		}
	}
	return args, true
}

// scanEdits reads [{Target, Replacement}, ...], the multi-edit form.
func scanEdits(b []byte, i int) ([]transcriptEdit, int, bool) {
	i = skipSpace(b, i)
	if i >= len(b) || b[i] != '[' {
		return nil, i, false
	}
	i++
	var out []transcriptEdit
	for {
		i = skipSpace(b, i)
		if i >= len(b) {
			return nil, i, false
		}
		if b[i] == ']' {
			return out, i + 1, true
		}
		if b[i] == ',' {
			i++
			continue
		}
		if b[i] != '{' {
			next, ok := skipJSONValue(b, i)
			if !ok {
				return nil, i, false
			}
			i = next
			continue
		}
		if len(out) >= argCapEdits {
			next, ok := skipJSONValue(b, i)
			if !ok {
				return nil, i, false
			}
			i = next
			continue
		}
		i++
		var e transcriptEdit
		for {
			i = skipSpace(b, i)
			if i >= len(b) {
				return nil, i, false
			}
			if b[i] == '}' {
				i++
				break
			}
			if b[i] == ',' {
				i++
				continue
			}
			if b[i] != '"' {
				next, ok := skipJSONValue(b, i)
				if !ok {
					return nil, i, false
				}
				i = next
				continue
			}
			key, next, ok := scanRawString(b, i)
			if !ok {
				return nil, i, false
			}
			i = skipSpace(b, next)
			if i >= len(b) || b[i] != ':' {
				return nil, i, false
			}
			i = skipSpace(b, i+1)
			if equalKey(key, "Target", "target") {
				v, next, ok := scanStringValue(b, i, argCapText)
				if !ok {
					return nil, i, false
				}
				e.Target = unwrapQuoted(v)
				i = next
				continue
			}
			if equalKey(key, "Replacement", "replacement") {
				v, next, ok := scanStringValue(b, i, argCapText)
				if !ok {
					return nil, i, false
				}
				e.Replacement = unwrapQuoted(v)
				i = next
				continue
			}
			next, ok = skipJSONValue(b, i)
			if !ok {
				return nil, i, false
			}
			i = next
		}
		out = append(out, e)
	}
}

// scanToolCalls reads the tool_calls array without going through reflection.
func scanToolCalls(b []byte, i int) ([]transcriptToolCall, int, bool) {
	i = skipSpace(b, i)
	if i >= len(b) || b[i] != '[' {
		return nil, i, false
	}
	i++
	var out []transcriptToolCall
	for {
		i = skipSpace(b, i)
		if i >= len(b) {
			return nil, i, false
		}
		if b[i] == ']' {
			return out, i + 1, true
		}
		if b[i] == ',' {
			i++
			continue
		}
		if b[i] != '{' {
			return nil, i, false
		}
		i++
		var tc transcriptToolCall
		for {
			i = skipSpace(b, i)
			if i >= len(b) {
				return nil, i, false
			}
			if b[i] == '}' {
				i++
				break
			}
			if b[i] == ',' {
				i++
				continue
			}
			if b[i] != '"' {
				return nil, i, false
			}
			key, next, ok := scanRawString(b, i)
			if !ok {
				return nil, i, false
			}
			i = skipSpace(b, next)
			if i >= len(b) || b[i] != ':' {
				return nil, i, false
			}
			i = skipSpace(b, i+1)
			switch {
			case equalKey(key, "name"):
				v, next, ok := scanStringValue(b, i, 256)
				if !ok {
					return nil, i, false
				}
				tc.Name = v
				i = next
			case equalKey(key, "args"):
				start := i
				next, ok := skipJSONValue(b, i)
				if !ok {
					return nil, i, false
				}
				tc.Args = parseTranscriptArgs(b[start:next])
				i = next
			default:
				next, ok := skipJSONValue(b, i)
				if !ok {
					return nil, i, false
				}
				i = next
			}
		}
		out = append(out, tc)
	}
}

// equalKey reports whether a raw JSON key matches any of these names exactly.
func equalKey(key []byte, names ...string) bool {
	for _, name := range names {
		if bytes.Equal(key, []byte(name)) {
			return true
		}
	}
	return false
}

// unwrapQuoted removes repeated pairs of wrapping quotes, which is how the
// host's doubly encoded argument values surface once the JSON layer is done.
func unwrapQuoted(s string) string {
	for i := 0; i < 2 && len(s) >= 2 && s[0] == '"' && s[len(s)-1] == '"'; i++ {
		var inner string
		if json.Unmarshal([]byte(s), &inner) != nil {
			break
		}
		s = inner
	}
	return s
}
