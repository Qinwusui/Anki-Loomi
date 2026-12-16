package com.anki.loomi.designsystem

import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf

/** Dashboard-owned slots avoid direct dependencies between sibling features. */
class DecisionSlots(
    val home: @Composable () -> Unit,
    val profile: @Composable () -> Unit,
    val launch: @Composable () -> Unit,
    val invitation: @Composable (String) -> Unit,
    val invitations: Set<String>,
)

val LocalDecisions = compositionLocalOf<DecisionSlots?> { null }
