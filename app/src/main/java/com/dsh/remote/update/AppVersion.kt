package com.dsh.remote.update

/**
 * An app version as the updater compares it.
 *
 * Why not just compare strings: "4.9.0" < "4.10.0" is false lexicographically, and a build that
 * reports `4.35.0` against a feed that says `4.350` would look "newer". Numeric segments plus a
 * monotonic [build] (the Android versionCode) are the only reliable pair.
 *
 * A leading `v` is accepted because release tags carry one. A missing patch reads as `.0`.
 */
data class AppVersion(
    val major: Int,
    val minor: Int,
    val patch: Int,
    /** Pre-release identifiers, `beta.2` -> ["beta","2"]. Empty for a normal release. */
    val preRelease: List<String> = emptyList(),
    /** Android versionCode, when the caller knows it. */
    val build: Int? = null,
) : Comparable<AppVersion> {

    val isPreRelease: Boolean get() = preRelease.isNotEmpty()

    /** `4.35.0` / `4.35.0-beta.2`, without the build number. */
    val name: String get() = "$major.$minor.$patch" + if (isPreRelease) "-${preRelease.joinToString(".")}" else ""

    override fun compareTo(other: AppVersion): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        if (patch != other.patch) return patch.compareTo(other.patch)
        val pre = comparePreRelease(preRelease, other.preRelease)
        if (pre != 0) return pre
        // Build numbers only break a tie when BOTH sides carry one: a feed tag "v4.35.0" and an
        // installed "4.35.0 (107)" describe the same release, not two different ones.
        if (build != null && other.build != null) return build.compareTo(other.build)
        return 0
    }

    fun isNewerThan(other: AppVersion): Boolean = compareTo(other) > 0

    companion object {
        private val PATTERN = Regex(
            """^[vV]?(\d+)\.(\d+)(?:\.(\d+))?(?:-([0-9A-Za-z.\-]+))?(?:\+([0-9A-Za-z.\-]+))?$"""
        )

        /** Parse `4.35.0`, `v4.35.0`, `4.35.0-beta.2`, `4.35.0+107`. Null when unparsable. */
        fun tryParse(input: String?): AppVersion? {
            val m = PATTERN.matchEntire(input?.trim().orEmpty()) ?: return null
            val pre = m.groupValues[4]
            if (pre.isNotEmpty() && pre.split('.').any { it.isEmpty() }) return null
            val buildText = m.groupValues[5]
            return AppVersion(
                major = m.groupValues[1].toIntOrNull() ?: return null,
                minor = m.groupValues[2].toIntOrNull() ?: return null,
                patch = m.groupValues[3].ifEmpty { "0" }.toIntOrNull() ?: return null,
                preRelease = if (pre.isEmpty()) emptyList() else pre.split('.'),
                build = buildText.toIntOrNull(),
            )
        }

        /**
         * Semver rule: a pre-release sorts BEFORE its release (`1.0.0-beta` < `1.0.0`).
         * Numeric identifiers compare numerically, so `beta.10` > `beta.9`.
         */
        internal fun comparePreRelease(a: List<String>, b: List<String>): Int {
            if (a.isEmpty() && b.isEmpty()) return 0
            if (a.isEmpty()) return 1     // no pre-release = the real release = newer
            if (b.isEmpty()) return -1
            val n = minOf(a.size, b.size)
            for (i in 0 until n) {
                val x = a[i]
                val y = b[i]
                val xn = x.toIntOrNull()
                val yn = y.toIntOrNull()
                val cmp = when {
                    xn != null && yn != null -> xn.compareTo(yn)
                    xn != null -> -1      // numeric identifiers sort before alphanumeric
                    yn != null -> 1
                    else -> x.compareTo(y)
                }
                if (cmp != 0) return cmp
            }
            return a.size.compareTo(b.size)
        }
    }
}
