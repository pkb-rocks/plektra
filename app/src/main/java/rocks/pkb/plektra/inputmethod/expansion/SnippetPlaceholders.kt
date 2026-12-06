package rocks.pkb.plektra.inputmethod.expansion

import android.content.ClipboardManager
import android.content.Context
import rocks.pkb.plektra.clipboard.ClipboardHistoryAccessPolicy
import rocks.pkb.plektra.clipboard.SystemClipboardHistoryAccessPolicy
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Dynamic parts of a snippet, filled in when it expands: {date}, {time}, {datetime}, {isodate},
 * {day} and {clipboard}. Anything else in braces stays as written.
 */
object SnippetPlaceholders {
    private val PLACEHOLDER = Regex("""\{(date|time|datetime|isodate|day|clipboard)\}""")

    fun hasPlaceholders(text: String): Boolean = PLACEHOLDER.containsMatchIn(text)

    /**
     * The text a snippet's {clipboard} takes: the clipboard's first item as text, or null when
     * there is none, the copy is marked sensitive (password managers) or the device is locked, as
     * the clipboard history keeps it then. A copied file or link to content stays unread: this
     * runs on the typing path, where another app's provider is not to be opened.
     */
    internal fun clipboardText(
        context: Context,
        accessPolicy: ClipboardHistoryAccessPolicy = SystemClipboardHistoryAccessPolicy(context)
    ): String? = runCatching {
        if (!accessPolicy.isHistoryAccessible()) return@runCatching null
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clip = clipboard?.primaryClip?.takeIf { it.itemCount > 0 } ?: return@runCatching null
        // ClipDescription.EXTRA_IS_SENSITIVE, as ClipboardHistoryManager reads it on every Android version
        val sensitive = clip.description?.extras?.getBoolean("android.content.extra.IS_SENSITIVE", false) == true
        if (sensitive) null else clip.getItemAt(0)?.text?.toString()
    }.getOrNull()

    /**
     * The locale for a snippet's dates while typing in [subtypeLocale] (the active input
     * language, as its subtype names it): the device's own when it is that language, so its
     * region's formats stay, else the input language's.
     */
    fun dateLocale(subtypeLocale: String?, deviceLocale: Locale = Locale.getDefault()): Locale {
        val input = subtypeLocale
            ?.replace('_', '-')
            ?.let(Locale::forLanguageTag)
            ?.takeIf { it.language.isNotBlank() }
            ?: return deviceLocale
        return if (input.language == deviceLocale.language) deviceLocale else input
    }

    /**
     * [text] with its placeholders replaced: dates and times as [locale] writes them at [now],
     * {isodate} as yyyy-MM-dd, and {clipboard} with [clipboard]'s text (empty when there is none).
     * The clipboard is read only when the text asks for it.
     */
    fun fill(
        text: String,
        now: Date = Date(),
        locale: Locale = Locale.getDefault(),
        clipboard: () -> String? = { null }
    ): String {
        if (!hasPlaceholders(text)) return text
        val clip by lazy(LazyThreadSafetyMode.NONE) { clipboard().orEmpty() }
        return PLACEHOLDER.replace(text) { match ->
            when (match.groupValues[1]) {
                "date" -> DateFormat.getDateInstance(DateFormat.MEDIUM, locale).format(now)
                "time" -> DateFormat.getTimeInstance(DateFormat.SHORT, locale).format(now)
                "datetime" -> DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, locale).format(now)
                "isodate" -> SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(now)
                "day" -> SimpleDateFormat("EEEE", locale).format(now)
                else -> clip
            }
        }
    }
}
