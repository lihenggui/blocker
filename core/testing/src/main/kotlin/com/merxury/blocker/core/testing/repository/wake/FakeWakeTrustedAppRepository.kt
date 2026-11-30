// Copyright 2026 Blocker
// SPDX-License-Identifier: Apache-2.0

package com.merxury.blocker.core.testing.repository.wake

import com.merxury.blocker.core.data.wake.WakeTrustedAppRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

class FakeWakeTrustedAppRepository(initial: Set<String> = emptySet()) : WakeTrustedAppRepository {
    private val trusted = MutableStateFlow(initial)
    val signers = mutableMapOf<String, String>()
    private val storedSigners = initial.associateWith { "sig-$it" }.toMutableMap()
    var failNextWrite: Boolean = false
    var onWrite: (suspend (String, Boolean) -> Unit)? = null

    override val trustedPackages: Flow<Set<String>> = trusted

    override fun isTrusted(packageName: String): Flow<Boolean> = trusted
        .map { packageName in it }
        .distinctUntilChanged()

    override suspend fun trustedSigners(packageName: String): String? = storedSigners[packageName]

    override suspend fun setTrusted(packageName: String, trusted: Boolean, expectedSigners: String?): Boolean {
        onWrite?.invoke(packageName, trusted)
        if (failNextWrite) {
            failNextWrite = false
            return false
        }
        val currentSigner = signers[packageName] ?: "sig-$packageName"
        if (trusted && expectedSigners != null && currentSigner != expectedSigners) {
            return false
        }
        if (trusted) {
            storedSigners[packageName] = currentSigner
        } else {
            storedSigners.remove(packageName)
        }
        this.trusted.update { current -> if (trusted) current + packageName else current - packageName }
        return true
    }
}
