package com.armplay

import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager

/**
 * The controller's battery as the phone's Bluetooth settings show it. Many controllers don't report it to Android's
 * game-controller side (what ArmPlay read before) but do over Bluetooth; reading it needs the "Nearby devices" permission.
 */
object Bt {
    fun allowed(ctx: Context) = ctx.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    /** the connected controller's battery (0..100), or -1 */
    fun padBattery(ctx: Context): Int {
        if (!allowed(ctx)) return -1
        return try {
            val ad = ctx.getSystemService(BluetoothManager::class.java)?.adapter ?: return -1
            var best = -1
            for (d in ad.bondedDevices ?: emptySet()) {
                val connected = try { d.javaClass.getMethod("isConnected").invoke(d) as Boolean } catch (_: Exception) { false }
                if (!connected) continue
                val cls = d.bluetoothClass
                val gamepad = cls == null || cls.majorDeviceClass == BluetoothClass.Device.Major.PERIPHERAL ||
                    (d.name ?: "").contains(Regex("controller|gamepad|xbox|dualsense|dualshock|8bitdo|gamesir|joy-con|pro controller", RegexOption.IGNORE_CASE))
                if (!gamepad) continue
                val lvl = try { d.javaClass.getMethod("getBatteryLevel").invoke(d) as Int } catch (_: Exception) { -1 }
                if (lvl in 0..100) { best = lvl; break }
            }
            best
        } catch (_: SecurityException) { -1 } catch (_: Exception) { -1 }
    }
}
