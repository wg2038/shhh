package io.github.wg2038.shhh

object PrefsKeys {
    const val PREFS_NAME = "shhh_prefs"
    const val KEY_ONBOARDING_COMPLETE = "onboarding_complete"
    const val KEY_DND_ACTIVE = "dnd_active"
    const val KEY_WAS_DND_ACTIVATED_BY_SERVICE = "was_dnd_activated_by_service"
    const val KEY_AUTO_LOCK_SCREEN = "auto_lock_screen"
    const val KEY_PENDING_AUTO_LOCK_AUTH = "pending_auto_lock_auth"
    const val KEY_PENDING_AUTO_LOCK_AUTH_TS = "pending_auto_lock_auth_ts"
    const val PENDING_AUTO_LOCK_AUTH_TTL_MS = 5 * 60 * 1000L
    const val KEY_AUTO_START_BOOT = "auto_start_on_boot"
    const val KEY_SERVICE_USER_ENABLED = "service_user_enabled"
    const val KEY_TOOLBAR_HINT_SEEN = "toolbar_hint_seen"
    const val KEY_NOTIF_PERMISSION_ASKED = "notif_permission_asked"
}
