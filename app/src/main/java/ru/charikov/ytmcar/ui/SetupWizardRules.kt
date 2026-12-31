package ru.charikov.ytmcar.ui

/** Pure validation rules, kept separate from UI and network operations for JVM tests. */
object SetupWizardRules {
    enum class Route(val label: String, val successMessage: String) {
        BUILTIN_VPN("встроенный VPN", "Встроенный VPN работает."),
        EXTERNAL_VPN("системный VPN", "Встроенный VPN не требуется."),
        DIRECT("обычный интернет", "VPN не требуется для этой проверки.")
    }

    fun normalizeStep(step: Int): Int = step.coerceIn(1, 4)

    data class NetworkSnapshot(val route: Route, val networkHandle: Long?, val engineGeneration: Long?)

    fun canProceedNetwork(
        checkedRoute: NetworkSnapshot?,
        currentRoute: NetworkSnapshot,
        reachable: Boolean,
        transitioning: Boolean
    ): Boolean = checkedRoute != null && checkedRoute == currentRoute && reachable && !transitioning
}
