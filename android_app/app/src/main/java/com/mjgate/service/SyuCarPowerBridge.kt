package com.mjgate.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.os.Parcel

/**
 * Pure-Kotlin ACC / sleep / wake state machine for ProximityService.
 * - FYT mode (carModeEnabled && com.syu.ms installed):
 *     * Sleeps immediately on ACC OFF (U_ACC_ON=0 / ACCOFF) or ARM sleep (U_ARM_SLEEP_WAKEUP=0 / SLEEP_IN).
 *     * On transition from sleep -> awake, enters a brief readiness wait (<= 4000ms) so hardware
 *       (Wi-Fi / BT / GPS) initializes before resuming active scans.
 *     * If neither ACC nor ARM state is known yet (binder not pushed & sys.sleep blank), falls back to screenOn.
 * - Non-FYT mode (TS10S / phone):
 *     * Uses ACTION_SCREEN_OFF / ACTION_SCREEN_ON directly without holding an artificial wake wait.
 */
class CarPowerStateMachine(
    val isFytMode: Boolean,
    val isTopwayMode: Boolean = false,
    private val readinessFallbackMs: Long = READINESS_FALLBACK_MS
) {
    val isCarHardwarePowerMode: Boolean
        get() = isFytMode || isTopwayMode

    var accOn: Boolean? = null
        private set
    var armAwake: Boolean? = null
        private set
    var screenOn: Boolean = true
        private set
    var isSleeping: Boolean = false
        private set
    var waitingReadiness: Boolean = false
        private set
    var readinessDeadlineMs: Long = 0L
        private set

    fun initializeFromSysSleep(sysSleepValue: String?) {
        if (!isFytMode) return
        when (sysSleepValue?.trim()) {
            "1" -> {
                armAwake = false
                recompute(nowMs = 0L, isInitial = true)
            }
            "0" -> {
                armAwake = true
                recompute(nowMs = 0L, isInitial = true)
            }
        }
    }

    /** Returns true if sleeping state changed. */
    fun onAccChanged(on: Boolean, nowMs: Long): Boolean {
        val prevAcc = accOn
        accOn = on
        // On Topway TS10S, a fresh rising ACC_ON edge clears any stale armAwake=false latch
        // so missing DO_WAKEUP can never keep the head unit stuck in sleep forever.
        if (isTopwayMode && on && prevAcc != true && armAwake == false) {
            armAwake = null
        }
        return recompute(nowMs, isInitial = false)
    }

    fun statusSummary(): String =
        "acc=${accOn ?: "?"},arm=${armAwake ?: "?"},scr=$screenOn,sleep=$isSleeping,wait=$waitingReadiness"

    /** Returns true if sleeping state changed. */
    fun onArmWakeChanged(awake: Boolean, nowMs: Long): Boolean {
        armAwake = awake
        return recompute(nowMs, isInitial = false)
    }

    /** Returns true if sleeping state changed. */
    fun onScreenChanged(on: Boolean, nowMs: Long): Boolean {
        screenOn = on
        return recompute(nowMs, isInitial = false)
    }

    /** Marks Wi-Fi / BT / GPS ready after wake. Returns true if readiness wait just cleared. */
    fun onPeripheralReady(): Boolean {
        if (!waitingReadiness) return false
        waitingReadiness = false
        readinessDeadlineMs = 0L
        return true
    }

    fun shouldScanNow(nowMs: Long): Boolean {
        if (isSleeping) return false
        if (isCarHardwarePowerMode && waitingReadiness) {
            if (nowMs >= readinessDeadlineMs) {
                waitingReadiness = false
                readinessDeadlineMs = 0L
                return true
            }
            return false
        }
        return true
    }

    private fun recompute(nowMs: Long, isInitial: Boolean): Boolean {
        val nextSleep = if (isCarHardwarePowerMode) {
            when {
                accOn == false || armAwake == false -> true
                accOn == true || armAwake == true -> false
                else -> !screenOn
            }
        } else {
            !screenOn
        }

        val prevSleep = isSleeping
        isSleeping = nextSleep
        if (nextSleep) {
            waitingReadiness = false
            readinessDeadlineMs = 0L
        } else if (prevSleep && !isInitial && isCarHardwarePowerMode) {
            waitingReadiness = true
            readinessDeadlineMs = nowMs + readinessFallbackMs
        }
        return prevSleep != nextSleep
    }

    companion object {
        const val READINESS_FALLBACK_MS = 4_000L
    }
}

/**
 * Lightweight raw-Binder bridge to FYT com.syu.ms.toolkit (MODULE_CODE_MAIN = 0).
 * Uses direct IBinder.transact() matching the documented AIDL descriptors in
 * docs/com-syu-ms-analysis-report.md so no external ModuleObject AIDL stub is needed.
 */
class SyuCarPowerBridge(
    private val context: Context,
    private val onAccChanged: (Boolean) -> Unit,
    private val onArmWakeChanged: (Boolean) -> Unit
) {
    private var bound = false
    private var mainModule: IBinder? = null

    private val deathRecipient = IBinder.DeathRecipient {
        mainModule = null
    }

    private val callbackBinder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            when (code) {
                INTERFACE_TRANSACTION -> {
                    reply?.writeString(DESC_CALLBACK)
                    return true
                }
                TX_CALLBACK_UPDATE -> {
                    try {
                        data.enforceInterface(DESC_CALLBACK)
                        val updateCode = data.readInt()
                        val ints = data.createIntArray()
                        data.createFloatArray()
                        data.createStringArray()
                        val firstVal = ints?.firstOrNull()
                        if (firstVal != null) {
                            when (updateCode) {
                                U_ACC_ON -> onAccChanged(firstVal != 0)
                                U_ARM_SLEEP_WAKEUP -> onArmWakeChanged(firstVal != 0)
                            }
                        }
                        reply?.writeNoException()
                    } catch (_: Exception) {
                        reply?.writeNoException()
                    }
                    return true
                }
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (service == null) return
            try {
                val main = queryMainModule(service) ?: return
                mainModule = main
                try {
                    main.linkToDeath(deathRecipient, 0)
                } catch (_: Exception) {
                }
                // update = 1 triggers immediate push of current cached ACC & ARM sleep state
                registerCallback(main, U_ACC_ON)
                registerCallback(main, U_ARM_SLEEP_WAKEUP)
            } catch (_: Exception) {
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            mainModule = null
        }
    }

    fun bind(): Boolean {
        if (bound) return true
        if (!FytKeepAliveController.isSyuMsInstalled(context)) return false
        return try {
            val intent = Intent(ACTION_TOOLKIT).setPackage(FytKeepAliveController.SYU_MS_PACKAGE)
            bound = context.bindService(intent, conn, Context.BIND_AUTO_CREATE)
            bound
        } catch (_: Exception) {
            bound = false
            false
        }
    }

    fun unbind() {
        val main = mainModule
        mainModule = null
        if (main != null) {
            try {
                unregisterCallback(main, U_ACC_ON)
                unregisterCallback(main, U_ARM_SLEEP_WAKEUP)
            } catch (_: Exception) {
            }
            try {
                main.unlinkToDeath(deathRecipient, 0)
            } catch (_: Exception) {
            }
        }
        if (bound) {
            bound = false
            try {
                context.unbindService(conn)
            } catch (_: Exception) {
            }
        }
    }

    private fun queryMainModule(toolkit: IBinder): IBinder? {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DESC_TOOLKIT)
            data.writeInt(MODULE_CODE_MAIN)
            if (!toolkit.transact(TX_GET_REMOTE_MODULE, data, reply, 0)) return null
            reply.readException()
            reply.readStrongBinder()
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun registerCallback(module: IBinder, updateCode: Int) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESC_MODULE)
            data.writeStrongBinder(callbackBinder)
            data.writeInt(updateCode)
            data.writeInt(1) // immediately callback current value
            module.transact(TX_REGISTER, data, reply, 0)
            reply.readException()
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun unregisterCallback(module: IBinder, updateCode: Int) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESC_MODULE)
            data.writeStrongBinder(callbackBinder)
            data.writeInt(updateCode)
            module.transact(TX_UNREGISTER, data, reply, 0)
            reply.readException()
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    companion object {
        const val ACTION_TOOLKIT = "com.syu.ms.toolkit"
        const val ACTION_FYT_ACCON = "com.fyt.boot.ACCON"
        const val ACTION_FYT_ACCOFF = "com.fyt.boot.ACCOFF"
        const val ACTION_GLSX_ACCON = "com.glsx.boot.ACCON"
        const val ACTION_GLSX_ACCOFF = "com.glsx.boot.ACCOFF"
        const val ACTION_SLEEP_IN = "android.intent.action.ACTION_MT_COMMAND_SLEEP_IN"
        const val ACTION_SLEEP_OUT = "android.intent.action.ACTION_MT_COMMAND_SLEEP_OUT"
        const val ACTION_SYU_CMD = "com.syu.ms"
        const val EXTRA_CMD_ACC = "cmd.acc"

        private const val DESC_TOOLKIT = "com.syu.ipc.IRemoteToolkit"
        private const val DESC_MODULE = "com.syu.ipc.IRemoteModule"
        private const val DESC_CALLBACK = "com.syu.ipc.IModuleCallback"

        private const val MODULE_CODE_MAIN = 0
        private const val U_ARM_SLEEP_WAKEUP = 43
        private const val U_ACC_ON = 50

        private const val TX_GET_REMOTE_MODULE = IBinder.FIRST_CALL_TRANSACTION + 0
        private const val TX_REGISTER = IBinder.FIRST_CALL_TRANSACTION + 2
        private const val TX_UNREGISTER = IBinder.FIRST_CALL_TRANSACTION + 3
        private const val TX_CALLBACK_UPDATE = IBinder.FIRST_CALL_TRANSACTION + 0

        fun readSysSleep(): String = try {
            val cls = Class.forName("android.os.SystemProperties")
            val m = cls.getMethod("get", String::class.java, String::class.java)
            (m.invoke(null, "sys.sleep", "") as? String).orEmpty()
        } catch (_: Exception) {
            ""
        }
    }
}
