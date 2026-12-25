package app.tandem.tv

import android.app.SearchManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.BaseColumns
import kotlinx.coroutines.*

/** Answers the search on the TV's home screen with films and shows from the add-ons. Choosing one opens it here. */
class TvSearch : ContentProvider() {
    override fun onCreate() = true
    override fun getType(uri: Uri) = SearchManager.SUGGEST_MIME_TYPE

    override fun query(uri: Uri, columns: Array<out String>?, where: String?, args: Array<out String>?, order: String?): Cursor {
        val out = MatrixCursor(COLUMNS); if (uri.pathSegments.firstOrNull() != SearchManager.SUGGEST_URI_PATH_QUERY) return out
        val q = (args?.firstOrNull() ?: uri.pathSegments.drop(1).firstOrNull().orEmpty()).trim().take(100); val app = context?.applicationContext as? App ?: return out
        if (q.length < 2) return out
        val most = uri.getQueryParameter(SearchManager.SUGGEST_PARAMETER_LIMIT)?.toIntOrNull()?.coerceIn(1, 20) ?: 10
        val got = runBlocking(Dispatchers.IO) { find(app, q) }.take(most)
        got.forEachIndexed { i, t -> out.addRow(arrayOf<Any?>(i.toLong(), t.name, t.year.ifEmpty { t.genres.take(2).joinToString() }, t.poster, "video/mp4", Regex("""\d{4}""").find(t.year)?.value?.toInt() ?: 0, 0L, Intent.ACTION_VIEW, Uri.Builder().scheme("tandem").authority("title").appendPath(t.type).appendPath(t.id).build().toString(), t.key)) }
        return out
    }

    /** The TV asks before anyone has chosen a profile. Then a limit on any profile counts, because it could be a child asking. */
    private suspend fun find(app: App, q: String): List<Title> {
        val kids = (app.profile?.let { listOf(it) } ?: app.profiles.list).filter { it.age > 0 }; if (app.profile?.let { it.age > 0 && !it.kid.search } == true) return emptyList()
        val got = java.util.Collections.synchronizedList(mutableListOf<Pair<Int, List<Title>>>()); val order = app.addons.catalogs().map { it.key }
        withTimeoutOrNull(4000) { app.addons.search(q) { c, l -> got += order.indexOf(c.key) to l } }
        return rank(synchronized(got) { got.toList() }.sortedBy { it.first }.flatMap { it.second }.filter { it.type in setOf("movie", "series") && kids.all { p -> app.ages.see(it, p) == See.YES } }, q)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, where: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, where: String?, args: Array<out String>?) = 0

    companion object {
        private val COLUMNS = arrayOf(BaseColumns._ID, SearchManager.SUGGEST_COLUMN_TEXT_1, SearchManager.SUGGEST_COLUMN_TEXT_2, SearchManager.SUGGEST_COLUMN_RESULT_CARD_IMAGE, SearchManager.SUGGEST_COLUMN_CONTENT_TYPE, SearchManager.SUGGEST_COLUMN_PRODUCTION_YEAR, SearchManager.SUGGEST_COLUMN_DURATION, SearchManager.SUGGEST_COLUMN_INTENT_ACTION, SearchManager.SUGGEST_COLUMN_INTENT_DATA, SearchManager.SUGGEST_COLUMN_SHORTCUT_ID)
        /** Exact names first, then those that start with the words. */
        fun rank(l: List<Title>, q: String): List<Title> { fun s(x: String) = x.lowercase().filter { it.isLetterOrDigit() }
            val w = s(q); return l.distinctBy { it.key }.sortedBy { t -> s(t.name).let { if (it == w) 0 else if (it.startsWith(w)) 1 else 2 } } }
    }
}
