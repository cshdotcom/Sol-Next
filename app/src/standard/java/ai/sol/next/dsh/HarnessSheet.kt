package ai.sol.next.dsh

import ai.sol.next.SolNextApp
import androidx.compose.runtime.Composable

internal const val hasLocalHost = false

@Composable
internal fun HarnessSheet(app: SolNextApp, draft: String, close: () -> Unit, prefill: (String) -> Unit) = Unit
