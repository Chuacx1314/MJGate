package com.mjgate.transport

import com.mjgate.model.TransportLink
import java.util.concurrent.atomic.AtomicReference

/**
 * Pure-Kotlin single-transmitter arbiter for parallel Wi-Fi/LAN + BLE preparation.
 * Guarantees AT MOST ONE channel may transmit a mutating command frame (relay_trigger),
 * eliminating any risk of double-triggering the gate while allowing instant pre-send
 * preemption to LAN when Wi-Fi finishes connecting during slow BLE handshake.
 */
class PreSendArbiter {
    private val claimed = AtomicReference<TransportLink?>(null)

    fun claim(channel: TransportLink): Boolean = claimed.compareAndSet(null, channel)

    fun winner(): TransportLink? = claimed.get()

    fun isClaimed(): Boolean = claimed.get() != null
}

object TransitionalRacePolicy {
    const val TRANSITIONAL_WIFI_WAIT_MS = 4_500L
    const val WIFI_HANDSHAKE_HEADSTART_MS = 1_200L

    /**
     * Enables the parallel Wi-Fi/LAN + BLE pre-send race ONLY in car AUTO mode when Wi-Fi
     * is turned on but not connected yet, and there is no fast remote path already ready.
     */
    fun shouldUseTransitionalWifiBleRace(
        carMode: Boolean,
        wifiEnabled: Boolean,
        wifiOrEthActive: Boolean,
        hasInternet: Boolean,
        hasRemoteConfig: Boolean
    ): Boolean = carMode &&
        wifiEnabled &&
        !wifiOrEthActive &&
        (!hasInternet || !hasRemoteConfig)
}
