package com.example.agyandroid.compose
import com.example.agyandroid.compose.data.*
import org.junit.Assert.*
import org.junit.Test

class AcceptanceRound3Test {
    private fun queued(id:String, version:Long, epoch:String)=ServerFrame(type=SERVER_DESKTOP_BUSY_QUEUED,source="desktop",cid="c1",queueId=id,text="text-$id",queueVersion=version,queueEpoch=epoch)
    private fun emptySnapshot(version:Long, epoch:String)=ServerFrame(type=SERVER_QUEUE_SNAPSHOT,source="desktop",cid="c1",queueVersion=version,queueEpoch=epoch)

    @Test fun secondSnapshotMustPreserveUnresolvedWordsFromPreviousEpoch() {
        val store=ChatStore()
        store.applyFrame(queued("q1",9,"old-bridge"))
        store.applyFrame(emptySnapshot(0,"new-bridge"))
        assertTrue(store.queuedSendOf(Source.Desktop,"c1","q1")!!.needsConfirm)
        // Ordinary reconnect or gap repair, no user decision in between.
        store.applyFrame(emptySnapshot(0,"new-bridge"))
        println("second snapshot queue="+store.conversation(Source.Desktop,"c1").queuedSends)
        assertTrue("Unresolved user content must survive every subsequent snapshot",store.queuedSendOf(Source.Desktop,"c1","q1")?.needsConfirm==true)
    }

    @Test fun reconnectedDispatchingCardMustSettleWhenItsTurnCompletes() {
        val store=ChatStore()
        store.applyFrame(ServerFrame(type=SERVER_QUEUE_SNAPSHOT,source="desktop",cid="c1",queueVersion=2,queueEpoch="bridge",queued=listOf(QueuedItemFrame(queueId="q1",clientMessageId="m1",text="run",state="dispatching"))))
        store.applyFrame(ServerFrame(type=SERVER_TURN_DONE,source="desktop",cid="c1",clientMessageId="m1"))
        println("after turn done queue="+store.conversation(Source.Desktop,"c1").queuedSends)
        assertNull("Completed reconnected dispatch must not remain sending forever",store.queuedSendOf(Source.Desktop,"c1","q1"))
    }
}
