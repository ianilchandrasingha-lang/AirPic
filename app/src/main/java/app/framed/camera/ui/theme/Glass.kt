package app.framed.camera.ui.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp

/**
 * "Liquid glass" styling: a translucent tint, a top highlight and a lit rim.
 * It does not blur what is behind it, so it stays cheap over the live preview.
 */
object Glass {
    val Fill = Brush.verticalGradient(
        listOf(Color.White.copy(alpha = 0.20f), Color.White.copy(alpha = 0.08f), Color.White.copy(alpha = 0.12f)),
    )
    val Rim = Brush.linearGradient(
        listOf(Color.White.copy(alpha = 0.55f), Color.White.copy(alpha = 0.08f), Color.White.copy(alpha = 0.30f)),
    )
    /** Darkens the preview behind glass so white text stays readable. */
    val Smoke = Color(0x73101014)
    /** Soft backdrop that gives the translucent surfaces something to sit on. */
    val Backdrop = Brush.verticalGradient(
        listOf(Color(0xFF1B2033), Color(0xFF050507), Color(0xFF17121F)),
    )
}

fun Modifier.liquidGlass(
    shape: Shape = RoundedCornerShape(24.dp),
    tint: Color? = null,
): Modifier = this
    .clip(shape)
    .background(Glass.Smoke)
    .background(Glass.Fill)
    .then(if (tint != null) Modifier.background(tint) else Modifier)
    .border(1.dp, Glass.Rim, shape)
