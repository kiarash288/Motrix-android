package app.motrix.android

import android.content.Context
import org.json.JSONObject

/** Motrix's own notification texts, in the language of the phone. */
class Texts(context: Context) {
    private val all = JSONObject(context.assets.open("notifications.json").bufferedReader().readText())
    private val english: JSONObject = all.getJSONObject("en-US")
    private val local: JSONObject = context.resources.configuration.locales[0].let { locale ->
        all.optJSONObject(locale.toLanguageTag())
            ?: all.optJSONObject(locale.language)
            ?: when (locale.language) {
                "zh" -> all.optJSONObject(if (locale.country in setOf("TW", "HK", "MO") || locale.script == "Hant") "zh-TW" else "zh-CN")
                "pt" -> all.optJSONObject("pt-BR")
                else -> null
            }
            ?: english
    }

    /** Null for a key this file does not have. */
    fun get(key: String?, params: JSONObject? = null): String? {
        if (key.isNullOrEmpty()) return null
        var text = local.optString(key).ifEmpty { english.optString(key) }.ifEmpty { return null }
        for (name in params?.keys() ?: return text) text = text.replace("{{$name}}", params.optString(name))
        return text
    }
}
