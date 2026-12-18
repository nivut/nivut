# Mikud Installer for Windows / מתקין מיקוד ל-Windows

## English

`Mikud-Installer.cmd` is one self-contained file: a tiny batch header that starts Windows PowerShell 5.1, plus the readable PowerShell/WinForms code. No exe, no obfuscation, nothing is downloaded and run. Open it in Notepad to read it.

**Before you start**
1. Put `Mikud-Installer.cmd` and `nivut.apk` in the same folder (or pick the APK with "Browse...", or let the installer download it from GitHub after asking).
2. ADB: the installer uses `adb.exe` next to it, then the one on PATH, then `%LOCALAPPDATA%\Mikud\platform-tools`. If none exists it offers to download Google's official platform-tools (dl.google.com) after asking.
3. On the phone: Settings > About phone > tap "Build number" 7 times; Developer options > turn on "USB debugging"; connect the USB cable; accept the "Allow USB debugging?" prompt.
4. Xiaomi / Redmi / POCO: also turn on "Install via USB" and "USB debugging (Security settings)".

**Modes**
- **Install**: checks the phone (other Device Owner/MDM, extra users such as Dual Messenger / Second Space / Secure Folder, with a data-loss warning before removing anything), installs the APK, sets Device Owner **without deleting your accounts** (Google/Samsung account services are paused for a few seconds and always re-enabled, WhatsApp is never touched), grants permissions, enables the accessibility service (appended to the existing list, never overwritten), opens the app and shows a 5-point final check.
- **Update the app**: `adb install -r` with the new APK (must be signed with the same key), then re-applies permissions and re-checks.
- **Remove protection / uninstall**: protection can only be released inside the app with your PIN (Mikud > PIN > release device). After that the installer can uninstall the app. The installer never bypasses the PIN.

**Errors and logs**: every failure explains why and what to do, with a **Retry** button. Raw adb output goes only to the log. Log files are in `%LOCALAPPDATA%\Mikud\logs` (named by date and time). Use "Open logs folder" or "Copy log" to post it on a forum. E-mail addresses and the phone serial number (all but the last 4 characters) are masked.

If the installer was killed while account services were paused, the next start re-enables them automatically (`%LOCALAPPDATA%\Mikud\recovery.txt`).

Language: Hebrew (default) / English toggle at the top.

Testing without a GUI: set `NIVUT_HEADLESS=1` (and optionally `NIVUT_OP=install|update|remove|refresh`, `NIVUT_ADB`, `NIVUT_APK`, `NIVUT_LANG=en`) before running the file.

&copy; The Mikud Authors

---

## עברית

‏`Mikud-Installer.cmd` הוא קובץ יחיד: כותרת batch קטנה שמפעילה Windows PowerShell 5.1 ואחריה קוד PowerShell/WinForms קריא. אין קובץ exe, אין ערפול, ושום דבר לא יורד ורץ אוטומטית. אפשר לפתוח אותו בפנקס רשימות ולקרוא.

**לפני שמתחילים**
1. שים את `Mikud-Installer.cmd` ו-`nivut.apk` באותה תיקייה (או בחר APK בכפתור "עיון...", או אשר הורדה מ-GitHub כשהמתקין שואל).
2. ‏ADB: המתקין משתמש ב-`adb.exe` שליד הקובץ, אחר כך ב-PATH, ואחר כך ב-`%LOCALAPPDATA%\Mikud\platform-tools`. אם אין, הוא מציע (ושואל קודם) להוריד את platform-tools הרשמי של גוגל.
3. בטלפון: הגדרות > אודות הטלפון > הקש 7 פעמים על "מספר Build"; אפשרויות מפתח > הפעל "ניפוי באגים ב-USB"; חבר כבל USB ואשר "לאפשר ניפוי באגים ב-USB?".
4. ‏Xiaomi / Redmi / POCO: הפעל גם "Install via USB" ו-"USB debugging (Security settings)".

**מצבים**
- **התקנה**: בודק את הטלפון (Device Owner / MDM אחר, משתמשים נוספים כמו Dual Messenger / מרחב שני / תיקייה מאובטחת - עם אזהרת אובדן מידע לפני הסרה), מתקין, מגדיר Device Owner **בלי למחוק חשבונות** (שירותי החשבונות של גוגל/סמסונג מושהים לכמה שניות וחוזרים תמיד; וואטסאפ לא נוגעים בו), מעניק הרשאות, מפעיל נגישות (מוסיף לרשימה הקיימת, לא דורס), פותח את האפליקציה ומציג בדיקה סופית של 5 נקודות.
- **עדכון האפליקציה**: ‏`adb install -r` עם APK חדש (חייב להיות חתום באותו מפתח), ואז הרשאות ובדיקה מחדש.
- **הסרת הגנה / הסרה**: את ההגנה אפשר לשחרר רק מתוך האפליקציה עם ה-PIN (מיקוד > PIN > שחרר מכשיר). אחר כך המתקין יכול להסיר את האפליקציה. המתקין אף פעם לא עוקף את ה-PIN.

**שגיאות ויומן**: כל כשל מסביר למה ומה לעשות, עם כפתור **נסה שוב**. פלט adb הגולמי נכתב ליומן בלבד. קבצי היומן ב-`%LOCALAPPDATA%\Mikud\logs` (שם לפי תאריך ושעה). "פתח תיקיית יומנים" / "העתק יומן" לפרסום בפורום. כתובות מייל ומספר סידורי של הטלפון (חוץ מ-4 התווים האחרונים) מוסתרים.

אם המתקין נסגר בזמן ששירותי חשבונות היו מושהים, בהפעלה הבאה הם יופעלו מחדש אוטומטית.

&copy; The Mikud Authors
