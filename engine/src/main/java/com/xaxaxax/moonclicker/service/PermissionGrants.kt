package com.xaxaxax.moonclicker.service

import android.Manifest
import android.app.AppOpsManager
import android.app.AppOpsManager.permissionToOp
import android.app.AppOpsManagerHidden
import android.app.AppOpsManagerHidden.strOpToOp
import android.content.pm.PackageManager
import android.content.pm.PackageManagerHidden
import android.os.UserHandle
import timber.log.Timber

/**
 * 纯 JVM 可测的权限授予输入校验工具：拦截空白、控制字符及非法包名/权限名。
 */
object PermissionGrantValidator {
    private val PERMISSION_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")

    fun isValidPackageName(packageName: String?): Boolean =
        ActivityLaunchValidator.isValidPackageName(packageName)

    fun isValidPermissionName(permissionName: String?): Boolean =
        !permissionName.isNullOrEmpty() &&
            permissionName.length <= 256 &&
            PERMISSION_REGEX.matches(permissionName)
}

/** 對外 AIDL 的權限授予：把 runtime permission 或 overlay 權限發給另一個已安裝的 app。 */
internal class PermissionGrants(
    private val packageManager: PackageManager,
    private val packageManagerHidden: PackageManagerHidden,
    private val appOpsManagerHidden: AppOpsManagerHidden,
) {
    fun grantRuntimePermission(packageName: String, permissionName: String): Boolean {
        if (!PermissionGrantValidator.isValidPackageName(packageName) ||
            !PermissionGrantValidator.isValidPermissionName(permissionName)
        ) {
            Timber.w(
                "grantRuntimePermission: rejected invalid args pkg='%s' perm='%s'",
                packageName,
                permissionName,
            )
            return false
        }
        return try {
            val uid = packageManager.getPackageUid(packageName, 0)
            packageManagerHidden
                .grantRuntimePermission(
                    packageName,
                    permissionName,
                    UserHandle.getUserHandleForUid(uid)
                )
            true
        } catch (t: Throwable) {
            Timber.w(
                t,
                "Unable to grant runtime permission $permissionName permission to package '$packageName'."
            )
            false
        }
    }

    fun setOverlayAllowed(packageName: String): Boolean {
        if (!PermissionGrantValidator.isValidPackageName(packageName)) {
            Timber.w("setOverlayAllowed: rejected invalid packageName='%s'", packageName)
            return false
        }
        return try {
            val opStr = permissionToOp(Manifest.permission.SYSTEM_ALERT_WINDOW)
            if (opStr.isNullOrBlank()) {
                Timber.w("setOverlayAllowed: permissionToOp returned null for SYSTEM_ALERT_WINDOW")
                return false
            }
            val uid = packageManager.getPackageUid(packageName, 0)
            appOpsManagerHidden.setMode(
                strOpToOp(opStr),
                uid, packageName, AppOpsManager.MODE_ALLOWED
            )
            true
        } catch (t: Throwable) {
            Timber.w(
                t,
                "Unable to grant the android.permission.SYSTEM_ALERT_WINDOW permission to package '$packageName'."
            )
            false
        }
    }
}
