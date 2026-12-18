package org.nivut.app.provisioning

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.Intent
import android.os.Build
import android.os.Bundle

/**
 * QR-code enrollment on a freshly reset device (Android 12+).
 *
 * Since Android 12 the setup wizard requires the DPC to answer `GET_PROVISIONING_MODE`
 * (which kind of enrollment it wants) and `ADMIN_POLICY_COMPLIANCE` (the last step, before the
 * wizard ends). Nivut only supports the fully managed device mode (Device Owner). Later
 * configuration is done by `NivutAdminReceiver.onProfileProvisioningComplete` and the app's
 * first launch.
 *
 * The QR JSON is built by the installer / web page (outside this app); its
 * `PROVISIONING_DEVICE_ADMIN_PACKAGE_DOWNLOAD_LOCATION` must point to
 * https://github.com/nivut/nivut/releases/latest/download/nivut.apk.
 */
class ProvisioningModeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val result = Intent()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            result.putExtra(
                DevicePolicyManager.EXTRA_PROVISIONING_MODE,
                DevicePolicyManager.PROVISIONING_MODE_FULLY_MANAGED_DEVICE
            )
        }
        setResult(RESULT_OK, result)
        finish()
    }
}

/** Last step of QR enrollment: there is nothing to ask the user here. */
class PolicyComplianceActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_OK)
        finish()
    }
}
