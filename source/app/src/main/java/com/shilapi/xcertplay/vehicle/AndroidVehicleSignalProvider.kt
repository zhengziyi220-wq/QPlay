package com.shilapi.xcertplay.vehicle

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.util.Log
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/**
 * 车辆信号读取：CarPropertyManager 反射（可选依赖）+ GPS 车速弱化填充。
 *
 * 为什么反射：`android.car` 只在 AAOS 车机上存在，普通手机/非 AAOS 车机没有这个类；
 * 编译期依赖会让 APK 在那些设备上类加载失败。反射失败/无服务/权限不足一律静默
 * （只记一次日志），快照对应字段为 null，绝不抛给控制循环、绝不填假值。
 *
 * 读取属性（VehiclePropertyIds，area=0 GLOBAL）：
 * - PERF_VEHICLE_SPEED 291504647 float m/s（权限 android.car.permission.CAR_SPEED）
 * - GEAR_SELECTION 289408000 int，读不到再试 CURRENT_GEAR 289408001
 * - ENV_OUTSIDE_TEMPERATURE 291505923 float °C
 *   （权限 android.car.permission.CAR_EXTERIOR_ENVIRONMENT）
 * 本模块不改 AndroidManifest；协调者若要声明上述权限（特权/签名安装才可能授予）
 * 在整合时加，普通安装读不到属预期，GPS 填充与「不发」兜底。
 *
 * 取数节奏：控制循环约每秒调 [latestSnapshot]，内部节流到 1s 真读一次 CarProperty
 * （binder 调用），GPS 靠 LocationListener 缓存最新定位。
 */
class AndroidVehicleSignalProvider(
    context: Context,
    private val gpsFallbackEnabled: () -> Boolean,
) : Iap2VehicleStatusProvider {

    private val appContext = context.applicationContext
    private val locationManager =
        appContext.getSystemService(LocationManager::class.java)

    private val stateLock = Any()
    private var started = false
    private var gpsSubscribed = false
    @Volatile private var latestLocation: Location? = null
    private var weakenedGpsKmh: Double? = null
    private var lastSnapshot: VehicleSignalSnapshot? = null
    private var lastReadAtMs = 0L

    // CarPropertyManager 反射句柄；null = 还没探或探不到（带重试间隔，不每秒反射）。
    private var carPropertyManager: Any? = null
    private var getFloatProperty: Method? = null
    private var getIntProperty: Method? = null
    private var carProbeFailedAtMs = 0L
    private var carUnavailableLogged = false
    private var gpsUnavailableLogged = false

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            latestLocation = location
        }

        override fun onProviderEnabled(provider: String) = Unit
        override fun onProviderDisabled(provider: String) = Unit
        override fun onStatusChanged(provider: String, status: Int, extras: Bundle?) = Unit
    }

    override fun start(): Boolean = synchronized(stateLock) {
        if (started) return@synchronized true
        started = true
        val carAvailable = probeCarPropertyManager() != null
        val gpsAvailable = startGpsLocked()
        val available = carAvailable || gpsAvailable
        Log.i(
            TAG,
            "vehicle provider start carProperty=$carAvailable gps=$gpsAvailable " +
                "gpsFallback=${gpsFallbackEnabled()}",
        )
        available
    }

    override fun stop() {
        val shouldUnregister = synchronized(stateLock) {
            val wasStarted = started
            started = false
            val wasSubscribed = gpsSubscribed
            gpsSubscribed = false
            wasStarted && wasSubscribed
        }
        if (shouldUnregister) {
            try {
                locationManager?.removeUpdates(locationListener)
            } catch (_: Exception) {
                // 已注销，忽略。
            }
        }
    }

    override fun latestSnapshot(): VehicleSignalSnapshot? = synchronized(stateLock) {
        if (!started) return@synchronized null
        val now = System.currentTimeMillis()
        if (lastSnapshot != null && now - lastReadAtMs < READ_INTERVAL_MS) {
            return@synchronized lastSnapshot
        }
        lastReadAtMs = now
        val manager = probeCarPropertyManager()
        val carSpeed = manager?.let { readFloatProperty(it, PERF_VEHICLE_SPEED) }
        val gearRaw = manager?.let {
            readIntProperty(it, GEAR_SELECTION) ?: readIntProperty(it, CURRENT_GEAR)
        }
        val outsideTemp = manager?.let { readFloatProperty(it, ENV_OUTSIDE_TEMPERATURE) }
        val gpsSample = latestLocation?.let { location ->
            VehicleSignalPolicy.GpsSpeedSample(
                speedMetersPerSecond = if (location.hasSpeed()) {
                    location.speed.toDouble()
                } else {
                    null
                },
                accuracyMeters = if (location.hasAccuracy()) {
                    location.accuracy.toDouble()
                } else {
                    null
                },
                ageMs = now - location.time,
            )
        }
        val (snapshot, weakened) = VehicleSignalPolicy.merge(
            carSpeedMetersPerSecond = carSpeed,
            gearRaw = gearRaw,
            outsideTemperatureRaw = outsideTemp,
            gpsSample = gpsSample,
            gpsFallbackEnabled = gpsFallbackEnabled(),
            previousWeakenedGpsKmh = weakenedGpsKmh,
            timestampMs = now,
        )
        weakenedGpsKmh = weakened
        lastSnapshot = snapshot
        snapshot
    }

    @SuppressLint("MissingPermission")
    private fun startGpsLocked(): Boolean {
        val manager = locationManager ?: return false
        if (!gpsFallbackEnabled()) return false
        var subscribed = 0
        for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            try {
                if (provider !in manager.allProviders) continue
                manager.getLastKnownLocation(provider)?.let { latestLocation = it }
                manager.requestLocationUpdates(
                    provider,
                    GPS_UPDATE_INTERVAL_MS,
                    0f,
                    locationListener,
                    Looper.getMainLooper(),
                )
                subscribed++
            } catch (error: Exception) {
                // 无定位权限/ provider 不存在：静默，GPS 填充自动失效。
                if (!gpsUnavailableLogged) {
                    gpsUnavailableLogged = true
                    Log.i(TAG, "vehicle gps unavailable ($provider): ${error.javaClass.simpleName}")
                }
            }
        }
        gpsSubscribed = subscribed > 0
        return gpsSubscribed
    }

    /**
     * 探测 CarPropertyManager：`android.car.Car.createCar(ctx).getCarManager("property")`。
     * 探不到时 60s 内不重试（避免每秒反射+异常刷日志），之后允许重试（车服务可能晚起）。
     */
    private fun probeCarPropertyManager(): Any? {
        carPropertyManager?.let { return it }
        val now = System.currentTimeMillis()
        if (carProbeFailedAtMs != 0L && now - carProbeFailedAtMs < CAR_PROBE_RETRY_MS) {
            return null
        }
        return try {
            val carClass = Class.forName("android.car.Car")
            val createCar = carClass.getMethod("createCar", Context::class.java)
            val car = createCar.invoke(null, appContext)
                ?: throw IllegalStateException("Car.createCar returned null")
            val getCarManager = carClass.getMethod("getCarManager", String::class.java)
            val manager = getCarManager.invoke(car, CAR_PROPERTY_SERVICE)
                ?: throw IllegalStateException("getCarManager(property) returned null")
            val managerClass = manager.javaClass
            getFloatProperty = managerClass.getMethod(
                "getFloatProperty",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
            getIntProperty = managerClass.getMethod(
                "getIntProperty",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
            carPropertyManager = manager
            Log.i(TAG, "vehicle CarPropertyManager available")
            manager
        } catch (error: Throwable) {
            carProbeFailedAtMs = now
            if (!carUnavailableLogged) {
                carUnavailableLogged = true
                val cause = (error as? InvocationTargetException)?.targetException ?: error
                Log.i(
                    TAG,
                    "vehicle CarPropertyManager unavailable: ${cause.javaClass.simpleName}" +
                        " (expected on non-AAOS / no permission)",
                )
            }
            null
        }
    }

    private fun readFloatProperty(manager: Any, propertyId: Int): Float? = try {
        (getFloatProperty?.invoke(manager, propertyId, AREA_GLOBAL) as? Number)?.toFloat()
    } catch (_: Throwable) {
        // 权限不足/属性不存在/HAL 未就绪：静默当读不到。
        null
    }

    private fun readIntProperty(manager: Any, propertyId: Int): Int? = try {
        (getIntProperty?.invoke(manager, propertyId, AREA_GLOBAL) as? Number)?.toInt()
    } catch (_: Throwable) {
        null
    }

    companion object {
        private const val TAG = "VehicleSignal"
        private const val CAR_PROPERTY_SERVICE = "property"
        private const val AREA_GLOBAL = 0
        private const val PERF_VEHICLE_SPEED = 291504647
        private const val GEAR_SELECTION = 289408000
        private const val CURRENT_GEAR = 289408001
        private const val ENV_OUTSIDE_TEMPERATURE = 291505923
        private const val READ_INTERVAL_MS = 1_000L
        private const val CAR_PROBE_RETRY_MS = 60_000L
        private const val GPS_UPDATE_INTERVAL_MS = 1_000L
    }
}
