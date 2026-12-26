package app.tandem.tv

import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** What Tandem is shown on: a TV with a remote, a phone held upright, or a tablet, which looks like the TV but is touched. */
object Form {
    var kind by mutableStateOf("tv"); private set
    val phone get() = kind == "phone"; val tv get() = kind == "tv"
    fun of(choice: String, television: Boolean, touch: Boolean, narrow: Int) = when { choice != "auto" -> choice; television || !touch -> "tv"; narrow < 600 -> "phone"; else -> "tablet" }
    fun read(c: Context, choice: String) {
        val now = c.resources.configuration; val pm = c.packageManager
        kind = of(choice, now.uiMode and Configuration.UI_MODE_TYPE_MASK == Configuration.UI_MODE_TYPE_TELEVISION || pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK), pm.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN), now.smallestScreenWidthDp)
    }
}

/** The room at the sides: on a page of the menu, and on a page of its own. */
val side: Dp get() = if (Form.phone) 20.dp else 32.dp
val wideSide: Dp get() = if (Form.phone) 20.dp else 48.dp
/** The room above a page. A phone has its clock and battery there. */
@Composable fun top(tv: Dp): Dp = if (Form.phone) WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + 12.dp else tv

/** The buttons at the top of a page. On a phone they run on past the edge, to be pushed along. On a TV they go on below when the words are too long for one line. */
@OptIn(ExperimentalLayoutApi::class)
@Composable fun Bar(modifier: Modifier = Modifier, gap: Dp = 10.dp, content: @Composable RowScope.() -> Unit) =
    if (Form.phone) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).then(modifier), Arrangement.spacedBy(gap), Alignment.CenterVertically, content)
    else FlowRow(modifier, Arrangement.spacedBy(gap), Arrangement.spacedBy(gap), Alignment.CenterVertically) { content() }

/** Buttons that belong together. They go on below when there's no room beside each other. */
@OptIn(ExperimentalLayoutApi::class)
@Composable fun Acts(modifier: Modifier = Modifier, content: @Composable FlowRowScope.() -> Unit) = FlowRow(modifier, Arrangement.spacedBy(10.dp), Arrangement.spacedBy(10.dp), content = content)
