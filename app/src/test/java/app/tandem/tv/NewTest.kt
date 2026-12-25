package app.tandem.tv

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import kotlin.random.Random

class NewTest {
    private val ar = "أين كنت طوال هذا الوقت؟ لم أعد أعرف ماذا أقول لك يا صديقي."
    private val ru = "Где ты был всё это время? Я больше не знаю, что тебе сказать."
    private val el = "Πού ήσουν τόση ώρα; Δεν ξέρω πια τι να σου πω, φίλε μου."
    private val he = "איפה היית כל הזמן הזה? אני כבר לא יודע מה להגיד לך."
    private fun mixed(vararg p: Pair<String, String>) = p.forEach { (t, cs) -> repeat(1) { val b = (t + "\n").repeat(8).toByteArray(Charset.forName(cs)); assertEquals(cs, (t + "\n").repeat(8), Letters.decode(b, "")) } }

    @Test fun oldAlphabetsWithLanguage() {
        for ((l, t, cs) in listOf(Triple("ar", ar, "windows-1256"), Triple("ara", ar, "ISO-8859-6"), Triple("ru", ru, "windows-1251"), Triple("rus", ru, "KOI8-R"), Triple("ru", ru, "IBM866"), Triple("el", el.replace("Πού", "Που"), "windows-1253"), Triple("he", he, "windows-1255"),
            Triple("tr", "Neredeydin şimdi? Güneş ışığı çok güzel, ağabey.", "windows-1254"), Triple("pl", "Gdzie byłeś? Już nie wiem, co ci powiedzieć, żółć.", "windows-1250"), Triple("cs", "Příliš žluťoučký kůň úpěl ďábelské ódy", "ISO-8859-2"), Triple("fr", "Où étais-tu ? Ça été très long, garçon.", "windows-1252"),
            Triple("zh", "你去哪儿了？我不知道该说什么。", "GB18030"), Triple("zh", "你去哪裡了？我不知道該說什麼。", "Big5"), Triple("ja", "どこにいたの？何を言えばいいのか分からない。", "Shift_JIS"), Triple("ko", "어디 있었어? 무슨 말을 해야 할지 모르겠어.", "EUC-KR")))
            assertEquals("$l $cs", t.repeat(6), Letters.decode(t.repeat(6).toByteArray(Charset.forName(cs)), l))
    }
    @Test fun oldAlphabetsWithoutLanguage() = mixed(ar to "windows-1256", ru to "windows-1251", el to "windows-1253", he to "windows-1255", "Où étais-tu ? Ça été très long, garçon. Déjà ?" to "windows-1252")
    @Test fun newAlphabets() { assertEquals(ar, Letters.decode(ar.toByteArray(), "ar")); assertEquals(ru, Letters.decode(byteArrayOf(-1, -2) + ru.toByteArray(Charsets.UTF_16LE), "").removePrefix("\uFEFF")); assertEquals("Hello", Letters.decode("Hello".toByteArray(), "ar"))
        val hurt = ar.repeat(9).toByteArray().also { it[40] = 0x20 }; assertTrue("أعرف ماذا أقول" in Letters.decode(hurt, "ar")) }

    @Test fun ranksSubtitlesByRelease() {
        val v = "The.Film.2019.1080p.BluRay.x264-SPARKS.mkv"
        fun s(n: String, l: String = "eng", exact: Boolean = false) = ExtraSub("http://x/${n.hashCode()}", l, "Add-on", n, exact)
        val same = s("The.Film.2019.1080p.BluRay.x264-SPARKS.srt"); val group = s("The.Film.2019.720p.BluRay.x264-SPARKS"); val web = s("The.Film.2019.1080p.WEB-DL.DDP5.1.H264-EVO"); val cam = s("The Film 2019 HDCAM"); val ar1 = s("The.Film.2019.WEB", "ara")
        val r = Match.rank(listOf(cam, web, ar1, group, same), v, listOf("en", "ar"))
        assertEquals(listOf(same, group, web, cam, ar1).map { it.name }, r.map { it.name }); assertEquals(100, r[0].fit)
        assertEquals("c", Match.rank(listOf(same, s("c", exact = true)), v, listOf("en")).first().name)
        assertEquals(0, Match.score("", "x"))
    }
    @Test fun fileHash() {
        val head = ByteArray(65536); val tail = ByteArray(65536); ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN).putLong(0x0102030405060708); ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN).putLong(1)
        assertEquals("%016x".format(0x0102030405060708 + 1 + 200_000), Match.hash(200_000, head, tail))
    }
    @Test fun readsSubtitleNames() {
        val a = ExtraSub.of(JSONObject("""{"url":"u","lang":"eng","m":"i","subtitleFileName":"Film.srt","movieReleaseName":"Film-X"}"""), "A"); assertEquals("Film.srt", a.name); assertFalse(a.exact)
        assertTrue(ExtraSub.of(JSONObject("""{"url":"u","lang":"eng","m":"h"}"""), "A").exact); assertEquals("", ExtraSub.of(JSONObject("""{"url":"u","lang":"eng"}"""), "A").name)
    }

    private fun talk(seed: Int, minutes: Int): List<SideSub.Line> { val r = Random(seed); var t = 5000L; return buildList { while (t < minutes * 60_000L) { val d = r.nextLong(900, 4200); add(SideSub.Line(t, t + d, "x")); t += d + if (r.nextInt(6) == 0) r.nextLong(6000, 25_000) else r.nextLong(80, 2500) } } }
    private fun moved(l: List<SideSub.Line>, by: Long, scale: Double = 1.0) = l.map { SideSub.Line((it.from / scale - by).toLong(), (it.to / scale - by).toLong(), it.text) }.filter { it.from >= 0 }
    @Test fun matchesAnotherFile() {
        val good = talk(1, 60)
        for (by in listOf(0L, 2300, -4100, 38_000)) { val f = Align.toLines(good, moved(good, by)); assertTrue("$by", f.sure); assertEquals(by.toDouble(), f.shift.toDouble(), 150.0); assertEquals(1.0, f.scale, 0.0) }
        val slow = Align.toLines(good, moved(good, 1500, 25 / 23.976)); assertTrue(slow.sure); assertEquals(25 / 23.976, slow.scale, 1e-9)
        assertFalse(Align.toLines(good, talk(2, 60)).sure)
    }
    /** Sound with bursts where people talk, over steady noise and a slow swell like music. */
    private fun sound(l: List<SideSub.Line>, from: Int, to: Int, ear: Ear) {
        val rate = 16_000; val r = Random(5); ear.on = true; ear.format(rate, 1, androidx.media3.common.C.ENCODING_PCM_16BIT)
        val b = ByteBuffer.allocateDirect(rate / 10 * 2).order(ByteOrder.nativeOrder()); var s = 0.0
        for (k in from * 10 until to * 10) { val ms = k * 100L; val on = l.any { ms + 50 in it.from..it.to } && r.nextInt(10) > 1; b.clear()
            for (i in 0 until rate / 10) { s = s * .55 + r.nextDouble(-1.0, 1.0); val music = Math.sin(2 * Math.PI * 90 * (k * 1600 + i) / rate) * 3000 * (1 + Math.sin(k / 170.0)); b.putShort((s * (if (on) 5200 else 900) + music).coerceIn(-32000.0, 32000.0).toInt().toShort()) }
            b.flip(); ear.hear(b, ms) }
    }
    @Test fun matchesVoices() {
        val real = talk(7, 40)
        for (by in listOf(0L, 3200, -6400)) { val ear = Ear(); sound(real, 600, 900, ear); val (v, seen, from) = ear.voices()!!; val f = Align.toSound(v, seen, from, moved(real, by)); assertTrue("$by fit ${f.fit}", f.sure); assertEquals(by.toDouble(), f.shift.toDouble(), 450.0) }
        val ear = Ear(); sound(real, 600, 900, ear); val (v, seen, from) = ear.voices()!!; assertFalse(Align.toSound(v, seen, from, talk(99, 40)).sure)
    }
    @Test fun earStaysOffUntilAsked() { val e = Ear(); e.format(16_000, 1, androidx.media3.common.C.ENCODING_PCM_16BIT); e.hear(ByteBuffer.allocate(32_000), 0); assertEquals(0, e.heardMs); assertNull(e.voices()) }

    @Test fun noticesASlowSource() {
        fun run(waits: List<Pair<Int, Int>>, jump: Int = -1): Boolean { val p = Pace(); var hit = false; for (t in 0..600) { if (t == jump) p.jumped(t * 1000L); if (p.check(1000L + t * 1000L, waits.any { t in it.first until it.second })) hit = true }; return hit }
        assertFalse(run(emptyList())); assertFalse(run(listOf(20 to 26, 200 to 206)))
        assertTrue(run(listOf(20 to 25, 40 to 45, 60 to 65, 80 to 85))); assertTrue(run(listOf(100 to 145)))
        assertFalse(run(listOf(20 to 25, 200 to 205, 400 to 405, 590 to 595))); assertFalse(run(listOf(100 to 112), jump = 100))
    }
    @Test fun picksALighterSource() {
        fun s(size: Long, seeds: Int) = Parse.source(JSONObject().put("name", "x").put("title", "Film 1080p 👤 $seeds 💾 $size GB").put("infoHash", "$size$seeds".padEnd(40, 'a')), "A", 0)
        val big = s(20, 10); val alsoBig = s(19, 3); val small = s(4, 30); assertEquals(small, lighter(big, listOf(alsoBig, small))); assertEquals(alsoBig, lighter(big, listOf(alsoBig))); assertNull(lighter(big, emptyList()))
    }

    @Test fun skipParts() {
        val dur = 1_400_000L
        assertEquals(listOf(Segment("intro", 61_000, 151_000), Segment("outro", 1_300_000, dur)), Skips.introdb(JSONObject("""{"intro":{"start_ms":61000,"end_ms":151000},"recap":null,"outro":{"start_ms":1300000,"end_ms":null}}"""), dur))
        assertEquals(listOf(Segment("intro", 0, 40_000), Segment("outro", 1_350_000, dur)), Skips.theintrodb(JSONObject("""{"intro":[{"start_ms":null,"end_ms":40000}],"credits":[{"start_ms":1350000,"end_ms":null}]}"""), dur))
        val ani = JSONObject("""{"found":true,"results":[{"interval":{"startTime":1290.5,"endTime":1380.5},"skipType":"ed","episodeLength":1410},{"interval":{"startTime":70,"endTime":160},"skipType":"op","episodeLength":1410}]}""")
        assertEquals(listOf(Segment("intro", 70_000, 160_000), Segment("outro", 1_280_500, 1_370_500)), Skips.aniskip(ani, dur))
        assertEquals(listOf(Segment("intro", 30_000, 100_000), Segment("outro", 1_300_000, dur)), Skips.chapters(listOf(0L to "Prologue", 30_000L to "Opening", 100_000L to "Part A", 1_300_000L to "Ending"), dur))
        assertTrue(Skips.introdb(JSONObject("""{"intro":{"start_ms":5000,"end_ms":4000}}"""), dur).isEmpty())
    }

    @Test fun channelLists() {
        val p = M3u.read("l", """#EXTM3U url-tvg="http://g/a.xml.gz"
#EXTINF:-1 tvg-id="one.uk" tvg-logo="http://l/1.png" group-title="News, World",One News (1080p) [Geo-blocked]
#EXTVLCOPT:http-user-agent=Agent X
http://s/1.m3u8
#EXTINF:-1,Bare
#EXTGRP:Sport
http://s/2.m3u8|Referer=http://r/
not a channel""".lineSequence())
        assertEquals(listOf("http://g/a.xml.gz"), p.guides); assertEquals(2, p.stations.size); val a = p.stations[0]; val b = p.stations[1]
        assertEquals("One News", ChannelName.tidy(a.title.name)); assertEquals("1080p", ChannelName.quality(a.title.name)); assertEquals("one.uk", a.guide); assertEquals("http://l/1.png", a.title.poster); assertEquals("Agent X", a.headers["User-Agent"]); assertEquals("http://s/1.m3u8", a.url)
        assertEquals("http://s/2.m3u8", b.url); assertEquals("http://r/", b.headers["Referer"]); assertEquals(listOf("Sport"), b.title.genres); assertTrue(a.title.live); assertNotEquals(a.title.id, b.title.id)
    }
    @Test fun channelNamesMeet() { assertEquals(ChannelName.key("BBC One HD"), ChannelName.key("bbc one (1080p)")); assertNotEquals(ChannelName.key("Canal"), ChannelName.key("Canal+")); assertNotEquals(ChannelName.key("One"), ChannelName.key("One 2")) }
    @Test fun guideTimes() { assertEquals(1_766_620_800_000, Xmltv.time("20251225000000 +0000")); assertEquals(1_766_620_800_000 - 5 * 3600_000, Xmltv.time("20251225000000 +0500")); assertEquals(1_766_620_800_000, Xmltv.time("20251225000000")); assertEquals(1_766_620_800_000, Xmltv.time("202512250000")) }
    @Test fun readsGuide() {
        val xml = """<?xml version="1.0"?><!DOCTYPE tv SYSTEM "xmltv.dtd"><tv><channel id="one.uk"><display-name>One</display-name><display-name>One HD</display-name></channel>
<programme start="20251225100000 +0000" stop="20251225110000 +0000" channel="one.uk"><title>News &amp; weather</title><desc>All of it.</desc></programme><programme start="20251220100000 +0000" stop="20251220110000 +0000" channel="one.uk"><title>Old</title></programme></tv>"""
        for (zip in listOf(false, true)) { val bytes = if (!zip) xml.toByteArray() else java.io.ByteArrayOutputStream().also { o -> java.util.zip.GZIPOutputStream(o).use { it.write(xml.toByteArray()) } }.toByteArray()
            val ch = ArrayList<Pair<String, List<String>>>(); val pr = ArrayList<Pair<String, Programme>>(); val day = Xmltv.time("20251225000000 +0000")
            Xmltv.read(bytes.inputStream(), day, day + 86_400_000, { a, b -> ch += a to b }, { a, b -> pr += a to b })
            assertEquals(listOf("one.uk" to listOf("One", "One HD")), ch); assertEquals(1, pr.size); assertEquals("News & weather", pr[0].second.name); assertEquals("All of it.", pr[0].second.about); assertEquals(day + 10 * 3600_000, pr[0].second.start) }
    }
    @Test fun logoPlates() {
        val w = 40; val h = 20; fun pic(ink: Int, back: Int) = IntArray(w * h) { i -> val x = i % w; val y = i / w; if (x in 8..31 && y in 6..13) ink else back }
        val usual = 0xFF171412.toInt()
        assertNull(Plate.behind(pic(0xFFFFFFFF.toInt(), 0), w, h, usual)); assertEquals(Plate.LIGHT, Plate.behind(pic(0xFF101010.toInt(), 0), w, h, usual))
        val red = 0xFFC01020.toInt(); val got = Plate.behind(pic(0xFFFFFFFF.toInt(), red), w, h, usual)!!; assertEquals(0xC0, got shr 16 and 255)
    }

    @Test fun translates() {
        val d = Dictionary(sequenceOf("// note", "Home = Accueil", "Films = Films", "Remove {}? = Retirer {} ?", "Found {} channels = {} chaînes", "{} channels = {} ch", "Swap {} and {} = {2} puis {1}", "made for this file = fait pour lui", "French = Français", "{} Trying next. = {} Suivant.", "Too slow. = Trop lent.", "Line\\nTwo = Un\\nDeux"))
        assertEquals("Accueil", d.of("Home")); assertEquals("Home", d.of("Home".raw)); assertEquals("Retirer Home ?", d.of("Remove ${"Home".raw}?")); assertEquals("Retirer Accueil ?", d.of("Remove Home?"))
        assertEquals("12 chaînes", d.of("Found 12 channels")); assertEquals("b puis a", d.of("Swap a and b")); assertEquals("Nothing known", d.of("Nothing known")); assertEquals("Un\nDeux", d.of("Line\nTwo"))
        assertEquals("Français, Add On, fait pour lui", d.of("French, ${"Add On".raw}, made for this file")); assertEquals("Trop lent. Suivant.", d.of("Too slow. Trying next."))
        val a = Dictionary(sequenceOf("Remove {}? = حذف {}؟"), rtl = true); assertEquals("\u2068Doc+\u2069", a.of("Doc+".raw)); assertEquals("حذف \u2068Doc+\u2069؟", a.of("Remove ${"Doc+".raw}?")); assertEquals("قناة", a.of("قناة".raw))
        val b = Dictionary(sequenceOf("{}, switch profile = {}، تبديل", "{} channels = {} قناة"), rtl = true); assertEquals("\u2068Me\u2069، تبديل", b.of("${"Me".opening}, switch profile")); assertEquals("\u2068Two channels\u2069", b.of("Two channels".raw))
        assertEquals("cash \$1 \\ back".let { "Retirer $it ?" }, d.of("Remove ${"cash \$1 \\ back".raw}?"))
    }
    @Test fun dictionariesAreWhole() {
        val dir = java.io.File("src/main/assets/lang"); val all = Lang.offered.map { it.first }.filter { it != "en" }.associateWith { c -> java.io.File(dir, "$c.txt").readLines().filter { " = " in it && !it.startsWith("//") }.associate { l -> l.substringBefore(" = ") to l.substringAfter(" = ") } }
        val keys = all.values.first().keys; assertTrue(keys.size > 800)
        for ((c, m) in all) { assertEquals(c, keys, m.keys); for ((k, v) in m) { assertTrue("$c $k", v.isNotBlank()); assertEquals("$c $k", Regex("""\{\d?\}""").findAll(k).count(), Regex("""\{\d?\}""").findAll(v).count()) } }
    }
    @Test fun choosesLanguage() { assertEquals("ar", Lang.resolve("auto", "ar")); assertEquals("en", Lang.resolve("auto", "ja")); assertEquals("de", Lang.resolve("de", "ar")) }

    @Test fun ages() {
        val raw = java.io.File("src/main/assets/ages.bin").readBytes(); val b = ByteBuffer.wrap(raw); val n = b.int; val l = IntArray(n) { b.int }; assertTrue(n > 40_000); assertTrue((1 until n).all { l[it - 1] < l[it] })
        assertTrue(Ages.find(l, "tt0133093")!! >= 16); assertEquals(0, Ages.find(l, "tt0114709")); assertNull(Ages.find(l, "tt9999999999")); assertNull(Ages.find(l, "kitsu:12")); assertNull(Ages.find(l, "tt0"))
        // Rated harmless in much of Europe, but not made for children.
        assertTrue(Ages.find(l, "tt0314331")!! >= 13); assertTrue(Ages.find(l, "tt0903747")!! >= 16); assertTrue(Ages.find(l, "tt2294629")!! <= 10); assertTrue(Ages.find(l, "tt0126029")!! <= 10)
    }
    @Test fun newEpisodeNotices() {
        val now = 1_766_620_800_000L; val day = 86_400_000L; fun ep(n: Int, at: Long) = Episode("tt1:1:$n", 1, n, "E$n", at, "", "")
        val t = Title("series", "tt1", "Show"); val old = t to ep(1, now - 5 * day); val fresh = t to ep(2, now - 3600_000)
        assertEquals(listOf(fresh), NewEpisodes.tellable(listOf(old, fresh), null, now)); assertEquals(listOf(old), NewEpisodes.tellable(listOf(old, fresh), setOf("tt1:1:2"), now))
    }
}
