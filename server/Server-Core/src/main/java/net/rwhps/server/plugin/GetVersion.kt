/*
 * Copyright 2020-2024 RW-HPS Team and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 *
 * https://github.com/RW-HPS/RW-HPS/blob/master/LICENSE
 */

package net.rwhps.server.plugin

import net.rwhps.server.plugin.tool.version.SemVersion
import net.rwhps.server.plugin.tool.version.VersionConstraint
import java.util.Locale

/** Host and legacy script facade. The CLI and the host compile the same parser. */
class GetVersion(version: String) {
    private val parsed = try {
        SemVersion.parse(version)
    } catch (invalid: IllegalArgumentException) {
        // Retain the constructor failure type expected by existing scripts and callers.
        throw IllegalStateException("Invalid semantic version: $version", invalid)
    }

    val major: Int = parsed.major
    val minor: Int = parsed.minor
    val patch: Int = parsed.patch
    val identifier: String = parsed.prerelease
    val metadata: String = parsed.metadata
    val formalEdition: Boolean = identifier.isEmpty()

    /** Preserved for scripts that display this number. It cannot express SemVer order. */
    @Deprecated("Lossy legacy value. Use getIfVersion for comparisons.")
    val version: Double
        get() {
            val base = major * 1000.0 + minor * 100.0 + patch * 10.0
            val label = identifier.uppercase(Locale.ROOT)
            return base + when {
                label.startsWith("M") -> (label.drop(1).toIntOrNull() ?: 0) * 0.1
                label.startsWith("RC") -> 9.999
                label.startsWith("DEV") -> (label.drop(3).toIntOrNull() ?: 1) * 0.001
                else -> 0.0
            }
        }

    fun getIfVersion(version: String): Boolean =
        version.isNotBlank() && VersionConstraint.parse(version).matches(parsed)

    override fun toString(): String =
        "GetVersion{major=$major, minor=$minor, patch=$patch, identifier='$identifier', " +
            "metadata='$metadata', formalEdition='$formalEdition'}"

    // Preserve the public Companion field for compiled callers.
    companion object
}
