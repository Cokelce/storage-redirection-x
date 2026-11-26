package com.storage.redirect.x.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BranchMonitorParserTest {
    private val timestamp = "2026-11-26 20:57:44"

    private fun entry(row: String) = BranchMonitorParser.parseSnapshot("$timestamp|$row").entries.single()

    @Test fun creationFilterSeparatesIntentObservedCreationAndMoveIn() {
        val request = entry("com.android.providers.media.module|com.example.app|OPEN|/storage/emulated/10/Pictures/new.jpg|field_encoding=percent|ret=17|errno=0|identify_method=caller|identify_reliability=high|event_role=request|op_filter=provider_open:create|caller_uid=1010123")
        assertEquals(MonitorCreationKind.REQUEST, request.creationKind)
        assertEquals("com.example.app", request.actorIdentity)
        assertTrue(request.matchesAction(MonitorActionType.CREATE))
        val observed = entry("com.example.app|com.example.app|CREATE|/storage/emulated/0/Download/new.jpg|event_role=observation|identify_method=owner_uid|identify_reliability=high|op=inotify|mask=0x100|ret=0")
        assertEquals(MonitorCreationKind.OBSERVED, observed.creationKind)
        assertEquals("com.example.app", observed.observedIdentity)
        assertTrue(observed.actorIdentity.isEmpty())
        val moved = entry("com.example.app|com.example.app|RENAME|/storage/emulated/0/Download/moved.jpg|event_role=observation|op=rename|mask=0x80|ret=0")
        assertNull(moved.creationKind)
        assertFalse(moved.matchesAction(MonitorActionType.CREATE))
    }

    @Test fun unknownProviderCleanupCanBeRecognizedWithoutInventingCaller() {
        val row = "com.android.providers.media.module|-|UNLINK|/storage/emulated/0/Pictures/.thumbnails/1.jpg|field_encoding=percent|ret=-1|errno=2|identify_method=unknown|identify_reliability=none|event_role=request|op=remove"
        val entry = entry(row)
        assertTrue(entry.actorIdentity.isEmpty())
        assertEquals("com.android.providers.media.module", entry.executorIdentity)
        assertTrue(entry.isUnattributedMediaMissingDelete)
        assertEquals(MonitorResultState.FAILED, entry.resultState)
    }

    @Test fun attributionCleanupHeuristicRequiresNoCallerEvidenceAndMissingTarget() {
        val base = "com.android.providers.media.module|-|UNLINK|/storage/emulated/0/Pictures/.thumbnails/1.jpg|event_role=request|identify_method=unknown|identify_reliability=none"
        assertFalse(entry("$base|ret=0|errno=0|caller_uid=10123").isUnattributedMediaMissingDelete)
        assertFalse(entry("$base|ret=-1|errno=13|caller_pid=123").isUnattributedMediaMissingDelete)
        assertFalse(entry("com.example.app|-|UNLINK|/storage/emulated/0/Pictures/.thumbnails/1.jpg|event_role=request|ret=-1|errno=2").isUnattributedMediaMissingDelete)
        assertFalse(entry("$base|ret=-1|errno=2|op=remove".replace("/Pictures/.thumbnails/1.jpg", "/Documents/file.txt")).isUnattributedMediaMissingDelete)
        assertFalse(entry("com.android.providers.media.module|-|OPEN|/storage/emulated/0/Pictures/.thumbnails/1.jpg|event_role=request|ret=-1|errno=2|op_filter=open:create").isUnattributedMediaMissingDelete)
    }

    @Test fun duplicateExtrasRemainAmbiguousAndNeverBecomeSuccess() {
        val parsed = BranchMonitorParser.parseSnapshot("$timestamp|com.android.providers.media.module|com.example.app|OPEN|/storage/emulated/0/Download/new|ret=0|ret=-1|event_role=request|op_filter=provider_open:create")
        val record = parsed.entries.single()
        assertEquals(0, parsed.malformed)
        assertTrue(record.hasAmbiguousFields)
        assertEquals(MonitorResultState.UNKNOWN, record.resultState)
        assertTrue(record.actorIdentity.isEmpty())
    }
}
