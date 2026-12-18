# Instalador de Nivut — Especificación de referencia

> Guía funcional para el instalador de Nivut (el `.cmd` de escritorio y el instalador WebUSB/WebADB de la página).
> Es una **referencia a implementar por etapas**, no un estado actual.
> Todo se implementa **de cero, con nombres propios**. No se copia ni se nombra ningún producto de terceros en código ni comentarios.

Principio rector: el usuario enchufa el teléfono, lee las advertencias, sigue los pasos y la app se instala sola, **aprobando cada paso**. El instalador detecta modelo, fabricante y versión de Android y elige la estrategia. Siempre protege WhatsApp y la cuenta de Xiaomi, guarda archivo de recuperación y deja logs.

## 1. Conexión y detección
- **adb propio** empaquetado en `tools/` — nunca el adb del sistema.
- Polling cada 2–3 s (`adb devices`). Estados: **Desconectado / No autorizado / Conectado**, con mensaje para aceptar la clave RSA en el teléfono.
- Ayuda de drivers y cable: pedir modo **Transferencia de archivos (MTP)** y enlazar el driver USB del fabricante (p.ej. Samsung).
- Reinicio de adb: `kill-server` / `start-server`.
- adb inalámbrico: `pair` / `connect`.
- Multi-equipo: `adb -s <serial>`.

## 2. Preflight (chequeos previos)
- Modelo / fabricante / SDK: `getprop`.
- Dueño de dispositivo actual: `dpm list-owners` → si hay OTRO Device Owner, **frenar**; si ya somos nosotros, pasar a **modo Actualizar**.
- Usuarios secundarios / perfiles de mensajería dual (p.ej. user id 95): `pm list users` → `pm remove-user`.
- Cuentas: `dumpsys account`.
- Aviso Xiaomi/MIUI: activar **"Instalar vía USB"** y **"Depuración USB (ajustes de seguridad)"**.
- JSON **propio** de modelos no soportados (archivo local).
- Pantalla desbloqueada: `dumpsys window`.
- Batería: `dumpsys battery` — **no reiniciar con poca carga**.

## 3. Cascada para obtener Device Owner (DO)
Regla absoluta: **nunca** tocar `com.whatsapp` ni `com.whatsapp.w4b`.

- **N1 — Directo:** `install -r -g` + `set-device-owner`.
- **N2 — Ocultar cuentas sin reiniciar:** `pm disable-user --user 0` de los proveedores de cuentas (GMS/GSF/Gmail/Vending, `com.samsung.android.mobileservice` y cualquier otro dueño de cuenta: Microsoft, Truecaller, etc.), **guardando archivo de recuperación**; luego `set-device-owner` y `pm enable` de lo deshabilitado.
- **N3 — Android 14/15 (sobre todo Samsung):** dejar deshabilitado, `adb reboot`, `wait-for-device`, esperar `sys.boot_completed=1`, pedir **desbloquear**, `set-device-owner`, `pm enable`.
- **N4 — Android 16+:** el usuario indica que no conoce otra solución salvo **guiar a borrar las cuentas a mano** (mostrar exactamente cuáles, con aviso de contraseñas y riesgos). El limpiador por `app_process` (.dex) queda **EN DUDA**: no prometerlo como camino principal. Si se intenta algo, respetar `com.xiaomi.account`.
- **N5 — Manual:** mostrar las cuentas restantes y abrir `am start -a android.settings.SYNC_SETTINGS`, con botón **Reintentar**.

## 4. Recuperación (seguridad)
- Guardar **archivo de recuperación local** ANTES de deshabilitar nada.
- Botón **"Rehabilitar Google/Samsung"** siempre visible (`pm enable` de lo guardado).
- Restaurar apps: `cmd package install-existing`.
- Cancelar seguro: al salir, rehabilitar todo.
- **Bloquear el cierre de la ventana** mientras haya un proceso activo.

## 5. Post-DO (permisos y configuración)
- `pm grant` / `install -g`.
- `appops`: `ACCESS_RESTRICTED_SETTINGS`, `GET_USAGE_STATS`, `SYSTEM_ALERT_WINDOW`, `ACTIVATE_VPN`.
- `WRITE_SECURE_SETTINGS`.
- `deviceidle whitelist +<pkg>`.
- **Accesibilidad por APPEND:** leer `enabled_accessibility_services`, agregar el nuestro con `:`, poner `accessibility_enabled 1` (nunca pisar los servicios ya presentes).
- `POST_NOTIFICATIONS`.
- `am start` para abrir la app.

## 6. Health check (verificado de verdad)
- `pm list packages`.
- `dpm list-owners`.
- `dumpsys package` (permisos).
- `dumpsys accessibility` (**bound**, no solo "enabled").
- `dumpsys activity activities`.
- Si algo quedó deshabilitado, avisar y ofrecer rehabilitar.

## 7. Errores `dpm` traducidos (hebreo / inglés) con botón "Copiar detalle"
- *already some accounts* → siguiente nivel de la cascada.
- *already several users* → borrar usuarios.
- *device owner already set* → quitar el otro MDM.
- *Unknown admin / ComponentInfo* → app no instalada o receiver mal declarado.
- *Xiaomi accounts* → faltan "Instalar vía USB" / "Ajustes de seguridad", o queda la cuenta Mi.
- *SecurityException* → autorizar depuración o pantalla bloqueada.

## 8. Modos del instalador
- **Instalación nueva.**
- **Actualizar** (ya somos DO): `install -r` + rechequear permisos/accesibilidad, **sin tocar cuentas**.
- **Reparar** (permisos/accesibilidad/batería, sin reinstalar).
- **Desinstalar con PIN** (quitar DO + desinstalar).

## 9. Extras (v1.1)
- **Debloater** con JSON propio: `pm uninstall --user 0` + historial + `install-existing`. Nunca sistema crítico ni WhatsApp.
- **Instalador de APKs:** `aapt dump badging`, `install-multiple` para `.apks` / `.xapk`.
- **scrcpy.**
- **Backup:** contactos `.vcf`/`.csv` **y SMS** (ver §11).
- Info del equipo.
- Modos de arranque con confirmación.
- Detectar MDM previo.

## 10. Arquitectura
- **100% offline**, sin login ni servidores, todo empaquetado.
- Progreso en vivo traducido ("Ocultando cuentas…", "Reiniciando…") + ver log. Log local.
- **Hebreo RTL e inglés.**
- **Misma lógica de pasos compartida** entre el WebUSB de la página y el instalador de escritorio (idealmente una sola definición de pasos).
- Sin PC: depuración inalámbrica desde el teléfono (Android 11+) y **QR** para equipos recién formateados.
- Antivirus: el `.cmd` + PowerShell evita el falso positivo típico de empaquetadores Python; si alguna vez se hace un `.exe`, conviene **firmarlo**.

## 11. Decisiones recientes del usuario
- **WebUSB adelantado a v1** (ya no queda para v1.1). Confirmado.
- **Backup de SMS incluido** (además de contactos), exportado a `.csv`. Como por adb no siempre se leen los SMS en Android 10+, hacerlo **vía la app Nivut**, que como Device Owner puede tomar `READ_SMS`, y la PC baja el archivo. En los logs: **enmascarar/limitar datos personales**, y **nunca** registrar el contenido de los SMS.

## 12. Notas WebUSB/WebADB
- Solo funciona en **Chrome o Edge de escritorio**.
- En Windows, algunos teléfonos (Samsung, etc.) necesitan el **driver USB del fabricante** — avisarlo.
- El **servidor adb de la PC no puede estar corriendo** — avisar que lo cierren (y otras herramientas).
- Tras el reinicio de Android 14/15 hay que **volver a elegir el dispositivo** en el diálogo de WebUSB — guiar ese paso.
- El APK se sirve desde la misma página o el Release, con **verificación del SHA-256**.
