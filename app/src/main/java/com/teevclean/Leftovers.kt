package com.teevclean

import java.io.File

/** A folder that seems to belong to an app that is no longer installed. */
data class LeftoverFolder(
    /** The app's name when it is a known one, otherwise its package name. */
    val app: String,
    val path: String,
    val size: Long,
)

/** Every app Android knows about on this device: package names, and the names shown to the user. */
class KnownApps(packages: Collection<String>, labels: Collection<String>) {
    private val packages = packages.mapTo(HashSet()) { it.lowercase() }
    private val labels = labels.map { simplify(it) }

    fun hasPackage(name: String): Boolean = name.lowercase() in packages

    /** Whether any version of [app] is present, including renamed builds and forks. */
    fun hasAny(app: LeftoverRules.App): Boolean =
        packages.any { installed -> app.packagePrefixes.any { installed.startsWith(it) } } ||
            labels.any { label -> app.keywords.any { it in label } }

    private fun simplify(label: String) = label.lowercase().filter { it.isLetterOrDigit() }
}

/**
 * Decides which folders were left behind by uninstalled apps. A folder only counts when its name
 * ties it to one app: either a package name, or a folder a well-known app always creates. Anything
 * else could be the user's own, so it is never suggested.
 */
object LeftoverRules {
    class App(
        val name: String,
        /** The folder it creates at the top of storage, in lower case. */
        val folder: String,
        val packagePrefixes: List<String>,
        /** Words in an installed app's name that mean it, or a fork of it, still uses the folder. */
        val keywords: List<String>,
    )

    private val KNOWN_APPS = listOf(
        App("RetroArch", "retroarch", listOf("com.retroarch"), listOf("retroarch")),
        App("PPSSPP", "psp", listOf("org.ppsspp"), listOf("ppsspp", "psp")),
        App("Dolphin Emulator", "dolphin-emu", listOf("org.dolphinemu"), listOf("dolphin")),
        App("ES-DE", "es-de", listOf("org.es_de"), listOf("esde", "emulationstation")),
    )

    /** Folders in `Android/` where each app gets one named after its package. */
    private val PER_APP_FOLDERS = listOf("data", "obb", "media")

    private val PACKAGE_NAME = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")

    /** Usual first parts of a package name, so "my.holiday.videos" isn't taken for one. */
    private val PACKAGE_STARTS = setOf("com", "org", "net", "io", "tv", "eu", "de", "fr", "uk", "cn", "ru")

    /** A package name; [strict] is for folders outside `Android/`, which could be named anything. */
    fun isPackageName(name: String, strict: Boolean): Boolean =
        PACKAGE_NAME.matches(name) &&
            (!strict || (name.count { it == '.' } >= 2 && name.substringBefore('.').lowercase() in PACKAGE_STARTS))

    /**
     * Leftover folders on the volume at [root], as folder to app name. On Android 11+ the system
     * hides `Android/data` and `Android/obb`, so those simply come back empty there.
     */
    fun find(root: File, known: KnownApps): List<Pair<File, String>> {
        val perApp = PER_APP_FOLDERS
            .flatMap { File(root, "Android/$it").listFiles().orEmpty().toList() }
            .filter { isPackageName(it.name, strict = false) && !known.hasPackage(it.name) }
            .map { it to it.name }
        val topLevel = root.listFiles().orEmpty().mapNotNull { folder ->
            val app = KNOWN_APPS.firstOrNull { it.folder == folder.name.lowercase() }
            when {
                app != null -> (folder to app.name).takeIf { !known.hasAny(app) }
                isPackageName(folder.name, strict = true) && !known.hasPackage(folder.name) -> folder to folder.name
                else -> null
            }
        }
        return (perApp + topLevel).filter { (folder, _) -> folder.isDirectory }
    }
}
