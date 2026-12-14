package protocol

import (
	"encoding/json"
	"strings"
	"testing"
)

// Audit A03 round 4: a zero TotalSeq must be explicit on the wire so
// clients can tell "host confirms empty timeline" apart from an older
// bridge that never sends the field.
func TestHistoryResponseExplicitZeroTotalSeq(t *testing.T) {
	b, err := json.Marshal(HistoryResponse{Source: SourceDesktop, CID: "c1"})
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(b), `"total_seq":0`) {
		t.Fatalf("zero total_seq must be explicit, got %s", string(b))
	}

	b, err = json.Marshal(HistoryResponse{Source: SourceDesktop, CID: "c1", TotalSeq: 135})
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(b), `"total_seq":135`) {
		t.Fatalf("total_seq 135 missing, got %s", string(b))
	}
}
