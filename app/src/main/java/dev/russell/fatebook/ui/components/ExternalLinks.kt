package dev.russell.fatebook.ui.components

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast

/**
 * Start an activity outside the app. A device with no browser (or with the
 * handler disabled, as on a work profile) has nothing to receive the intent,
 * and an unguarded startActivity then crashes the app.
 */
fun Context.startExternal(intent: Intent, unavailableMessage: String = "No app on this device can open that") {
    try {
        startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(this, unavailableMessage, Toast.LENGTH_LONG).show()
    }
}

/** Open [url] in the browser, or say that there is none. */
fun Context.openUrl(url: String) {
    startExternal(
        Intent(Intent.ACTION_VIEW, Uri.parse(url)),
        unavailableMessage = "No browser available to open $url",
    )
}
