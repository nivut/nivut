@echo off
rem ============================================================================
rem  Mikud Installer  -  single-file Windows installer (batch header + PowerShell)
rem  This header only re-launches the file in Windows PowerShell 5.1 and runs the
rem  readable PowerShell code below the "PAYLOAD" marker line. Nothing is
rem  downloaded and executed, nothing is obfuscated: open the file and read it.
rem ============================================================================
setlocal
set "NIVUT_SELF=%~f0"
set "NIVUT_DIR=%~dp0"
set "NIVUT_WS=Hidden"
if defined NIVUT_HEADLESS set "NIVUT_WS=Normal"
powershell.exe -NoProfile -ExecutionPolicy Bypass -STA -WindowStyle %NIVUT_WS% -Command "$t=[IO.File]::ReadAllText($env:NIVUT_SELF,[Text.Encoding]::UTF8);$m='##PS'+'-PAYLOAD##';$i=$t.LastIndexOf($m);& ([scriptblock]::Create($t.Substring($i)))"
exit /b %errorlevel%
##PS-PAYLOAD##
# ============================================================================
#  Mikud Installer (PowerShell 5.1, WinForms)             (c) The Mikud Authors
# ============================================================================
$ErrorActionPreference = 'Stop'

# ----------------------------------------------------------------------------
#  CONFIG BLOCK  -  the ONLY place with app component names
# ----------------------------------------------------------------------------
$ScriptDir = $env:NIVUT_DIR
if ([string]::IsNullOrEmpty($ScriptDir)) { $ScriptDir = (Get-Location).Path }
$ScriptDir = $ScriptDir.TrimEnd('\')

$Cfg = @{
    Pkg              = 'org.nivut.app'
    AdminReceiver    = 'org.nivut.app/.receiver.NivutAdminReceiver'
    A11yService      = 'org.nivut.app/org.nivut.app.service.NivutAccessibilityService'
    ApkName          = 'nivut.apk'
    ApkUrl           = 'https://github.com/nivut/nivut/releases/latest/download/nivut.apk'
    PlatformToolsUrl = 'https://dl.google.com/android/repository/platform-tools-latest-windows.zip'
    # Account authenticators that are paused for a few seconds while Device Owner is set.
    GatePackages     = @('com.google.android.gms','com.google.android.gsf','com.google.android.gm','com.android.vending','com.samsung.android.mobileservice')
    # Packages that are NEVER touched, whatever dumpsys says.
    NeverTouch       = @('com.whatsapp','com.whatsapp.w4b','org.nivut.app','android','com.android.settings','com.android.systemui','com.android.phone','com.android.shell','com.android.providers.settings','com.android.providers.contacts','com.android.server.telecom')
    Version          = '1.0.0'
    RebootWait       = 240
    DataDir          = (Join-Path $env:LOCALAPPDATA 'Mikud')
    ScriptDir        = $ScriptDir
}
$Cfg.LogDir       = Join-Path $Cfg.DataDir 'logs'
$Cfg.RecoveryFile = Join-Path $Cfg.DataDir 'recovery.txt'
New-Item -ItemType Directory -Force -Path $Cfg.LogDir | Out-Null

# ----------------------------------------------------------------------------
#  STRINGS  -  all user-visible text, Hebrew + English ("\n" = new line)
# ----------------------------------------------------------------------------
$T = @{}
$T['en'] = @{
    app_title   = 'Mikud Installer'
    subtitle    = 'Install Mikud on an Android phone with a USB cable. Free and fully offline.'
    btn_lang    = 'עברית'
    g_setup     = 'Setup'
    l_adb       = 'ADB:'
    l_apk       = 'Mikud APK:'
    l_dev       = 'Phone:'
    sha_none    = 'SHA-256: (no APK selected)'
    sha_fmt     = 'SHA-256: {0}'
    adb_none    = '(not found - it will be offered for download)'
    btn_browse  = 'Browse...'
    btn_dl_adb  = 'Get ADB'
    btn_dl_apk  = 'Download APK'
    btn_refresh = 'Refresh'
    g_mode      = 'What do you want to do?'
    m_install   = 'Install'
    m_update    = 'Update the app'
    m_remove    = 'Remove protection / uninstall'
    btn_start   = 'Start'
    g_health    = 'Final check'
    h1 = 'App installed'
    h2 = 'Device Owner active'
    h3 = 'Permissions granted'
    h4 = 'Accessibility service bound'
    h5 = 'App opened'
    fix1 = 'The app is not installed. Run "Install" again and watch the log for the error.'
    fix2 = 'Device Owner is not active. Remove other users/accounts on the phone (see the log) and run "Install" again.'
    fix3 = 'Some permissions are missing. Run "Update the app" - it re-applies all permissions.'
    fix4 = 'Accessibility did not turn on: on the phone go to Settings > Accessibility > Mikud and turn it on, then press Retry.'
    fix5 = 'The app did not open. Unlock the phone screen and open Mikud from the app list.'
    g_log       = 'Log (every adb command is shown here)'
    btn_logs    = 'Open logs folder'
    btn_clear   = 'Clear'
    footer      = '© The Mikud Authors'
    dev_none    = '(no phone detected)'
    dev_fmt     = '{0}  [{1}]  {2}'
    dev_info    = '{0} {1}  -  Android {2} (API {3})'
    st_ready    = 'Ready.'
    st_working  = 'Working...'
    st_done_ok  = 'Finished successfully.'
    st_done_bad = 'Stopped. See the log and the messages above.'
    st_adb      = 'Checking ADB...'
    st_pre      = 'Checking the phone...'
    st_install  = 'Installing the app...'
    st_owner    = 'Activating Device Owner...'
    st_grants   = 'Granting permissions...'
    st_a11y     = 'Enabling accessibility...'
    st_launch   = 'Opening the app...'
    st_health   = 'Final check...'
    st_remove   = 'Checking protection status...'
    ask_exit    = 'An operation is in progress. Close the installer anyway?'
    ask_exit_gate = 'The installer is in the middle of a sensitive step (Google services are paused for a few seconds). Please wait a moment and close the window again.'
    adb_ask_dl  = 'ADB (Android platform-tools) was not found on this computer.\n\nDownload the official package from Google now?\n\nSource: dl.google.com (about 7 MB)\nDestination: {0}'
    adb_declined = 'ADB is required. Put adb.exe next to this file, install platform-tools, or press "Get ADB".'
    adb_dl_start = 'Downloading platform-tools from Google...'
    adb_dl_ok   = 'platform-tools installed in {0}'
    adb_dl_fail = 'Could not download ADB: {0}\n\nCheck your internet connection or download platform-tools manually from developer.android.com and put adb.exe next to this file.'
    adb_used    = 'Using ADB: {0}'
    adb_bad     = 'ADB was found but does not start: {0}'
    apk_missing = 'No Mikud APK was found next to this file (nivut.apk).\n\nDownload the latest APK from GitHub now?\n\nSource: github.com/nivut/nivut (releases)\n\nOr press No and use the "Browse..." button to choose a file you already have.'
    apk_dl_start = 'Downloading the APK...'
    apk_dl_ok   = 'APK saved: {0}'
    apk_dl_fail = 'Could not download the APK: {0}'
    apk_sha     = 'APK: {0}  ({1} MB)\nSHA-256: {2}'
    apk_sha_hint = 'Compare this SHA-256 with the one published where you got the file.'
    apk_none    = 'No APK selected. Press "Browse..." and choose nivut.apk.'
    no_device   = 'No phone detected.\n\n1. Connect the phone with a USB cable that carries data.\n2. On the phone: Settings > About phone > tap "Build number" 7 times, then Settings > Developer options > turn on "USB debugging".\n3. If the phone asks, choose "File transfer" mode.\n4. Accept the "Allow USB debugging?" prompt on the phone.\n5. Some PCs need the phone maker USB driver.\n\nThen press "Refresh".'
    unauthorized = 'USB debugging not authorized: accept the prompt on the phone.\n\nThe phone is connected but NOT authorized.\n\nLook at the phone screen and tap "Allow" on the "Allow USB debugging?" (RSA key) prompt. Tick "Always allow from this computer". If no prompt appears: unplug, then Developer options > "Revoke USB debugging authorizations", and plug in again.'
    offline     = 'The phone shows as "offline". Unplug and re-plug the cable, toggle USB debugging off and on, and try again.'
    multi_dev   = 'More than one phone is connected. Unplug the others, or choose the right one in the Phone list and start again.'
    dev_ok      = 'Phone: {0} {1} - Android {2} (API {3}) - serial {4}'
    other_owner = 'Another Device Owner already exists: {0}.\n\nThis phone is already managed by another app.\n\nMikud cannot become Device Owner while another Device Owner / MDM exists. Release it from inside that app, or factory reset the phone, and run the installer again.\n\nNothing was changed.'
    profile_owner = 'A work profile / profile owner exists on this phone ({0}). It may block Device Owner. Continuing, but if it fails remove the work profile.'
    owner_ours  = 'Mikud is already the Device Owner of this phone.'
    users_found = 'Extra user / Secure Folder / profile found - remove it:\n\n{0}\n\n(Examples: Samsung Dual Messenger / Secure Folder, Xiaomi Second Space, work profile.)\n\nAndroid will refuse to set Device Owner while they exist.\n\nREMOVE them now?\n\nWARNING: everything inside those profiles (apps, chats, photos) will be DELETED permanently. The main user is not affected.'
    users_removed = 'Removed user {0}.'
    users_fail  = 'Could not remove user {0}: {1}'
    users_kept  = 'Extra users were kept. Setting Device Owner will probably fail.'
    xiaomi      = 'Xiaomi / Redmi / POCO phone detected.\n\nBefore continuing, on the phone open Settings > Additional settings > Developer options and turn ON:\n  - "Install via USB"\n  - "USB debugging (Security settings)"\n\n(Xiaomi may ask you to sign in with a Mi account and insert a SIM for this. Accept any prompts on the phone.)\n\nPress OK when both are on.'
    xiaomi_title = 'Xiaomi setup'
    err_user_restricted = 'The phone blocked the installation (INSTALL_FAILED_USER_RESTRICTED).\n\nOn Xiaomi / Redmi / POCO turn on "Install via USB" and "USB debugging (Security settings)" in Developer options. On other phones, look at the screen and tap "Install" if asked, and disable any "Block installs via USB" option.\n\nRetry?'
    err_sig     = 'The APK is signed with a different key than the installed app (INSTALL_FAILED_UPDATE_INCOMPATIBLE). An update must use the SAME signature.\n\nDo NOT uninstall: you would lose protection. Use the official APK from the same source as the installed version.'
    err_downgrade = 'The installed version is newer than this APK (downgrade). Choose a newer APK.'
    err_storage = 'The phone has no free storage. Free some space and try again.'
    err_oldsdk  = 'This APK does not support the Android version of this phone.'
    err_verify  = 'The phone rejected the install (verification / Play Protect). Look at the phone screen: tap "Install anyway" if a Play Protect dialog is shown, then retry.'
    err_parse   = 'The APK file is damaged or incomplete. Download it again.'
    err_install = 'The installation failed and the phone did not say why in a way we can fix automatically. Make sure the phone screen is unlocked, there is free space, and no prompt is waiting on the phone. The technical details are in the log (use "Copy log" if you ask for help on the forum).'
    err_timeout = 'The phone did not answer in time. Look at the phone screen for a prompt (tap Install / Allow) and try again.'
    inst_ok     = 'App installed.'
    gate_intro  = 'Pausing account services for a few seconds (your accounts and chats are NOT deleted)...'
    gate_skip   = 'Could not pause: {0}'
    gate_paused = 'Paused {0} package(s): {1}'
    gate_restored = 'Re-enabled all paused packages.'
    gate_restore_bad = 'WARNING: could not re-enable: {0}. Run the installer again (it repairs this automatically) or enable them in Settings > Apps.'
    recovery_found = 'A previous run was interrupted. Re-enabling paused packages...'
    recovery_wait = 'A previous run left paused packages for phone {0}. Connect that phone to repair it.'
    dpm_ok      = 'Device Owner activated.'
    dpm_already = 'Mikud was already Device Owner.'
    dpm_retry   = 'Device Owner failed because of accounts. Retrying after a fresh scan of account services...'
    dpm_users   = 'Android refuses Device Owner because other users/profiles exist. Remove them (Settings > Users / Dual Messenger / Second Space / Secure Folder) and run the installer again.'
    dpm_prov    = 'Android refuses Device Owner because the phone is already set up in a way that does not allow it. The phone usually needs a factory reset and installation BEFORE adding any account (or use the QR provisioning method).'
    dpm_comp    = 'Android does not recognise the admin component {0}. The APK does not match this installer (wrong version).'
    dpm_sec     = 'The phone blocked the command (SecurityException). On Xiaomi/Redmi/POCO turn on "USB debugging (Security settings)" and "Install via USB". On other phones re-authorize USB debugging.'
    dpm_other   = 'Another Device Owner is already set on this phone.'
    dpm_fail    = 'Device Owner could not be set and the reason is not one we recognise. Make sure there are no extra users or accounts on the phone and that USB debugging is allowed, then retry. The technical details are in the log (use "Copy log" to share it).'
    acct_manual = 'Device Owner is blocked because these accounts are on the phone (name, type):\n\n{0}\n\nFor EACH account above: on the phone open Settings > Accounts (or Passwords & accounts), choose the account and tap Remove. You can add them back right after the installation (WhatsApp chats are not affected by removing a Google account, but make a backup if unsure).\n\nPress Retry when done.'
    acct_none   = '(the list could not be read)'
    grants_ok   = 'Permissions applied.'
    a11y_already = 'Accessibility service already in the list - kept as is.'
    a11y_added  = 'Accessibility service appended (existing services kept).'
    a11y_fail   = 'Could not write the accessibility setting: {0}'
    hc_title    = 'FINAL CHECK'
    hc_ok       = 'All 5 checks passed. Mikud is installed and protecting this phone.'
    hc_bad      = '{0} check(s) failed. See the fix hints in the box.'
    done_install = 'Done! Next step on the phone: open Mikud and set your PIN. Write the PIN down: it is needed to remove the protection.'
    upd_none    = 'Mikud is not installed on this phone. Use "Install" instead.'
    upd_owner_lost = 'WARNING: Mikud was Device Owner before the update but is not anymore. Do not uninstall it. Check the log and run "Install".'
    upd_ver     = 'Installed version: {0}'
    rm_not_inst = 'Mikud is not installed on this phone. Nothing to remove.'
    rm_still_owner = 'Mikud is still the Device Owner, so it cannot be removed from the computer.\n\nThis is on purpose: protection can only be removed with your PIN, from inside the app.\n\nOn the phone:\n  1. Open Mikud and enter your PIN.\n  2. Choose "Release device" (remove protection).\n  3. Come back here and press Start again to uninstall.\n\nOpen Mikud on the phone now?'
    rm_confirm  = 'Mikud is no longer Device Owner. Uninstall it from this phone now?'
    rm_ok       = 'Mikud was uninstalled.'
    rm_fail     = 'The uninstall failed. If the phone says the app is protected by a device policy, Mikud is still Device Owner: release it inside the app with your PIN first. Details are in the log.'
    rm_cancel   = 'Cancelled. Nothing was removed.'
    err_unexpected = 'Unexpected error. Details were saved in the log file:\n{0}'
    err_adb_dead = 'ADB did not answer. Unplug and re-plug the phone, then press Refresh.'
    log_saved   = 'Log file: {0}'
    pick_dev    = 'Choose the phone in the list first.'
    retry_hint  = 'Press Retry to try again after fixing it, or Cancel to stop.'
    btn_copy    = 'Copy log'
    log_copied  = 'The log was copied to the clipboard (e-mails and serial numbers are masked).'
    miss_perm   = 'Missing permission: {0}.'
    hc_summary  = 'The final check found problems:'
    unauth_short = 'USB debugging is not authorized.'
    tb_doctor   = 'Account Doctor'
    tb_wireless = 'Wireless ADB'
    tb_diag     = 'Diagnostics'
    tb_contacts = 'Back up contacts'
    dr_title    = 'Account Doctor'
    dr_info     = 'Find out what blocks Device Owner (accounts, extra users) and fix it safely. Nothing is deleted unless you confirm.'
    dr_scan     = 'Scan accounts and users'
    dr_pause    = 'Pause account services temporarily'
    dr_restore  = 'Restore everything paused by Mikud'
    dr_settings = 'Open Settings > Accounts on the phone'
    wl_title    = 'Wireless ADB'
    wl_help     = 'Android 11 or newer, phone and PC on the same Wi-Fi.\n1. Phone: Settings > Developer options > Wireless debugging > ON.\n2. Tap "Pair device with pairing code": it shows an address like 192.168.1.20:37123 and a 6-digit code. Type both below and press Pair.\n3. Back on the main Wireless debugging screen note the "IP address & Port" (a different port) and press Connect.'
    wl_pair_l   = 'Pairing address (ip:port):'
    wl_code_l   = '6-digit code:'
    wl_conn_l   = 'Connect address (ip:port):'
    wl_pair_b   = 'Pair'
    wl_conn_b   = 'Connect'
    wl_restart_b = 'Restart ADB server'
    dg_title    = 'Diagnostics'
    dg_info     = 'Shows phone details and the state of Mikud. The exported report is masked (no e-mails, serial shortened) and safe to post on a forum.'
    dg_run      = 'Run diagnostics'
    dg_export   = 'Export report'
    dg_regrant  = 'Re-grant Mikud permissions'
    ct_title    = 'Back up contacts'
    ct_info     = 'Saves your contacts from the phone to this PC as .vcf (vCard 3.0) and .csv. Contacts never appear in the log. SMS are not backed up.'
    ct_folder_l = 'Folder:'
    ct_choose   = 'Choose...'
    ct_run      = 'Back up now'
    acct_scan_fmt = 'Accounts on the phone ({0}):\n{1}\n\nExtra users / profiles ({2}):\n{3}\n\nTo remove an account: on the phone Settings > Accounts > choose it > Remove.'
    acct_scan_none = '  (none)'
    pause_q     = 'Pause Google / Samsung / other account services for a few seconds?\n\nYES = pause and set Device Owner now (Mikud must be installed).\nNO = only pause, so you can add or remove accounts; then restore.\nCANCEL = do nothing.\n\nWhatsApp, the Xiaomi account and system-critical packages are never touched. Your accounts are not deleted.'
    pause_hold  = 'Account services are paused now. Do what you need on the phone, then press OK here to restore them.'
    restore_none = 'Nothing to restore: no package paused by Mikud is still disabled.'
    restore_ok  = 'Restored {0} package(s) that Mikud had paused.'
    settings_ok = 'Settings opened on the phone.'
    settings_fail = 'Could not open Settings on the phone. Unlock the screen and press Retry.'
    wl_bad_pair = 'Enter the pairing address as ip:port (for example 192.168.1.20:37123) and the 6-digit code shown on the phone.'
    wl_bad_conn = 'Enter the connect address as ip:port (for example 192.168.1.20:41555).'
    wl_pair_ok  = 'Paired. Now type the connect address (from the main Wireless debugging screen, NOT the pairing one) and press Connect.'
    wl_pair_fail = 'Pairing failed: the code or the address is wrong or expired (they change each time the pairing screen opens). Open "Pair device with pairing code" again on the phone, make sure phone and PC are on the same Wi-Fi, and retry.'
    wl_conn_ok  = 'Connected over Wi-Fi.'
    wl_conn_fail = 'Could not connect. Check the address and port on the main Wireless debugging screen, that Wireless debugging is ON, and that you paired first. Then retry.'
    wl_restart_ok = 'ADB server restarted.'
    dg_saved    = 'Report saved (masked): {0}'
    ct_ask      = 'Back up your contacts to this PC before changing anything? (recommended)\n\nFiles (.vcf and .csv) go to:\n{0}\n\nContacts are never written to the log.'
    ct_done     = 'Backed up {0} contacts (.vcf and .csv) to:\n{1}'
    ct_zero     = 'No contacts could be read from the phone. They may be stored only in an account (that is fine - they stay in your account) or the phone blocked reading. Nothing was written.'
    ct_fail     = 'The contacts backup failed (details without personal data are in the log).'
    ct_cont     = 'The contacts backup failed. Continue the installation WITHOUT a backup?'
    ct_folder_fail = 'Could not create the folder. Choose another folder and retry.'
    lvl_try     = 'Level {0}: trying - {1}'
    lvl_fail    = 'Level {0} failed because: {1}. Next: {2}'
    lvl_ok      = 'Level {0} succeeded.'
    lvl1_desc   = 'set Device Owner directly (nothing paused)'
    lvl2_desc   = 'pause the account services for a few seconds, set Device Owner, restore them immediately'
    lvl3_desc   = 'cached accounts (Android 14/15): keep the services paused, restart the phone, set Device Owner right after boot, restore'
    lvl4_desc   = 'manual removal of the remaining accounts'
    next_l2     = 'level 2 (authenticator pause)'
    next_l3     = 'level 3 (restart with services paused)'
    next_l4     = 'level 4 (remove the accounts yourself)'
    why_accounts = 'the phone still has accounts that Android counts (accounts)'
    why_users   = 'other users or profiles exist (users)'
    why_prov    = 'the phone is already set up in a way that blocks it (already provisioned)'
    why_comp    = 'the admin component was not recognised'
    why_sec     = 'the phone blocked the command (security)'
    why_other   = 'another Device Owner already exists'
    why_unknown = 'unrecognised reason (see the raw dpm output above)'
    n3_q        = 'Level 3 of 4 - restart method.\n\nWhy: Android 14/15 keeps accounts in a cache, so the quick pause was not enough.\n\nWhat will happen: the account services stay paused, the phone RESTARTS, Device Owner is set right after it boots, and everything is restored. It takes about 2 minutes.\n\nKeep the cable connected and UNLOCK the phone screen when it restarts. If anything is interrupted, the installer restores everything the next time the phone is connected.\n\nRestart the phone now?'
    n3_boot     = 'Waiting for the phone to restart...'
    n3_reboot   = 'Restarting the phone with the account services paused (recovery file written first).'
    n3_timeout  = 'The phone did not come back in time. Reconnect it with the cable: the installer will restore everything automatically.'
    n3_skipped  = 'Level 3 skipped by the user.'
    n3_unlock   = 'Phone is back. If it asks for the PIN/pattern, unlock it now.'
    n4_hook     = 'Level 4: automatic account cleaner is not available in this version (planned).'
    warn_title  = 'Before you continue'
    warn_short  = 'This changes how the phone is managed. Have your passwords ready (Google / Samsung / Xiaomi, PIN) and back up WhatsApp chats first.'
    warn_full   = 'You are about to remove accounts from the phone. Have ALL of this at hand first:\n  - the Google, Samsung and Xiaomi account passwords\n  - the phone PIN / pattern\n  - 2-step verification codes or backup codes\n\nRisks of each action:\n  - Removing the Google account: if the phone is reset later without that password, Factory Reset Protection (FRP) locks it. You will also sign in again to Gmail, Play Store and Photos.\n  - Removing the Samsung account: Samsung Cloud sync and Find My Mobile stop working.\n  - The Xiaomi account is NEVER touched by Mikud: removing it can trigger a Mi Account lock. Do not remove it either.\n  - WhatsApp is never touched, but back up your chats first (WhatsApp > Settings > Chats > Chat backup).'
    warn_check  = 'I have my passwords and understand the risks'
    warn_continue = 'Continue'
    warn_cancel = 'Cancel'
    warn_accepted = 'Risk warning ({0}) accepted by the user at {1}.'
    warn_cancelled = 'Risk warning cancelled by the user. Nothing was changed.'
}
$T['he'] = @{
    app_title   = 'מתקין מיקוד'
    subtitle    = 'התקנת מיקוד בטלפון אנדרואיד באמצעות כבל USB. חינמי ופועל ללא אינטרנט.'
    btn_lang    = 'English'
    g_setup     = 'הכנה'
    l_adb       = 'ADB:'
    l_apk       = 'קובץ APK של מיקוד:'
    l_dev       = 'טלפון:'
    sha_none    = 'SHA-256: (לא נבחר קובץ APK)'
    sha_fmt     = 'SHA-256: {0}'
    adb_none    = '(לא נמצא - תוצע הורדה)'
    btn_browse  = 'עיון...'
    btn_dl_adb  = 'הורד ADB'
    btn_dl_apk  = 'הורד APK'
    btn_refresh = 'רענן'
    g_mode      = 'מה ברצונך לעשות?'
    m_install   = 'התקנה'
    m_update    = 'עדכון האפליקציה'
    m_remove    = 'הסרת הגנה / הסרת האפליקציה'
    btn_start   = 'התחל'
    g_health    = 'בדיקה סופית'
    h1 = 'האפליקציה מותקנת'
    h2 = 'מנהל מכשיר (Device Owner) פעיל'
    h3 = 'ההרשאות ניתנו'
    h4 = 'שירות הנגישות מחובר'
    h5 = 'האפליקציה נפתחה'
    fix1 = 'האפליקציה לא מותקנת. הפעל שוב "התקנה" ועיין ביומן כדי לראות את השגיאה.'
    fix2 = 'מנהל המכשיר לא פעיל. הסר משתמשים/חשבונות נוספים בטלפון (ראה ביומן) והפעל שוב "התקנה".'
    fix3 = 'חסרות הרשאות. הפעל "עדכון האפליקציה" - הוא מחיל מחדש את כל ההרשאות.'
    fix4 = 'הנגישות לא הופעלה: בטלפון עבור אל הגדרות > נגישות > מיקוד והפעל אותה, ואז לחץ נסה שוב.'
    fix5 = 'האפליקציה לא נפתחה. בטל את נעילת המסך ופתח את מיקוד מרשימת האפליקציות.'
    g_log       = 'יומן (כל פקודת adb מוצגת כאן)'
    btn_logs    = 'פתח תיקיית יומנים'
    btn_clear   = 'נקה'
    footer      = '© The Mikud Authors'
    dev_none    = '(לא זוהה טלפון)'
    dev_fmt     = '{0}  [{1}]  {2}'
    dev_info    = '{0} {1}  -  אנדרואיד {2} (API {3})'
    st_ready    = 'מוכן.'
    st_working  = 'עובד...'
    st_done_ok  = 'הסתיים בהצלחה.'
    st_done_bad = 'הפעולה נעצרה. ראה את היומן ואת ההודעות.'
    st_adb      = 'בודק ADB...'
    st_pre      = 'בודק את הטלפון...'
    st_install  = 'מתקין את האפליקציה...'
    st_owner    = 'מפעיל Device Owner...'
    st_grants   = 'מעניק הרשאות...'
    st_a11y     = 'מפעיל נגישות...'
    st_launch   = 'פותח את האפליקציה...'
    st_health   = 'בדיקה סופית...'
    st_remove   = 'בודק את מצב ההגנה...'
    ask_exit    = 'פעולה מתבצעת כרגע. לסגור את המתקין בכל זאת?'
    ask_exit_gate = 'המתקין נמצא באמצע שלב רגיש (שירותי גוגל מושהים לכמה שניות). המתן רגע וסגור את החלון שוב.'
    adb_ask_dl  = 'לא נמצא ADB (Android platform-tools) במחשב.\n\nלהוריד עכשיו את החבילה הרשמית מגוגל?\n\nמקור: dl.google.com (כ-7MB)\nיעד: {0}'
    adb_declined = 'ADB נדרש. שים את adb.exe ליד הקובץ הזה, התקן platform-tools, או לחץ "הורד ADB".'
    adb_dl_start = 'מוריד platform-tools מגוגל...'
    adb_dl_ok   = 'platform-tools הותקן ב-{0}'
    adb_dl_fail = 'לא ניתן להוריד את ADB: {0}\n\nבדוק את חיבור האינטרנט, או הורד platform-tools ידנית מ-developer.android.com ושים את adb.exe ליד הקובץ הזה.'
    adb_used    = 'משתמש ב-ADB: {0}'
    adb_bad     = 'נמצא ADB אך הוא לא עולה: {0}'
    apk_missing = 'לא נמצא קובץ APK של מיקוד ליד הקובץ הזה (nivut.apk).\n\nלהוריד עכשיו את ה-APK העדכני מ-GitHub?\n\nמקור: github.com/nivut/nivut (releases)\n\nאו לחץ "לא" ובחר קובץ קיים בכפתור "עיון...".'
    apk_dl_start = 'מוריד את ה-APK...'
    apk_dl_ok   = 'ה-APK נשמר: {0}'
    apk_dl_fail = 'לא ניתן להוריד את ה-APK: {0}'
    apk_sha     = 'APK: {0}  ({1} MB)\nSHA-256: {2}'
    apk_sha_hint = 'השווה את ה-SHA-256 לזה שפורסם במקום שממנו הורדת את הקובץ.'
    apk_none    = 'לא נבחר קובץ APK. לחץ "עיון..." ובחר את nivut.apk.'
    no_device   = 'לא זוהה טלפון.\n\n1. חבר את הטלפון בכבל USB שתומך בהעברת נתונים.\n2. בטלפון: הגדרות > אודות הטלפון > הקש 7 פעמים על "מספר Build", ואז הגדרות > אפשרויות מפתח > הפעל "ניפוי באגים ב-USB".\n3. אם הטלפון שואל, בחר מצב "העברת קבצים".\n4. אשר את החלון "לאפשר ניפוי באגים ב-USB?" בטלפון.\n5. בחלק מהמחשבים נדרש דרייבר USB של יצרן הטלפון.\n\nלאחר מכן לחץ "רענן".'
    unauthorized = 'ניפוי באגים ב-USB לא מאושר: אשר את החלון בטלפון.\n\nהטלפון מחובר אך לא מאושר.\n\nהסתכל על מסך הטלפון ולחץ "אפשר" בחלון "לאפשר ניפוי באגים ב-USB?" (מפתח RSA). סמן "אפשר תמיד מהמחשב הזה". אם החלון לא מופיע: נתק, ואז באפשרויות מפתח לחץ "ביטול הרשאות ניפוי באגים ב-USB" וחבר שוב.'
    offline     = 'הטלפון מופיע כ"offline". נתק וחבר מחדש את הכבל, כבה והפעל מחדש את ניפוי הבאגים ב-USB ונסה שוב.'
    multi_dev   = 'מחוברים כמה טלפונים. נתק את האחרים, או בחר את הטלפון הנכון ברשימה והתחל שוב.'
    dev_ok      = 'טלפון: {0} {1} - אנדרואיד {2} (API {3}) - מספר סידורי {4}'
    other_owner = 'כבר קיים Device Owner אחר: {0}.\n\nהטלפון הזה כבר מנוהל על ידי אפליקציה אחרת.\n\nמיקוד לא יכול להפוך למנהל מכשיר כל עוד קיים Device Owner / MDM אחר. שחרר אותו מתוך אותה אפליקציה, או אפס את הטלפון להגדרות יצרן, והפעל את המתקין שוב.\n\nלא בוצע שום שינוי.'
    profile_owner = 'קיים בטלפון פרופיל עבודה / Profile Owner ({0}). הוא עלול לחסום Device Owner. ממשיך, אך אם זה ייכשל הסר את פרופיל העבודה.'
    owner_ours  = 'מיקוד כבר מוגדר כ-Device Owner בטלפון הזה.'
    users_found = 'נמצא משתמש נוסף / תיקייה מאובטחת / פרופיל - יש להסיר אותו:\n\n{0}\n\n(למשל: Dual Messenger / תיקייה מאובטחת של סמסונג, "מרחב שני" של שיאומי, פרופיל עבודה.)\n\nאנדרואיד מסרב להגדיר Device Owner כל עוד הם קיימים.\n\nלהסיר אותם עכשיו?\n\nאזהרה: כל מה שבתוך הפרופילים האלה (אפליקציות, צ''אטים, תמונות) יימחק לצמיתות. המשתמש הראשי לא ייפגע.'
    users_removed = 'משתמש {0} הוסר.'
    users_fail  = 'לא ניתן להסיר את משתמש {0}: {1}'
    users_kept  = 'המשתמשים הנוספים נשארו. כנראה שהגדרת Device Owner תיכשל.'
    xiaomi      = 'זוהה טלפון Xiaomi / Redmi / POCO.\n\nלפני שממשיכים, בטלפון פתח הגדרות > הגדרות נוספות > אפשרויות מפתח והפעל:\n  - "Install via USB" (התקנה דרך USB)\n  - "USB debugging (Security settings)" (ניפוי באגים ב-USB - הגדרות אבטחה)\n\n(שיאומי עשויה לבקש התחברות לחשבון Mi והכנסת כרטיס SIM. אשר כל הודעה בטלפון.)\n\nלחץ אישור כששתי האפשרויות פועלות.'
    xiaomi_title = 'הגדרת Xiaomi'
    err_user_restricted = 'הטלפון חסם את ההתקנה (INSTALL_FAILED_USER_RESTRICTED).\n\nב-Xiaomi / Redmi / POCO הפעל "Install via USB" ו-"USB debugging (Security settings)" באפשרויות מפתח. בטלפונים אחרים הסתכל על המסך ולחץ "התקן" אם מתבקש, וכבה אפשרות "חסימת התקנה דרך USB".\n\nלנסות שוב?'
    err_sig     = 'ה-APK חתום במפתח שונה מהאפליקציה המותקנת (INSTALL_FAILED_UPDATE_INCOMPATIBLE). עדכון חייב להשתמש באותה חתימה.\n\nאל תסיר את האפליקציה: תאבד את ההגנה. השתמש ב-APK הרשמי מאותו מקור של הגרסה המותקנת.'
    err_downgrade = 'הגרסה המותקנת חדשה יותר מה-APK הזה. בחר APK חדש יותר.'
    err_storage = 'אין מקום פנוי בטלפון. פנה מקום ונסה שוב.'
    err_oldsdk  = 'ה-APK הזה אינו תומך בגרסת האנדרואיד של הטלפון.'
    err_verify  = 'הטלפון דחה את ההתקנה (אימות / Play Protect). הסתכל על מסך הטלפון: לחץ "התקן בכל זאת" אם מוצג חלון Play Protect, ונסה שוב.'
    err_parse   = 'קובץ ה-APK פגום או לא שלם. הורד אותו שוב.'
    err_install = 'ההתקנה נכשלה והטלפון לא מסר סיבה שאפשר לתקן אוטומטית. ודא שמסך הטלפון פתוח, שיש מקום פנוי ושאין הודעה שממתינה בטלפון. הפרטים הטכניים נמצאים ביומן (השתמש ב"העתק יומן" אם אתה מבקש עזרה בפורום).'
    err_timeout = 'הטלפון לא הגיב בזמן. הסתכל על מסך הטלפון וחפש הודעה (לחץ התקן / אפשר) ונסה שוב.'
    inst_ok     = 'האפליקציה הותקנה.'
    gate_intro  = 'משהה לכמה שניות את שירותי החשבונות (החשבונות והצ''אטים שלך לא נמחקים)...'
    gate_skip   = 'לא ניתן להשהות: {0}'
    gate_paused = 'הושהו {0} חבילות: {1}'
    gate_restored = 'כל החבילות שהושהו הופעלו מחדש.'
    gate_restore_bad = 'אזהרה: לא ניתן להפעיל מחדש: {0}. הפעל שוב את המתקין (הוא מתקן זאת אוטומטית) או הפעל אותן בהגדרות > אפליקציות.'
    recovery_found = 'הרצה קודמת הופסקה באמצע. מפעיל מחדש חבילות שהושהו...'
    recovery_wait = 'הרצה קודמת השאירה חבילות מושהות בטלפון {0}. חבר את הטלפון הזה כדי לתקן.'
    dpm_ok      = 'Device Owner הופעל.'
    dpm_already = 'מיקוד כבר היה Device Owner.'
    dpm_retry   = 'הפעלת Device Owner נכשלה בגלל חשבונות. מנסה שוב לאחר סריקה מחדש של שירותי החשבונות...'
    dpm_users   = 'אנדרואיד מסרב להגדיר Device Owner כי קיימים משתמשים/פרופילים נוספים. הסר אותם (הגדרות > משתמשים / Dual Messenger / מרחב שני / תיקייה מאובטחת) והפעל את המתקין שוב.'
    dpm_prov    = 'אנדרואיד מסרב להגדיר Device Owner כי הטלפון כבר הוגדר באופן שאינו מאפשר זאת. בדרך כלל צריך לאפס להגדרות יצרן ולהתקין לפני הוספת חשבון כלשהו (או להשתמש בשיטת קוד QR).'
    dpm_comp    = 'אנדרואיד לא מזהה את רכיב המנהל {0}. ה-APK לא מתאים למתקין הזה (גרסה שגויה).'
    dpm_sec     = 'הטלפון חסם את הפקודה (SecurityException). ב-Xiaomi/Redmi/POCO הפעל "USB debugging (Security settings)" ו-"Install via USB". בטלפונים אחרים אשר מחדש את ניפוי הבאגים ב-USB.'
    dpm_other   = 'כבר מוגדר Device Owner אחר בטלפון הזה.'
    dpm_fail    = 'לא ניתן היה להגדיר Device Owner והסיבה לא מוכרת. ודא שאין בטלפון משתמשים או חשבונות נוספים ושניפוי הבאגים ב-USB מאושר, ונסה שוב. הפרטים הטכניים ביומן (השתמש ב"העתק יומן" כדי לשתף).'
    acct_manual = 'הגדרת Device Owner נחסמה בגלל החשבונות הבאים בטלפון (שם, סוג):\n\n{0}\n\nעבור כל חשבון ברשימה: בטלפון פתח הגדרות > חשבונות (או סיסמאות וחשבונות), בחר את החשבון ולחץ הסר. אפשר להוסיף אותם בחזרה מיד אחרי ההתקנה (הסרת חשבון גוגל לא מוחקת צ''אטים של וואטסאפ, אבל אם יש ספק - גבה קודם).\n\nלחץ "נסה שוב" כשסיימת.'
    acct_none   = '(לא ניתן לקרוא את הרשימה)'
    grants_ok   = 'ההרשאות הוחלו.'
    a11y_already = 'שירות הנגישות כבר ברשימה - נשאר ללא שינוי.'
    a11y_added  = 'שירות הנגישות נוסף לסוף הרשימה (שירותים קיימים נשמרו).'
    a11y_fail   = 'לא ניתן לכתוב את הגדרת הנגישות: {0}'
    hc_title    = 'בדיקה סופית'
    hc_ok       = 'כל 5 הבדיקות עברו. מיקוד מותקן ומגן על הטלפון.'
    hc_bad      = '{0} בדיקות נכשלו. ראה את הנחיות התיקון בתיבה.'
    done_install = 'סיימנו! השלב הבא בטלפון: פתח את מיקוד והגדר קוד PIN. רשום את ה-PIN: הוא נדרש להסרת ההגנה.'
    upd_none    = 'מיקוד אינו מותקן בטלפון הזה. השתמש ב"התקנה".'
    upd_owner_lost = 'אזהרה: מיקוד היה Device Owner לפני העדכון אך כבר אינו. אל תסיר אותו. בדוק את היומן והפעל "התקנה".'
    upd_ver     = 'גרסה מותקנת: {0}'
    rm_not_inst = 'מיקוד אינו מותקן בטלפון הזה. אין מה להסיר.'
    rm_still_owner = 'מיקוד עדיין Device Owner ולכן אי אפשר להסיר אותו מהמחשב.\n\nזה בכוונה: את ההגנה אפשר להסיר רק עם קוד ה-PIN שלך, מתוך האפליקציה.\n\nבטלפון:\n  1. פתח את מיקוד והזן את ה-PIN.\n  2. בחר "שחרר מכשיר" (הסרת הגנה).\n  3. חזור לכאן ולחץ שוב "התחל" כדי להסיר.\n\nלפתוח את מיקוד בטלפון עכשיו?'
    rm_confirm  = 'מיקוד כבר אינו Device Owner. להסיר אותו מהטלפון עכשיו?'
    rm_ok       = 'מיקוד הוסר.'
    rm_fail     = 'ההסרה נכשלה. אם הטלפון מדווח שהאפליקציה מוגנת במדיניות מכשיר, מיקוד עדיין Device Owner: שחרר אותו בתוך האפליקציה עם ה-PIN קודם. הפרטים ביומן.'
    rm_cancel   = 'בוטל. שום דבר לא הוסר.'
    err_unexpected = 'שגיאה לא צפויה. הפרטים נשמרו בקובץ היומן:\n{0}'
    err_adb_dead = 'ADB לא הגיב. נתק וחבר מחדש את הטלפון ולחץ רענן.'
    log_saved   = 'קובץ יומן: {0}'
    pick_dev    = 'בחר קודם טלפון מהרשימה.'
    retry_hint  = 'לחץ נסה שוב לאחר התיקון, או ביטול כדי לעצור.'
    btn_copy    = 'העתק יומן'
    log_copied  = 'היומן הועתק ללוח (כתובות מייל ומספרים סידוריים מוסתרים).'
    miss_perm   = 'חסרה הרשאה: {0}.'
    hc_summary  = 'הבדיקה הסופית מצאה בעיות:'
    unauth_short = 'ניפוי הבאגים ב-USB לא מאושר.'
    tb_doctor   = 'רופא חשבונות'
    tb_wireless = 'ADB אלחוטי'
    tb_diag     = 'אבחון'
    tb_contacts = 'גיבוי אנשי קשר'
    dr_title    = 'רופא חשבונות'
    dr_info     = 'מגלה מה חוסם Device Owner (חשבונות, משתמשים נוספים) ומתקן בבטחה. שום דבר לא נמחק בלי אישור שלך.'
    dr_scan     = 'סרוק חשבונות ומשתמשים'
    dr_pause    = 'השהה זמנית שירותי חשבונות'
    dr_restore  = 'שחזר כל מה שמיקוד השהה'
    dr_settings = 'פתח בטלפון הגדרות > חשבונות'
    wl_title    = 'ADB אלחוטי'
    wl_help     = 'אנדרואיד 11 ומעלה, הטלפון והמחשב באותה רשת Wi-Fi.\n1. בטלפון: הגדרות > אפשרויות מפתח > ניפוי באגים אלחוטי > הפעל.\n2. לחץ "התאמת מכשיר עם קוד התאמה": יוצגו כתובת כמו 192.168.1.20:37123 וקוד בן 6 ספרות. הקלד את שניהם למטה ולחץ "התאם".\n3. חזור למסך הראשי של ניפוי באגים אלחוטי, רשום את "כתובת IP ויציאה" (יציאה אחרת) ולחץ "התחבר".'
    wl_pair_l   = 'כתובת התאמה (ip:port):'
    wl_code_l   = 'קוד בן 6 ספרות:'
    wl_conn_l   = 'כתובת חיבור (ip:port):'
    wl_pair_b   = 'התאם'
    wl_conn_b   = 'התחבר'
    wl_restart_b = 'הפעל מחדש את שרת ADB'
    dg_title    = 'אבחון'
    dg_info     = 'מציג פרטי טלפון ואת מצב מיקוד. הדוח המיוצא מוסתר (בלי מיילים, מספר סידורי מקוצר) ובטוח לפרסום בפורום.'
    dg_run      = 'הרץ אבחון'
    dg_export   = 'ייצא דוח'
    dg_regrant  = 'הענק מחדש הרשאות למיקוד'
    ct_title    = 'גיבוי אנשי קשר'
    ct_info     = 'שומר את אנשי הקשר מהטלפון למחשב כקובצי .vcf (vCard 3.0) ו-.csv. אנשי הקשר לא מופיעים ביומן. הודעות SMS לא מגובות.'
    ct_folder_l = 'תיקייה:'
    ct_choose   = 'בחר...'
    ct_run      = 'גבה עכשיו'
    acct_scan_fmt = 'חשבונות בטלפון ({0}):\n{1}\n\nמשתמשים / פרופילים נוספים ({2}):\n{3}\n\nכדי להסיר חשבון: בטלפון הגדרות > חשבונות > בחר אותו > הסר.'
    acct_scan_none = '  (אין)'
    pause_q     = 'להשהות לכמה שניות את שירותי גוגל / סמסונג / חשבונות אחרים?\n\nכן = להשהות ולהגדיר Device Owner עכשיו (מיקוד חייב להיות מותקן).\nלא = רק להשהות, כדי שתוכל להוסיף או להסיר חשבונות; ואז לשחזר.\nביטול = לא לעשות כלום.\n\nוואטסאפ, חשבון שיאומי וחבילות מערכת קריטיות אף פעם לא נפגעים. החשבונות שלך לא נמחקים.'
    pause_hold  = 'שירותי החשבונות מושהים כעת. בצע בטלפון מה שצריך, ואז לחץ אישור כאן כדי לשחזר אותם.'
    restore_none = 'אין מה לשחזר: אף חבילה שמיקוד השהה אינה מושבתת.'
    restore_ok  = 'שוחזרו {0} חבילות שמיקוד השהה.'
    settings_ok = 'ההגדרות נפתחו בטלפון.'
    settings_fail = 'לא ניתן לפתוח את ההגדרות בטלפון. בטל את נעילת המסך ולחץ נסה שוב.'
    wl_bad_pair = 'הזן כתובת התאמה בפורמט ip:port (למשל 192.168.1.20:37123) ואת הקוד בן 6 הספרות שמוצג בטלפון.'
    wl_bad_conn = 'הזן כתובת חיבור בפורמט ip:port (למשל 192.168.1.20:41555).'
    wl_pair_ok  = 'ההתאמה הצליחה. עכשיו הקלד את כתובת החיבור (מהמסך הראשי של ניפוי באגים אלחוטי, לא ממסך ההתאמה) ולחץ התחבר.'
    wl_pair_fail = 'ההתאמה נכשלה: הקוד או הכתובת שגויים או שפג תוקפם (הם משתנים בכל פתיחה של מסך ההתאמה). פתח שוב "התאמת מכשיר עם קוד התאמה" בטלפון, ודא שהטלפון והמחשב באותה רשת Wi-Fi ונסה שוב.'
    wl_conn_ok  = 'מחובר דרך Wi-Fi.'
    wl_conn_fail = 'לא ניתן להתחבר. בדוק את הכתובת והיציאה במסך הראשי של ניפוי באגים אלחוטי, שהאפשרות פועלת ושביצעת התאמה קודם. ואז נסה שוב.'
    wl_restart_ok = 'שרת ADB הופעל מחדש.'
    dg_saved    = 'הדוח נשמר (מוסתר): {0}'
    ct_ask      = 'לגבות את אנשי הקשר למחשב לפני שמשנים משהו? (מומלץ)\n\nהקבצים (.vcf ו-.csv) יישמרו ב:\n{0}\n\nאנשי הקשר לא נכתבים ליומן.'
    ct_done     = 'גובו {0} אנשי קשר (.vcf ו-.csv) אל:\n{1}'
    ct_zero     = 'לא ניתן היה לקרוא אנשי קשר מהטלפון. ייתכן שהם שמורים רק בחשבון (זה בסדר - הם נשארים בחשבון שלך) או שהטלפון חסם את הקריאה. לא נכתב דבר.'
    ct_fail     = 'גיבוי אנשי הקשר נכשל (פרטים ללא מידע אישי ביומן).'
    ct_cont     = 'גיבוי אנשי הקשר נכשל. להמשיך בהתקנה ללא גיבוי?'
    ct_folder_fail = 'לא ניתן ליצור את התיקייה. בחר תיקייה אחרת ונסה שוב.'
    lvl_try     = 'שלב {0}: מנסה - {1}'
    lvl_fail    = 'שלב {0} נכשל כי: {1}. הבא: {2}'
    lvl_ok      = 'שלב {0} הצליח.'
    lvl1_desc   = 'הגדרת Device Owner ישירות (בלי להשהות כלום)'
    lvl2_desc   = 'השהיית שירותי החשבונות לכמה שניות, הגדרת Device Owner ושחזור מיידי'
    lvl3_desc   = 'חשבונות במטמון (אנדרואיד 14/15): השירותים נשארים מושהים, הטלפון מופעל מחדש, מגדירים Device Owner מיד אחרי האתחול ומשחזרים'
    lvl4_desc   = 'הסרה ידנית של החשבונות שנותרו'
    next_l2     = 'שלב 2 (השהיית שירותי חשבונות)'
    next_l3     = 'שלב 3 (הפעלה מחדש כשהשירותים מושהים)'
    next_l4     = 'שלב 4 (הסרת החשבונות בעצמך)'
    why_accounts = 'בטלפון עדיין יש חשבונות שאנדרואיד סופר (חשבונות)'
    why_users   = 'קיימים משתמשים או פרופילים נוספים (משתמשים)'
    why_prov    = 'הטלפון כבר הוגדר באופן שחוסם זאת (already provisioned)'
    why_comp    = 'רכיב המנהל לא זוהה'
    why_sec     = 'הטלפון חסם את הפקודה (אבטחה)'
    why_other   = 'כבר קיים Device Owner אחר'
    why_unknown = 'סיבה לא מזוהה (ראה את פלט dpm הגולמי למעלה)'
    n3_q        = 'שלב 3 מתוך 4 - שיטת האתחול.\n\nלמה: אנדרואיד 14/15 שומר חשבונות במטמון, ולכן ההשהיה המהירה לא הספיקה.\n\nמה יקרה: שירותי החשבונות יישארו מושהים, הטלפון יופעל מחדש, Device Owner יוגדר מיד אחרי האתחול והכול ישוחזר. זה לוקח כ-2 דקות.\n\nהשאר את הכבל מחובר ובטל את נעילת המסך כשהטלפון עולה. אם משהו יופסק, המתקין ישחזר הכול בפעם הבאה שהטלפון יחובר.\n\nלהפעיל את הטלפון מחדש עכשיו?'
    n3_boot     = 'ממתין להפעלה מחדש של הטלפון...'
    n3_reboot   = 'מפעיל מחדש את הטלפון כששירותי החשבונות מושהים (קובץ השחזור נכתב קודם).'
    n3_timeout  = 'הטלפון לא חזר בזמן. חבר אותו שוב בכבל: המתקין ישחזר הכול אוטומטית.'
    n3_skipped  = 'שלב 3 דולג על ידי המשתמש.'
    n3_unlock   = 'הטלפון חזר. אם הוא מבקש PIN/תבנית, בטל את הנעילה עכשיו.'
    n4_hook     = 'שלב 4: מנקה חשבונות אוטומטי אינו זמין בגרסה זו (מתוכנן).'
    warn_title  = 'לפני שממשיכים'
    warn_short  = 'הפעולה משנה את אופן הניהול של הטלפון. הכן את הסיסמאות (גוגל / סמסונג / שיאומי, PIN) וגבה קודם את הצ''אטים של וואטסאפ.'
    warn_full   = 'אתה עומד להסיר חשבונות מהטלפון. הכן מראש את כל אלה:\n  - סיסמאות חשבונות גוגל, סמסונג ושיאומי\n  - קוד ה-PIN / התבנית של הטלפון\n  - קודי אימות דו-שלבי או קודי גיבוי\n\nהסיכונים בכל פעולה:\n  - הסרת חשבון גוגל: אם הטלפון יאופס בהמשך בלי הסיסמה, הגנת איפוס יצרן (FRP) תנעל אותו. תצטרך גם להתחבר מחדש ל-Gmail, Play ותמונות.\n  - הסרת חשבון סמסונג: סנכרון Samsung Cloud ו-Find My Mobile יפסיקו לעבוד.\n  - חשבון שיאומי לעולם לא נוגעים בו: הסרתו עלולה לגרום לנעילת חשבון Mi. גם אתה אל תסיר אותו.\n  - וואטסאפ לעולם לא נפגע, אבל גבה קודם את הצ''אטים (וואטסאפ > הגדרות > צ''אטים > גיבוי צ''אטים).'
    warn_check  = 'יש לי את הסיסמאות שלי ואני מבין את הסיכונים'
    warn_continue = 'המשך'
    warn_cancel = 'ביטול'
    warn_accepted = 'אזהרת סיכון ({0}) אושרה על ידי המשתמש ב-{1}.'
    warn_cancelled = 'אזהרת הסיכון בוטלה על ידי המשתמש. לא שונה דבר.'
}

# ----------------------------------------------------------------------------
#  SHARED STATE (UI thread <-> worker runspace)
# ----------------------------------------------------------------------------
$Shared = [hashtable]::Synchronized(@{})
$Shared.Q        = New-Object 'System.Collections.Concurrent.ConcurrentQueue[object]'
$Shared.T        = $T
$Shared.Lang     = 'he'
$Shared.Adb      = $null
$Shared.Apk      = $null
$Shared.Serial   = $null
$Shared.Abort    = $false
$Shared.GateActive = $false
$Shared.Retry = $false
$Shared.KnownSerials = [hashtable]::Synchronized(@{})
$Shared.Headless = [bool]$env:NIVUT_HEADLESS
$Shared.LogFile  = Join-Path $Cfg.LogDir ('nivut-{0}.log' -f (Get-Date -Format 'yyyyMMdd-HHmmss'))

# ============================================================================
#  WORKER FUNCTIONS  (these also run inside the background runspace)
# ============================================================================
$Script:FnBefore = @(Get-ChildItem Function: | ForEach-Object { $_.Name })

function S([string]$k) {
    $v = $Shared.T[$Shared.Lang][$k]
    if ($null -eq $v) { $v = $Shared.T['en'][$k] }
    if ($null -eq $v) { return $k }
    $v = $v.Replace('\n', "`n")
    if ($args.Count -gt 0) { return ($v -f $args) }
    return $v
}

function Mask-Serial([string]$s) {
    if ($s.Length -le 4) { return '****' }
    return ('*' * [Math]::Min(6, $s.Length - 4)) + $s.Substring($s.Length - 4)
}

# Privacy: masks e-mail addresses, account names, device serials and the Windows user profile path.
function Mask-Text([string]$t) {
    if ([string]::IsNullOrEmpty($t)) { return $t }
    $t = [regex]::Replace($t, '([A-Za-z0-9._%+\-])[A-Za-z0-9._%+\-]*@([A-Za-z0-9\-]+(?:\.[A-Za-z0-9\-]+)+)', '$1***@$2')
    $t = [regex]::Replace($t, '(Account \{name=)([^,\}]+)', [Text.RegularExpressions.MatchEvaluator]{ param($m) $v = $m.Groups[2].Value; if ($v -notmatch '\*\*\*') { $v = $v.Substring(0, 1) + '***' }; return $m.Groups[1].Value + $v })
    $t = [regex]::Replace($t, '(?m)^([ \t]*)([A-Za-z0-9:._\-]{5,})(\s+)(device|unauthorized|offline|recovery|sideload|bootloader|authorizing|connecting)\b', [Text.RegularExpressions.MatchEvaluator]{ param($m) $m.Groups[1].Value + (Mask-Serial $m.Groups[2].Value) + $m.Groups[3].Value + $m.Groups[4].Value })
    if ($Shared.Serial) { $Shared.KnownSerials[$Shared.Serial] = $true }
    foreach ($k in @($Shared.KnownSerials.Keys)) { if ($k.Length -ge 6) { $t = $t.Replace($k, (Mask-Serial $k)) } }
    if ($env:USERPROFILE) { $t = [regex]::Replace($t, [regex]::Escape($env:USERPROFILE), '%USERPROFILE%', 'IgnoreCase') }
    return $t
}

function Write-Log([string]$Text, [string]$Level = 'info', [switch]$FileOnly) {
    $Text = Mask-Text $Text
    foreach ($ln in ($Text -split "`r?`n")) {
        $line = '[{0}] {1}' -f (Get-Date -Format 'HH:mm:ss'), $ln
        try { [IO.File]::AppendAllText($Shared.LogFile, $line + "`r`n", [Text.Encoding]::UTF8) } catch { }
        if (-not $FileOnly) { $Shared.Q.Enqueue(@{ t = 'log'; text = $line; level = $Level }) }
        if ($Shared.Headless) { Write-Host $line }
    }
}

function Post([hashtable]$Msg) { $Shared.Q.Enqueue($Msg) }
function Post-Status([string]$Text) { Post @{ t = 'status'; text = $Text }; Write-Log $Text 'info' -FileOnly }
function Post-Health([int]$I, $Ok) { Post @{ t = 'health'; i = $I; ok = $Ok } }

# Modal question/notice shown by the UI thread. Returns 'OK','Yes','No','Retry','Cancel'.
function Ask-User([string]$Title, [string]$Text, [string]$Buttons = 'OK', [string]$Icon = 'Information') {
    $Text = Mask-Text $Text
    Write-Log ("[{0}] {1}" -f $Title, $Text) 'warn'
    if ($Shared.Headless -and $env:NIVUT_ANS) { return $env:NIVUT_ANS }
    if ($Shared.Headless) { if ($Buttons -eq 'YesNo') { if ($env:NIVUT_YES) { return 'Yes' }; return 'No' }; if ($Buttons -eq 'RetryCancel' -or $Buttons -eq 'OKCancel') { return 'Cancel' }; return 'OK' }
    $ev  = New-Object Threading.ManualResetEvent($false)
    $ans = @{ v = 'Cancel' }
    Post @{ t = 'ask'; title = $Title; text = $Text; buttons = $Buttons; icon = $Icon; ev = $ev; ans = $ans }
    while (-not $ev.WaitOne(300)) { if ($Shared.Abort) { return 'Cancel' } }
    return $ans.v
}

# Risk warning with a checkbox gate (UI thread shows the dialog). Kind: 'short' or 'full'.
function Confirm-Risk([string]$Kind) {
    if ($Shared.Headless) {
        if ($env:NIVUT_WARN -eq 'Cancel') { Write-Log (S 'warn_cancelled') 'warn'; return $false }
        Write-Log (S 'warn_accepted' $Kind (Get-Date -Format 's')) 'ok'; return $true
    }
    $ev = New-Object Threading.ManualResetEvent($false)
    $ans = @{ v = 'Cancel' }
    Post @{ t = 'warnbox'; kind = $Kind; ev = $ev; ans = $ans }
    while (-not $ev.WaitOne(300)) { if ($Shared.Abort) { return $false } }
    if ($ans.v -eq 'Continue') { Write-Log (S 'warn_accepted' $Kind (Get-Date -Format 's')) 'ok'; return $true }
    Write-Log (S 'warn_cancelled') 'warn'
    return $false
}

# Show a message and abort the running operation.
function Stop-Op([string]$Text, [string]$Icon = 'Warning') {
    if ($Icon -eq 'Information') { [void](Ask-User (S 'app_title') $Text 'OK' $Icon); throw 'NIVUT_STOP' }
    $a = Ask-User (S 'app_title') ($Text + "`n`n" + (S 'retry_hint')) 'RetryCancel' $Icon
    if ($a -eq 'Retry') { $Shared.Retry = $true }
    throw 'NIVUT_STOP'
}

function Quote-Arg([string]$a) {
    if ($a -eq '') { return '""' }
    if ($a -notmatch '[\s"]') { return $a }
    return '"' + (($a -replace '(\\*)"', '$1$1\"') -replace '(\\+)$', '$1$1') + '"'
}

# Runs adb with a hard timeout. Never throws.
function Invoke-Adb {
    param([string[]]$ArgList, [int]$Timeout = 30, [switch]$NoSerial, [switch]$Quiet, [switch]$Silent, [switch]$NoOutput)
    $a = New-Object System.Collections.ArrayList
    if ($Shared.Serial -and -not $NoSerial) { [void]$a.Add('-s'); [void]$a.Add($Shared.Serial) }
    foreach ($x in $ArgList) { [void]$a.Add($x) }
    $argStr = (($a | ForEach-Object { Quote-Arg ([string]$_) }) -join ' ')
    # Quiet = full record in the log file only; Silent = not logged at all (background polling)
    $disp = $ArgList
    if ($ArgList.Count -ge 3 -and $ArgList[0] -eq 'pair') { $disp = @($ArgList[0], $ArgList[1], '******') }
    if (-not $Silent) { Write-Log ('> adb ' + (($disp | ForEach-Object { Quote-Arg ([string]$_) }) -join ' ')) 'cmd' -FileOnly:$Quiet }
    $res = [pscustomobject]@{ Code = -1; Out = ''; Err = ''; TimedOut = $false; All = '' }
    try {
        $psi = New-Object Diagnostics.ProcessStartInfo
        $psi.FileName = $Shared.Adb
        $psi.Arguments = $argStr
        $psi.UseShellExecute = $false
        $psi.CreateNoWindow = $true
        $psi.RedirectStandardOutput = $true
        $psi.RedirectStandardError = $true
        $psi.StandardOutputEncoding = [Text.Encoding]::UTF8
        $psi.StandardErrorEncoding = [Text.Encoding]::UTF8
        $p = New-Object Diagnostics.Process
        $p.StartInfo = $psi
        [void]$p.Start()
        $tOut = $p.StandardOutput.ReadToEndAsync()
        $tErr = $p.StandardError.ReadToEndAsync()
        if (-not $p.WaitForExit($Timeout * 1000)) {
            $res.TimedOut = $true
            try { $p.Kill() } catch { }
        } else {
            $p.WaitForExit()
            $res.Code = $p.ExitCode
        }
        [void]$tOut.Wait(3000); [void]$tErr.Wait(3000)
        if ($tOut.IsCompleted) { $res.Out = ($tOut.Result -replace "`r", '').Trim() }
        if ($tErr.IsCompleted) { $res.Err = ($tErr.Result -replace "`r", '').Trim() }
    } catch {
        $res.Err = $_.Exception.Message
    }
    $res.All = (($res.Out + "`n" + $res.Err).Trim())
    if (-not $Silent) {
        $lines = @($res.All -split "`n" | Where-Object { $_.Trim() -ne '' })
        $max = 25
        if ($NoOutput) { Write-Log ('  (output hidden - personal data: ' + $lines.Count + ' lines)') 'out'; $lines = @() }
        for ($i = 0; $i -lt $lines.Count; $i++) {
            if (-not $Quiet -and $i -lt $max) { Write-Log ('  ' + $lines[$i]) 'out' } else { Write-Log ('  ' + $lines[$i]) 'out' -FileOnly }
        }
        if (-not $Quiet -and $lines.Count -gt $max) { Write-Log ('  ... (' + ($lines.Count - $max) + ' more lines in the log file)') 'out' }
        $tag = '  (exit code ' + $res.Code + $(if ($res.TimedOut) { ', TIMEOUT' } else { '' }) + ')'
        Write-Log $tag $(if ($res.Code -eq 0) { 'out' } else { 'warn' }) -FileOnly:$Quiet
    }
    return $res
}

function Invoke-AdbShell([string]$Cmd, [int]$Timeout = 30, [switch]$Quiet) {
    return (Invoke-Adb -ArgList @('shell', $Cmd) -Timeout $Timeout -Quiet:$Quiet)
}

# ---- ADB discovery / download ----------------------------------------------
function Find-Adb {
    $c = @(
        (Join-Path $Cfg.ScriptDir 'adb.exe'),
        (Join-Path $Cfg.ScriptDir 'platform-tools\adb.exe')
    )
    foreach ($p in $c) { if (Test-Path -LiteralPath $p) { return $p } }
    $g = Get-Command adb.exe -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($g) { return $g.Source }
    $own = Join-Path $Cfg.DataDir 'platform-tools\adb.exe'
    if (Test-Path -LiteralPath $own) { return $own }
    return $null
}

function Install-PlatformTools {
    Post-Status (S 'adb_dl_start'); Write-Log (S 'adb_dl_start')
    try {
        [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
        $zip = Join-Path $env:TEMP 'nivut-platform-tools.zip'
        $wc = New-Object Net.WebClient
        $wc.DownloadFile($Cfg.PlatformToolsUrl, $zip)
        Add-Type -AssemblyName System.IO.Compression.FileSystem
        $dest = Join-Path $Cfg.DataDir 'platform-tools'
        if (Test-Path -LiteralPath $dest) { Remove-Item -LiteralPath $dest -Recurse -Force }
        [IO.Compression.ZipFile]::ExtractToDirectory($zip, $Cfg.DataDir)
        Remove-Item -LiteralPath $zip -Force -ErrorAction SilentlyContinue
        $adb = Join-Path $dest 'adb.exe'
        if (-not (Test-Path -LiteralPath $adb)) { throw 'adb.exe missing in the package' }
        Write-Log (S 'adb_dl_ok' $dest) 'ok'
        return $adb
    } catch {
        Write-Log $_.Exception.Message 'err' -FileOnly
        [void](Ask-User (S 'app_title') (S 'adb_dl_fail' $_.Exception.Message) 'OK' 'Error')
        return $null
    }
}

# Finds adb (or offers the official download), starts the server. Throws NIVUT_STOP when not possible.
function Ensure-Adb {
    Post-Status (S 'st_adb')
    $adb = $null
    if ($Shared.Adb -and (Test-Path -LiteralPath $Shared.Adb)) { $adb = $Shared.Adb } else { $adb = Find-Adb }
    if (-not $adb) {
        $a = Ask-User (S 'app_title') (S 'adb_ask_dl' (Join-Path $Cfg.DataDir 'platform-tools')) 'YesNo' 'Question'
        if ($a -ne 'Yes') { Stop-Op (S 'adb_declined') }
        $adb = Install-PlatformTools
        if (-not $adb) { throw 'NIVUT_STOP' }
    }
    $Shared.Adb = $adb
    Post @{ t = 'adb'; path = $adb }
    Write-Log (S 'adb_used' $adb)
    # Start the server with output sent to NUL so the daemon never holds our pipes.
    try {
        $psi = New-Object Diagnostics.ProcessStartInfo
        $psi.FileName = $env:ComSpec
        $psi.Arguments = '/c ""' + $adb + '" start-server >nul 2>&1"'
        $psi.UseShellExecute = $false; $psi.CreateNoWindow = $true
        $p = [Diagnostics.Process]::Start($psi)
        if (-not $p.WaitForExit(25000)) { try { $p.Kill() } catch { } }
    } catch { }
    $v = Invoke-Adb -ArgList @('version') -Timeout 15 -NoSerial -Quiet
    if ($v.Code -ne 0) { Stop-Op (S 'adb_bad' $v.All) 'Error' }
}

# ---- APK -------------------------------------------------------------------
function Get-ApkPath {
    if ($Shared.Apk -and (Test-Path -LiteralPath $Shared.Apk)) { return $Shared.Apk }
    $n = Join-Path $Cfg.ScriptDir $Cfg.ApkName
    if (Test-Path -LiteralPath $n) { return $n }
    return $null
}

function Get-Apk-Download {
    Post-Status (S 'apk_dl_start'); Write-Log (S 'apk_dl_start')
    try {
        [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
        $dir = Join-Path $Cfg.DataDir 'download'
        New-Item -ItemType Directory -Force -Path $dir | Out-Null
        $tmp = Join-Path $dir 'nivut.apk.part'
        $dst = Join-Path $dir $Cfg.ApkName
        $wc = New-Object Net.WebClient
        $wc.DownloadFile($Cfg.ApkUrl, $tmp)
        Move-Item -LiteralPath $tmp -Destination $dst -Force
        Write-Log (S 'apk_dl_ok' $dst) 'ok'
        return $dst
    } catch {
        Write-Log $_.Exception.Message 'err' -FileOnly
        [void](Ask-User (S 'app_title') (S 'apk_dl_fail' $_.Exception.Message) 'OK' 'Error')
        return $null
    }
}

function Ensure-Apk {
    $apk = Get-ApkPath
    if (-not $apk) {
        $a = Ask-User (S 'app_title') (S 'apk_missing') 'YesNo' 'Question'
        if ($a -ne 'Yes') { Stop-Op (S 'apk_none') }
        $apk = Get-Apk-Download
        if (-not $apk) { throw 'NIVUT_STOP' }
    }
    $Shared.Apk = $apk
    Post @{ t = 'apk'; path = $apk }
    $h = (Get-FileHash -Algorithm SHA256 -LiteralPath $apk).Hash
    $mb = '{0:N1}' -f ((Get-Item -LiteralPath $apk).Length / 1MB)
    Write-Log (S 'apk_sha' $apk $mb $h) 'ok'
    Write-Log (S 'apk_sha_hint')
    return $apk
}

# ---- Devices ---------------------------------------------------------------
function Get-Devices([switch]$Quiet) {
    $r = Invoke-Adb -ArgList @('devices', '-l') -Timeout 20 -NoSerial -Silent:$Quiet
    $list = @()
    foreach ($ln in ($r.Out -split "`n")) {
        if ($ln -match '^(\S+)\s+(device|unauthorized|offline|recovery|sideload|bootloader|no permissions\S*|authorizing|connecting)\b(.*)$') {
            $ser = $Matches[1]; $st = $Matches[2]; $rest = $Matches[3]
            $model = ''
            if ($rest -match 'model:(\S+)') { $model = $Matches[1] }
            $Shared.KnownSerials[$ser] = $true
            $list += @{ Serial = $ser; State = $st; Model = $model }
        }
    }
    return ,$list
}

function Get-Prop([string]$Name) {
    $r = Invoke-AdbShell ('getprop ' + $Name) -Timeout 15 -Quiet
    return $r.Out.Trim()
}

# Detect + validate the phone. Returns info hashtable; throws NIVUT_STOP with a message otherwise.
function Do-Preflight {
    Post-Status (S 'st_pre')
    $devs = Get-Devices
    Post @{ t = 'devices'; list = $devs }
    if ($devs.Count -eq 0) { Stop-Op (S 'no_device') }
    $pick = $null
    if ($Shared.Serial) { $pick = $devs | Where-Object { $_.Serial -eq $Shared.Serial } | Select-Object -First 1 }
    if (-not $pick) {
        $ready = @($devs | Where-Object { $_.State -eq 'device' })
        if ($ready.Count -gt 1) { Stop-Op (S 'multi_dev') }
        if ($ready.Count -eq 1) { $pick = $ready[0] }
        else { $pick = $devs[0] }
    }
    if ($pick.State -eq 'unauthorized' -or $pick.State -eq 'authorizing') { Stop-Op (S 'unauthorized') }
    if ($pick.State -ne 'device') { Stop-Op (S 'offline') }
    $Shared.Serial = $pick.Serial
    $info = @{
        Manufacturer = (Get-Prop 'ro.product.manufacturer')
        Model        = (Get-Prop 'ro.product.model')
        Release      = (Get-Prop 'ro.build.version.release')
        Sdk          = 0
    }
    $sdk = 0; [void][int]::TryParse((Get-Prop 'ro.build.version.sdk'), [ref]$sdk); $info.Sdk = $sdk
    if (-not $info.Model) { Stop-Op (S 'err_adb_dead') 'Error' }
    Write-Log (S 'dev_ok' $info.Manufacturer $info.Model $info.Release $info.Sdk $Shared.Serial) 'ok'
    Post @{ t = 'devinfo'; text = (S 'dev_info' $info.Manufacturer $info.Model $info.Release $info.Sdk) }
    return $info
}

# ---- Owners / users --------------------------------------------------------
# Returns list of @{Pkg=..;Kind='device'|'profile'|'unknown'}
function Get-Owners {
    $res = @()
    $r = Invoke-AdbShell 'dpm list-owners' -Timeout 20
    $text = $r.All
    if ($r.Code -eq 0 -and $text -notmatch '(?i)unknown command|usage:|not found') {
        foreach ($ln in ($text -split "`n")) {
            if ($ln -match 'ComponentInfo\{([\w\.]+)/') {
                $opkg = $Matches[1]
                $kind = 'unknown'
                if ($ln -match '(?i)device ?owner') { $kind = 'device' } elseif ($ln -match '(?i)profile ?owner') { $kind = 'profile' }
                $res += @{ Pkg = $opkg; Kind = $kind }
            }
        }
        return ,$res
    }
    $d = Invoke-AdbShell 'dumpsys device_policy' -Timeout 30 -Quiet
    foreach ($m in [regex]::Matches($d.Out, '(?is)(Device Owner|Profile Owner[^:\n]*):\s*\n\s*admin=ComponentInfo\{([\w\.]+)/')) {
        $kind = 'device'; if ($m.Groups[1].Value -match 'Profile') { $kind = 'profile' }
        $res += @{ Pkg = $m.Groups[2].Value; Kind = $kind }
    }
    return ,$res
}

function Get-ExtraUsers {
    $r = Invoke-AdbShell 'pm list users' -Timeout 20
    $out = @()
    foreach ($m in [regex]::Matches($r.Out, 'UserInfo\{(\d+):([^:}]*):')) {
        $id = [int]$m.Groups[1].Value
        if ($id -ne 0) { $out += @{ Id = $id; Name = $m.Groups[2].Value } }
    }
    return ,$out
}

# ---- Authenticator gate ----------------------------------------------------
function Get-AuthenticatorPackages {
    $set = @{}
    foreach ($p in $Cfg.GatePackages) { $set[$p] = $true }
    $d = Invoke-AdbShell 'dumpsys account' -Timeout 30 -Quiet
    foreach ($m in [regex]::Matches($d.Out, 'AuthenticatorDescription[^\n]*?ComponentInfo\{([\w\.]+)/')) { $set[$m.Groups[1].Value] = $true }
    $q = Invoke-AdbShell 'cmd package query-services -a android.accounts.AccountAuthenticator' -Timeout 30 -Quiet
    foreach ($m in [regex]::Matches($q.Out, 'packageName=([\w\.]+)')) { $set[$m.Groups[1].Value] = $true }
    foreach ($n in $Cfg.NeverTouch) { [void]$set.Remove($n) }
    # only packages that are installed AND enabled for user 0
    $en = Invoke-AdbShell 'pm list packages -e --user 0' -Timeout 30 -Quiet
    $enabled = @{}
    foreach ($m in [regex]::Matches($en.Out, 'package:([\w\.]+)')) { $enabled[$m.Groups[1].Value] = $true }
    $res = @($set.Keys | Where-Object { $enabled.ContainsKey($_) } | Sort-Object)
    return ,$res
}

function Save-Recovery([string[]]$Pkgs) {
    $lines = @($Shared.Serial) + $Pkgs
    [IO.File]::WriteAllLines($Cfg.RecoveryFile, $lines)
}

# Re-enables packages; returns the ones still disabled.
function Restore-Packages([string[]]$Pkgs) {
    $left = @($Pkgs)
    for ($try = 1; $try -le 3 -and $left.Count -gt 0; $try++) {
        foreach ($p in $left) {
            if ($p -like 'com.whatsapp*') { continue }
            [void](Invoke-AdbShell ('pm enable --user 0 ' + $p) -Timeout 20)
        }
        $dis = Invoke-AdbShell 'pm list packages -d --user 0' -Timeout 30 -Quiet
        $still = @()
        if ($dis.Code -ne 0 -or $dis.TimedOut) { $left = @($left); continue }   # cannot verify = assume still disabled
        foreach ($p in $left) { if ($dis.Out -match ('(?m)^package:' + [regex]::Escape($p) + '\s*$')) { $still += $p } }
        $left = $still
    }
    return ,$left
}

function Do-Recovery {
    if (-not (Test-Path -LiteralPath $Cfg.RecoveryFile)) { return }
    $lines = @(Get-Content -LiteralPath $Cfg.RecoveryFile | Where-Object { $_.Trim() -ne '' })
    if ($lines.Count -lt 2) { Remove-Item -LiteralPath $Cfg.RecoveryFile -Force; return }
    $serial = $lines[0]; $pkgs = @($lines[1..($lines.Count - 1)])
    $devs = Get-Devices -Quiet
    $d = $devs | Where-Object { $_.Serial -eq $serial -and $_.State -eq 'device' } | Select-Object -First 1
    if (-not $d) { Write-Log (S 'recovery_wait' $serial) 'warn'; return }
    Write-Log (S 'recovery_found') 'warn'
    $old = $Shared.Serial; $Shared.Serial = $serial
    $left = Restore-Packages $pkgs
    $Shared.Serial = $old
    if ($left.Count -eq 0) { Remove-Item -LiteralPath $Cfg.RecoveryFile -Force; Write-Log (S 'gate_restored') 'ok' }
    else { Write-Log (S 'gate_restore_bad' ($left -join ', ')) 'err' }
}

function Classify-Dpm([string]$t) {
    if ($t -match 'Success') { return 'ok' }
    if ($t -match '(?i)SecurityException|MANAGE_DEVICE_ADMINS|Neither user') { return 'security' }
    if ($t -match '(?i)already some accounts|there are already.{0,40}account|accounts on the device') { return 'accounts' }
    if ($t -match '(?i)already.{0,30}(several|more than one|other) users?|several users|multiple users') { return 'users' }
    if ($t -match '(?i)already provisioned|has already been set up|already.{0,20}complete|user setup') { return 'provisioned' }
    if ($t -match '(?i)device owner is already set|already.{0,30}device owner|already set') { return 'already' }
    if ($t -match '(?i)not a valid|does not exist|unknown admin|not found|InvalidArgument|not.{0,20}receiver|no such component') { return 'component' }
    return 'fail'
}

# One attempt: pause authenticators -> dpm set-device-owner -> ALWAYS re-enable (finally).
function Get-DeviceDir {
    $n = (Mask-Serial $Shared.Serial) -replace '\*', 'x'
    $d = Join-Path (Join-Path $Cfg.DataDir 'devices') $n
    New-Item -ItemType Directory -Force -Path $d | Out-Null
    return $d
}

function Add-History([string]$Event, [string[]]$Pkgs) {
    try {
        $f = Join-Path (Get-DeviceDir) 'history.txt'
        foreach ($p in $Pkgs) { [IO.File]::AppendAllText($f, ('{0}|{1}|{2}' -f (Get-Date -Format 's'), $Event, $p) + "`r`n") }
    } catch { }
}

function Try-SetOwnerWithGate([string]$Mode = 'owner') {
    Write-Log (S 'gate_intro')
    $pkgs = Get-AuthenticatorPackages
    $disabled = @()
    $outcome = 'fail'; $text = ''
    $Shared.GateActive = $true
    try {
        if ($pkgs.Count -gt 0) { Save-Recovery $pkgs }
        foreach ($p in $pkgs) {
            $r = Invoke-AdbShell ('pm disable-user --user 0 ' + $p) -Timeout 20
            if ($r.Code -eq 0 -and $r.All -match '(?i)disabled') { $disabled += $p }
            else { Write-Log (S 'gate_skip' $p) 'warn' }
        }
        if ($disabled.Count -gt 0) { Write-Log (S 'gate_paused' $disabled.Count ($disabled -join ', ')); Add-History 'disable' $disabled }
        Start-Sleep -Milliseconds 700
        if ($Mode -eq 'hold') {
            [void](Ask-User (S 'app_title') (S 'pause_hold') 'OK' 'Information')
            $outcome = 'held'
        } else {
            $r = Invoke-AdbShell ('dpm set-device-owner ' + $Cfg.AdminReceiver) -Timeout 45
            $text = $r.All
            $outcome = Classify-Dpm $text
            if ($r.TimedOut) { $outcome = 'fail' }
        }
    } finally {
        if ($pkgs.Count -gt 0) {
            $left = Restore-Packages $pkgs
            if ($left.Count -eq 0) {
                Write-Log (S 'gate_restored') 'ok'
                Add-History 'enable' $pkgs
                Remove-Item -LiteralPath $Cfg.RecoveryFile -Force -ErrorAction SilentlyContinue
            } else {
                Write-Log (S 'gate_restore_bad' ($left -join ', ')) 'err'
            }
        }
        $Shared.GateActive = $false
    }
    return @{ Outcome = $outcome; Text = $text }
}

function Get-AccountList {
    $d = Invoke-AdbShell 'dumpsys account' -Timeout 30 -Quiet
    $items = @{}
    foreach ($m in [regex]::Matches($d.Out, 'Account \{name=([^,]+), type=([^\}]+)\}')) {
        $n = $m.Groups[1].Value
        $mask = if ($n.Length -gt 3) { $n.Substring(0, 2) + '***' + $(if ($n.Contains('@')) { $n.Substring($n.IndexOf('@')) } else { '' }) } else { '***' }
        $items[$m.Groups[2].Value + '|' + $mask] = ('  - {0}   [{1}]' -f $mask, $m.Groups[2].Value)
    }
    return ,@($items.Values)
}

# ---- Device Owner: staged cascade (levels 1-4) ----------------------------
function Invoke-DpmDirect {
    $r = Invoke-AdbShell ('dpm set-device-owner ' + $Cfg.AdminReceiver) -Timeout 45
    $o = Classify-Dpm $r.All
    if ($r.TimedOut) { $o = 'fail' }
    return @{ Outcome = $o; Text = $r.All }
}

function Why-Dpm([string]$o) {
    switch ($o) {
        'accounts'    { return (S 'why_accounts') }
        'users'       { return (S 'why_users') }
        'provisioned' { return (S 'why_prov') }
        'component'   { return (S 'why_comp') }
        'security'    { return (S 'why_sec') }
        'already'     { return (S 'why_other') }
        default       { return (S 'why_unknown') }
    }
}

# 'ok' / 'already' when finished, 'next' when the next level may help; terminal causes stop here.
function Resolve-Dpm($Res, [int]$Level) {
    switch ($Res.Outcome) {
        'ok' { Write-Log (S 'lvl_ok' $Level) 'ok'; Write-Log (S 'dpm_ok') 'ok'; return 'ok' }
        'already' {
            $o = Get-Owners
            if (@($o | Where-Object { $_.Pkg -eq $Cfg.Pkg }).Count -gt 0) { Write-Log (S 'dpm_already') 'ok'; return 'already' }
            Write-Log (S 'lvl_fail' $Level (Why-Dpm 'already') '-') 'err'
            Stop-Op (S 'dpm_other') 'Error'
        }
        'users'       { Write-Log (S 'lvl_fail' $Level (Why-Dpm 'users') '-') 'err'; Stop-Op (S 'dpm_users') 'Error' }
        'provisioned' { Write-Log (S 'lvl_fail' $Level (Why-Dpm 'provisioned') '-') 'err'; Stop-Op (S 'dpm_prov') 'Error' }
        'component'   { Write-Log (S 'lvl_fail' $Level (Why-Dpm 'component') '-') 'err'; Stop-Op (S 'dpm_comp' $Cfg.AdminReceiver) 'Error' }
        'security'    { Write-Log (S 'lvl_fail' $Level (Why-Dpm 'security') '-') 'err'; Stop-Op (S 'dpm_sec') 'Error' }
        'cut'         { Write-Log (S 'lvl_fail' $Level (S 'n3_timeout') '-') 'err'; Stop-Op (S 'n3_timeout') 'Error' }
        default       { return 'next' }
    }
}

# Level 3: keep authenticators paused across a reboot. Recovery file is written FIRST.
function Try-RebootCascade {
    $pkgs = Get-AuthenticatorPackages
    $res = @{ Outcome = 'fail'; Text = '' }
    $Shared.GateActive = $true
    try {
        if ($pkgs.Count -gt 0) { Save-Recovery $pkgs }
        $disabled = @()
        foreach ($p in $pkgs) {
            $r = Invoke-AdbShell ('pm disable-user --user 0 ' + $p) -Timeout 20
            if ($r.Code -eq 0 -and $r.All -match '(?i)disabled') { $disabled += $p } else { Write-Log (S 'gate_skip' $p) 'warn' }
        }
        if ($disabled.Count -gt 0) { Write-Log (S 'gate_paused' $disabled.Count ($disabled -join ', ')); Add-History 'disable' $disabled }
        Post-Status (S 'n3_boot'); Write-Log (S 'n3_reboot') 'warn'
        [void](Invoke-Adb -ArgList @('reboot') -Timeout 30)
        Start-Sleep -Seconds 4
        $wait = [int]$Cfg.RebootWait
        $w = Invoke-Adb -ArgList @('wait-for-device') -Timeout $wait
        if ($w.TimedOut -or $w.Code -ne 0) { Write-Log (S 'n3_timeout') 'err'; $res.Outcome = 'cut'; return $res }
        $deadline = (Get-Date).AddSeconds($wait); $booted = $false
        while ((Get-Date) -lt $deadline -and -not $booted) {
            $b = Invoke-Adb -ArgList @('shell', 'getprop sys.boot_completed') -Timeout 10 -Silent
            if ($b.Code -eq 0 -and $b.Out.Trim() -eq '1') { $booted = $true } else { Start-Sleep -Seconds 3 }
        }
        if (-not $booted) { Write-Log (S 'n3_timeout') 'err'; $res.Outcome = 'cut'; return $res }
        Write-Log (S 'n3_unlock') 'warn'
        Start-Sleep -Seconds 3
        for ($i = 1; $i -le 3; $i++) {
            $res = Invoke-DpmDirect
            if ($res.Outcome -eq 'ok' -or $res.Outcome -ne 'fail') { break }
            Start-Sleep -Seconds 5
        }
        return $res
    } finally {
        if ($pkgs.Count -gt 0) {
            $left = Restore-Packages $pkgs
            if ($left.Count -eq 0) {
                Write-Log (S 'gate_restored') 'ok'
                Add-History 'enable' $pkgs
                Remove-Item -LiteralPath $Cfg.RecoveryFile -Force -ErrorAction SilentlyContinue
            } else {
                Write-Log (S 'gate_restore_bad' ($left -join ', ')) 'err'
            }
        }
        $Shared.GateActive = $false
    }
}

# Level 4 hook: reserved for a future automatic account cleaner. Intentionally does nothing now.
function Invoke-AccountCleanerHook {
    Write-Log (S 'n4_hook') 'info'
    return $false
}

# Returns 'ok' or 'already'; throws NIVUT_STOP on definitive failure.
function Set-DeviceOwner([int]$Sdk = 0) {
    Post-Status (S 'st_owner')
    # Level 1: direct
    Write-Log (S 'lvl_try' 1 (S 'lvl1_desc')) 'info'
    $res = Invoke-DpmDirect
    $r = Resolve-Dpm $res 1; if ($r -ne 'next') { return $r }
    Write-Log (S 'lvl_fail' 1 (Why-Dpm $res.Outcome) (S 'next_l2')) 'warn'
    # Level 2: authenticator pause
    Write-Log (S 'lvl_try' 2 (S 'lvl2_desc')) 'info'
    $res = Try-SetOwnerWithGate 'owner'
    $r = Resolve-Dpm $res 2; if ($r -ne 'next') { return $r }
    $useL3 = ($Sdk -ge 34 -and $Sdk -lt 36 -and $res.Outcome -eq 'accounts')
    $nx = if ($useL3) { S 'next_l3' } else { S 'next_l4' }
    Write-Log (S 'lvl_fail' 2 (Why-Dpm $res.Outcome) $nx) 'warn'
    # Level 3: reboot with services paused (Android 14/15)
    if ($useL3) {
        Write-Log (S 'lvl_try' 3 (S 'lvl3_desc')) 'info'
        if (-not (Confirm-Risk 'short')) { throw 'NIVUT_STOP' }
        $a = Ask-User (S 'app_title') (S 'n3_q') 'YesNo' 'Question'
        if ($a -eq 'Yes') {
            $res = Try-RebootCascade
            $r = Resolve-Dpm $res 3; if ($r -ne 'next') { return $r }
            Write-Log (S 'lvl_fail' 3 (Why-Dpm $res.Outcome) (S 'next_l4')) 'warn'
        } else { Write-Log (S 'n3_skipped') 'warn' }
    }
    # Level 4: remaining accounts must be removed by the user
    Write-Log (S 'lvl_try' 4 (S 'lvl4_desc')) 'info'
    [void](Invoke-AccountCleanerHook)
    if (-not (Confirm-Risk 'full')) { throw 'NIVUT_STOP' }
    for ($loops = 0; $loops -lt 5; $loops++) {
        $acc = Get-AccountList
        $list = if ($acc.Count -gt 0) { $acc -join "`n" } else { S 'acct_none' }
        Write-Log ('Remaining accounts (masked): ' + $acc.Count) 'warn'
        $a = Ask-User (S 'app_title') (S 'acct_manual' $list) 'RetryCancel' 'Warning'
        if ($a -ne 'Retry') { throw 'NIVUT_STOP' }
        $res = Invoke-DpmDirect
        $r = Resolve-Dpm $res 4; if ($r -ne 'next') { return $r }
        $res = Try-SetOwnerWithGate 'owner'
        $r = Resolve-Dpm $res 4; if ($r -ne 'next') { return $r }
        Write-Log (S 'lvl_fail' 4 (Why-Dpm $res.Outcome) (S 'next_l4')) 'warn'
    }
    throw 'NIVUT_STOP'
}

# ---- Install / grants ------------------------------------------------------
function Test-Installed {
    $r = Invoke-AdbShell ('pm path ' + $Cfg.Pkg) -Timeout 20 -Quiet
    return ($r.Out -match '^package:')
}

function Get-PkgVersion {
    $r = Invoke-AdbShell ('dumpsys package ' + $Cfg.Pkg) -Timeout 30 -Quiet
    if ($r.Out -match 'versionName=(\S+)') { return $Matches[1] }
    return '?'
}

function Install-Apk([string]$Apk) {
    Post-Status (S 'st_install')
    $map = [ordered]@{
        'INSTALL_FAILED_UPDATE_INCOMPATIBLE'  = 'err_sig'
        'INSTALL_FAILED_VERSION_DOWNGRADE'    = 'err_downgrade'
        'INSTALL_FAILED_INSUFFICIENT_STORAGE' = 'err_storage'
        'INSTALL_FAILED_OLDER_SDK'            = 'err_oldsdk'
        'INSTALL_FAILED_VERIFICATION_FAILURE' = 'err_verify'
        'INSTALL_PARSE_FAILED'                = 'err_parse'
    }
    for ($attempt = 1; $attempt -le 4; $attempt++) {
        $r = Invoke-Adb -ArgList @('install', '-r', $Apk) -Timeout 240
        if ($r.All -match '(?m)^Success') { Write-Log (S 'inst_ok') 'ok'; return }
        if ($r.TimedOut) { Stop-Op (S 'err_timeout') 'Warning' }
        if ($r.All -match 'INSTALL_FAILED_USER_RESTRICTED|INSTALL_FAILED_ABORTED|Install canceled by user') {
            $a = Ask-User (S 'xiaomi_title') (S 'err_user_restricted') 'RetryCancel' 'Warning'
            if ($a -eq 'Retry') { continue }
            throw 'NIVUT_STOP'
        }
        foreach ($k in $map.Keys) { if ($r.All -match $k) { Stop-Op (S $map[$k]) 'Error' } }
        Stop-Op (S 'err_install' $r.All) 'Error'
    }
    throw 'NIVUT_STOP'
}

function Apply-Grants([int]$Sdk) {
    Post-Status (S 'st_grants')
    $p = $Cfg.Pkg
    if ($Sdk -ge 33) { [void](Invoke-AdbShell "appops set $p ACCESS_RESTRICTED_SETTINGS allow") }
    [void](Invoke-AdbShell "pm grant $p android.permission.WRITE_SECURE_SETTINGS")
    [void](Invoke-AdbShell "appops set $p GET_USAGE_STATS allow")
    [void](Invoke-AdbShell "appops set $p PACKAGE_USAGE_STATS allow")
    [void](Invoke-AdbShell "appops set $p SYSTEM_ALERT_WINDOW allow")
    [void](Invoke-AdbShell "appops set $p ACTIVATE_VPN allow")
    [void](Invoke-AdbShell "appops set $p WRITE_SETTINGS allow")
    [void](Invoke-AdbShell "appops set $p REQUEST_INSTALL_PACKAGES allow")
    if ($Sdk -ge 33) { [void](Invoke-AdbShell "pm grant $p android.permission.POST_NOTIFICATIONS") }
    [void](Invoke-AdbShell "pm grant $p android.permission.CAMERA")
    [void](Invoke-AdbShell "dumpsys deviceidle whitelist +$p")
    Write-Log (S 'grants_ok') 'ok'
}

function Normalize-Svc([string]$s) {
    $s = $s.Trim()
    return ($s -replace '^(org\.nivut\.app)/\.', '$1/org.nivut.app.').ToLowerInvariant()
}

# APPENDS our service to enabled_accessibility_services (never overwrites others).
function Enable-Accessibility {
    Post-Status (S 'st_a11y')
    $r = Invoke-AdbShell 'settings get secure enabled_accessibility_services'
    if ($r.Code -ne 0 -or $r.TimedOut) { Write-Log (S 'a11y_fail' $r.All) 'err'; return $false }
    $cur = $r.Out.Trim()
    if ($cur -eq 'null') { $cur = '' }
    $items = @($cur -split ':' | Where-Object { $_.Trim() -ne '' })
    $mine = Normalize-Svc $Cfg.A11yService
    $has = $false
    foreach ($i in $items) { if ((Normalize-Svc $i) -eq $mine) { $has = $true } }
    if ($has) { Write-Log (S 'a11y_already') 'ok' }
    else {
        $new = if ($cur -eq '') { $Cfg.A11yService } else { $cur + ':' + $Cfg.A11yService }
        $w = Invoke-AdbShell ('settings put secure enabled_accessibility_services ' + $new)
        if ($w.Code -ne 0) { Write-Log (S 'a11y_fail' $w.All) 'err'; return $false }
        Write-Log (S 'a11y_added') 'ok'
    }
    [void](Invoke-AdbShell 'settings put secure accessibility_enabled 1')
    return $true
}

function Launch-App {
    Post-Status (S 'st_launch')
    [void](Invoke-AdbShell ('monkey -p ' + $Cfg.Pkg + ' -c android.intent.category.LAUNCHER 1') -Timeout 30)
}

# ---- Health check ----------------------------------------------------------
function Test-A11yBound {
    $r = Invoke-AdbShell 'dumpsys accessibility' -Timeout 30 -Quiet
    $t = $r.Out
    $i = $t.IndexOf('Bound services')
    if ($i -lt 0) { return $false }
    $seg = $t.Substring($i, [Math]::Min(4000, $t.Length - $i))
    $j = $seg.IndexOf('Enabled services'); if ($j -gt 0) { $seg = $seg.Substring(0, $j) }
    return ($seg -match [regex]::Escape($Cfg.Pkg))
}

function Run-Health {
    Post-Status (S 'st_health')
    Write-Log ('=== ' + (S 'hc_title') + ' ===')
    $fail = 0
    $p = $Cfg.Pkg
    # 1 installed
    $ok1 = Test-Installed; Post-Health 1 $ok1; if (-not $ok1) { $fail++ }
    # 2 device owner
    $own = Get-Owners; $ok2 = (@($own | Where-Object { $_.Pkg -eq $p }).Count -gt 0); Post-Health 2 $ok2; if (-not $ok2) { $fail++ }
    # 3 permissions
    $pk = Invoke-AdbShell "dumpsys package $p" -Timeout 30 -Quiet
    $wss = ($pk.Out -match 'android\.permission\.WRITE_SECURE_SETTINGS: granted=true')
    $saw = (Invoke-AdbShell "appops get $p SYSTEM_ALERT_WINDOW" -Quiet).Out -match 'allow'
    $usg = (Invoke-AdbShell "appops get $p GET_USAGE_STATS" -Quiet).Out -match 'allow'
    $ok3 = ($wss -and $saw -and $usg)
    Write-Log ('  WRITE_SECURE_SETTINGS={0}  SYSTEM_ALERT_WINDOW={1}  GET_USAGE_STATS={2}' -f $wss, $saw, $usg) 'info'
    $Shared.Missing = @()
    if (-not $wss) { $Shared.Missing += 'WRITE_SECURE_SETTINGS' }
    if (-not $saw) { $Shared.Missing += 'SYSTEM_ALERT_WINDOW' }
    if (-not $usg) { $Shared.Missing += 'GET_USAGE_STATS' }
    Post-Health 3 $ok3; if (-not $ok3) { $fail++ }
    # 4 accessibility (binding is asynchronous: poll up to ~12 s)
    $ok4 = $false
    for ($i = 0; $i -lt 6 -and -not $ok4; $i++) { $ok4 = Test-A11yBound; if (-not $ok4) { Start-Sleep -Seconds 2 } }
    Post-Health 4 $ok4; if (-not $ok4) { $fail++ }
    # 5 app opened
    $ok5 = $false
    for ($i = 0; $i -lt 3 -and -not $ok5; $i++) {
        $pid1 = (Invoke-AdbShell "pidof $p" -Quiet).Out
        $act  = (Invoke-AdbShell 'dumpsys activity activities' -Timeout 30 -Quiet).Out
        $ok5 = (($pid1 -match '^\d+') -or ($act -match ('(?i)(topResumedActivity|mResumedActivity)[^\n]*' + [regex]::Escape($p))))
        if (-not $ok5) { Start-Sleep -Seconds 1 }
    }
    Post-Health 5 $ok5; if (-not $ok5) { $fail++ }
    $names = @{ 1 = $ok1; 2 = $ok2; 3 = $ok3; 4 = $ok4; 5 = $ok5 }
    foreach ($k in 1..5) { Write-Log (('  {0} {1}' -f $(if ($names[$k]) { 'OK  ' } else { 'FAIL' }), (S ('h' + $k)))) $(if ($names[$k]) { 'ok' } else { 'err' }) }
    if ($fail -eq 0) { Write-Log (S 'hc_ok') 'ok' } else { Write-Log (S 'hc_bad' $fail) 'err' }
    $det = @()
    foreach ($k in 1..5) {
        if (-not $names[$k]) {
            $line = '- ' + (S ('h' + $k)) + ': ' + (S ('fix' + $k))
            if ($k -eq 3 -and $Shared.Missing.Count -gt 0) { $line = '- ' + (S 'miss_perm' ($Shared.Missing -join ', ')) + ' ' + (S 'fix3') }
            $det += $line
        }
    }
    $Shared.HealthDetail = ($det -join "`n`n")
    return $fail
}

# ---- Operations ------------------------------------------------------------
function Op-Install([bool]$Update) {
    Ensure-Adb
    $apk = Ensure-Apk
    $info = Do-Preflight
    if (-not $Update) {
        if (-not (Confirm-Risk 'short')) { throw 'NIVUT_STOP' }
        $defDir = Get-DefaultBackupDir
        $a = Ask-User (S 'app_title') (S 'ct_ask' $defDir) 'YesNo' 'Question'
        if ($a -eq 'Yes') {
            $n = Backup-Contacts $defDir
            if ($n -gt 0) { [void](Ask-User (S 'app_title') (S 'ct_done' $n $defDir) 'OK' 'Information') }
            elseif ($n -eq 0) { [void](Ask-User (S 'app_title') (S 'ct_zero') 'OK' 'Information') }
            else { if ((Ask-User (S 'app_title') (S 'ct_cont') 'YesNo' 'Warning') -ne 'Yes') { throw 'NIVUT_STOP' } }
        }
    }
    $isXiaomi = ($info.Manufacturer -match '(?i)xiaomi|redmi|poco|blackshark')
    $owners = Get-Owners
    $ours = (@($owners | Where-Object { $_.Pkg -eq $Cfg.Pkg }).Count -gt 0)
    $wasOwner = $ours
    if ($Update) {
        if (-not (Test-Installed)) { Stop-Op (S 'upd_none') }
        Write-Log (S 'upd_ver' (Get-PkgVersion))
    } else {
        $others = @($owners | Where-Object { $_.Pkg -ne $Cfg.Pkg })
        $otherDev = @($others | Where-Object { $_.Kind -ne 'profile' })
        if ($otherDev.Count -gt 0) { Stop-Op (S 'other_owner' $otherDev[0].Pkg) 'Warning' }
        foreach ($o in @($others | Where-Object { $_.Kind -eq 'profile' })) { Write-Log (S 'profile_owner' $o.Pkg) 'warn' }
        if ($ours) { Write-Log (S 'owner_ours') 'ok' }
        else {
            $users = Get-ExtraUsers
            if ($users.Count -gt 0) {
                $txt = ($users | ForEach-Object { '  - id {0}: {1}' -f $_.Id, $_.Name }) -join "`n"
                $a = Ask-User (S 'app_title') (S 'users_found' $txt) 'YesNo' 'Warning'
                if ($a -eq 'Yes') {
                    foreach ($u in $users) {
                        $r = Invoke-AdbShell ('pm remove-user ' + $u.Id) -Timeout 40
                        if ($r.All -match 'Success') { Write-Log (S 'users_removed' $u.Id) 'ok' } else { Write-Log (S 'users_fail' $u.Id $r.All) 'err' }
                    }
                } else { Write-Log (S 'users_kept') 'warn' }
            }
        }
        if ($isXiaomi) { [void](Ask-User (S 'xiaomi_title') (S 'xiaomi') 'OK' 'Information') }
    }
    Install-Apk $apk
    if ($Update) { Write-Log (S 'upd_ver' (Get-PkgVersion)) }
    if (-not $Update -and -not $ours) { [void](Set-DeviceOwner $info.Sdk) }
    Apply-Grants $info.Sdk
    [void](Enable-Accessibility)
    Launch-App
    $fail = Run-Health
    if ($Update -and $wasOwner) {
        $o2 = Get-Owners
        if (@($o2 | Where-Object { $_.Pkg -eq $Cfg.Pkg }).Count -eq 0) { [void](Ask-User (S 'app_title') (S 'upd_owner_lost') 'OK' 'Error') }
    }
    if ($fail -eq 0 -and -not $Update) { [void](Ask-User (S 'app_title') (S 'done_install') 'OK' 'Information') }
    if ($fail -gt 0) { Stop-Op ((S 'hc_summary') + "`n`n" + $Shared.HealthDetail) 'Warning' }
    return ($fail -eq 0)
}

function Op-Remove {
    Ensure-Adb
    $info = Do-Preflight
    Post-Status (S 'st_remove')
    if (-not (Test-Installed)) { Stop-Op (S 'rm_not_inst') 'Information' }
    $owners = Get-Owners
    if (@($owners | Where-Object { $_.Pkg -eq $Cfg.Pkg }).Count -gt 0) {
        $a = Ask-User (S 'app_title') (S 'rm_still_owner') 'YesNo' 'Information'
        if ($a -eq 'Yes') { Launch-App }
        return $false
    }
    $a = Ask-User (S 'app_title') (S 'rm_confirm') 'YesNo' 'Question'
    if ($a -ne 'Yes') { Write-Log (S 'rm_cancel'); return $false }
    $r = Invoke-Adb -ArgList @('uninstall', $Cfg.Pkg) -Timeout 90
    if ($r.All -match '(?m)^Success') { Write-Log (S 'rm_ok') 'ok'; [void](Ask-User (S 'app_title') (S 'rm_ok') 'OK' 'Information'); return $true }
    Stop-Op (S 'rm_fail' $r.All) 'Error'
}

# ============================================================================
#  TOOLS: Account Doctor / Wireless ADB / Diagnostics / Contacts backup
# ============================================================================
function Get-DefaultBackupDir {
    return (Join-Path ([Environment]::GetFolderPath('MyDocuments')) ('Mikud-Backup\' + (Get-Date -Format 'yyyy-MM-dd')))
}

function Start-AdbServer {
    try {
        $psi = New-Object Diagnostics.ProcessStartInfo
        $psi.FileName = $env:ComSpec
        $psi.Arguments = '/c ""' + $Shared.Adb + '" start-server >nul 2>&1"'
        $psi.UseShellExecute = $false; $psi.CreateNoWindow = $true
        $p = [Diagnostics.Process]::Start($psi)
        if (-not $p.WaitForExit(25000)) { try { $p.Kill() } catch { } }
    } catch { }
}

function Op-AcctScan {
    Ensure-Adb
    [void](Do-Preflight)
    $acc = Get-AccountList
    $users = Get-ExtraUsers
    $accTxt = if ($acc.Count -gt 0) { $acc -join "`n" } else { S 'acct_scan_none' }
    $usrTxt = if ($users.Count -gt 0) { ($users | ForEach-Object { '  - id {0}: {1}' -f $_.Id, $_.Name }) -join "`n" } else { S 'acct_scan_none' }
    [void](Ask-User (S 'dr_title') (S 'acct_scan_fmt' $acc.Count $accTxt $users.Count $usrTxt) 'OK' 'Information')
    if ($users.Count -gt 0) {
        $a = Ask-User (S 'app_title') (S 'users_found' $usrTxt) 'YesNo' 'Warning'
        if ($a -eq 'Yes') {
            foreach ($u in $users) {
                $r = Invoke-AdbShell ('pm remove-user ' + $u.Id) -Timeout 40
                if ($r.All -match 'Success') { Write-Log (S 'users_removed' $u.Id) 'ok' } else { Write-Log (S 'users_fail' $u.Id 'see log') 'err' }
            }
        }
    }
    return $true
}

function Op-AcctPause {
    Ensure-Adb
    $info = Do-Preflight
    $a = Ask-User (S 'dr_title') (S 'pause_q') 'YesNoCancel' 'Question'
    if ($a -eq 'Cancel') { return $false }
    if ($a -eq 'Yes') {
        if (-not (Test-Installed)) { Stop-Op (S 'upd_none') }
        $o = Get-Owners
        if (@($o | Where-Object { $_.Pkg -eq $Cfg.Pkg }).Count -gt 0) { Write-Log (S 'owner_ours') 'ok'; return $true }
        [void](Set-DeviceOwner $info.Sdk)
        return $true
    }
    [void](Try-SetOwnerWithGate 'hold')
    return $true
}

function Op-Restore {
    Ensure-Adb
    [void](Do-Preflight)
    $set = @{}
    foreach ($p in $Cfg.GatePackages) { $set[$p] = $true }
    if (Test-Path -LiteralPath $Cfg.RecoveryFile) {
        $lines = @(Get-Content -LiteralPath $Cfg.RecoveryFile | Where-Object { $_.Trim() -ne '' })
        if ($lines.Count -gt 1) { foreach ($p in $lines[1..($lines.Count - 1)]) { $set[$p] = $true } }
    }
    $hf = Join-Path (Get-DeviceDir) 'history.txt'
    if (Test-Path -LiteralPath $hf) {
        foreach ($ln in (Get-Content -LiteralPath $hf)) {
            $f = $ln -split '\|'
            if ($f.Count -ge 3) { if ($f[1] -eq 'disable') { $set[$f[2]] = $true } }
        }
    }
    foreach ($n in $Cfg.NeverTouch) { [void]$set.Remove($n) }
    $dis = Invoke-AdbShell 'pm list packages -d --user 0' -Timeout 30 -Quiet
    $todo = @($set.Keys | Where-Object { $dis.Out -match ('(?m)^package:' + [regex]::Escape($_) + '\s*$') -and $_ -notlike 'com.whatsapp*' })
    if ($todo.Count -eq 0) {
        [void](Ask-User (S 'dr_title') (S 'restore_none') 'OK' 'Information')
        if (Test-Path -LiteralPath $Cfg.RecoveryFile) { Remove-Item -LiteralPath $Cfg.RecoveryFile -Force -ErrorAction SilentlyContinue }
        return $true
    }
    $left = Restore-Packages $todo
    $okp = @($todo | Where-Object { $left -notcontains $_ })
    Add-History 'enable' $okp
    if ($left.Count -eq 0) {
        Remove-Item -LiteralPath $Cfg.RecoveryFile -Force -ErrorAction SilentlyContinue
        Write-Log (S 'gate_restored') 'ok'
        [void](Ask-User (S 'dr_title') (S 'restore_ok' $okp.Count) 'OK' 'Information')
        return $true
    }
    Stop-Op (S 'gate_restore_bad' ($left -join ', ')) 'Error'
}

function Op-OpenAccounts {
    Ensure-Adb
    [void](Do-Preflight)
    $r = Invoke-AdbShell 'am start -a android.settings.SYNC_SETTINGS' -Timeout 20
    if ($r.Code -ne 0 -or $r.All -match '(?i)error|exception|unable to resolve|does not exist') {
        $r = Invoke-AdbShell 'am start -a android.settings.SETTINGS' -Timeout 20
        if ($r.Code -ne 0 -or $r.All -match '(?i)error|exception|unable to resolve|does not exist') { Stop-Op (S 'settings_fail') }
    }
    Write-Log (S 'settings_ok') 'ok'
    return $true
}

function Op-AdbPair {
    Ensure-Adb
    $pa = [string]$Shared.Params.Pair; $code = [string]$Shared.Params.Code
    if ($pa -notmatch '^[\w\.\-]+:\d{2,5}$' -or $code -notmatch '^\d{6}$') { Stop-Op (S 'wl_bad_pair') }
    $r = Invoke-Adb -ArgList @('pair', $pa, $code) -Timeout 40 -NoSerial
    if ($r.All -match '(?i)Successfully paired') { [void](Ask-User (S 'app_title') (S 'wl_pair_ok') 'OK' 'Information'); return $true }
    Stop-Op (S 'wl_pair_fail')
}

function Op-AdbConnect {
    Ensure-Adb
    $ca = [string]$Shared.Params.Conn
    if ($ca -notmatch '^[\w\.\-]+:\d{2,5}$') { Stop-Op (S 'wl_bad_conn') }
    $r = Invoke-Adb -ArgList @('connect', $ca) -Timeout 30 -NoSerial
    if ($r.All -match '(?i)connected to' -and $r.All -notmatch '(?i)failed|cannot|refused|unable') {
        $Shared.Serial = $ca
        Post @{ t = 'devices'; list = (Get-Devices -Quiet) }
        Write-Log (S 'wl_conn_ok') 'ok'
        return $true
    }
    Stop-Op (S 'wl_conn_fail')
}

function Op-AdbRestart {
    Ensure-Adb
    [void](Invoke-Adb -ArgList @('kill-server') -Timeout 20 -NoSerial)
    Start-Sleep -Milliseconds 800
    Start-AdbServer
    Post @{ t = 'devices'; list = (Get-Devices -Quiet) }
    Write-Log (S 'wl_restart_ok') 'ok'
    return $true
}

function Op-Diag([bool]$Export) {
    Ensure-Adb
    $info = Do-Preflight
    $rep = New-Object System.Collections.ArrayList
    [void]$rep.Add('Mikud Installer ' + $Cfg.Version + ' - diagnostics ' + (Get-Date -Format 's'))
    [void]$rep.Add('Manufacturer: ' + $info.Manufacturer)
    [void]$rep.Add('Model: ' + $info.Model)
    [void]$rep.Add('Android: ' + $info.Release + ' (SDK ' + $info.Sdk + ')')
    [void]$rep.Add('Security patch: ' + (Get-Prop 'ro.build.version.security_patch'))
    $b = (Invoke-AdbShell 'dumpsys battery' -Timeout 20 -Quiet).Out
    $lvl = '?'; $hl = '?'; $tp = '?'
    if ($b -match '(?m)^\s*level:\s*(\d+)') { $lvl = $Matches[1] + '%' }
    if ($b -match '(?m)^\s*health:\s*(\d+)') { $h = [int]$Matches[1]; $hl = @{ 2 = 'Good'; 3 = 'Overheat'; 4 = 'Dead'; 5 = 'Over voltage'; 6 = 'Failure'; 7 = 'Cold' }[$h]; if (-not $hl) { $hl = "code $h" } }
    if ($b -match '(?m)^\s*temperature:\s*(\d+)') { $tp = ('{0:N1} C' -f ([int]$Matches[1] / 10)) }
    [void]$rep.Add("Battery: level $lvl, health $hl, temperature $tp")
    $own = Get-Owners
    if ($own.Count -eq 0) { [void]$rep.Add('Owners: none') } else { foreach ($o in $own) { [void]$rep.Add('Owner: ' + $o.Pkg + ' (' + $o.Kind + ')') } }
    $ul = (Invoke-AdbShell 'pm list users' -Timeout 20 -Quiet).Out
    $uc = ([regex]::Matches($ul, 'UserInfo\{(\d+):([^:}]*):')).Count
    [void]$rep.Add('Users: ' + $uc)
    $inst = Test-Installed
    [void]$rep.Add('Mikud installed: ' + $inst)
    if ($inst) { [void]$rep.Add('Mikud version: ' + (Get-PkgVersion)) }
    [void]$rep.Add('Mikud is Device Owner: ' + (@($own | Where-Object { $_.Pkg -eq $Cfg.Pkg }).Count -gt 0))
    [void]$rep.Add('Accessibility bound: ' + (Test-A11yBound))
    foreach ($l in $rep) { Write-Log $l 'ok' }
    if ($Export) {
        $f = Join-Path $Cfg.LogDir ('nivut-report-{0}.txt' -f (Get-Date -Format 'yyyyMMdd-HHmmss'))
        [IO.File]::WriteAllText($f, (Mask-Text (($rep -join "`r`n") + "`r`n")), (New-Object Text.UTF8Encoding($true)))
        [void](Ask-User (S 'dg_title') (S 'dg_saved' (Mask-Text $f)) 'OK' 'Information')
    }
    return $true
}

function Op-Regrant {
    Ensure-Adb
    $info = Do-Preflight
    if (-not (Test-Installed)) { Stop-Op (S 'upd_none') }
    Apply-Grants $info.Sdk
    [void](Enable-Accessibility)
    Launch-App
    $fail = Run-Health
    if ($fail -gt 0) { Stop-Op ((S 'hc_summary') + "`n`n" + $Shared.HealthDetail) 'Warning' }
    return $true
}

function Esc-Vcard([string]$v) { return ((($v -replace '\\', '\\') -replace ';', '\;') -replace ',', '\,') -replace "`n", '\n' }
function Esc-Csv([string]$v) { return ('"' + ($v -replace '"', '""') + '"') }

# Returns number of contacts saved, 0 if none found, -1 on error. Contact data is NEVER logged.
function Backup-Contacts([string]$Dir) {
    try {
        Post-Status (S 'ct_title')
        $people = [ordered]@{}
        $proj = 'contact_id:display_name:mimetype:data1:data2'
        $r = Invoke-Adb -ArgList @('shell', ('content query --uri content://com.android.contacts/data --projection ' + $proj)) -Timeout 180 -NoOutput
        foreach ($ln in ($r.Out -split "`n")) {
            if ($ln -match '^Row: \d+ contact_id=(?<id>.*?), display_name=(?<n>.*?), mimetype=(?<m>.*?), data1=(?<d1>.*?), data2=(?<d2>.*)$') {
                $id = $Matches['id']; $nm = $Matches['n']; $m = $Matches['m']; $d1 = $Matches['d1']
                if (-not $people.Contains($id)) { $people[$id] = @{ Name = ''; Phones = @(); Emails = @() } }
                if ($nm -ne 'NULL' -and $nm) { $people[$id].Name = $nm }
                if ($d1 -ne 'NULL' -and $d1) {
                    if ($m -match 'phone_v2') { $people[$id].Phones += $d1 } elseif ($m -match 'email_v2') { $people[$id].Emails += $d1 }
                }
            }
        }
        if ($people.Count -eq 0) {
            $r2 = Invoke-Adb -ArgList @('shell', 'content query --uri content://contacts/phones --projection name:number') -Timeout 120 -NoOutput
            $i = 0
            foreach ($ln in ($r2.Out -split "`n")) {
                if ($ln -match '^Row: \d+ name=(?<n>.*?), number=(?<p>.*)$') {
                    $i++; $people["f$i"] = @{ Name = $(if ($Matches['n'] -eq 'NULL') { '' } else { $Matches['n'] }); Phones = @($Matches['p']); Emails = @() }
                }
            }
        }
        $list = @($people.Values | Where-Object { $_.Name -or $_.Phones.Count -gt 0 })
        Write-Log ('Contacts read: ' + $list.Count) 'info'
        if ($list.Count -eq 0) { return 0 }
        try { New-Item -ItemType Directory -Force -Path $Dir | Out-Null } catch { Write-Log (S 'ct_folder_fail') 'err'; return -1 }
        $v = New-Object Text.StringBuilder
        $c = New-Object Text.StringBuilder
        [void]$c.Append("Name,Phones,Emails`r`n")
        foreach ($p in $list) {
            $name = $p.Name; if (-not $name) { $name = $p.Phones[0] }
            [void]$v.Append("BEGIN:VCARD`r`nVERSION:3.0`r`nFN:" + (Esc-Vcard $name) + "`r`nN:;" + (Esc-Vcard $name) + ";;;`r`n")
            foreach ($t in ($p.Phones | Select-Object -Unique)) { [void]$v.Append('TEL;TYPE=CELL:' + (Esc-Vcard $t) + "`r`n") }
            foreach ($e in ($p.Emails | Select-Object -Unique)) { [void]$v.Append('EMAIL:' + (Esc-Vcard $e) + "`r`n") }
            [void]$v.Append("END:VCARD`r`n")
            [void]$c.Append((Esc-Csv $name) + ',' + (Esc-Csv (($p.Phones | Select-Object -Unique) -join ' ; ')) + ',' + (Esc-Csv (($p.Emails | Select-Object -Unique) -join ' ; ')) + "`r`n")
        }
        [IO.File]::WriteAllText((Join-Path $Dir 'contacts.vcf'), $v.ToString(), (New-Object Text.UTF8Encoding($false)))
        [IO.File]::WriteAllText((Join-Path $Dir 'contacts.csv'), $c.ToString(), (New-Object Text.UTF8Encoding($true)))
        Write-Log ('Contacts saved: ' + $list.Count) 'ok'
        return $list.Count
    } catch {
        Write-Log ('Contacts backup error: ' + $_.Exception.GetType().Name) 'err'
        return -1
    }
}

function Op-Contacts {
    Ensure-Adb
    [void](Do-Preflight)
    $dir = [string]$Shared.Params.BackupDir
    if (-not $dir) { $dir = Get-DefaultBackupDir }
    $n = Backup-Contacts $dir
    if ($n -gt 0) { [void](Ask-User (S 'app_title') (S 'ct_done' $n $dir) 'OK' 'Information'); return $true }
    if ($n -eq 0) { [void](Ask-User (S 'app_title') (S 'ct_zero') 'OK' 'Information'); return $true }
    Stop-Op (S 'ct_fail') 'Error'
}

function Op-Refresh([bool]$Init) {
    $adb = $null
    if ($Shared.Adb -and (Test-Path -LiteralPath $Shared.Adb)) { $adb = $Shared.Adb } else { $adb = Find-Adb }
    if (-not $adb) { Post @{ t = 'adb'; path = $null }; return $true }
    if (-not $Shared.Adb) {
        $Shared.Adb = $adb
        try {
            $psi = New-Object Diagnostics.ProcessStartInfo
            $psi.FileName = $env:ComSpec; $psi.Arguments = '/c ""' + $adb + '" start-server >nul 2>&1"'
            $psi.UseShellExecute = $false; $psi.CreateNoWindow = $true
            $p = [Diagnostics.Process]::Start($psi); if (-not $p.WaitForExit(25000)) { try { $p.Kill() } catch { } }
        } catch { }
    }
    Post @{ t = 'adb'; path = $adb }
    if ($Init) { Do-Recovery }
    $devs = Get-Devices -Quiet
    Post @{ t = 'devices'; list = $devs }
    if (-not $Init -and (Test-Path -LiteralPath $Cfg.RecoveryFile)) {
        $rs = (Get-Content -LiteralPath $Cfg.RecoveryFile -TotalCount 1)
        if (@($devs | Where-Object { $_.Serial -eq $rs -and $_.State -eq 'device' }).Count -gt 0) { Do-Recovery }
    }
    return $true
}

function Invoke-Op([string]$Op) {
    $ok = $false
    $Shared.Retry = $false
    if (-not $Shared.Params) { $Shared.Params = @{} }
    if ($Op -notin @('refresh', 'init')) { Write-Log ('Mikud Installer ' + $Cfg.Version + ' | op=' + $Op + ' | Windows ' + [Environment]::OSVersion.Version + ' | PowerShell ' + $PSVersionTable.PSVersion) 'info' }
    try {
        switch ($Op) {
            'init'    { $ok = Op-Refresh $true }
            'refresh' { $ok = Op-Refresh $false }
            'install' { $ok = Op-Install $false }
            'update'  { $ok = Op-Install $true }
            'remove'  { $ok = Op-Remove }
            'acct_scan'     { $ok = Op-AcctScan }
            'acct_pause'    { $ok = Op-AcctPause }
            'acct_restore'  { $ok = Op-Restore }
            'acct_settings' { $ok = Op-OpenAccounts }
            'adb_pair'      { $ok = Op-AdbPair }
            'adb_connect'   { $ok = Op-AdbConnect }
            'adb_restart'   { $ok = Op-AdbRestart }
            'diag'          { $ok = Op-Diag $false }
            'diag_export'   { $ok = Op-Diag $true }
            'regrant'       { $ok = Op-Regrant }
            'contacts'      { $ok = Op-Contacts }
            'dladb'   {
                $adb = Install-PlatformTools
                if ($adb) { $Shared.Adb = $adb; Post @{ t = 'adb'; path = $adb }; $ok = $true }
            }
            'dlapk'   { $apk = Get-Apk-Download; if ($apk) { $Shared.Apk = $apk; Post @{ t = 'apk'; path = $apk }; $ok = $true } }
        }
    } catch {
        if ($_.Exception.Message -ne 'NIVUT_STOP') {
            Write-Log ('EXCEPTION: ' + $_.Exception.ToString()) 'err' -FileOnly
            Write-Log (S 'err_unexpected' $Shared.LogFile) 'err'
            if (-not $Shared.Headless) { [void](Ask-User (S 'app_title') (S 'err_unexpected' $Shared.LogFile) 'OK' 'Error') }
        }
        $ok = $false
    } finally {
        # Safety net: whatever happened, make sure nothing we paused stays paused.
        if (Test-Path -LiteralPath $Cfg.RecoveryFile) {
            try { Do-Recovery } catch { }
        }
        Post @{ t = 'done'; ok = [bool]$ok; op = $Op; retry = [bool]$Shared.Retry }
    }
}

$Script:WorkerFns = @(Get-ChildItem Function: | Where-Object { $Script:FnBefore -notcontains $_.Name })

# ============================================================================
#  HEADLESS MODE (testing without a GUI):  set NIVUT_HEADLESS=1 [NIVUT_OP=install|update|remove|refresh]
# ============================================================================
if ($Shared.Headless) {
    $Shared.Lang = 'en'
    if ($env:NIVUT_LANG) { $Shared.Lang = $env:NIVUT_LANG }
    if ($env:NIVUT_ADB) { $Shared.Adb = $env:NIVUT_ADB }
    if ($env:NIVUT_APK) { $Shared.Apk = $env:NIVUT_APK }
    $Shared.Params = @{ Pair = $env:NIVUT_PAIR; Code = $env:NIVUT_CODE; Conn = $env:NIVUT_CONN; BackupDir = $env:NIVUT_BACKUPDIR }
    if ($env:NIVUT_REBOOT_WAIT) { $Cfg.RebootWait = [int]$env:NIVUT_REBOOT_WAIT }
    $op = $env:NIVUT_OP; if (-not $op) { $op = 'install' }
    Write-Host ("Mikud installer headless test, op=$op, log=" + $Shared.LogFile)
    Invoke-Op $op
    exit 0
}

# ============================================================================
#  GUI
# ============================================================================
try {
    Add-Type -AssemblyName System.Windows.Forms
    Add-Type -AssemblyName System.Drawing
    [Windows.Forms.Application]::EnableVisualStyles()
} catch {
    Write-Host 'Windows Forms is not available on this system.'
    exit 1
}

$Script:Busy = $false
$Script:Ps = $null; $Script:Handle = $null; $Script:Rs = $null
$Script:DevSerials = @()
$Script:Health = @($null, $null, $null, $null, $null)
$Script:InTick = $false
$Script:CurrentOp = ''
$Script:RetryNow = $false

$fontUi   = New-Object Drawing.Font('Segoe UI', 9)
$fontBold = New-Object Drawing.Font('Segoe UI', 9, [Drawing.FontStyle]::Bold)
$fontBig  = New-Object Drawing.Font('Segoe UI', 15, [Drawing.FontStyle]::Bold)
$fontMono = New-Object Drawing.Font('Consolas', 9)

$form = New-Object Windows.Forms.Form
$form.Size = New-Object Drawing.Size(960, 800)
$form.MinimumSize = New-Object Drawing.Size(900, 740)
$form.StartPosition = 'CenterScreen'
$form.Font = $fontUi
$form.BackColor = [Drawing.Color]::FromArgb(245, 247, 250)

function New-Ctl($Type, [int]$X, [int]$Y, [int]$W, [int]$H, $Parent) {
    $c = New-Object $Type
    $c.Location = New-Object Drawing.Point($X, $Y)
    $c.Size = New-Object Drawing.Size($W, $H)
    if ($Parent) { $Parent.Controls.Add($c) }
    return $c
}

$lblTitle = New-Ctl Windows.Forms.Label 15 10 600 34 $form
$lblTitle.Font = $fontBig; $lblTitle.ForeColor = [Drawing.Color]::FromArgb(30, 64, 120)
$btnLang = New-Ctl Windows.Forms.Button 820 12 110 28 $form
$btnLang.Anchor = 'Top,Right'
$lblSub = New-Ctl Windows.Forms.Label 15 46 915 20 $form
$lblSub.Anchor = 'Top,Left,Right'; $lblSub.ForeColor = [Drawing.Color]::FromArgb(80, 90, 105)

# --- setup group
$gSetup = New-Ctl Windows.Forms.GroupBox 15 72 915 150 $form; $gSetup.Anchor = 'Top,Left,Right'
$lAdb = New-Ctl Windows.Forms.Label 12 27 110 20 $gSetup
$txtAdb = New-Ctl Windows.Forms.TextBox 125 24 560 24 $gSetup; $txtAdb.ReadOnly = $true; $txtAdb.Anchor = 'Top,Left,Right'; $txtAdb.RightToLeft = 'No'
$btnDlAdb = New-Ctl Windows.Forms.Button 695 22 205 27 $gSetup; $btnDlAdb.Anchor = 'Top,Right'
$lApk = New-Ctl Windows.Forms.Label 12 59 110 20 $gSetup
$txtApk = New-Ctl Windows.Forms.TextBox 125 56 560 24 $gSetup; $txtApk.Anchor = 'Top,Left,Right'; $txtApk.RightToLeft = 'No'
$btnBrowse = New-Ctl Windows.Forms.Button 695 54 100 27 $gSetup; $btnBrowse.Anchor = 'Top,Right'
$btnDlApk = New-Ctl Windows.Forms.Button 800 54 100 27 $gSetup; $btnDlApk.Anchor = 'Top,Right'
$lblSha = New-Ctl Windows.Forms.TextBox 125 86 775 22 $gSetup
$lblSha.ReadOnly = $true; $lblSha.BorderStyle = 'None'; $lblSha.BackColor = $form.BackColor; $lblSha.Font = $fontMono; $lblSha.Anchor = 'Top,Left,Right'; $lblSha.RightToLeft = 'No'
$lDev = New-Ctl Windows.Forms.Label 12 117 110 20 $gSetup
$cmbDev = New-Ctl Windows.Forms.ComboBox 125 114 400 24 $gSetup; $cmbDev.DropDownStyle = 'DropDownList'; $cmbDev.Anchor = 'Top,Left,Right'; $cmbDev.RightToLeft = 'No'
$btnRefresh = New-Ctl Windows.Forms.Button 535 112 100 27 $gSetup; $btnRefresh.Anchor = 'Top,Right'
$lblDevInfo = New-Ctl Windows.Forms.Label 645 117 260 20 $gSetup; $lblDevInfo.Anchor = 'Top,Right'; $lblDevInfo.ForeColor = [Drawing.Color]::FromArgb(30, 100, 60)

# --- mode group
$gMode = New-Ctl Windows.Forms.GroupBox 15 228 915 62 $form; $gMode.Anchor = 'Top,Left,Right'
$rbInstall = New-Ctl Windows.Forms.RadioButton 15 24 200 24 $gMode; $rbInstall.Checked = $true
$rbUpdate  = New-Ctl Windows.Forms.RadioButton 225 24 200 24 $gMode
$rbRemove  = New-Ctl Windows.Forms.RadioButton 435 24 270 24 $gMode
$btnStart = New-Ctl Windows.Forms.Button 740 17 160 34 $gMode
$btnStart.Anchor = 'Top,Right'; $btnStart.Font = $fontBold; $btnStart.BackColor = [Drawing.Color]::FromArgb(30, 100, 190); $btnStart.ForeColor = [Drawing.Color]::White; $btnStart.FlatStyle = 'Flat'

# --- health group
$btnTDoc  = New-Ctl Windows.Forms.Button 15 294 220 30 $form
$btnTWl   = New-Ctl Windows.Forms.Button 245 294 220 30 $form
$btnTDiag = New-Ctl Windows.Forms.Button 475 294 220 30 $form
$btnTCt   = New-Ctl Windows.Forms.Button 705 294 225 30 $form
$gHealth = New-Ctl Windows.Forms.GroupBox 15 330 915 130 $form; $gHealth.Anchor = 'Top,Left,Right'
$lblH = @()
for ($i = 0; $i -lt 5; $i++) {
    $l = New-Ctl Windows.Forms.Label 15 (20 + 21 * $i) 420 20 $gHealth
    $l.Font = $fontBold; $lblH += $l
}
$txtHint = New-Ctl Windows.Forms.TextBox 450 20 450 100 $gHealth
$txtHint.Multiline = $true; $txtHint.ReadOnly = $true; $txtHint.BackColor = [Drawing.Color]::White; $txtHint.Anchor = 'Top,Left,Right'; $txtHint.ScrollBars = 'Vertical'

# --- status + progress
$lblStatus = New-Ctl Windows.Forms.Label 15 464 915 20 $form; $lblStatus.Anchor = 'Top,Left,Right'; $lblStatus.Font = $fontBold
$bar = New-Ctl Windows.Forms.ProgressBar 15 486 915 8 $form; $bar.Anchor = 'Top,Left,Right'; $bar.Style = 'Continuous'

# --- log
$gLog = New-Ctl Windows.Forms.GroupBox 15 498 915 225 $form; $gLog.Anchor = 'Top,Bottom,Left,Right'
$txtLog = New-Ctl Windows.Forms.RichTextBox 10 20 895 165 $gLog
$txtLog.Anchor = 'Top,Bottom,Left,Right'; $txtLog.ReadOnly = $true; $txtLog.Font = $fontMono; $txtLog.RightToLeft = 'No'
$txtLog.BackColor = [Drawing.Color]::FromArgb(18, 24, 38); $txtLog.ForeColor = [Drawing.Color]::Gainsboro; $txtLog.WordWrap = $true
$btnLogs = New-Ctl Windows.Forms.Button 10 190 170 27 $gLog; $btnLogs.Anchor = 'Bottom,Left'
$btnClear = New-Ctl Windows.Forms.Button 190 190 90 27 $gLog; $btnClear.Anchor = 'Bottom,Left'
$btnCopy = New-Ctl Windows.Forms.Button 290 190 130 27 $gLog; $btnCopy.Anchor = 'Bottom,Left'

$lblFoot = New-Ctl Windows.Forms.Label 15 730 915 20 $form
$lblFoot.Anchor = 'Bottom,Left,Right'; $lblFoot.TextAlign = 'MiddleCenter'; $lblFoot.ForeColor = [Drawing.Color]::Gray

$colGreen = [Drawing.Color]::FromArgb(22, 140, 60)
$colRed   = [Drawing.Color]::FromArgb(200, 40, 40)
$colGray  = [Drawing.Color]::Gray

function Update-Health {
    for ($i = 0; $i -lt 5; $i++) {
        $st = $Script:Health[$i]
        $mark = [string][char]0x25CF   # filled circle
        $lblH[$i].Text = $mark + '  ' + (S ('h' + ($i + 1)))
        if ($null -eq $st) { $lblH[$i].ForeColor = $colGray } elseif ($st) { $lblH[$i].ForeColor = $colGreen } else { $lblH[$i].ForeColor = $colRed }
    }
    $hints = @()
    for ($i = 0; $i -lt 5; $i++) { if ($Script:Health[$i] -eq $false) { $hints += ('{0}. {1}' -f ($i + 1), (S ('fix' + ($i + 1)))) } }
    $txtHint.Text = ($hints -join "`r`n`r`n")
}

function Apply-Lang {
    $he = ($Shared.Lang -eq 'he')
    $form.Text = (S 'app_title') + '  v' + $Cfg.Version
    $lblTitle.Text = S 'app_title'; $lblSub.Text = S 'subtitle'; $btnLang.Text = S 'btn_lang'
    $gSetup.Text = S 'g_setup'; $lAdb.Text = S 'l_adb'; $lApk.Text = S 'l_apk'; $lDev.Text = S 'l_dev'
    $btnBrowse.Text = S 'btn_browse'; $btnDlAdb.Text = S 'btn_dl_adb'; $btnDlApk.Text = S 'btn_dl_apk'; $btnRefresh.Text = S 'btn_refresh'
    $gMode.Text = S 'g_mode'; $rbInstall.Text = S 'm_install'; $rbUpdate.Text = S 'm_update'; $rbRemove.Text = S 'm_remove'; $btnStart.Text = S 'btn_start'
    $gHealth.Text = S 'g_health'; $gLog.Text = S 'g_log'; $btnLogs.Text = S 'btn_logs'; $btnClear.Text = S 'btn_clear'; $btnCopy.Text = S 'btn_copy'
    $btnTDoc.Text = S 'tb_doctor'; $btnTWl.Text = S 'tb_wireless'; $btnTDiag.Text = S 'tb_diag'; $btnTCt.Text = S 'tb_contacts'
    $lblFoot.Text = S 'footer'
    if (-not $Shared.Adb) { $txtAdb.Text = S 'adb_none' }
    if (-not $Script:Busy) { $lblStatus.Text = S 'st_ready' }
    Update-Sha
    if ($he) { $form.RightToLeft = 'Yes'; $form.RightToLeftLayout = $true } else { $form.RightToLeft = 'No'; $form.RightToLeftLayout = $false }
    foreach ($c in @($txtAdb, $txtApk, $lblSha, $cmbDev, $txtLog)) { $c.RightToLeft = 'No' }
    Update-Health
}

function Update-Sha {
    $p = $txtApk.Text.Trim()
    if ($p -and (Test-Path -LiteralPath $p -PathType Leaf)) {
        try { $lblSha.Text = (S 'sha_fmt' (Get-FileHash -Algorithm SHA256 -LiteralPath $p).Hash) } catch { $lblSha.Text = S 'sha_none' }
    } else { $lblSha.Text = S 'sha_none' }
}

function Add-LogLine([string]$text, [string]$level) {
    $c = [Drawing.Color]::Gainsboro
    switch ($level) { 'cmd' { $c = [Drawing.Color]::FromArgb(110, 190, 255) } 'ok' { $c = [Drawing.Color]::FromArgb(110, 220, 130) } 'warn' { $c = [Drawing.Color]::FromArgb(250, 200, 80) } 'err' { $c = [Drawing.Color]::FromArgb(255, 110, 110) } 'out' { $c = [Drawing.Color]::Silver } }
    $txtLog.SelectionStart = $txtLog.TextLength; $txtLog.SelectionLength = 0
    $txtLog.SelectionColor = $c
    $txtLog.AppendText($text + "`r`n")
    $txtLog.SelectionStart = $txtLog.TextLength; $txtLog.ScrollToCaret()
}

function Set-BusyUi([bool]$busy) {
    $Script:Busy = $busy
    foreach ($c in @($btnStart, $btnDlAdb, $btnDlApk, $btnBrowse, $btnRefresh, $cmbDev, $rbInstall, $rbUpdate, $rbRemove, $txtApk, $btnLang, $btnTDoc, $btnTWl, $btnTDiag, $btnTCt)) { $c.Enabled = -not $busy }
    if ($busy) { $bar.Style = 'Marquee'; $bar.MarqueeAnimationSpeed = 30 } else { $bar.Style = 'Continuous'; $bar.Value = 0 }
}

function Start-Op([string]$op, [bool]$quiet = $false, $params = $null) {
    if ($Script:Busy) { return }
    if ($null -ne $params) { $Shared.Params = $params }
    $Shared.Apk = $txtApk.Text.Trim()
    if ($cmbDev.SelectedIndex -ge 0 -and $cmbDev.SelectedIndex -lt $Script:DevSerials.Count) { $Shared.Serial = $Script:DevSerials[$cmbDev.SelectedIndex] } else { $Shared.Serial = $null }
    if (-not $quiet) {
        Set-BusyUi $true
        $lblStatus.Text = S 'st_working'
        if ($op -in @('install', 'update', 'regrant')) { $Script:Health = @($null, $null, $null, $null, $null); Update-Health }
    } else { $Script:Busy = $true }
    $Script:CurrentOp = $op
    $iss = [Management.Automation.Runspaces.InitialSessionState]::CreateDefault()
    foreach ($f in $Script:WorkerFns) {
        $iss.Commands.Add((New-Object Management.Automation.Runspaces.SessionStateFunctionEntry($f.Name, $f.ScriptBlock.ToString())))
    }
    $iss.Variables.Add((New-Object Management.Automation.Runspaces.SessionStateVariableEntry('Shared', $Shared, '')))
    $iss.Variables.Add((New-Object Management.Automation.Runspaces.SessionStateVariableEntry('Cfg', $Cfg, '')))
    $Script:Rs = [runspacefactory]::CreateRunspace($iss)
    $Script:Rs.ApartmentState = 'STA'
    $Script:Rs.Open()
    $Script:Ps = [powershell]::Create()
    $Script:Ps.Runspace = $Script:Rs
    [void]$Script:Ps.AddScript('param($op) $ErrorActionPreference = "Stop"; Invoke-Op $op').AddArgument($op)
    $Script:Handle = $Script:Ps.BeginInvoke()
}

function Finish-Op($ok, [string]$op) {
    try { if ($Script:Ps) { $Script:Ps.Dispose() } } catch { }
    try { if ($Script:Rs) { $Script:Rs.Close(); $Script:Rs.Dispose() } } catch { }
    $Script:Ps = $null; $Script:Rs = $null; $Script:Handle = $null
    $quiet = ($op -in @('init', 'refresh'))
    $Script:Busy = $false
    if (-not $quiet) {
        Set-BusyUi $false
        if ($ok) { $lblStatus.Text = S 'st_done_ok' } else { $lblStatus.Text = S 'st_done_bad' }
        Add-LogLine (Mask-Text (S 'log_saved' $Shared.LogFile)) 'info'
    }
    if ($Script:RetryNow) { $Script:RetryNow = $false; Start-Op $op }
}

function Show-Ask($m) {
    $btn = [Windows.Forms.MessageBoxButtons]$m.buttons
    $ico = [Windows.Forms.MessageBoxIcon]$m.icon
    $opt = [Windows.Forms.MessageBoxOptions]0
    if ($Shared.Lang -eq 'he') { $opt = [Windows.Forms.MessageBoxOptions]'RightAlign, RtlReading' }
    $r = [Windows.Forms.MessageBox]::Show($form, $m.text, $m.title, $btn, $ico, [Windows.Forms.MessageBoxDefaultButton]::Button1, $opt)
    $m.ans.v = [string]$r
    [void]$m.ev.Set()
}

# Risk warning with a checkbox gate: Continue stays disabled until the box is ticked.
function Show-Warn($m) {
    $f = New-Object Windows.Forms.Form
    $f.Text = S 'warn_title'; $f.Font = $fontUi; $f.StartPosition = 'CenterParent'; $f.FormBorderStyle = 'FixedDialog'
    $f.MaximizeBox = $false; $f.MinimizeBox = $false; $f.ShowInTaskbar = $false; $f.ClientSize = New-Object Drawing.Size(560, 100)
    if ($Shared.Lang -eq 'he') { $f.RightToLeft = 'Yes'; $f.RightToLeftLayout = $true }
    $lbl = New-Object Windows.Forms.Label
    $lbl.Location = New-Object Drawing.Point(15, 15); $lbl.MaximumSize = New-Object Drawing.Size(530, 0); $lbl.AutoSize = $true
    if ($m.kind -eq 'full') { $lbl.Text = S 'warn_full' } else { $lbl.Text = S 'warn_short' }
    $f.Controls.Add($lbl)
    $y = $lbl.Bottom + 15
    $chk = New-Object Windows.Forms.CheckBox
    $chk.Location = New-Object Drawing.Point(15, $y); $chk.Size = New-Object Drawing.Size(530, 24); $chk.Text = S 'warn_check'; $chk.Font = $fontBold
    $f.Controls.Add($chk)
    $ok = New-Object Windows.Forms.Button
    $ok.Text = S 'warn_continue'; $ok.Size = New-Object Drawing.Size(110, 30); $ok.Location = New-Object Drawing.Point(15, ($y + 35)); $ok.Enabled = $false
    $ok.DialogResult = 'OK'
    $cn = New-Object Windows.Forms.Button
    $cn.Text = S 'warn_cancel'; $cn.Size = New-Object Drawing.Size(110, 30); $cn.Location = New-Object Drawing.Point(135, ($y + 35)); $cn.DialogResult = 'Cancel'
    $f.Controls.Add($ok); $f.Controls.Add($cn)
    $chk.Add_CheckedChanged({ $ok.Enabled = $chk.Checked }.GetNewClosure())
    $f.AcceptButton = $null; $f.CancelButton = $cn
    $f.ClientSize = New-Object Drawing.Size(560, ($y + 80))
    $r = $f.ShowDialog($form)
    if ($r -eq 'OK' -and $chk.Checked) { $m.ans.v = 'Continue' } else { $m.ans.v = 'Cancel' }
    [void]$m.ev.Set()
}

function Drain-Queue {
    $item = $null
    while ($Shared.Q.TryDequeue([ref]$item)) {
        switch ($item.t) {
            'log'     { Add-LogLine $item.text $item.level }
            'status'  { $lblStatus.Text = $item.text }
            'health'  { $Script:Health[$item.i - 1] = $item.ok; Update-Health }
            'adb'     { if ($item.path) { $txtAdb.Text = $item.path } else { $txtAdb.Text = S 'adb_none' } }
            'apk'     { if ($item.path -and $txtApk.Text -ne $item.path) { $txtApk.Text = $item.path }; Update-Sha }
            'devinfo' { $lblDevInfo.Text = $item.text }
            'devices' {
                $prev = $null
                if ($cmbDev.SelectedIndex -ge 0 -and $cmbDev.SelectedIndex -lt $Script:DevSerials.Count) { $prev = $Script:DevSerials[$cmbDev.SelectedIndex] }
                $cmbDev.Items.Clear(); $Script:DevSerials = @()
                foreach ($d in $item.list) { [void]$cmbDev.Items.Add((S 'dev_fmt' (Mask-Serial $d.Serial) $d.State $d.Model)); $Script:DevSerials += $d.Serial }
                if ($Script:DevSerials.Count -eq 0) { [void]$cmbDev.Items.Add((S 'dev_none')); $cmbDev.SelectedIndex = 0; $lblDevInfo.Text = '' }
                else {
                    $idx = [Array]::IndexOf($Script:DevSerials, $prev); if ($idx -lt 0) { $idx = 0 }
                    $cmbDev.SelectedIndex = $idx
                }
            }
            'ask'     { Show-Ask $item }
            'warnbox' { Show-Warn $item }
            'done'    { $Script:RetryNow = [bool]$item.retry; Finish-Op $item.ok $item.op }
        }
        $item = $null
    }
}

$timer = New-Object Windows.Forms.Timer
$timer.Interval = 250
$Script:PollTicks = 0
$timer.Add_Tick({
    if ($Script:InTick) { return }
    $Script:InTick = $true
    try {
        Drain-Queue
        if (-not $Script:Busy) {
            $Script:PollTicks++
            if ($Script:PollTicks -ge 20) { $Script:PollTicks = 0; Start-Op 'refresh' $true }   # auto-refresh every ~5 s
        }
    } catch { try { Write-Log ('UI: ' + $_.Exception.Message) 'err' -FileOnly } catch { } }
    finally { $Script:InTick = $false }
})

# ---- tool dialogs (modeless; actions run in the same background runspace and log to the main log)
function New-ToolForm([string]$TitleKey, [int]$W, [int]$H) {
    $f = New-Object Windows.Forms.Form
    $f.Text = S $TitleKey; $f.Font = $fontUi; $f.ClientSize = New-Object Drawing.Size($W, $H)
    $f.StartPosition = 'CenterParent'; $f.FormBorderStyle = 'FixedDialog'; $f.MaximizeBox = $false; $f.MinimizeBox = $false; $f.ShowInTaskbar = $false
    if ($Shared.Lang -eq 'he') { $f.RightToLeft = 'Yes'; $f.RightToLeftLayout = $true }
    return $f
}
function Add-ToolLabel($f, [string]$text, [int]$x, [int]$y, [int]$w, [int]$h) {
    $l = New-Ctl Windows.Forms.Label $x $y $w $h $f; $l.Text = $text; return $l
}
function Add-ToolBtn($f, [string]$text, [int]$x, [int]$y, [int]$w, [string]$op) {
    $b = New-Ctl Windows.Forms.Button $x $y $w 30 $f; $b.Text = $text; $b.Tag = $op
    if ($op) { $b.Add_Click({ Start-Op ([string]$this.Tag) }) }
    return $b
}
function Show-Tool([string]$kind) {
    switch ($kind) {
        'doctor' {
            $f = New-ToolForm 'dr_title' 480 240
            [void](Add-ToolLabel $f (S 'dr_info') 15 12 450 50)
            [void](Add-ToolBtn $f (S 'dr_scan') 15 70 450 'acct_scan')
            [void](Add-ToolBtn $f (S 'dr_pause') 15 108 450 'acct_pause')
            [void](Add-ToolBtn $f (S 'dr_restore') 15 146 450 'acct_restore')
            [void](Add-ToolBtn $f (S 'dr_settings') 15 184 450 'acct_settings')
        }
        'wireless' {
            $f = New-ToolForm 'wl_title' 520 350
            [void](Add-ToolLabel $f (S 'wl_help') 15 10 490 130)
            [void](Add-ToolLabel $f (S 'wl_pair_l') 15 150 230 20)
            $Script:WlPair = New-Ctl Windows.Forms.TextBox 250 147 150 24 $f; $Script:WlPair.RightToLeft = 'No'
            [void](Add-ToolLabel $f (S 'wl_code_l') 15 182 230 20)
            $Script:WlCode = New-Ctl Windows.Forms.TextBox 250 179 150 24 $f; $Script:WlCode.RightToLeft = 'No'; $Script:WlCode.MaxLength = 6
            $bp = Add-ToolBtn $f (S 'wl_pair_b') 410 160 95 ''
            $bp.Add_Click({ Start-Op 'adb_pair' $false @{ Pair = $Script:WlPair.Text.Trim(); Code = $Script:WlCode.Text.Trim() } })
            [void](Add-ToolLabel $f (S 'wl_conn_l') 15 222 230 20)
            $Script:WlConn = New-Ctl Windows.Forms.TextBox 250 219 150 24 $f; $Script:WlConn.RightToLeft = 'No'
            $bc = Add-ToolBtn $f (S 'wl_conn_b') 410 216 95 ''
            $bc.Add_Click({ Start-Op 'adb_connect' $false @{ Conn = $Script:WlConn.Text.Trim() } })
            [void](Add-ToolBtn $f (S 'wl_restart_b') 15 280 490 'adb_restart')
        }
        'diag' {
            $f = New-ToolForm 'dg_title' 480 200
            [void](Add-ToolLabel $f (S 'dg_info') 15 12 450 50)
            [void](Add-ToolBtn $f (S 'dg_run') 15 70 450 'diag')
            [void](Add-ToolBtn $f (S 'dg_export') 15 108 450 'diag_export')
            [void](Add-ToolBtn $f (S 'dg_regrant') 15 146 450 'regrant')
        }
        'contacts' {
            $f = New-ToolForm 'ct_title' 520 170
            [void](Add-ToolLabel $f (S 'ct_info') 15 12 490 50)
            [void](Add-ToolLabel $f (S 'ct_folder_l') 15 72 70 20)
            $Script:CtDir = New-Ctl Windows.Forms.TextBox 90 69 310 24 $f; $Script:CtDir.RightToLeft = 'No'; $Script:CtDir.Text = Get-DefaultBackupDir
            $bb = Add-ToolBtn $f (S 'ct_choose') 410 66 95 ''
            $bb.Add_Click({ $d = New-Object Windows.Forms.FolderBrowserDialog; $d.SelectedPath = $Script:CtDir.Text; if ($d.ShowDialog($form) -eq 'OK') { $Script:CtDir.Text = (Join-Path $d.SelectedPath ('Mikud-Backup\' + (Get-Date -Format 'yyyy-MM-dd'))) } })
            $br = Add-ToolBtn $f (S 'ct_run') 15 120 490 ''
            $br.Add_Click({ Start-Op 'contacts' $false @{ BackupDir = $Script:CtDir.Text.Trim() } })
        }
    }
    $f.Show($form)
}
$btnTDoc.Add_Click({ Show-Tool 'doctor' })
$btnTWl.Add_Click({ Show-Tool 'wireless' })
$btnTDiag.Add_Click({ Show-Tool 'diag' })
$btnTCt.Add_Click({ Show-Tool 'contacts' })

$btnLang.Add_Click({ if ($Shared.Lang -eq 'he') { $Shared.Lang = 'en' } else { $Shared.Lang = 'he' }; Apply-Lang })
$btnBrowse.Add_Click({
    $dlg = New-Object Windows.Forms.OpenFileDialog
    $dlg.Filter = 'APK (*.apk)|*.apk|*.*|*.*'; $dlg.Title = S 'l_apk'
    if ($dlg.ShowDialog($form) -eq 'OK') { $txtApk.Text = $dlg.FileName }
})
$txtApk.Add_Leave({ Update-Sha })
$btnRefresh.Add_Click({ Start-Op 'refresh' })
$btnDlAdb.Add_Click({ Start-Op 'dladb' })
$btnDlApk.Add_Click({ Start-Op 'dlapk' })
$btnClear.Add_Click({ $txtLog.Clear() })
$btnCopy.Add_Click({
    try {
        $txt = [IO.File]::ReadAllText($Shared.LogFile, [Text.Encoding]::UTF8)
        [Windows.Forms.Clipboard]::SetText($txt)
        $lblStatus.Text = S 'log_copied'
    } catch { }
})
$btnLogs.Add_Click({ Start-Process explorer.exe $Cfg.LogDir })
$btnStart.Add_Click({
    Update-Sha
    if ($rbInstall.Checked) { Start-Op 'install' } elseif ($rbUpdate.Checked) { Start-Op 'update' } else { Start-Op 'remove' }
})
$form.Add_FormClosing({
    param($s, $e)
    if ($Shared.GateActive) {
        [void][Windows.Forms.MessageBox]::Show($form, (S 'ask_exit_gate'), (S 'app_title'), 'OK', 'Warning')
        $e.Cancel = $true; return
    }
    if ($Script:Busy -and $Script:CurrentOp -notin @('init', 'refresh')) {
        $r = [Windows.Forms.MessageBox]::Show($form, (S 'ask_exit'), (S 'app_title'), 'YesNo', 'Question')
        if ($r -ne 'Yes') { $e.Cancel = $true; return }
    }
    $Shared.Abort = $true
    $timer.Stop()
})
$form.Add_Shown({
    Apply-Lang
    $a = Find-Adb
    if ($a) { $Shared.Adb = $a; $txtAdb.Text = $a }
    $t = Join-Path $Cfg.ScriptDir $Cfg.ApkName
    if (Test-Path -LiteralPath $t) { $txtApk.Text = $t; Update-Sha }
    Write-Log ('Mikud Installer ' + $Cfg.Version) 'info'
    Add-LogLine ('Mikud Installer ' + $Cfg.Version + '  -  ' + (Mask-Text (S 'log_saved' $Shared.LogFile))) 'info'
    $timer.Start()
    Start-Op 'init' $true
})

# Optional self-test hook: NIVUT_GUITEST=<folder> renders both languages to PNG and exits.
if ($env:NIVUT_GUITEST) {
    $form.Show()
    for ($k = 0; $k -lt 10; $k++) { [Windows.Forms.Application]::DoEvents(); Start-Sleep -Milliseconds 100 }
    foreach ($lg in @('he', 'en')) {
        $Shared.Lang = $lg; Apply-Lang
        $Script:Health = @($true, $false, $true, $null, $false); Update-Health
        Add-LogLine '> adb devices -l' 'cmd'; Add-LogLine '  List of devices attached' 'out'; Add-LogLine 'Device Owner activated.' 'ok'
        [Windows.Forms.Application]::DoEvents()
        $bmp = New-Object Drawing.Bitmap($form.Width, $form.Height)
        $form.DrawToBitmap($bmp, (New-Object Drawing.Rectangle(0, 0, $form.Width, $form.Height)))
        $bmp.Save((Join-Path $env:NIVUT_GUITEST ("ui-$lg.png")), [Drawing.Imaging.ImageFormat]::Png); $bmp.Dispose()
    }
    $timer.Stop(); $Shared.Abort = $true
    exit 0
}

try {
    [void]$form.ShowDialog()
} catch {
    try { [IO.File]::AppendAllText($Shared.LogFile, ('FATAL: ' + $_.Exception.ToString()), [Text.Encoding]::UTF8) } catch { }
    [void][Windows.Forms.MessageBox]::Show(('Mikud Installer error. Log: ' + $Shared.LogFile), 'Mikud', 'OK', 'Error')
}
