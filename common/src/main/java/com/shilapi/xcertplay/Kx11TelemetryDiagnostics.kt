package com.shilapi.xcertplay

import android.content.Context
import android.os.SystemClock
import java.io.File
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 3-step VHAL & ISensor diagnostic probe for KX11_A2 (Document Section 3.2):
 * 1. Subscribes to `ENGINE_RPM (0x11600305)` at `SENSOR_RATE_NORMAL (1 Hz)` for 5s and records
 *    live callbacks alongside `GEAR_SELECTION (0x11400400)` / `CURRENT_GEAR (0x11400401)`.
 * 2. Enumerates `CarPropertyManager.getPropertyList()` and lists all `VENDOR` (`0x21xxxxxx`)
 *    numeric properties.
 * 3. Reflects all `SENSOR_TYPE_*` constants from `ecarx.adaptapi.car.sensor.ISensor` in the app's
 *    ClassLoader to verify whether any RPM-related AdaptAPI sensor exists.
 */
internal object Kx11TelemetryDiagnostics {
    private const val VENDOR_GROUP_MASK = 0x20000000
    private val running = AtomicBoolean(false)
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "diplay-kx11-telemetry-diag").apply { isDaemon = true }
    }

    fun runFullProbe(context: Context, onReport: (String) -> Unit) {
        if (!running.compareAndSet(false, true)) {
            runCatching { onReport("[Telemetry] SKIP: 车况自检正在运行中，请等待 5 秒结果返回。") }
            return
        }
        val app = context.applicationContext
        worker.execute {
            try {
                val out = StringBuilder()
                out.appendLine("=== KX11_A2 档位与转速全量自检 ===")
                probeCarPropertyManager(app, out)
                probeISensorConstants(out)
                val text = out.toString().trim()
                runCatching {
                    File(app.filesDir, "kx11_telemetry_probe.log").writeText(text + "\n")
                }
                runCatching { onReport(text) }
            } finally {
                running.set(false)
            }
        }
    }

    private fun probeCarPropertyManager(app: Context, out: StringBuilder) {
        val car = runCatching {
            Class.forName("android.car.Car").getMethod("createCar", Context::class.java).invoke(null, app)
        }.getOrNull()
        if (car == null) {
            out.appendLine("[1-2] android.car.Car 不可用")
            return
        }
        try {
            val manager = car.javaClass.getMethod("getCarManager", String::class.java).invoke(car, "property")
            if (manager == null) {
                out.appendLine("[1-2] CarPropertyManager 不可用")
                return
            }

            // Step 1A: Read current gear selection & current gear synchronously
            val getInt = runCatching {
                manager.javaClass.getMethod("getIntProperty", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            }.getOrNull()
            if (getInt != null) {
                val sel = runCatching { getInt.invoke(manager, Kx11TelemetryMath.PROP_GEAR_SELECTION, 0) as? Int }.getOrNull()
                val cur = runCatching { getInt.invoke(manager, Kx11TelemetryMath.PROP_CURRENT_GEAR, 0) as? Int }.getOrNull()
                out.appendLine("[1] 实时档位: GEAR_SELECTION=${sel ?: "err"}(${sel?.let(Kx11TelemetryMath::mapVehicleGearCode) ?: "--"}) " +
                    "CURRENT_GEAR=${cur ?: "err"}(${cur?.let(Kx11TelemetryMath::mapVehicleGearCode) ?: "--"})")
            }

            // Step 1B: Subscribe to ENGINE_RPM (0x11600305) for 5 seconds with cached accessors
            val rpmEvents = CopyOnWriteArrayList<String>()
            val cbCls = runCatching {
                Class.forName("android.car.hardware.property.CarPropertyManager\$CarPropertyEventCallback")
            }.getOrNull()
            val propValCls = runCatching {
                Class.forName("android.car.hardware.CarPropertyValue")
            }.getOrNull()
            val cachedGetValue: Method? = propValCls?.let { runCatching { it.getMethod("getValue") }.getOrNull() }
            val cachedGetTimestamp: Method? = propValCls?.let { runCatching { it.getMethod("getTimestamp") }.getOrNull() }

            if (cbCls != null) {
                val proxy = Proxy.newProxyInstance(cbCls.classLoader, arrayOf(cbCls)) { p, m, args ->
                    when (m.name) {
                        "hashCode" -> System.identityHashCode(p)
                        "equals" -> p === args?.getOrNull(0)
                        "toString" -> "Kx11RpmDiagCb"
                        "onChangeEvent" -> {
                            val ev = args?.getOrNull(0)
                            if (ev != null) {
                                val v = runCatching { (cachedGetValue ?: ev.javaClass.getMethod("getValue")).invoke(ev) }.getOrNull()
                                val ts = runCatching { (cachedGetTimestamp ?: ev.javaClass.getMethod("getTimestamp")).invoke(ev) as? Long }.getOrNull()
                                val ageMs = ts?.let { (SystemClock.elapsedRealtimeNanos() - it) / 1_000_000L }
                                rpmEvents.add("val=$v ageMs=${ageMs ?: -1}")
                            }
                            null
                        }
                        "onErrorEvent" -> {
                            rpmEvents.add("ERR_EVENT prop=${args?.getOrNull(0)} zone=${args?.getOrNull(1)}")
                            null
                        }
                        else -> null
                    }
                }
                var regReturned: Boolean? = null
                var regErr: String? = null
                runCatching {
                    val res = manager.javaClass.getMethod(
                        "registerCallback",
                        cbCls,
                        Int::class.javaPrimitiveType,
                        Float::class.javaPrimitiveType,
                    ).invoke(manager, proxy, Kx11TelemetryMath.PROP_ENGINE_RPM, 1f)
                    regReturned = (res as? Boolean) ?: true
                }.onFailure { err ->
                    val root = err.cause ?: err
                    regErr = "${root.javaClass.simpleName}:${root.message}"
                }
                val regOk = regReturned == true && regErr == null
                if (regOk) {
                    runCatching { Thread.sleep(5_000L) }
                    runCatching {
                        manager.javaClass.getMethod("unregisterCallback", cbCls).invoke(manager, proxy)
                    }
                }
                val errSuffix = regErr?.let { " err=$it" } ?: ""
                out.appendLine("[1] ENGINE_RPM(0x11600305) 5秒订阅: regOk=$regOk(ret=$regReturned$errSuffix) " +
                    "收到回调=${rpmEvents.size}条 " +
                    if (rpmEvents.isNotEmpty()) rpmEvents.take(5).joinToString("; ") else "(无推送)")
            }

            // Step 2: Enumerate VENDOR properties from getPropertyList()
            val list = runCatching {
                manager.javaClass.getMethod("getPropertyList").invoke(manager) as? List<*>
            }.getOrNull().orEmpty()
            val cfgCls = list.firstOrNull { it != null }?.javaClass
            val cfgGetId = cfgCls?.let { runCatching { it.getMethod("getPropertyId") }.getOrNull() }
            val cfgGetType = cfgCls?.let { runCatching { it.getMethod("getPropertyType") }.getOrNull() }
            val vendorIds = mutableListOf<String>()
            for (cfg in list) {
                if (cfg == null) continue
                val pid = runCatching { (cfgGetId ?: cfg.javaClass.getMethod("getPropertyId")).invoke(cfg) as? Int }.getOrNull() ?: continue
                if ((pid and 0xf0000000.toInt()) == VENDOR_GROUP_MASK) {
                    val typeName = runCatching {
                        ((cfgGetType ?: cfg.javaClass.getMethod("getPropertyType")).invoke(cfg) as? Class<*>)?.simpleName
                    }.getOrNull() ?: "?"
                    vendorIds.add("0x${Integer.toHexString(pid)}($typeName)")
                }
            }
            val shown = vendorIds.take(40).joinToString(", ")
            val more = if (vendorIds.size > 40) " ... (仅展示前 40 项，共 ${vendorIds.size} 项)" else ""
            out.appendLine("[2] VHAL 总属性数=${list.size}, VENDOR厂商组(${vendorIds.size}): " +
                if (vendorIds.isEmpty()) "(无)" else "$shown$more")
        } finally {
            runCatching { car.javaClass.getMethod("disconnect").invoke(car) }
        }
    }

    private fun probeISensorConstants(out: StringBuilder) {
        val cls = runCatching { Class.forName("ecarx.adaptapi.car.sensor.ISensor") }.getOrNull()
            ?: runCatching { Class.forName("com.ecarx.xui.adaptapi.car.sensor.ISensor") }.getOrNull()
        if (cls == null) {
            out.appendLine("[3] AdaptAPI ISensor 未加载到当前进程 ClassLoader")
            return
        }
        val matches = mutableListOf<String>()
        var total = 0
        for (field in cls.fields) {
            val mods = field.modifiers
            if (!Modifier.isStatic(mods) || !Modifier.isFinal(mods) || field.type != Int::class.javaPrimitiveType) continue
            if (!field.name.startsWith("SENSOR_TYPE_")) continue
            total++
            val value = runCatching { field.getInt(null) }.getOrNull() ?: continue
            if (field.name.contains("RPM", ignoreCase = true) ||
                field.name.contains("ENGINE", ignoreCase = true) ||
                field.name.contains("GEAR", ignoreCase = true) ||
                field.name.contains("SPEED", ignoreCase = true)
            ) {
                matches.add("${field.name}=0x${Integer.toHexString(value)}($value)")
            }
        }
        out.appendLine("[3] ISensor 常量总数=$total, 动力/转速相关(${matches.size}): " +
            if (matches.isEmpty()) "(无)" else matches.joinToString(", "))
    }
}
