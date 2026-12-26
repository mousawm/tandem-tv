package app.tandem.tv

import org.junit.Assert.*
import org.junit.Test

class HintsTest {
    private fun film(n: String, y: String = "") = Title("movie", n + y, n, year = y)
    private fun chan(n: String) = Title("tv", "m3u:1:$n", n)
    private fun names(q: String, l: List<Title>) = Hints.best(q, l).map { it.name }

    @Test fun startsFirstThenWordsAndNeverMoreThanFour() {
        val l = listOf("The Dune Sea", "Dune: Part Two", "Dunes of Mars", "Dune", "Sand Dune", "Arrakis").map { film(it) }
        assertEquals(listOf("Dune", "Dune: Part Two", "Dunes of Mars", "The Dune Sea"), names("dune", l))
    }
    @Test fun marksAccentsAndSpacesDoNotMatter() {
        assertEquals(listOf("Amélie"), names("amelie", listOf(film("Amélie"), film("Alien"))))
        assertEquals(listOf("Spider-Man"), names("spiderman", listOf(film("Spider-Man"), film("Superman"))))
        assertEquals(listOf("مسلسل النور"), names("النور", listOf(film("مسلسل النور"), film("Nour"))))
    }
    @Test fun wellKnownBeforeObscureNamesakes() { assertEquals(listOf("2021", "2024", "1984", "1989"), Hints.best("dune", listOf(film("Dune", "2021"), film("Dune: Part Two", "2024"), film("Dune", "1984"), film("Dune", "1989"))).map { it.year }) }
    @Test fun nothingThatDoesNotMatch() { assertEquals(emptyList<String>(), names("zzz", listOf(film("Dune")))); assertEquals(emptyList<String>(), names("  ", listOf(film("Dune")))) }
    @Test fun sameFilmOnceButRemakesBoth() { assertEquals(2, Hints.best("dune", listOf(film("Dune", "1984"), film("Dune", "2021"), film("Dune", "2021").copy(id = "x"))).size) }
    @Test fun channelsMatchEveryWord() { assertEquals(listOf("BBC News HD"), names("news bbc", listOf(chan("BBC One"), chan("BBC News HD"), chan("Sky News")))) }
    @Test fun officialTrailersFirst() {
        val l = listOf(Clip("DUNE - FINAL TRAILER", "a"), Clip("Behind the scenes", "b", "Featurette"), Clip("Dune Teaser", "c"), Clip("Dune Official Trailer", "d"), Clip("Dune concept trailer (fan made)", "e"), Clip("Main", "f", "Trailer", true), Clip("Official Teaser", "g", "Teaser"))
        assertEquals(listOf("d", "f", "a", "g", "c", "b", "e"), Clip.order(l).map { it.id })
    }
    @Test fun listsStayStillUntilTheEdgeIsNear() {
        fun go(at: Float) = Calm.calculateScrollDistance(at, 50f, 500f)
        assertEquals(0f, go(100f), .1f); assertEquals(0f, go(300f), .1f); assertEquals(60f, go(400f), .1f); assertEquals(-40f, go(30f), .1f); assertEquals(330f, Calm.calculateScrollDistance(400f, 900f, 500f), .1f)
    }
    @Test fun highlightGoesToTheNextOneLeft() {
        val l = listOf("a", "b", "c", "d")
        assertEquals("c", Focus.after(l, 1, listOf("a", "c", "d"))); assertEquals("c", Focus.after(l, 1, listOf("d", "a", "c"))); assertEquals("c", Focus.after(l, 3, listOf("a", "b", "c")))
        assertEquals(null, Focus.after(l, 0, emptyList())); assertEquals("x", Focus.after(l, 0, listOf("x")))
    }

    @Test fun findsArabicHoweverItsTyped() {
        for ((typed, name) in listOf("اخبار" to "قناة الأخبار", "الجزيره" to "الجزيرة HD", "مستشفي" to "مستشفى", "الاسلام" to "الإسلام", "محمد" to "مُحَمَّد", "سؤال" to "سوال", "العربية" to "العـــربية", "24" to "العربية ٢٤", "کتاب" to "كتاب", "ISTANBUL" to "İstanbul", "istanbul" to "ISTANBUL", "kislar" to "Kışlar", "amelie" to "Amélie", "bbc one" to "BBC One HD", "one bbc" to "BBC One"))
            assertTrue("$typed in $name", Hints.having(typed)(name))
        for ((typed, name) in listOf("اخبار" to "الجزيرة", "bbc two" to "BBC One")) assertFalse("$typed in $name", Hints.having(typed)(name))
        assertTrue(Hints.having("")("Anything")); assertTrue(Hints.having("+")("Canal+")); assertFalse(Hints.having("+")("Canal"))
        assertEquals("spider man", Hints.plain("  Spider-Man! ")); assertEquals("", Hints.plain("★ ")); assertEquals("عربي 24", Hints.plain("عَرَبي ٢٤"))
    }
}
