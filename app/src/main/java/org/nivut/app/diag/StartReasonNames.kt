package org.nivut.app.diag

/**
 * NOMBRES DE `ApplicationStartInfo.START_REASON_*` y `START_TYPE_*`
 * (Android 15+). Con los CÓDIGOS numéricos, como `DiagExits`, para probar con JUnit puro y no
 * depender de que la clase exista en el equipo.
 */
object StartReasonNames {

    fun reason(code: Int): String = when (code) {
        0 -> "ALARM (an alarm)"
        1 -> "BACKUP"
        2 -> "BOOT_COMPLETE (device boot)"
        3 -> "BROADCAST (a broadcast)"
        4 -> "CONTENT_PROVIDER"
        5 -> "JOB (a scheduled job, e.g. the Worker)"
        6 -> "LAUNCHER (the user opened the app)"
        7 -> "OTHER"
        8 -> "PUSH (an FCM message)"
        10 -> "SERVICE (a service)"
        11 -> "START_ACTIVITY"
        12 -> "LAUNCHER_RECENTS (the user opened the app from recents)"
        else -> "code $code"
    }

    fun startType(code: Int): String = when (code) {
        0 -> "unknown type"
        1 -> "cold start"
        2 -> "warm start"
        3 -> "hot start"
        else -> "type $code"
    }
}
