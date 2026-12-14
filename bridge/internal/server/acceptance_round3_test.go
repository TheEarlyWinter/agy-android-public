package server

import (
	"agy-android/shared/protocol"
	"testing"
	"time"
)

func TestAcceptanceDispatchFinishMustNotifyReconnectedSubscriber(t *testing.T) {
	s := newTestServer(t)
	key := queueKey(protocol.SourceDesktop, srvCID)
	s.srv.qmu.Lock()
	s.srv.ensureQueueMapsLocked()
	s.srv.queues[key] = []queuedPrompt{{QueueID: "q1", ClientMessageID: "m1", Text: "run", Key: key}}
	s.srv.qmu.Unlock()
	item, _, ok := s.srv.queueClaimNext(key)
	if !ok {
		t.Fatal("claim failed")
	}
	c := newFakeClient(s.srv)
	defer c.close()
	s.srv.hub.add(c)
	defer s.srv.hub.remove(c)
	s.srv.subscribe(c, protocol.ClientFrame{Type: protocol.ClientSubscribe, Source: protocol.SourceDesktop, CID: srvCID})
	frames := drainFrames(c, 25*time.Millisecond)
	snapshots := framesOfType(frames, protocol.ServerQueueSnapshot)
	if len(snapshots) != 1 || len(snapshots[0].Queued) != 1 || snapshots[0].Queued[0].State != "dispatching" {
		t.Fatalf("bad setup: %#v", snapshots)
	}
	s.srv.queueFinishDispatch(item.QueueID)
	frames = drainFrames(c, 30*time.Millisecond)
	for _, f := range frames {
		if f.Type == protocol.ServerQueueSnapshot || (f.Type == protocol.ServerDesktopQueueCleared && f.QueueID == "q1") {
			return
		}
	}
	t.Fatal("dispatching item vanished server-side without any retirement update to the reconnected phone")
}
