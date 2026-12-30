package com.haise.jiyu.security

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Reference-counted tracker for active privacy-sensitive UI scopes (NSFW screens and
 * active incognito reader sessions). Tokenized scopes prevent FLAG_SECURE flickering
 * during overlapping Compose transitions (e.g. AdultHome -> Detail -> Reader).
 */
@Singleton
class PrivacySessionTracker @Inject constructor() {
    private val lock = Any()
    private val nsfwTokens = mutableSetOf<String>()

    private val _isNsfwActive = MutableStateFlow(false)
    val isNsfwActive: StateFlow<Boolean> = _isNsfwActive.asStateFlow()

    private val _isReaderIncognitoActive = MutableStateFlow(false)
    val isReaderIncognitoActive: StateFlow<Boolean> = _isReaderIncognitoActive.asStateFlow()

    fun enterNsfwScope(token: String) {
        synchronized(lock) {
            nsfwTokens.add(token)
            _isNsfwActive.value = nsfwTokens.isNotEmpty()
        }
    }

    fun exitNsfwScope(token: String) {
        synchronized(lock) {
            nsfwTokens.remove(token)
            _isNsfwActive.value = nsfwTokens.isNotEmpty()
        }
    }

    fun setReaderIncognitoActive(active: Boolean) {
        _isReaderIncognitoActive.value = active
    }
}
