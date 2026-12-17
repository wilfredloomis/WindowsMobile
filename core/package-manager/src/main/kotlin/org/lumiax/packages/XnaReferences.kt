package org.lumiax.packages

/**
 * Distinguishes XNA game runtimes from Silverlight applications that merely
 * reference an XNA helper assembly (most often `Microsoft.Xna.Framework.Media`
 * for background audio). Windows Phone 8.x Silverlight apps frequently include
 * such references without being XNA titles, so a blanket rejection of every
 * `Microsoft.Xna.Framework*` reference blocks otherwise runnable packages.
 */
object XnaReferences {
    private val GAME_ASSEMBLIES = listOf(
        "microsoft.xna.framework.game",
        "microsoft.xna.framework.graphics",
        "microsoft.xna.framework.gamerservices",
        "microsoft.xna.framework.network",
        "microsoft.xna.framework.content",
    )

    /** True when the assembly is one that only an XNA game would reference. */
    fun isGameAssembly(name: String): Boolean {
        val lower = name.trim().lowercase()
        return GAME_ASSEMBLIES.any { lower == it || lower.startsWith("$it.") }
    }

    fun hasGameAssemblies(dependencies: PackageDependencies): Boolean =
        dependencies.referencedAssemblies.any(::isGameAssembly)

    fun hasAnyAssemblies(dependencies: PackageDependencies): Boolean =
        dependencies.referencedAssemblies.any {
            it.trim().startsWith("Microsoft.Xna.Framework", ignoreCase = true)
        }
}
