package dev.veridroid.app

import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import dev.veridroid.core.ExecutionResult
import dev.veridroid.core.IntentCatalog

/**
 * Translates closed-vocabulary IntentCatalog calls into explicit Android Intents.
 * Never constructs arbitrary URIs or unverified actions.
 */
class IntentDispatcher(private val context: Context) {

    fun dispatch(fn: String, args: Map<String, Any>, foregroundPkgProvider: () -> String): ExecutionResult {
        val intent = buildIntent(fn, args) ?: return ExecutionResult.Rejected("unsupported_intent:$fn")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        val resolved = context.packageManager.resolveActivity(intent, 0)
            ?: return ExecutionResult.Failed("no_handler_for_intent:$fn")

        val started = runCatching { context.startActivity(intent) }.isSuccess
        if (!started) {
            return ExecutionResult.Failed("start_activity_failed:$fn")
        }

        val targetPkg = resolved.activityInfo?.packageName ?: foregroundPkgProvider()
        return ExecutionResult.Ok(targetPkg)
    }

    fun openAppByAlias(alias: String): ExecutionResult {
        val pm = context.packageManager
        val candidates = IntentCatalog.defaultAppAliases[alias.lowercase()] ?: listOf(alias)
        for (pkg in candidates) {
            val launch = pm.getLaunchIntentForPackage(pkg)
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val ok = runCatching { context.startActivity(launch) }.isSuccess
                if (ok) return ExecutionResult.Ok(pkg)
            }
        }
        return ExecutionResult.Failed("app_not_installed:$alias")
    }

    private fun buildIntent(fn: String, args: Map<String, Any>): Intent? = when (fn) {
        "set_alarm" -> Intent(AlarmClock.ACTION_SET_ALARM).apply {
            (args["hour"] as? Number)?.toInt()?.let { putExtra(AlarmClock.EXTRA_HOUR, it) }
            (args["minute"] as? Number)?.toInt()?.let { putExtra(AlarmClock.EXTRA_MINUTES, it) }
            (args["label"] as? String)?.let { putExtra(AlarmClock.EXTRA_MESSAGE, it) }
            putExtra(AlarmClock.EXTRA_SKIP_UI, false)
        }
        "set_timer" -> Intent(AlarmClock.ACTION_SET_TIMER).apply {
            (args["seconds"] as? Number)?.toInt()?.let { putExtra(AlarmClock.EXTRA_LENGTH, it) }
            (args["label"] as? String)?.let { putExtra(AlarmClock.EXTRA_MESSAGE, it) }
            putExtra(AlarmClock.EXTRA_SKIP_UI, false)
        }
        "show_alarms" -> Intent(AlarmClock.ACTION_SHOW_ALARMS)
        "insert_calendar_event" -> Intent(Intent.ACTION_INSERT).apply {
            data = CalendarContract.Events.CONTENT_URI
            (args["title"] as? String)?.let { putExtra(CalendarContract.Events.TITLE, it) }
            (args["location"] as? String)?.let { putExtra(CalendarContract.Events.EVENT_LOCATION, it) }
        }
        "sms_compose" -> {
            val to = (args["to"] as? String).orEmpty()
            val body = (args["body"] as? String).orEmpty()
            Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(to)}")).apply {
                if (body.isNotEmpty()) putExtra("sms_body", body)
            }
        }
        "email_compose" -> {
            val to = (args["to"] as? String).orEmpty()
            Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:${Uri.encode(to)}")).apply {
                (args["subject"] as? String)?.let { putExtra(Intent.EXTRA_SUBJECT, it) }
                (args["body"] as? String)?.let { putExtra(Intent.EXTRA_TEXT, it) }
            }
        }
        "dial_number" -> {
            val phone = (args["phone"] as? String).orEmpty()
            Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(phone)}"))
        }
        "call_number" -> {
            val phone = (args["phone"] as? String).orEmpty()
            Intent(Intent.ACTION_CALL, Uri.parse("tel:${Uri.encode(phone)}"))
        }
        "add_contact" -> Intent(Intent.ACTION_INSERT).apply {
            type = ContactsContract.Contacts.CONTENT_TYPE
            (args["name"] as? String)?.let { putExtra(ContactsContract.Intents.Insert.NAME, it) }
            (args["phone"] as? String)?.let { putExtra(ContactsContract.Intents.Insert.PHONE, it) }
        }
        "web_search" -> Intent(Intent.ACTION_WEB_SEARCH).apply {
            putExtra(SearchManager.QUERY, (args["query"] as? String).orEmpty())
        }
        "map_search" -> {
            val q = Uri.encode((args["query"] as? String).orEmpty())
            Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=$q"))
        }
        "map_navigate" -> {
            val dest = Uri.encode((args["destination"] as? String).orEmpty())
            Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=$dest"))
        }
        "open_camera" -> Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
        "media_search" -> Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
            putExtra(SearchManager.QUERY, (args["query"] as? String).orEmpty())
        }
        "create_note" -> Intent("com.google.android.gms.actions.CREATE_NOTE").apply {
            type = "text/plain"
            (args["title"] as? String)?.let { putExtra(Intent.EXTRA_SUBJECT, it) }
            (args["text"] as? String)?.let { putExtra(Intent.EXTRA_TEXT, it) }
        }
        "open_wifi_settings" -> Intent(Settings.ACTION_WIFI_SETTINGS)
        "open_bluetooth_settings" -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
        "open_display_settings" -> Intent(Settings.ACTION_DISPLAY_SETTINGS)
        "open_sound_settings" -> Intent(Settings.ACTION_SOUND_SETTINGS)
        else -> null
    }
}
