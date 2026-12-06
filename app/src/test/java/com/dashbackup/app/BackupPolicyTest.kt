package com.dashbackup.app

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime

class BackupPolicyTest {
    @Test fun fullCardPartialBackup() {
        val gb = 1_000_000_000L
        assertEquals(17, fittingPrefix(List(50) { 10 * gb }, 180 * gb, 10 * gb))
    }
    @Test fun neverSplitsFile() { assertEquals(1, fittingPrefix(listOf(60, 40, 1), 100, 10)) }
    @Test fun belowReserve() { assertEquals(0, fittingPrefix(listOf(1), 9, 10)) }
    @Test fun fitsExactly() { assertTrue(fitsInStorage(90, 100, 10)) }
    @Test fun rejectsNegative() { assertFalse(fitsInStorage(-1, 100, 10)) }
    @Test fun empty() { assertEquals(0, fittingPrefix(emptyList(), 100, 10)) }
    @Test fun viofoDate() { assertEquals(LocalDateTime.of(2026, 11, 27, 12, 34, 56), filenameTime("2026_1127_123456_00123F.MP4")) }
    @Test fun invalidDateFallback() { assertNull(filenameTime("2026_0230_123456_00123R.MP4")); assertEquals(123L, recordingTime("clip.mp4", 123L)) }
    @Test fun inclusiveDateRange() {
        val from = java.time.LocalDate.of(2026, 11, 27)
        val to = java.time.LocalDate.of(2026, 11, 30)
        val range = RecordingRange(from, to)
        assertTrue(range.includes("2026_1127_000000_00123F.MP4", 0))
        assertTrue(range.includes("2026_1130_235959_00123R.MP4", 0))
        assertFalse(range.includes("2026_1201_000000_00123F.MP4", 0))
        assertFalse(range.includes("2026_1126_235959_00123R.MP4", 0))
        assertTrue(RecordingRange.ALL.includes("unknown.mp4", 0))
    }
    @Test fun singleDay() {
        val day = java.time.LocalDate.of(2026, 11, 27)
        assertTrue(RecordingRange(day, day).includes("2026_1127_123456_00123PFR.MP4", 0))
    }
}
