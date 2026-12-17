package com.metrolist.shared.ui.settings

import androidx.compose.runtime.Composable
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.integration_off
import com.metrolist.shared.generated.resources.integration_on
import com.metrolist.shared.generated.resources.integration_on_account
import com.metrolist.shared.generated.resources.integration_on_signed_out
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun integrationStatus(
    enabled: Boolean,
    account: String? = null,
    requiresAccount: Boolean = false,
): String =
    when {
        !enabled -> stringResource(Res.string.integration_off)
        !account.isNullOrBlank() -> stringResource(Res.string.integration_on_account, account)
        requiresAccount -> stringResource(Res.string.integration_on_signed_out)
        else -> stringResource(Res.string.integration_on)
    }
