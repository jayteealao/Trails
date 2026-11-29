package com.jayteealao.trails.common

import com.google.firebase.appcheck.AppCheckProviderFactory
import com.google.firebase.appcheck.playintegrity.PlayIntegrityAppCheckProviderFactory

/**
 * A release build proves itself to Firebase with Play Integrity. Firebase AI Logic enforces
 * App Check, so without a provider every on-device summary request is refused.
 */
fun appCheckProviderFactory(): AppCheckProviderFactory =
    PlayIntegrityAppCheckProviderFactory.getInstance()
