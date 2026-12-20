package org.nivut.app.util

object Constants {
    // AUDITORÍA DE SEGURIDAD: la liberación de emergencia pasó por tres etapas.
    //   1. Un hash+salt "maestro" FIJO, idéntico en cada instalación y ofuscado con un
    //      XOR de un byte: decompilando la APK se recuperaba en segundos y daba la llave
    //      de purga de TODOS los equipos, para siempre.
    //   2. Un código de recuperación de 10 dígitos aleatorio POR DISPOSITIVO (hash+salt),
    //      visible en el panel local detrás del PIN. Mejor que (1), pero seguía siendo un
    //      secreto estático que el usuario del equipo podía ver y anotar.
    //   3. (actual) SOS por desafío-respuesta FIRMADO con Ed25519: el equipo solo guarda
    //      una clave PÚBLICA; la privada vive únicamente en la herramienta offline del
    //      soporte. El equipo no guarda ningún secreto reutilizable. Ver security/SosRelease.kt.
    // Por eso ya no existen claves de código de recuperación acá.

    const val PREFS_NAME = "nivut_secure_prefs"
    const val KEY_PIN_HASH = "pin_hash"
    const val KEY_PIN_SALT = "pin_salt"
    const val LOCKOUT_COUNT_KEY = "lockout_count"
    const val LOCKOUT_TIME_KEY = "lockout_timestamp"
    // Marca monotónica (SystemClock.elapsedRealtime) del momento del bloqueo, además
    // del reloj de pared. Sin esto, el bloqueo de 5 minutos tras 5 PINs fallidos se
    // saltaba simplemente adelantando la hora del celular en Ajustes — ver
    // PinManager.getLockoutState.
    const val LOCKOUT_ELAPSED_KEY = "lockout_elapsed_realtime"
    const val MAX_ATTEMPTS = 5
    const val LOCKOUT_DURATION_MS = 5 * 60 * 1000L // 5 minutos
    
    const val MDM_STATE_PREFS = "mdm_state"
    const val KIOSK_MODE_KEY = "kiosk_mode"
    
    // Default Factory Reset Protection account id(s). Supplied at build time from
    // local.properties via BuildConfig.FRP_DEFAULT_ACCOUNT_ID (comma-separated
    // Google numeric account ids), so no account id is hard-coded in the source.
    // Empty in the public build => no default FRP account. The responsible party's
    // account can also be set/changed at runtime behind the admin PIN.
    fun getDefaultFrpAccounts(): List<String> {
        return org.nivut.app.BuildConfig.FRP_DEFAULT_ACCOUNT_ID
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

}
