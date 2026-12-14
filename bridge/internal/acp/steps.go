package acp

// The desktop agent's step list ("todo"): the checklists the desktop app draws
// at the bottom of the chat while it works. Two channels carry it and both are
// full replacements, never diffs:
//
//	disk   PLANNER_RESPONSE.tool_calls[i] {name:"update_steps", args:{steps:[…]}}
//	live   session/update {sessionUpdate:"plan", entries:[…]}          (ACP)
//	       session/update {sessionUpdate:"tool_call", name:"update_steps"} (ACP)
//
// The shapes differ, so every entry point funnels through the same two
// decoders below and stores protocol.TodoStep. args.steps is an array in
// 39/39 real calls on this machine, but the plan also describes a doubly
// encoded JSON string; both are accepted because it costs one branch.

import (
	"bytes"
	"encoding/json"
	"strings"

	"agy-android/shared/protocol"
)

// updateStepsTool is the tool name the desktop writes its checklist with.
const updateStepsTool = "update_steps"

// isUpdateStepsTool reports whether a tool call carries the step list.
func isUpdateStepsTool(name string) bool {
	return strings.EqualFold(strings.TrimSpace(name), updateStepsTool)
}

// normalizeStepStatus folds the spellings the host uses into the five values
// the wire contract allows. An unknown value is passed through verbatim (the
// phone draws it as pending) — the bridge must not invent progress.
func normalizeStepStatus(status string) string {
	s := strings.TrimSpace(status)
	switch strings.ToLower(s) {
	case protocol.StepPending, "todo", "open", "not_started", "notstarted", "queued", "waiting":
		return protocol.StepPending
	case protocol.StepInProgress, "inprogress", "in-progress", "running", "active", "doing", "started":
		return protocol.StepInProgress
	case protocol.StepDone, "completed", "complete", "success", "succeeded", "finished":
		return protocol.StepDone
	case protocol.StepSkipped, "skip", "ignored":
		return protocol.StepSkipped
	case protocol.StepFailed, "failure", "error", "errored", "cancelled", "canceled":
		return protocol.StepFailed
	}
	return s
}

// decodeTodoSteps turns one `steps` JSON value into the wire list. raw may be
// an array of {title|content|name, status} objects or a JSON string holding
// that array (the doubly encoded form). A null/absent/unparseable value yields
// nil, which callers read as "this record carries no step list".
func decodeTodoSteps(raw []byte) []protocol.TodoStep {
	raw = bytes.TrimSpace(raw)
	if len(raw) == 0 || bytes.Equal(raw, []byte("null")) {
		return nil
	}
	// Doubly encoded: the whole value is a quoted JSON document.
	if raw[0] == '"' {
		var inner string
		if json.Unmarshal(raw, &inner) != nil {
			return nil
		}
		return decodeTodoSteps([]byte(inner))
	}
	if raw[0] != '[' {
		return nil
	}
	var rows []map[string]json.RawMessage
	if json.Unmarshal(raw, &rows) != nil {
		return nil
	}
	out := make([]protocol.TodoStep, 0, len(rows))
	for _, row := range rows {
		title := jsonFieldString(row, "title", "content", "name", "step", "text")
		status := jsonFieldString(row, "status")
		if title == "" && status == "" {
			continue // an empty row is noise, not a checklist item
		}
		out = append(out, protocol.TodoStep{Title: title, Status: normalizeStepStatus(status)})
	}
	if len(out) == 0 {
		return nil
	}
	return out
}

// jsonFieldString returns the first non-empty string among names, matched
// case-insensitively (the host writes lower-case keys, ACP plan entries use
// lower-case "content").
func jsonFieldString(row map[string]json.RawMessage, names ...string) string {
	for _, name := range names {
		for actual, v := range row {
			if !strings.EqualFold(actual, name) {
				continue
			}
			var s string
			if json.Unmarshal(v, &s) == nil {
				return strings.TrimSpace(s)
			}
		}
	}
	return ""
}

// stepsFromToolArgs pulls the step list out of a tool call's arguments. Both
// keys the host uses are tried: `args` and `rawInput` (ACP sends rawInput for
// tools whose args it could not normalise).
func stepsFromToolArgs(args, rawInput json.RawMessage) []protocol.TodoStep {
	for _, raw := range []json.RawMessage{args, rawInput} {
		if steps := stepsFromArgsObject(raw); steps != nil {
			return steps
		}
	}
	return nil
}

// stepsFromArgsObject finds the "steps" member of one arguments object and
// decodes it. A whole-object string encoding is unwrapped first.
func stepsFromArgsObject(raw json.RawMessage) []protocol.TodoStep {
	raw = bytes.TrimSpace(raw)
	if len(raw) == 0 || bytes.Equal(raw, []byte("null")) {
		return nil
	}
	if raw[0] == '"' {
		var inner string
		if json.Unmarshal(raw, &inner) != nil {
			return nil
		}
		return stepsFromArgsObject(json.RawMessage(inner))
	}
	if raw[0] != '{' {
		return nil
	}
	var obj map[string]json.RawMessage
	if json.Unmarshal(raw, &obj) != nil {
		return nil
	}
	for key, v := range obj {
		if strings.EqualFold(key, "steps") {
			return decodeTodoSteps(v)
		}
	}
	return nil
}

// decodePlanEntries maps a `plan` session update's entries to the wire list.
// ACP plan entries are {content, priority, status}; the phone's TodoStep is
// {title, status}, so content becomes the title.
func decodePlanEntries(raw json.RawMessage) []protocol.TodoStep {
	return decodeTodoSteps(raw)
}

// cloneSteps detaches a step list from the state that owns it, so a caller
// can hand it to a frame without sharing the slice the reader keeps editing.
func cloneSteps(in []protocol.TodoStep) []protocol.TodoStep {
	if in == nil {
		return nil
	}
	out := make([]protocol.TodoStep, len(in))
	copy(out, in)
	return out
}

// sameSteps reports whether two lists are identical, which is what decides
// whether a new update is worth broadcasting.
func sameSteps(a, b []protocol.TodoStep) bool {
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
