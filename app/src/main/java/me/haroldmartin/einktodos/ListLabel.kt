package me.haroldmartin.einktodos

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp
import me.haroldmartin.riso.RisoTheme
import me.haroldmartin.todos.sync.ListColor

private data class Shades(val light: Color, val dark: Color)

private val palette = mapOf(
    ListColor.BLUE to Shades(Color(0xFF007AFF), Color(0xFF0A84FF)),
    ListColor.BROWN to Shades(Color(0xFF9D8563), Color(0xFFC9A675)),
    ListColor.GRAY to Shades(Color(0xFF5B6770), Color(0xFF727E87)),
    ListColor.GREEN to Shades(Color(0xFF19C759), Color(0xFF30D15B)),
    ListColor.INDIGO to Shades(Color(0xFF5856D6), Color(0xFF5E5CE6)),
    ListColor.LIGHT_BLUE to Shades(Color(0xFF51AAF2), Color(0xFF78C3FF)),
    ListColor.ORANGE to Shades(Color(0xFFFF9500), Color(0xFFFF9F0A)),
    ListColor.PINK to Shades(Color(0xFFEA426A), Color(0xFFFF4F79)),
    ListColor.PURPLE to Shades(Color(0xFFC077DB), Color(0xFFD57FF5)),
    ListColor.RED to Shades(Color(0xFFFF3B30), Color(0xFFFF453A)),
    ListColor.ROSE to Shades(Color(0xFFD9A69F), Color(0xFFEBB5AE)),
    ListColor.YELLOW to Shades(Color(0xFFFFCC00), Color(0xFFFFD60A)),
)

@Composable
internal fun ListLabel(name: String, color: ListColor?) {
    val shades = palette[color]
    if (shades == null) {
        Text(name)
        return
    }
    val theme = RisoTheme.colors
    val fill = if (theme.background.luminance() < theme.content.luminance()) shades.dark else shades.light
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.size(12.dp).background(fill, CircleShape).border(1.dp, theme.content, CircleShape))
        Text(name)
    }
}
