package com.x2f.demo.core.auth

import android.app.Activity
import java.lang.ref.WeakReference

/**
 * The Activity Credential Manager anchors its sheet on, held weakly so a ViewModel that outlives a
 * configuration change never keeps an old Activity alive. The UI sets it while it is composed
 * ([AndroidCredentialManagerSeam]'s `activityProvider` reads it on each ceremony).
 */
object ForegroundActivity {
    @Volatile private var ref: WeakReference<Activity>? = null

    fun set(activity: Activity?) {
        ref = activity?.let(::WeakReference)
    }

    fun clear(activity: Activity) {
        if (ref?.get() === activity) ref = null
    }

    fun get(): Activity? = ref?.get()
}
