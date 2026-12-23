package com.wyltek.wallet.logo

import com.wyltek.wallet.feedback.KeyValueBlobs
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class VmMemBlobs : KeyValueBlobs {
    val map = mutableMapOf<String, String>()
    override fun load(key: String): String? = map[key]
    override fun store(key: String, value: String) { map[key] = value }
    override fun delete(key: String) { map.remove(key) }
}

private class VmFiles(var failWrites: Boolean = false) : LogoFiles {
    val m = mutableMapOf<String, ByteArray>()
    var writes = 0
    override fun read(name: String) = m[name]
    override fun write(name: String, bytes: ByteArray): Boolean { writes++; if (failWrites) return false; m[name] = bytes; return true }
    override fun delete(name: String) { m.remove(name) }
    override fun list() = m.keys.toList()
}

/** Reads and/or writes can be made to throw, like EncryptedSharedPreferences does when a value cannot be decrypted. */
private class FlakyBlobs : KeyValueBlobs {
    val map = mutableMapOf<String, String>()
    var failLoads = false
    var failStores = false
    override fun load(key: String): String? { if (failLoads) throw SecurityException("cannot decrypt"); return map[key] }
    override fun store(key: String, value: String) { if (failStores) throw SecurityException("cannot write"); map[key] = value }
    override fun delete(key: String) { map.remove(key) }
}

@OptIn(ExperimentalCoroutinesApi::class)
class LogoViewModelTest {
    private val files = VmFiles()
    private val store = LogoStore(files, VmMemBlobs())
    private var token: String? = "tok1"

    private fun TestScope.vm(): LogoViewModel {
        val d = StandardTestDispatcher(testScheduler)
        return LogoViewModel(store, { token }, d, TestScope(d))
    }

    private fun solid(w: Int, h: Int, argb: Int) = IntArray(w * h) { argb }

    /** Left half black, right half white, 120 x 40 for both outputs. */
    private fun halfHalf(): LogoImage.Scaled {
        val a = IntArray(120 * 40) { if (it % 120 < 60) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
        return LogoImage.Scaled(a, 120, 40, a, 120, 40)
    }

    /** A grey ramp so that moving the threshold changes which dots are black. */
    private fun ramp(): LogoImage.Scaled {
        val a = IntArray(100 * 20) { val g = (it % 100) * 255 / 99; (0xFF shl 24) or (g shl 16) or (g shl 8) or g }
        return LogoImage.Scaled(a, 100, 20, a, 100, 20)
    }

    private fun uniform(argb: Int) = LogoImage.Scaled(solid(100, 20, argb), 100, 20, solid(100, 20, argb), 100, 20)

    @Test fun sampleSize_bound() {
        assertEquals(8, LogoImage.sampleSize(6000, 4000))
        assertEquals(1, LogoImage.sampleSize(1024, 1024))
        assertEquals(2, LogoImage.sampleSize(1025, 10))
        assertEquals(1, LogoImage.sampleSize(0, 0))
        assertEquals(1, LogoImage.sampleSize(-5, 100))
        assertEquals(2, LogoImage.sampleSize(10, 1025))
        assertEquals(4, LogoImage.sampleSize(1024, 2049))
    }

    @Test fun orient_allExifTags() {
        // 3 wide x 2 high:  A B C / D E F
        val src = intArrayOf(1, 2, 3, 4, 5, 6)
        fun check(tag: Int, w: Int, h: Int, vararg px: Int) {
            val o = LogoImage.orient(src, 3, 2, tag)
            assertEquals("width tag $tag", w, o.w)
            assertEquals("height tag $tag", h, o.h)
            assertArrayEquals("pixels tag $tag", px, o.argb)
        }
        val A = 1; val B = 2; val C = 3; val D = 4; val E = 5; val F = 6
        check(1, 3, 2, A, B, C, D, E, F)
        check(2, 3, 2, C, B, A, F, E, D)
        check(3, 3, 2, F, E, D, C, B, A)
        check(4, 3, 2, D, E, F, A, B, C)
        check(5, 2, 3, A, D, B, E, C, F)
        check(6, 2, 3, D, A, E, B, F, C)
        check(7, 2, 3, F, C, E, B, D, A)
        check(8, 2, 3, C, F, B, E, A, D)
        for (t in listOf(0, 9, 99, -1)) check(t, 3, 2, A, B, C, D, E, F)
    }

    @Test fun aNewerEncodeSupersedesAnOlderOne() = runTest {
        val v = vm(); v.pick { ramp() }; advanceUntilIdle()
        val seen = mutableListOf<String>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { v.state.collect { s -> s.draft?.let { seen += LogoBlob.id(it) } } }
        v.setThreshold(60); v.setThreshold(200); advanceUntilIdle()
        job.cancel()
        val src = ramp()
        fun idFor(t: Int) = LogoBlob.id(LogoBlob.assemble(LogoBlob.screenPixels(src.screen, 100, 20),
            LogoBlob.printRows(src.print, 100, 20, t, false, LOGO_DEFAULT_STYLE)))
        assertEquals(idFor(200), LogoBlob.id(v.state.value.draft!!))
        assertFalse("the superseded encode must never be shown", seen.contains(idFor(60)))
    }

    @Test fun errorClearsWhenTheControlsMove() = runTest {
        val v = vm(); v.pick { null }; advanceUntilIdle()
        assertNotNull(v.state.value.error)
        v.setThreshold(100)
        assertNull(v.state.value.error)
    }

    @Test fun sendingStaysSetUntilPublishedIsUpdated() = runTest {
        val seen = mutableListOf<Pair<Boolean, Boolean>>() // (sending, published != null)
        val v = vm(); v.pick { halfHalf() }; advanceUntilIdle()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { v.state.collect { seen += it.sending to (it.published != null) } }
        v.send(); advanceUntilIdle(); job.cancel()
        assertFalse("sending cleared before published was set", seen.dropWhile { !it.first }.contains(false to false))
        assertTrue(seen.last() == (false to true))
    }

    @Test fun doubleSendPublishesOnce() = runTest {
        val v = vm(); v.pick { halfHalf() }; advanceUntilIdle()
        files.writes = 0
        v.send(); v.send(); advanceUntilIdle()
        assertEquals(1, files.writes)
        assertFalse(v.state.value.sending)
    }

    @Test fun startsEmptyWithNoLogoPublished() = runTest {
        val v = vm(); advanceUntilIdle()
        assertNull(v.state.value.draft)
        assertNull(v.state.value.published)
        assertEquals(LogoStatus.NotSent, v.state.value.status)
        assertFalse(v.state.value.canSend)
    }

    @Test fun pickBuildsAValidDraft() = runTest {
        val v = vm(); v.pick { halfHalf() }; advanceUntilIdle()
        val d = v.state.value.draft
        assertNotNull(d); assertTrue(LogoBlob.isValid(d!!))
        assertTrue(v.state.value.canSend)
        assertNull(v.state.value.error)
    }

    @Test fun unreadableImageSetsErrorAndKeepsDraft() = runTest {
        val v = vm(); v.pick { halfHalf() }; advanceUntilIdle()
        val before = v.state.value.draft
        v.pick { null }; advanceUntilIdle()
        assertEquals("That image could not be read.", v.state.value.error)
        assertArrayEquals(before, v.state.value.draft)
    }

    @Test fun loaderThrowingIsAnUnreadableImage() = runTest {
        val v = vm(); v.pick { throw IllegalStateException("boom") }; advanceUntilIdle()
        assertEquals("That image could not be read.", v.state.value.error)
    }

    @Test fun sliderReEncodesAndChangesTheId() = runTest {
        val v = vm(); v.pick { ramp() }; advanceUntilIdle()
        val id1 = LogoBlob.id(v.state.value.draft!!)
        v.setThreshold(200); advanceUntilIdle()
        assertEquals(200, v.state.value.threshold)
        assertNotEquals(id1, LogoBlob.id(v.state.value.draft!!))
    }

    @Test fun thresholdIsClamped() = runTest {
        val v = vm(); v.setThreshold(0); assertEquals(32, v.state.value.threshold)
        v.setThreshold(999); assertEquals(224, v.state.value.threshold)
    }

    @Test fun aNewLogoStartsInTheSolidStyle() = runTest {
        assertEquals(PrintStyle.SOLID, vm().state.value.printStyle)
    }

    @Test fun eachPrintStyleGivesItsOwnDraft_andSendPublishesTheOneShown() = runTest {
        val v = vm(); v.pick { ramp() }; advanceUntilIdle()
        val src = ramp()
        fun expected(style: PrintStyle) = LogoBlob.id(LogoBlob.assemble(LogoBlob.screenPixels(src.screen, 100, 20),
            LogoBlob.printRows(src.print, 100, 20, 128, false, style)))
        val seen = PrintStyle.values().map { style ->
            v.setPrintStyle(style); advanceUntilIdle()
            assertEquals(style, v.state.value.printStyle)
            assertEquals(expected(style), LogoBlob.id(v.state.value.draft!!))
            LogoBlob.id(v.state.value.draft!!)
        }
        assertEquals(2, seen.toSet().size)
        v.send(); advanceUntilIdle()
        assertEquals(expected(PrintStyle.values().last()), LogoBlob.id(v.state.value.published!!))
    }

    private fun blobOf(screenSrc: LogoImage.Scaled, printSrc: LogoImage.Scaled) = LogoBlob.id(LogoBlob.assemble(
        LogoBlob.screenPixels(screenSrc.screen, screenSrc.sw, screenSrc.sh),
        LogoBlob.printRows(printSrc.print, printSrc.pw, printSrc.ph, 128, false, LOGO_DEFAULT_STYLE)))

    @Test fun aSeparateReceiptImage_changesOnlyThePrintRows() = runTest {
        val v = vm(); v.pick { ramp() }; advanceUntilIdle()
        assertFalse(v.state.value.separatePrintImage)
        v.pickPrint { halfHalf() }; advanceUntilIdle()
        assertTrue(v.state.value.separatePrintImage)
        assertEquals(blobOf(ramp(), halfHalf()), LogoBlob.id(v.state.value.draft!!))
        v.send(); advanceUntilIdle()
        assertEquals(blobOf(ramp(), halfHalf()), LogoBlob.id(v.state.value.published!!))
    }

    @Test fun useSameImage_goesBackToOneImageForBoth() = runTest {
        val v = vm(); v.pick { ramp() }; advanceUntilIdle()
        v.pickPrint { halfHalf() }; advanceUntilIdle()
        v.useSameImage(); advanceUntilIdle()
        assertFalse(v.state.value.separatePrintImage)
        assertEquals(blobOf(ramp(), ramp()), LogoBlob.id(v.state.value.draft!!))
    }

    @Test fun anUnreadableReceiptImage_showsTheError_andKeepsWhatWasThere() = runTest {
        val v = vm(); v.pick { ramp() }; advanceUntilIdle()
        v.pickPrint { null }; advanceUntilIdle()
        assertEquals("That image could not be read.", v.state.value.error)
        assertFalse(v.state.value.separatePrintImage)
        assertFalse(v.state.value.busy)
        assertEquals(blobOf(ramp(), ramp()), LogoBlob.id(v.state.value.draft!!))
        v.pickPrint { halfHalf() }; advanceUntilIdle()
        v.pickPrint { throw IllegalStateException("x") }; advanceUntilIdle()
        assertTrue(v.state.value.separatePrintImage)
        assertEquals(blobOf(ramp(), halfHalf()), LogoBlob.id(v.state.value.draft!!))
    }

    @Test fun aReceiptImageWithNoScreenImage_isIgnored() = runTest {
        val v = vm(); v.pickPrint { halfHalf() }; advanceUntilIdle()
        assertNull(v.state.value.draft)
        assertFalse(v.state.value.separatePrintImage)
    }

    @Test fun aNewScreenImage_keepsTheSeparateReceiptImage() = runTest {
        val v = vm(); v.pick { ramp() }; advanceUntilIdle()
        v.pickPrint { halfHalf() }; advanceUntilIdle()
        v.pick { uniform(0xFF2040C0.toInt()) }; advanceUntilIdle()
        assertTrue(v.state.value.separatePrintImage)
        assertEquals(blobOf(uniform(0xFF2040C0.toInt()), halfHalf()), LogoBlob.id(v.state.value.draft!!))
    }

    @Test fun invertChangesTheDraft() = runTest {
        val v = vm(); v.pick { halfHalf() }; advanceUntilIdle()
        val id1 = LogoBlob.id(v.state.value.draft!!)
        v.setInvert(true); advanceUntilIdle()
        assertTrue(v.state.value.invert)
        assertNotEquals(id1, LogoBlob.id(v.state.value.draft!!))
    }

    @Test fun nothingPrints_allWhite() = runTest {
        val v = vm(); v.pick { uniform(0xFFFFFFFF.toInt()) }; advanceUntilIdle()
        assertTrue(v.state.value.nothingPrints)
    }

    @Test fun nothingPrints_allBlack() = runTest {
        val v = vm(); v.pick { uniform(0xFF000000.toInt()) }; advanceUntilIdle()
        assertTrue(v.state.value.nothingPrints)
    }

    @Test fun nothingPrints_halfAndHalfIsFine() = runTest {
        val v = vm(); v.pick { halfHalf() }; advanceUntilIdle()
        assertFalse(v.state.value.nothingPrints)
    }

    @Test fun nothingPrints_measuredOnTheLogoAreaNotTheWholeStrip() = runTest {
        // 100 x 20 solid black is only ~5% of the 384 x 20 strip but 100% of the logo's own area.
        val v = vm(); v.pick { uniform(0xFF000000.toInt()) }; advanceUntilIdle()
        assertTrue(LogoBlob.blackDots(v.state.value.draft!!.copyOfRange(16 + 34560, v.state.value.draft!!.size)) < 384 * 20 * 95 / 100)
        assertTrue(v.state.value.nothingPrints)
    }

    @Test fun nothingPrints_justUnderOnePercentIsStillWarned_andOnePercentIsNot() = runTest {
        // 100 x 20 = 2000 dots: 19 black (0.95%) warns, 20 black (1.0%) does not.
        fun withBlack(n: Int): LogoImage.Scaled {
            val a = IntArray(2000) { if (it < n) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
            return LogoImage.Scaled(a, 100, 20, a, 100, 20)
        }
        val v1 = vm(); v1.pick { withBlack(19) }; advanceUntilIdle(); assertTrue(v1.state.value.nothingPrints)
        val v2 = vm(); v2.pick { withBlack(20) }; advanceUntilIdle(); assertFalse(v2.state.value.nothingPrints)
        // 95% = 1900: 1900 black is fine, 1901 warns.
        val v3 = vm(); v3.pick { withBlack(1900) }; advanceUntilIdle(); assertFalse(v3.state.value.nothingPrints)
        val v4 = vm(); v4.pick { withBlack(1901) }; advanceUntilIdle(); assertTrue(v4.state.value.nothingPrints)
    }

    @Test fun sendPublishesExactlyThePreviewedBlobAndShowsWaiting() = runTest {
        val v = vm(); v.pick { halfHalf() }; advanceUntilIdle()
        val shown = v.state.value.draft!!
        v.send(); advanceUntilIdle()
        assertArrayEquals(shown, store.publishedBlob())
        assertEquals(LogoStatus.Waiting, v.state.value.status)
        assertArrayEquals(shown, v.state.value.published)
        assertNull(v.state.value.error)
    }

    @Test fun sendIsOffWithNoDraft() = runTest {
        val v = vm(); advanceUntilIdle()
        v.send(); advanceUntilIdle()
        assertEquals("none", store.announced())
    }

    @Test fun sendIsDisabledWhenDraftEqualsPublished() = runTest {
        val v = vm(); v.pick { halfHalf() }; advanceUntilIdle()
        v.send(); advanceUntilIdle()
        assertFalse(v.state.value.canSend)
        v.setThreshold(40); advanceUntilIdle()
        // threshold 40 vs 128 gives the same dots for pure black/white: same blob, still disabled
        assertFalse(v.state.value.canSend)
        v.setInvert(true); advanceUntilIdle()
        assertTrue(v.state.value.canSend)
    }

    @Test fun failedPublishSetsErrorAndKeepsStatus() = runTest {
        val v = vm(); v.pick { halfHalf() }; advanceUntilIdle()
        files.failWrites = true
        v.send(); advanceUntilIdle()
        assertNotNull(v.state.value.error)
        assertEquals(LogoStatus.NotSent, v.state.value.status)
        assertNull(v.state.value.published)
        assertEquals("none", store.announced())
    }

    @Test fun removeCallsPublishNone() = runTest {
        val v = vm(); v.pick { halfHalf() }; advanceUntilIdle()
        v.send(); advanceUntilIdle()
        v.remove(); advanceUntilIdle()
        assertEquals("none", store.announced())
        assertNull(v.state.value.published)
        assertEquals(LogoStatus.Waiting, v.state.value.status)
    }

    @Test fun opensWithThePublishedLogo() = runTest {
        val a = vm(); a.pick { halfHalf() }; advanceUntilIdle(); a.send(); advanceUntilIdle()
        val b = vm(); advanceUntilIdle()
        assertNotNull(b.state.value.published)
        assertNull(b.state.value.draft)
        assertFalse(b.state.value.canSend)
        assertEquals(LogoStatus.Waiting, b.state.value.status)
    }

    @Test fun refreshStatusPicksUpTheTerminalReport() = runTest {
        val v = vm(); v.pick { halfHalf() }; advanceUntilIdle(); v.send(); advanceUntilIdle()
        store.terminalReported(store.announced(), "tok1", 1_000L)
        v.refreshStatus(); advanceUntilIdle()
        assertEquals(LogoStatus.OnTerminal(1_000L), v.state.value.status)
    }

    /** Exceptions that escape the view model's scope (which would kill the app) land here. */
    private val escaped = mutableListOf<Throwable>()

    private fun TestScope.flakyVm(kv: FlakyBlobs, f: VmFiles = files): LogoViewModel {
        val d = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(d + SupervisorJob() + CoroutineExceptionHandler { _, e -> escaped += e })
        return LogoViewModel(LogoStore(f, kv), { token }, d, scope)
    }

    @Test fun opening_withAnUnreadableStore_doesNotCrash_andShowsAnError() = runTest {
        val kv = FlakyBlobs().also { it.failLoads = true }
        val v = flakyVm(kv); advanceUntilIdle()
        assertEquals(LOGO_READ_FAILED, v.state.value.error)
        assertNull(v.state.value.published)
        assertNull(v.state.value.status)
        assertTrue("escaped: $escaped", escaped.isEmpty())
    }

    @Test fun send_withAFailingStore_doesNotCrash_showsSendFailed_andClearsSending() = runTest {
        val kv = FlakyBlobs()
        val v = flakyVm(kv); v.pick { halfHalf() }; advanceUntilIdle()
        kv.failLoads = true
        v.send(); advanceUntilIdle()
        assertEquals(LOGO_SEND_FAILED, v.state.value.error)
        assertFalse(v.state.value.sending)
        assertNull(v.state.value.published)
        assertNotNull(v.state.value.draft)
        assertTrue("escaped: $escaped", escaped.isEmpty())
    }

    @Test fun remove_withAFailingStore_doesNotCrash_andKeepsThePublishedLogo() = runTest {
        val kv = FlakyBlobs()
        val v = flakyVm(kv); v.pick { halfHalf() }; advanceUntilIdle(); v.send(); advanceUntilIdle()
        val published = v.state.value.published
        kv.failLoads = true
        v.remove(); advanceUntilIdle()
        assertEquals(LOGO_REMOVE_FAILED, v.state.value.error)
        assertArrayEquals(published, v.state.value.published)
        assertTrue("escaped: $escaped", escaped.isEmpty())
    }

    @Test fun refreshStatus_withAFailingStore_doesNotCrash_andKeepsTheState() = runTest {
        val kv = FlakyBlobs()
        val v = flakyVm(kv); v.pick { halfHalf() }; advanceUntilIdle(); v.send(); advanceUntilIdle()
        val before = v.state.value
        kv.failLoads = true
        v.refreshStatus(); advanceUntilIdle()
        assertEquals(before.status, v.state.value.status)
        assertEquals(before.damaged, v.state.value.damaged)
        assertNull(v.state.value.error)
        assertTrue("escaped: $escaped", escaped.isEmpty())
    }

    @Test fun anEncodeThatFails_clearsEncoding_andShowsUnreadable_withoutCrashing() = runTest {
        val v = flakyVm(FlakyBlobs())
        val bad = LogoImage.Scaled(IntArray(100 * 20), 100, 20, IntArray(1), 100, 20) // print array too short
        v.pick { bad }; advanceUntilIdle()
        assertFalse(v.state.value.encoding)
        assertEquals(LOGO_UNREADABLE, v.state.value.error)
        assertTrue("escaped: $escaped", escaped.isEmpty())
    }

    @Test fun theStoreItselfStillThrowsOnAReadFailure() {
        val kv = FlakyBlobs().also { it.failLoads = true }
        assertEquals("threw", try { LogoStore(files, kv).announced() } catch (_: SecurityException) { "threw" })
    }

    @Test fun statusIsUnknownUntilTheStoreHasBeenRead() = runTest {
        val v = vm()
        assertNull(v.state.value.status)
        assertEquals("…", logoStatusText(v.state.value.status))
        advanceUntilIdle()
        assertEquals(LogoStatus.NotSent, v.state.value.status)
    }

    @Test fun statusText_afterRemove_saysRemoved() {
        val utc = java.time.ZoneOffset.UTC
        val t = 14 * 3600L + 5 * 60
        assertEquals("Removed from the terminal at 14:05", logoStatusText(LogoStatus.OnTerminal(t), utc, nothingPublished = true))
        assertEquals("On the terminal since 14:05", logoStatusText(LogoStatus.OnTerminal(t), utc, nothingPublished = false))
    }

    @Test fun removeThenTerminalReportsNone_statusSaysRemoved() = runTest {
        val v = vm(); v.pick { halfHalf() }; advanceUntilIdle(); v.send(); advanceUntilIdle()
        v.remove(); advanceUntilIdle()
        store.terminalReported("none", "tok1", 3_600L)
        v.refreshStatus(); advanceUntilIdle()
        assertEquals(LogoStatus.OnTerminal(3_600L), v.state.value.status)
        assertNull(v.state.value.published)
    }

    @Test fun anAnnouncedLogoWithNoFileIsDamaged_andCanBeRemoved() = runTest {
        val a = vm(); a.pick { halfHalf() }; advanceUntilIdle(); a.send(); advanceUntilIdle()
        files.m.clear()
        val b = vm(); advanceUntilIdle()
        assertNull(b.state.value.published)
        assertTrue(b.state.value.damaged)
        assertEquals(LogoStatus.Waiting, b.state.value.status)
        b.remove(); advanceUntilIdle()
        assertFalse(b.state.value.damaged)
        assertEquals("none", store.announced())
    }

    @Test fun damagedIsFoundByTheStatusPollToo_andClearsOnSend() = runTest {
        val v = vm(); v.pick { halfHalf() }; advanceUntilIdle(); v.send(); advanceUntilIdle()
        assertFalse(v.state.value.damaged)
        files.m.clear()
        v.refreshStatus(); advanceUntilIdle()
        assertTrue(v.state.value.damaged)
        v.pick { ramp() }; advanceUntilIdle(); v.send(); advanceUntilIdle()
        assertFalse(v.state.value.damaged)
    }

    @Test fun nothingAnnounced_isNotDamaged() = runTest {
        val v = vm(); advanceUntilIdle()
        assertFalse(v.state.value.damaged)
    }

    @Test fun sendRightAfterTheSliderMovesPublishesNothing_thenPublishesTheNewDraft() = runTest {
        val v = vm(); v.pick { ramp() }; advanceUntilIdle()
        files.writes = 0
        v.setThreshold(200)
        assertTrue(v.state.value.encoding)
        assertFalse(v.state.value.canSend)
        v.send()
        advanceUntilIdle()
        assertEquals(0, files.writes)
        assertFalse(v.state.value.encoding)
        val src = ramp()
        val expected = LogoBlob.assemble(LogoBlob.screenPixels(src.screen, 100, 20), LogoBlob.printRows(src.print, 100, 20, 200, false, LOGO_DEFAULT_STYLE))
        v.send(); advanceUntilIdle()
        assertArrayEquals(expected, store.publishedBlob())
    }

    @Test fun statusText() {
        val utc = java.time.ZoneOffset.UTC
        assertEquals("Not sent", logoStatusText(LogoStatus.NotSent, utc))
        assertEquals("Waiting for terminal…", logoStatusText(LogoStatus.Waiting, utc))
        assertEquals("On the terminal since 14:02", logoStatusText(LogoStatus.OnTerminal(14 * 3600L + 2 * 60), utc))
    }

    @Test fun previewRoundTripsScreenAndPrint() {
        val sw = 4; val sh = 2
        val src = IntArray(sw * sh) { if (it == 0) 0xFFF80000.toInt() else 0xFF000000.toInt() }
        val screen = LogoBlob.screenPixels(src, sw, sh)
        val printSrc = IntArray(8 * 8) { if (it % 8 == 0) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
        val blob = LogoBlob.assemble(screen, LogoBlob.printRows(printSrc, 8, 8, 128, false))
        val s = LogoPreview.screenArgb(blob)
        val ox = (240 - sw) / 2; val oy = (72 - sh) / 2
        assertEquals(0xFFFF0000.toInt(), s[oy * 240 + ox]) // 5-bit red 31 expands back to 255
        assertEquals(0xFF000000.toInt(), s[0])
        val p = LogoPreview.printArgb(blob)
        assertEquals(8, LogoPreview.printHeight(blob))
        assertEquals(384 * 8, p.size)
        val px = (384 - 8) / 2
        assertEquals(0xFF000000.toInt(), p[px])
        assertEquals(0xFFFFFFFF.toInt(), p[px + 1])
        assertEquals(0xFFFFFFFF.toInt(), p[0])
    }

    // ── Why "Send to terminal" is greyed out ──

    @Test fun sendIsBlockedWithoutAnImageAndSaysSo() {
        assertEquals(LOGO_CHOOSE_FIRST, logoSendBlockedReason(LogoUiState(draft = null, status = null)))
    }

    @Test fun sendIsBlockedForALogoAlreadySentAndSaysSo() {
        val s = LogoUiState(draft = byteArrayOf(1, 2), status = null, published = byteArrayOf(1, 2))
        assertEquals(LOGO_ALREADY_SENT, logoSendBlockedReason(s))
    }

    @Test fun aNewDraftHasNoBlockedReason() {
        assertNull(logoSendBlockedReason(LogoUiState(draft = byteArrayOf(1, 2), status = null, published = byteArrayOf(9))))
        assertNull(logoSendBlockedReason(LogoUiState(draft = byteArrayOf(1, 2), status = null)))
    }

    @Test fun workUnderWayShowsNoReason() {
        // Busy, sending or encoding pass in a moment: no message flickers under the button.
        assertNull(logoSendBlockedReason(LogoUiState(draft = null, status = null, busy = true)))
        assertNull(logoSendBlockedReason(LogoUiState(draft = byteArrayOf(1), status = null, published = byteArrayOf(1), sending = true)))
        assertNull(logoSendBlockedReason(LogoUiState(draft = byteArrayOf(1), status = null, published = byteArrayOf(1), encoding = true)))
    }
}
