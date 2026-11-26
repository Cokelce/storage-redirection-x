package com.storage.redirect.x.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MonitorFilterStoreTest {
    @Test fun editablePatternsRespectPathBoundaries() {
        assertEquals("Android/data", MonitorCaptureFilters.normalizePath("Android\\data"))
        assertEquals("Pictures/Cache/*", MonitorCaptureFilters.normalizePath("Pictures/Cache/*"))
        assertNull(MonitorCaptureFilters.normalizePath("../Private"))
        assertNull(MonitorCaptureFilters.normalizePath("/storage/emulated/0/Pictures"))
        assertNull(MonitorCaptureFilters.normalizePath("!Pictures"))
        assertNull(MonitorCaptureFilters.normalizePath("x".repeat(513)))
    }

    @Test fun operationRulesAreCanonicalAndRejectPaths() {
        assertEquals("open*:create", MonitorCaptureFilters.normalizeOperation(" OPEN*:CREATE "))
        assertNull(MonitorCaptureFilters.normalizeOperation("../open"))
        assertNull(MonitorCaptureFilters.normalizeOperation("operation\nwith-line-break"))
    }

    @Test fun blankEditedListsRemoveAllCaptureExclusions() {
        assertEquals(emptyList<String>(), parseMonitorRuleLines("\n  \n", listOf("Android/data")) {
            MonitorCaptureFilters.normalizePath(it)
        })
        assertEquals(emptyList<String>(), parseMonitorRuleLines("", listOf("open:read")) {
            MonitorCaptureFilters.normalizeOperation(it)
        })
    }

    @Test fun unchangedLegacyInputIsPreservedAndNewRulesAreSortedAndDeduplicated() {
        val legacy = listOf("/Pictures//Cache/")
        assertEquals(legacy, parseMonitorRuleLines(legacy.joinToString("\n"), legacy) {
            MonitorCaptureFilters.normalizePath(it, isLegacy = true)
        })
        assertEquals(listOf("Movies/*", "Pictures/Cache"), parseMonitorRuleLines(
            "Pictures/Cache\nMovies/*\nPictures/Cache", emptyList(), MonitorCaptureFilters::normalizePath,
        ))
    }

    @Test fun rejectsMoreThanTwoHundredRulesAndCommonStorageRootPrefixes() {
        assertNull(parseMonitorRuleLines((0..200).joinToString("\n") { "Operation$it" }, emptyList()) {
            MonitorCaptureFilters.normalizeOperation(it)
        })
        listOf("sdcard", "storage/emulated/0", "storage/self/primary/Movies", "data/media/0/cache").forEach {
            assertNull(MonitorCaptureFilters.normalizePath(it))
        }
        assertTrue(MonitorCaptureFilters.MAX_RULES == 200)
    }
}
