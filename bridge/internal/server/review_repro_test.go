package server

import (
	"testing"
	"time"

	"agy-android/bridge/internal/acp"
	"agy-android/shared/protocol"
)

func TestReviewReconnectMustRestoreTheOutstandingDesktopQueue(t *testing.T) {
	s := newTestServer(t)
	fastQueue(s)
	setBusy(s.engine, 10000, acp.BusyReasonRunningStep)
	old := newFakeClient(s.srv)
	s.srv.dispatch(old, protocol.ClientFrame{Type: protocol.ClientPrompt, Source: protocol.SourceDesktop, CID: srvCID, Text: "do this later", ClientMessageID: "phone-1"})
	if s.srv.queueLen(queueKeyOf(s)) != 1 {
		t.Fatal("failed to enqueue test message")
	}
	old.close()
	fresh := newFakeClient(s.srv)
	defer fresh.close()
	// A process restart discards the phone's memory; subscribe is its recovery path.
	s.srv.subscribe(fresh, protocol.ClientFrame{Type: protocol.ClientSubscribe, Source: protocol.SourceDesktop, CID: srvCID})
	frames := drainFrames(fresh, 80*time.Millisecond)
	// Stop the artificial watcher after observing the reconnect.
	s.srv.queueTake(queueKeyOf(s))
	if len(framesOfType(frames, protocol.ServerDesktopBusyQueued)) == 0 {
		t.Fatal("outstanding host queue was not replayed on resubscribe: restarted phone cannot see or cancel it")
	}
}
