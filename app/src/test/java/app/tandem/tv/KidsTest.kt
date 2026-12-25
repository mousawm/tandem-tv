package app.tandem.tv

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

class KidsTest {
    private fun film(id: String, vararg g: String) = Title("movie", id, id, genres = g.toList())
    private val news = Title("tv", "live:news", "News")

    @Test fun ratingsDecide() {
        val k = Kid()
        assertEquals(See.YES, Rules.see(film("a"), 0, k, 18)); assertEquals(See.YES, Rules.see(film("a"), 12, k, 12)); assertEquals(See.NO, Rules.see(film("a"), 12, k, 16)); assertEquals(See.NO, Rules.see(film("a"), 12, k, null))
        assertEquals(See.NO, Rules.see(film("a"), Rules.CHOSEN, k, 6)); assertEquals(See.NO, Rules.see(Title("torrent", "x", "x"), 17, k, 0))
    }

    @Test fun choicesByHandWin() {
        val a = film("a", "Horror"); val k = Kid(allow = listOf(a), noGenres = setOf("Horror"))
        assertEquals(See.YES, Rules.see(a, Rules.CHOSEN, k, 18)); assertEquals(See.NO, Rules.see(a, 17, k.copy(block = listOf(a)), 0)); assertEquals(See.NO, Rules.see(film("b", "horror"), 17, k, 6))
        val no = k.let(a, false); assertEquals(See.NO, Rules.see(a, 17, no, 0)); assertTrue(no.allow.isEmpty()); assertEquals(See.YES, Rules.see(a, 7, no.let(a, true), 18))
    }

    @Test fun unratedAndAskable() {
        val fam = Kid(unrated = "family")
        assertEquals(See.YES, Rules.see(film("a", "Animation", "Family"), 7, fam, null)); assertEquals("South Park", See.NO, Rules.see(film("a", "Animation", "Comedy"), 7, fam, null)); assertEquals(See.NO, Rules.see(film("a", "Family", "Thriller"), 7, fam, null)); assertEquals(See.NO, Rules.see(film("a", "Family"), Rules.CHOSEN, fam, null)); assertEquals(See.NO, Rules.see(film("a"), 7, fam, null))
        val ask = Kid(beyond = "ask")
        assertEquals(See.ASK, Rules.see(film("a"), 7, ask, 12)); assertEquals(See.NO, Rules.see(film("a"), 7, ask, 18)); assertEquals(See.NO, Rules.see(film("a"), 7, ask, null)); assertEquals(See.ASK, Rules.see(film("a", "Family"), 7, ask, null))
    }

    @Test fun channelsHaveTheirOwnRule() {
        val past = Title("past", "live:news@123", "News")
        assertEquals(See.NO, Rules.see(news, 17, Kid(), null)); assertEquals(See.YES, Rules.see(news, 7, Kid(live = "all"), null)); assertEquals(See.NO, Rules.see(news, 7, Kid(live = "picked"), null))
        val k = Kid().let(news, true); assertEquals("picked", k.live); assertEquals(See.YES, Rules.see(news, 7, k, null)); assertEquals(See.YES, Rules.see(past, 7, k, null)); assertEquals(See.NO, Rules.see(news, 7, k.let(news, false), null))
    }

    @Test fun timesOfTheDay() {
        val fri = LocalDate.of(2026, 12, 25); assertEquals(5, fri.dayOfWeek.value); val k = Kid(minutes = 60, restMinutes = 120, wake = 7 * 60, bed = 20 * 60, restBed = 21 * 60)
        fun left(d: LocalDate, h: Int, m: Int, used: Long, x: Kid = k) = Rules.left(x, used, LocalDateTime.of(d, java.time.LocalTime.of(h, m)))
        assertNull(left(fri, 3, 0, 99999, Kid())); assertEquals("wake", left(fri, 6, 59, 0)!!.why); assertEquals(3600L, left(fri, 7, 0, 0)!!.seconds)
        assertEquals(0L, left(fri, 12, 0, 3600)!!.seconds); assertEquals("time", left(fri, 12, 0, 3600)!!.why)
        assertEquals(1800L, left(fri, 20, 30, 0)!!.seconds) // the night before Saturday
        assertEquals("bed", left(fri.minusDays(1), 20, 30, 0)!!.why); assertTrue(left(fri.minusDays(1), 20, 30, 0)!!.seconds < 0)
        assertEquals(7200L, left(fri.plusDays(1), 12, 0, 0)!!.seconds) // Saturday
        assertEquals(3600L, left(fri.plusDays(1), 12, 0, 0, k.copy(restMinutes = Kid.SAME))!!.seconds); assertEquals("bed", left(fri.plusDays(1), 12, 0, 0, k.copy(restMinutes = 0))!!.why)
        assertEquals(7200L, left(fri, 12, 0, 0, k.copy(restDays = "56"))!!.seconds)
    }

    @Test fun kidsAreKept() {
        val k = Kid("family", "ask", setOf("War"), listOf(film("a")), listOf(film("b")), "picked", listOf(news), 45, 90, 420, 1200, Kid.ANY, "56", false, false, true, false, listOf(film("c")), true)
        assertEquals(k.json().toString(), Kid.of(org.json.JSONObject(k.json().toString())).json().toString()); assertEquals(Kid(), Kid.of(org.json.JSONObject(Kid().json().toString()))); assertEquals(Kid(), Kid.of(null)); assertEquals("movie/c", Kid.of(k.json()).asks[0].key)
    }

    @Test fun timeIsCounted() {
        val f = File.createTempFile("kid", ".json"); val t = KidTime(f); val today = LocalDate.now()
        t.count("Old", 50, today.minusDays(20)); repeat(30) { t.count("Cars") }; t.count("Up", 90); t.close()
        val again = KidTime(f); assertEquals(120L, again.used()); assertEquals(listOf("Up", "Cars"), again.days()[0].second.map { it.name }); assertEquals(1, again.days().size)
        val noon = today.atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(); val k = Kid(minutes = 1)
        assertTrue(again.left(k, noon)!!.seconds <= 0); again.allow(noon + 900_000); assertEquals(900L, KidTime(f).left(k, noon)!!.seconds); f.delete()
    }
}
