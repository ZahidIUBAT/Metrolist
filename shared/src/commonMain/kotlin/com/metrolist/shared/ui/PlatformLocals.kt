package com.metrolist.shared.ui

import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.compositionLocalOf

val LocalPlayerImmersiveMode: ProvidableCompositionLocal<Boolean> = compositionLocalOf { false }
