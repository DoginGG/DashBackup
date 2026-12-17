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
    @Test fun categoriesOverlap() {
        val front = classifyRecording("DCIM/RO/2026_1127_123456_00123F.MP4")
        assertTrue(front.matches(RecordingKind.FRONT))
        assertTrue(front.matches(RecordingKind.PROTECTED))
        assertFalse(front.matches(RecordingKind.REAR))
        val rear = classifyRecording("DCIM/Movie/2026_1127_123456_00123PR.MP4")
        assertTrue(rear.matches(RecordingKind.REAR))
        assertTrue(rear.matches(RecordingKind.PARKING))
        assertTrue(classifyRecording("Parking/clip.mp4").matches(RecordingKind.PARKING))
        assertTrue(classifyRecording("Movie/clip.mp4").matches(RecordingKind.UNKNOWN))
    }
    @Test fun filteredAllDatesDoNotCopyEmptyDirectories() {
        assertTrue(RecordingRange.ALL.isAll)
        assertFalse(RecordingRange.ALL.copy(kind = RecordingKind.REAR).isAll)
        assertTrue(RecordingRange.ALL.copy(kind = RecordingKind.REAR).includes("clip.mp4", 0))
        assertFalse(RecordingRange.ALL.skipRemoved)
    }
    @Test fun insideOnlyExcludesFrontAndRear() {
        val filter = RecordingFilters(cameras = setOf(CameraChoice.INSIDE))
        assertTrue(filter.matches(classifyRecording("Movie/2026_1127_123456_00123I.MP4")))
        assertTrue(filter.matches(classifyRecording("Movie/2026_1127_123456_00123PI.MP4")))
        assertFalse(filter.matches(classifyRecording("Movie/2026_1127_123456_00123F.MP4")))
        assertFalse(filter.matches(classifyRecording("Movie/2026_1127_123456_00123R.MP4")))
    }
    @Test fun camerasAndModesAreIndependent() {
        val filter = RecordingFilters(setOf(CameraChoice.FRONT, CameraChoice.INSIDE), setOf(ModeChoice.EVENT))
        assertTrue(filter.matches(classifyRecording("RO/2026_1127_123456_00123I.MP4")))
        assertFalse(filter.matches(classifyRecording("Movie/2026_1127_123456_00123I.MP4")))
        assertFalse(filter.matches(classifyRecording("RO/2026_1127_123456_00123R.MP4")))
        assertFalse(RecordingRange.ALL.copy(filters = filter).accepts("photo.jpg", false))
    }
    @Test fun preferSdAndFallBackToPhone() {
        assertEquals(CopyTarget.SD, chooseTarget(50, 60, 100, 10, 10))
        assertEquals(CopyTarget.PHONE, chooseTarget(51, 60, 100, 10, 10))
        assertNull(chooseTarget(91, 60, 100, 10, 10))
        assertEquals(CopyTarget.SD, chooseTarget(5, 15, 20, 10, 10))
    }
}
