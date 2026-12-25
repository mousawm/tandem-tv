package app.tandem.tv

import android.content.Context
import org.json.JSONArray
import java.io.DataInputStream
import java.io.File

/**
 * Age ratings, from a list that comes with the app. Nothing about what a child looks at leaves the TV.
 * The list was made from Wikidata, which is free for anyone to use (CC0).
 */
class Ages(private val context: Context) {
    private val list by lazy { runCatching { context.assets.open("ages.bin").use { s -> val d = DataInputStream(s.buffered(1 shl 16)); IntArray(d.readInt()) { d.readInt() } } }.getOrDefault(IntArray(0)) }
    /** Until 0.8 one list of allowed titles counted for all children. Each has their own now, and starts with what was on it. */
    fun hand(profiles: Profiles) {
        val file = File(context.filesDir, "allowed.json"); if (!file.exists()) return
        share(profiles, runCatching { JSONArray(file.readText()).strings() }.getOrDefault(emptyList())); file.delete()
    }
    fun share(profiles: Profiles, keys: List<String>) { for (p in profiles.list.filter { it.age > 0 }) { val new = keys.filter { k -> '/' in k && p.kid.allow.none { it.key == k } }.map { Title(it.substringBefore('/'), it.substringAfter('/'), "") }; if (new.isNotEmpty()) profiles.put(p.copy(kid = p.kid.copy(allow = p.kid.allow + new))) } }

    fun of(id: String): Int? = find(list, id)
    fun see(t: Title, p: Profile): See = if (p.age == 0) See.YES else Rules.see(t, p.age, p.kid, of(t.id))

    companion object {
        /** Each number is an IMDb number and an age in its last five bits, in order. */
        fun find(list: IntArray, id: String): Int? {
            val n = id.takeIf { it.startsWith("tt") }?.drop(2)?.takeWhile { it.isDigit() }?.toLongOrNull()?.takeIf { it in 1 until (1L shl 26) } ?: return null
            val i = java.util.Arrays.binarySearch(list, (n shl 5).toInt()).let { if (it < 0) -it - 1 else it }
            return list.getOrNull(i)?.takeIf { it shr 5 == n.toInt() }?.and(31)
        }
        val limits = listOf(7 to "7 and under", 10 to "10 and under", 13 to "13 and under", 16 to "16 and under")
    }
}
