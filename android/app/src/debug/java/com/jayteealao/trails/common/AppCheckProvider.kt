package com.jayteealao.trails.common

import com.google.firebase.appcheck.AppCheckProviderFactory
import com.google.firebase.appcheck.debug.DebugAppCheckProviderFactory

/**
 * A debug build uses the App Check debug provider: on first start it logs a debug token
 * ("Enter this debug secret into the allow list"), which is added under App Check → Apps →
 * Manage debug tokens in the Firebase console. Emulators and sideloaded builds have no
 * Play Integrity verdict, so they need this to reach Firebase AI Logic.
 */
fun appCheckProviderFactory(): AppCheckProviderFactory =
    DebugAppCheckProviderFactory.getInstance()
