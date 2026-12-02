package com.passvault.core.designsystem.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import com.passvault.core.designsystem.generated.resources.*
import com.passvault.core.designsystem.theme.LocalPassVaultExtendedColors
import com.passvault.core.designsystem.theme.PassVaultTextStyles
import com.passvault.core.designsystem.tokens.LocalReducedMotion
import org.jetbrains.compose.resources.stringResource

@Composable
fun SecurityScoreRing(score: Int, modifier: Modifier = Modifier) {
    val value = score.coerceIn(0, 100)
    val description = stringResource(Res.string.workspace_score, value)
    val colors = LocalPassVaultExtendedColors.current
    val ink = when (value) {
        in 80..100 -> colors.strong
        in 50..79 -> colors.moderate
        else -> colors.weak
    }
    val track = MaterialTheme.colorScheme.outlineVariant
    val sweep = value * 3.6f
    val angle = if (LocalReducedMotion.current) sweep else animateFloatAsState(sweep).value
    Box(modifier.size(88.dp).clearAndSetSemantics { contentDescription = description }, Alignment.Center) {
        Canvas(Modifier.matchParentSize()) {
            val width = 5.dp.toPx()
            val origin = Offset(width / 2, width / 2)
            val bounds = Size(size.width - width, size.height - width)
            val stroke = Stroke(width, cap = StrokeCap.Round)
            drawArc(track, -90f, 360f, false, origin, bounds, style = stroke)
            drawArc(ink, -90f, angle, false, origin, bounds, style = stroke)
        }
        Text(value.toString(), style = PassVaultTextStyles.MonospaceLarge)
    }
}
