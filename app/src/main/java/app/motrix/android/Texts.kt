package app.motrix.android

import android.content.Context
import android.text.TextUtils
import android.view.View
import org.json.JSONObject

/** Motrix's own notification texts, in the language of the phone. */
class Texts(context: Context) {
    private val all = JSONObject(context.assets.open("notifications.json").bufferedReader().readText())
    private val english: JSONObject = all.getJSONObject("en-US")
    private val locale = context.resources.configuration.locales[0]
    private val local: JSONObject =
        all.optJSONObject(locale.toLanguageTag())
            ?: all.optJSONObject(locale.language)
            ?: when (locale.language) {
                "zh" -> all.optJSONObject(if (locale.country in setOf("TW", "HK", "MO") || locale.script == "Hant") "zh-TW" else "zh-CN")
                "pt" -> all.optJSONObject("pt-BR")
                else -> null
            }
            ?: english

    /** Android lays out a text by its first letter, but a Persian text may start with "Motrix" or a file name. */
    private val direction =
        if (local !== english && TextUtils.getLayoutDirectionFromLocale(locale) == View.LAYOUT_DIRECTION_RTL) "\u200F" else ""

    /** Null for a key this file does not have. */
    fun get(key: String?, params: JSONObject? = null): String? {
        if (key.isNullOrEmpty()) return null
        var text = local.optString(key).ifEmpty { english.optString(key) }.ifEmpty { return null }
        params?.keys()?.forEach { name -> text = text.replace("{{$name}}", params.optString(name)) }
        return direction + text
    }
}
