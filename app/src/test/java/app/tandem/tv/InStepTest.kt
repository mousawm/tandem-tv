package app.tandem.tv

import org.junit.Assert.*
import org.junit.Test

class InStepTest {
    private val t = Title("movie", "tt1", "Film"); private val s = Title("series", "tt2", "Show")
    private fun m(vararg e: Entry) = e.associateBy { it.title.key }

    @Test fun firstMeetingKeepsBoth() {
        val a = Entry(t, watchlist = true, added = 5); val b = Entry(s, videos = mapOf("e1" to Progress(0, 9, true, 3)), at = 3)
        assertEquals(setOf(t.key, s.key), InStep.merge(emptyMap(), m(a), m(b)).keys)
        val both = InStep.merge(null, Entry(s, videos = mapOf("e2" to Progress(4, 9, false, 8)), lastVideo = "e2", at = 8), Entry(s, true, videos = mapOf("e1" to Progress(0, 9, true, 3)), lastVideo = "e1", at = 3, added = 2))!!
        assertEquals(setOf("e1", "e2"), both.videos.keys); assertEquals("e2", both.lastVideo); assertTrue(both.watchlist)
    }
    @Test fun removingIsntUndone() {
        val a = Entry(t, watchlist = true, added = 5)
        assertTrue(InStep.merge(m(a), emptyMap(), m(a)).isEmpty()); assertTrue(InStep.merge(m(a), m(a), emptyMap()).isEmpty())
        val c = Entry(t, collections = setOf("Best", "Old")); val here = c.copy(collections = setOf("Best")); val there = c.copy(collections = setOf("Best", "Old", "New"))
        assertEquals(setOf("Best", "New"), InStep.merge(c, here, there)!!.collections)
    }
    @Test fun watchedThereAndTakenOffHere() {
        val base = Entry(t, watchlist = true, added = 5); val there = base.copy(videos = mapOf("tt1" to Progress(7, 9, false, 20)), lastVideo = "tt1", at = 20)
        val e = InStep.merge(base, null, there)!!; assertFalse(e.watchlist); assertEquals(7, e.videos["tt1"]!!.pos)
    }
    @Test fun theLaterPlaceWins() {
        fun at(p: Long, w: Long) = Entry(t, videos = mapOf("tt1" to Progress(p, 90, false, w)), lastVideo = "tt1", at = w)
        assertEquals(30, InStep.merge(at(10, 1), at(20, 2), at(30, 3))!!.videos["tt1"]!!.pos); assertEquals(20, InStep.merge(at(10, 1), at(20, 4), at(30, 3))!!.videos["tt1"]!!.pos)
    }
    @Test fun traktKeepsTheExactTime() {
        val here = Progress(2_712_000, 6_780_500, false, 1_000)
        assertNull(Progress.told(here, 40.0, 3_000)); assertNull(Progress.told(here, 40.4, 3_000)); assertNull(Progress.told(here, 70.0, 900))
        assertEquals(Progress(4_746_350, 6_780_500, false, 3_000), Progress.told(here, 70.0, 3_000))
        val far = Progress.told(null, 40.0, 3_000)!!; assertEquals(Progress(40_000, Progress.SHARE, false, 3_000), far)
        assertEquals(45 * 60_000L, far.from(113)); assertNull(far.from(0)); assertEquals(2_712_000L, here.from(113))
        assertEquals(50_000, Progress.told(far, 50.0, 4_000)!!.pos)
        val full = Progress.told(far, 40.0, 3_000, 113)!!; assertEquals(113 * 60_000L + 1, full.dur); assertFalse(Progress(110_000, 240_000).rough); assertEquals(110_000L, Progress(110_000, 240_000).from(4)); assertEquals("1 h 7 min", full.left); assertTrue(full.rough); assertFalse(here.rough); assertEquals(45 * 60_000L, full.from(0)); assertNull(far.left)
        assertNull(Progress.told(full, 40.0, 3_000, 113))
    }
    @Test fun nothingChangesOnceTheyAgree() {
        val a = m(Entry(t, true, setOf("Best"), added = 5, mine = 8), Entry(s, videos = mapOf("e1" to Progress(1, 9, false, 3)), lastVideo = "e1", at = 3))
        assertEquals(a, InStep.entries(InStep.json(a))); assertEquals(a, InStep.merge(a, a, a)); assertEquals(a, InStep.merge(emptyMap(), a, a))
    }
}
