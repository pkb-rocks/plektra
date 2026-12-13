package rocks.pkb.plektra

import rocks.pkb.plektra.BuildConfig

/**
 * Fornisce informazioni sulla build dell'app.
 */
object BuildInfo {
    fun technicalVersion(): String = listOf(
        BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE.toString(), BuildConfig.GIT_COMMIT.take(10)
    ).filter { it.isNotBlank() }.joinToString(" · ")

    fun displayVersion(): String {
        val version = BuildConfig.VERSION_NAME
        val base = version.substringBefore("-nightly")
        val channel = BuildConfig.RELEASE_CHANNEL.replaceFirstChar { it.uppercase() }
        val stamp = version.substringAfter("-nightly.", "").substringBefore('-')
        val date = runCatching {
            val parser = java.text.SimpleDateFormat("yy.MM.dd.HHmmss'Z'", java.util.Locale.ROOT).apply {
                isLenient = false
                timeZone = java.util.TimeZone.getTimeZone("UTC")
            }
            val instant = requireNotNull(parser.parse("$base.$stamp"))
            java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT).format(instant)
        }.getOrNull()
        return listOfNotNull("$base · $channel", date).joinToString(" · ")
    }

    /**
     * Ottiene la stringa formattata con versione e canale di release.
     */
    fun getBuildInfoString(): String {
        val version = BuildConfig.VERSION_NAME
        val channel = BuildConfig.RELEASE_CHANNEL.replaceFirstChar { it.uppercase() }
        return "Ver. $version - $channel"
    }
}
