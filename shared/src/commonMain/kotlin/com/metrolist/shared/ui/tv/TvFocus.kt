package com.metrolist.shared.ui.tv

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.metrolist.shared.ui.components.focusOutline

@Composable
fun Modifier.tvFocusHighlight(
    shape: Shape = RoundedCornerShape(12.dp),
    scale: Float = 1f,
    bringIntoView: Boolean = true,
    borderWidth: Dp = 3.dp,
    color: Color = MaterialTheme.colorScheme.primary,
): Modifier = focusOutline(shape, color, borderWidth)
