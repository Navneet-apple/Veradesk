package dev.veradesk.controlled

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.WindowManager
import dev.veradesk.core.SessionLog
import org.json.JSONArray
import org.json.JSONObject
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class DeviceInfoProvider(
    private val context: Context,
    private val rootManager: RootManager
) {

    fun collect(): JSONObject {
        val data = JSONObject()
        runCatching {
            data.put("manufacturer", Build.MANUFACTURER)
            data.put("brand", Build.BRAND)
            data.put("model", Build.MODEL)
            data.put("device", Build.DEVICE)
            data.put("product", Build.PRODUCT)
            data.put("android", Build.VERSION.RELEASE)
            data.put("sdk", Build.VERSION.SDK_INT)
            data.put("security_patch", Build.VERSION.SECURITY_PATCH)
            if (Build.VERSION.SDK_INT >= 31) data.put("soc", Build.SOC_MODEL)
            data.put("abis", JSONArray(Build.SUPPORTED_ABIS.toList()))
            data.put("cpu_cores", Runtime.getRuntime().availableProcessors())
        }

        runCatching {
            val uptime = SystemClock.elapsedRealtime()
            data.put("uptime", formatDuration(uptime))
        }

        runCatching {
            val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (battery != null) {
                val level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
                val status = battery.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                val temperature = battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0
                val batteryInfo = JSONObject()
                    .put("percent", if (scale > 0) (level * 100 / scale) else level)
                    .put("temperature_c", temperature)
                    .put("status", batteryStatus(status))
                    .put("plugged", battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0))
                data.put("battery", batteryInfo)
            }
        }

        runCatching {
            val activity = context.getSystemService(ActivityManager::class.java)
            val memory = ActivityManager.MemoryInfo()
            activity.getMemoryInfo(memory)
            data.put(
                "memory",
                JSONObject()
                    .put("total", human(memory.totalMem))
                    .put("available", human(memory.availMem))
                    .put("low", memory.lowMemory)
            )
            val services = activity.getRunningServices(40).map { it.service.className }
            data.put("running_services_local", JSONArray(services))
        }

        runCatching {
            val stat = StatFs(Environment.getDataDirectory().path)
            data.put(
                "storage_data",
                JSONObject()
                    .put("total", human(stat.blockCountLong * stat.blockSizeLong))
                    .put("available", human(stat.availableBlocksLong * stat.blockSizeLong))
            )
            val external = Environment.getExternalStorageDirectory()
            if (external != null) {
                val externalStat = StatFs(external.path)
                data.put(
                    "storage_shared",
                    JSONObject()
                        .put("total", human(externalStat.blockCountLong * externalStat.blockSizeLong))
                        .put("available", human(externalStat.availableBlocksLong * externalStat.blockSizeLong))
                )
            }
        }

        runCatching {
            val metrics = DisplayMetrics()
            val windowManager = context.getSystemService(WindowManager::class.java)
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            data.put(
                "display",
                JSONObject()
                    .put("width", metrics.widthPixels)
                    .put("height", metrics.heightPixels)
                    .put("density_dpi", metrics.densityDpi)
                    .put("refresh_hz", windowManager.defaultDisplay.refreshRate)
            )
        }

        runCatching { data.put("network", networkInfo()) }

        if (RootManager.authorized) runCatching {
            val thermal = rootManager.exec(
                "dumpsys thermalservice 2>/dev/null | grep -iE 'temperature|thermal' | head -25",
                6000
            ).output.trim()
            if (thermal.isNotEmpty()) data.put("thermal", thermal)
            val services = rootManager.exec(
                "dumpsys activity services 2>/dev/null | grep -i 'ServiceRecord' | head -40",
                6000
            ).output.trim()
            if (services.isNotEmpty()) data.put("running_services_root", services)
        }

        return data
    }

    fun installedApps(): JSONArray {
        if (RootManager.authorized) {
            val root = rootManager.exec("pm list packages -3", 10_000)
            val packages = root.output.lineSequence()
                .map { it.trim() }
                .filter { it.startsWith("package:") }
                .map { it.removePrefix("package:") }
                .filter { it.isNotBlank() }
                .sorted()
                .toList()
            if (packages.isNotEmpty()) return JSONArray(packages)
        }

        val manager = context.packageManager
        val result = JSONArray()
        @Suppress("DEPRECATION")
        manager.getInstalledApplications(0)
            .map { it.packageName }
            .sorted()
            .forEach { result.put(it) }
        return result
    }

    private fun networkInfo(): JSONObject {
        val info = JSONObject()
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val network = manager.activeNetwork
        val capabilities = manager.getNetworkCapabilities(network)
        if (capabilities != null) {
            val type = when {
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
                else -> "other"
            }
            info.put("type", type)
            info.put("validated", capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
            info.put("down_kbps", capabilities.linkDownstreamBandwidthKbps)
            info.put("up_kbps", capabilities.linkUpstreamBandwidthKbps)
        }
        val addresses = runCatching {
            java.util.Collections.list(NetworkInterface.getNetworkInterfaces())
                .flatMap { java.util.Collections.list(it.inetAddresses) }
                .filterNot { it.isLoopbackAddress }
                .mapNotNull { it.hostAddress }
        }.getOrDefault(emptyList())
        info.put("addresses", JSONArray(addresses))
        return info
    }

    private fun batteryStatus(status: Int): String = when (status) {
        BatteryManager.BATTERY_STATUS_CHARGING -> "charging"
        BatteryManager.BATTERY_STATUS_DISCHARGING -> "discharging"
        BatteryManager.BATTERY_STATUS_FULL -> "full"
        BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "not_charging"
        else -> "unknown"
    }

    private fun human(bytes: Long): String {
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var index = 0
        while (value >= 1024 && index < units.lastIndex) {
            value /= 1024
            index++
        }
        return String.format(Locale.US, "%.1f %s", value, units[index])
    }

    private fun formatDuration(millis: Long): String {
        val seconds = millis / 1000
        val days = seconds / 86400
        val hours = (seconds % 86400) / 3600
        val minutes = (seconds % 3600) / 60
        return "${days}d ${hours}h ${minutes}m"
    }

    @Suppress("unused")
    private fun now(): String = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
}
