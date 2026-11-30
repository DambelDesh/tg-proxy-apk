package com.amurcanov.tgwsproxy

data class BackgroundProfile(val mode: String = "balanced", val stats: Int = 60,
    val notification: Int = 60, val poolCheck: Int = 30, val keepAwake: Boolean = false) {
    fun effective() = when (mode) {
        "performance" -> BackgroundProfile(mode, 3, 3, 5, true)
        "saving" -> BackgroundProfile(mode, 120, 120, 60, false)
        "custom" -> copy(stats = stats.coerceIn(3, 600), notification = notification.coerceIn(3, 600),
            poolCheck = poolCheck.coerceIn(5, 120))
        else -> BackgroundProfile()
    }
}
object BackgroundRuntime {
    @Volatile var activityVisible = false
}
