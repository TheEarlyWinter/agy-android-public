package protocol

import (
	"encoding/json"
	"reflect"
	"strings"
	"testing"
)

// v1.1.1: Message.Images is a pure append. Legacy frames gain no key, new
// frames round-trip, and an old-shape JSON payload decodes to an empty list.
func TestMessageImagesWireCompat(t *testing.T) {
	legacy := Message{ID: "m1", Role: RoleUser, Text: "继续", Seq: 3}
	b, err := json.Marshal(legacy)
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(b), "images") {
		t.Fatalf("legacy message grew an images key: %s", b)
	}

	withImages := Message{
		ID: "m2", Role: RoleUser, Text: "看图", Seq: 4,
		Images: []string{".user_uploaded/a.jpg", ".user_uploaded/b.png"},
	}
	b, err = json.Marshal(withImages)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(b), `"images":[".user_uploaded/a.jpg",".user_uploaded/b.png"]`) {
		t.Fatalf("images not on the wire: %s", b)
	}
	var back Message
	if err := json.Unmarshal(b, &back); err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(back.Images, withImages.Images) {
		t.Fatalf("round trip images = %v, want %v", back.Images, withImages.Images)
	}

	// Old bridge frame: no images key at all.
	var old Message
	if err := json.Unmarshal([]byte(`{"id":"m1","role":"user","text":"继续","seq":3}`), &old); err != nil {
		t.Fatal(err)
	}
	if len(old.Images) != 0 || old.Text != "继续" || old.Seq != 3 {
		t.Fatalf("legacy decode = %+v", old)
	}

	// HistoryResponse carries the field through its messages too.
	hr := HistoryResponse{Source: SourceDesktop, CID: "c1", Messages: []Message{withImages}}
	b, err = json.Marshal(hr)
	if err != nil {
		t.Fatal(err)
	}
	var hrBack HistoryResponse
	if err := json.Unmarshal(b, &hrBack); err != nil {
		t.Fatal(err)
	}
	if len(hrBack.Messages) != 1 || !reflect.DeepEqual(hrBack.Messages[0].Images, withImages.Images) {
		t.Fatalf("history round trip = %+v", hrBack)
	}
}
