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

enum class WifiConnectStage {
    DISCONNECTED,
    HANDSHAKING,
    DHCP,
    HAS_IP,
    ACTIVE_LAN
}

object TransitionalRacePolicy {
    const val TRANSITIONAL_WIFI_WAIT_MS = 4_500L
    const val TRANSITIONAL_WIFI_ACTIVE_WAIT_MS = 8_000L
    const val WIFI_HANDSHAKE_HEADSTART_MS = 1_200L

    fun waitTimeoutForStage(stage: WifiConnectStage): Long = when (stage) {
        WifiConnectStage.HANDSHAKING, WifiConnectStage.DHCP -> TRANSITIONAL_WIFI_ACTIVE_WAIT_MS
        WifiConnectStage.HAS_IP, WifiConnectStage.ACTIVE_LAN -> 0L
        WifiConnectStage.DISCONNECTED -> TRANSITIONAL_WIFI_WAIT_MS
    }

    fun isActivelyConnecting(stage: WifiConnectStage): Boolean =
        stage == WifiConnectStage.HANDSHAKING || stage == WifiConnectStage.DHCP

    fun isReadyForLanProbe(stage: WifiConnectStage): Boolean =
        stage == WifiConnectStage.HAS_IP || stage == WifiConnectStage.ACTIVE_LAN

    fun stageLabel(stage: WifiConnectStage): String = when (stage) {
        WifiConnectStage.DISCONNECTED -> "Wi-Fi 连接中"
        WifiConnectStage.HANDSHAKING -> "Wi-Fi 握手中"
        WifiConnectStage.DHCP -> "DHCP 获取 IP 中"
        WifiConnectStage.HAS_IP -> "已获 IP，正在连接局域网..."
        WifiConnectStage.ACTIVE_LAN -> "Wi-Fi 已连，改走局域网..."
    }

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
