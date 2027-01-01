package rocks.pkb.plektra.update

import org.json.JSONArray

internal data class GitHubRelease(
    val tagName: String,
    val name: String?,
    val prerelease: Boolean,
    val draft: Boolean,
    val htmlUrl: String?,
    val downloadUrl: String? = null
)

internal data class ReleaseInfo(
    val tagName: String,
    val displayName: String,
    val releasePageUrl: String?,
    val downloadUrl: String? = null
)

internal fun parseGitHubReleases(releases: JSONArray, apkVariant: String = "full"): List<GitHubRelease> =
    buildList {
        for (index in 0 until releases.length()) {
            val release = releases.optJSONObject(index) ?: continue
            val tagName = release.optString("tag_name").takeIf(String::isNotBlank) ?: continue

            add(
                GitHubRelease(
                    tagName = tagName,
                    name = release.optString("name").takeIf(String::isNotBlank),
                    prerelease = release.optBoolean("prerelease"),
                    draft = release.optBoolean("draft"),
                    htmlUrl = release.optString("html_url").takeIf(String::isNotBlank),
                    downloadUrl = selectApkDownloadUrl(release.optJSONArray("assets"), tagName, apkVariant)
                )
            )
        }
    }

private fun selectApkDownloadUrl(assets: JSONArray?, tagName: String, apkVariant: String): String? {
    if (assets == null) return null
    val prefix = "Plektra-${normalizeReleaseVersion(tagName)}"
    val names = when (apkVariant) {
        "full" -> setOf("$prefix-full.apk", "$prefix-github.apk")
        "no-accessibility" -> setOf("$prefix-no-accessibility.apk")
        else -> return null
    }
    val matches = (0 until assets.length()).mapNotNull { assets.optJSONObject(it) }
        .filter { it.optString("name") in names }
    return matches.singleOrNull()?.optString("browser_download_url")
        ?.takeIf { it.startsWith("https://") }
}

internal fun findLatestRelease(releases: List<GitHubRelease>, releaseChannel: String): ReleaseInfo? {
    val normalizedChannel = releaseChannel.lowercase()

    for (release in releases) {
        if (release.draft) continue

        val matchesChannel = when (normalizedChannel) {
            "nightly" -> release.prerelease
            else -> !release.prerelease
        }
        if (!matchesChannel) continue

        return ReleaseInfo(
            tagName = release.tagName,
            displayName = release.name?.takeIf(String::isNotBlank) ?: release.tagName,
            releasePageUrl = release.htmlUrl?.takeIf(String::isNotBlank)
        )
    }

    return null
}

internal fun findNewerStableRelease(
    releases: List<GitHubRelease>,
    currentVersion: String
): ReleaseInfo? = releases
    .filter { release ->
        !release.draft &&
            !release.prerelease &&
            (compareReleaseVersions(release.tagName, currentVersion) ?: -1) > 0
    }
    .maxWithOrNull { first, second ->
        compareReleaseVersions(first.tagName, second.tagName) ?: 0
    }
    ?.let { release ->
        ReleaseInfo(
            tagName = release.tagName,
            displayName = release.name?.takeIf(String::isNotBlank) ?: release.tagName,
            releasePageUrl = release.htmlUrl?.takeIf(String::isNotBlank),
            downloadUrl = release.downloadUrl
        )
    }

internal fun normalizeReleaseVersion(version: String): String =
    version.removePrefix("nightly/").removePrefix("v").removePrefix("V")

internal fun normalizeReleaseNotesVersion(version: String): String =
    normalizeReleaseVersion(version).removeSuffix("-nightly").substringBefore("-nightly.")
