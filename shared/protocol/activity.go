package protocol

import "encoding/json"

// PendingPermissionItem is one outstanding tool approval, flattened across
// every source so the phone can show a global inbox without opening each
// session first (phase 10, step 10.1). The CID is the session id, the title
// is best-effort (empty when the bridge never learned one).
type PendingPermissionItem struct {
	Source       Source            `json:"source"`
	CID          string            `json:"cid"`
	SessionTitle string            `json:"sessionTitle,omitempty"`
	Request      PermissionRequest `json:"request"`
}

// PendingQuestionItem is one outstanding agent question, flattened the same
// way as PendingPermissionItem.
type PendingQuestionItem struct {
	Source       Source   `json:"source"`
	CID          string   `json:"cid"`
	SessionTitle string   `json:"sessionTitle,omitempty"`
	Question     Question `json:"question"`
}

// RunningSessionItem is one session with a live turn on the bridge right now
// (audit A08 turn registry). StartedMs is when that turn registered.
type RunningSessionItem struct {
	Source    Source `json:"source"`
	CID       string `json:"cid"`
	Title     string `json:"title,omitempty"`
	StartedMs int64  `json:"startedMs"`
}

// ActivityResponse is the one-shot aggregate behind GET /api/v1/activity: every
// pending card of every source, every running turn, and the bridge's clock so
// the phone can bucket "today" without trusting its own timezone.
//
// The three slices are never null on the wire: a phone renders "nothing to do"
// from an empty array, and a null would make it check for both cases forever.
// MarshalJSON enforces that even for a zero value built by a caller that
// forgot to initialize the fields.
type ActivityResponse struct {
	Permissions []PendingPermissionItem `json:"permissions"`
	Questions   []PendingQuestionItem   `json:"questions"`
	Running     []RunningSessionItem    `json:"running"`
	ServerNowMs int64                   `json:"serverNowMs"`
}

// Normalize replaces nil slices with empty ones, so the wire form always
// carries [] instead of null. It returns the receiver for chaining.
func (a *ActivityResponse) Normalize() *ActivityResponse {
	if a.Permissions == nil {
		a.Permissions = []PendingPermissionItem{}
	}
	if a.Questions == nil {
		a.Questions = []PendingQuestionItem{}
	}
	if a.Running == nil {
		a.Running = []RunningSessionItem{}
	}
	return a
}

// MarshalJSON serializes the normalized response. It exists so that even a
// value assembled without Normalize (a test fixture, a future caller) still
// encodes the three collections as arrays. The alias type keeps the encoder
// from recursing back into this method.
func (a ActivityResponse) MarshalJSON() ([]byte, error) {
	type alias ActivityResponse
	norm := a
	norm.Normalize()
	return json.Marshal(alias(norm))
}
