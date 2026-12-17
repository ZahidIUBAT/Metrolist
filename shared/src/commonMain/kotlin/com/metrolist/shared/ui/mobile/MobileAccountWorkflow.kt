package com.metrolist.shared.ui.mobile

import com.metrolist.shared.auth.AuthManager

internal class MobileAccountWorkflow {
    val authManager by lazy { AuthManager().also(AuthManager::restorePersistedSession) }

    suspend fun restoreSession() = authManager.restoreSession()

    suspend fun logout() = authManager.clearAllCredentials()
}
