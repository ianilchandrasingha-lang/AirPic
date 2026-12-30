package app.framed.camera.ui.camera

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.framed.camera.ui.theme.FramedColors
import app.framed.camera.ui.theme.liquidGlass

/** Round glass button. Shows [text] in place of the icon when a value is set. */
@Composable
internal fun GlassCircle(
    icon: ImageVector,
    description: String,
    modifier: Modifier = Modifier,
    text: String? = null,
    active: Boolean = false,
    enabled: Boolean = true,
    size: Int = 42,
    onClick: () -> Unit,
) {
    val tint = if (active) FramedColors.TungstenAmber else Color.White
    Box(
        modifier = modifier
            .size(size.dp)
            .alpha(if (enabled) 1f else 0.4f)
            .liquidGlass(CircleShape)
            .clickable(enabled = enabled, onClickLabel = description, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (text != null) {
            Text(text, color = tint, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        } else {
            Icon(icon, description, tint = tint, modifier = Modifier.size((size / 2).dp))
        }
    }
}

internal class ControlTile(
    val label: String,
    val value: String,
    val icon: ImageVector,
    val active: Boolean = false,
    val onClick: () -> Unit,
)

/** Control-Center style panel: every camera setting, labelled, in one place. */
@Composable
internal fun ControlPanel(tiles: List<ControlTile>, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(10.dp)
            .liquidGlass(RoundedCornerShape(32.dp), tint = Color(0x99101014))
            .verticalScroll(rememberScrollState())
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        tiles.chunked(3).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { tile ->
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .height(84.dp)
                            .clip(RoundedCornerShape(22.dp))
                            .background(
                                if (tile.active) FramedColors.TungstenAmber else Color.White.copy(alpha = 0.12f),
                            )
                            .clickable(role = Role.Button, onClick = tile.onClick)
                            .padding(6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        val tint = if (tile.active) Color.Black else Color.White
                        Icon(tile.icon, null, tint = tint, modifier = Modifier.size(22.dp))
                        Text(tile.label, color = tint, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                        Text(tile.value, color = tint.copy(alpha = 0.65f), fontSize = 10.sp, maxLines = 1)
                    }
                }
                repeat(3 - row.size) { Box(Modifier.weight(1f)) }
            }
        }
    }
}

/** iOS-style mode switch above the shutter. */
@Composable
internal fun ModeSelector(labels: List<String>, selected: Int, enabled: Boolean, onSelect: (Int) -> Unit) {
    Row(
        modifier = Modifier
            .alpha(if (enabled) 1f else 0.4f)
            .liquidGlass(CircleShape)
            .padding(3.dp),
    ) {
        labels.forEachIndexed { index, label ->
            val isSelected = index == selected
            Text(
                label,
                color = if (isSelected) FramedColors.TungstenAmber else Color.White,
                fontSize = 12.sp,
                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(if (isSelected) Color.White.copy(alpha = 0.18f) else Color.Transparent)
                    .clickable(enabled = enabled, role = Role.Tab) { if (!isSelected) onSelect(index) }
                    .padding(horizontal = 13.dp, vertical = 7.dp),
            )
        }
    }
}
