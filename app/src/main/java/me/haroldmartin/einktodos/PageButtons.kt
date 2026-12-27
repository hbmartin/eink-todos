package me.haroldmartin.einktodos

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import me.haroldmartin.riso.RisoButton
import me.haroldmartin.riso.RisoTheme
import kotlinx.coroutines.launch

@Composable
internal fun PageButtons(scroll: LazyListState) {
    val scope = rememberCoroutineScope()
    val overlap = RisoTheme.layout.minimumTouchTarget
    val overlapPx = with(LocalDensity.current) { overlap.toPx() }

    fun page(direction: Int) {
        scope.launch {
            val viewport = scroll.layoutInfo.viewportSize.height.toFloat()
            val distance = (viewport - overlapPx).coerceAtLeast(viewport / 2)
            scroll.scrollBy(direction * distance)
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = RisoTheme.spacing.extraSmall),
        horizontalArrangement = Arrangement.spacedBy(RisoTheme.spacing.small),
    ) {
        RisoButton(
            onClick = { page(-1) },
            modifier = Modifier.weight(1f),
            enabled = scroll.canScrollBackward,
        ) { Text("Previous") }
        RisoButton(
            onClick = { page(1) },
            modifier = Modifier.weight(1f),
            enabled = scroll.canScrollForward,
        ) { Text("Next") }
    }
}
