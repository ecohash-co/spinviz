package com.sendspin.tv.logging

import com.google.firebase.crashlytics.FirebaseCrashlytics
import com.sendspin.logging.CrashReporter

/**
 * Adapter that forwards [CrashReporter] calls to Firebase Crashlytics.
 *
 * Only compiled when `app/google-services.json` is present. Otherwise the app
 * falls back to [CrashReporter.NoOp] and the Firebase SDK is absent entirely.
 */
class CrashlyticsReporter : CrashReporter {

    private val delegate: FirebaseCrashlytics by lazy { FirebaseCrashlytics.getInstance() }

    override fun recordNonFatal(t: Throwable, message: String?) {
        if (message != null) delegate.log(message)
        delegate.recordException(t)
    }

    override fun leaveBreadcrumb(message: String) {
        delegate.log(message)
    }

    override fun setUserId(id: String) {
        delegate.setUserId(id)
    }

    override fun setCustomKey(key: String, value: String) {
        delegate.setCustomKey(key, value)
    }
}
