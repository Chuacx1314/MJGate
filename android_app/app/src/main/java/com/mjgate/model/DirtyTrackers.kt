package com.mjgate.model

data class NetworkFormState(
    val wifiEnabled: Boolean = true,
    val wifiSsid: String = "",
    val wifiPass: String = "",
    val dhcp: Boolean = true,
    val ip: String = "",
    val gw: String = "",
    val mask: String = "",
    val mdns: String = "mjgate.local",
    val apSsid: String = "",
    val apPass: String = "",
    val apAlwaysOn: Boolean = false,
    val apOfflineDelaySec: Int = 60,
    val bleName: String = "",
    val mqttEnabled: Boolean = false,
    val mqttHost: String = "",
    val mqttPort: Int = 1883,
    val mqttUser: String = "",
    val mqttPass: String = "",
    val mqttPrefix: String = "mjgate",
    val remoteUrl: String = "",
    val remoteHeaderName: String = GateDeviceProfile.DEFAULT_REMOTE_HEADER,
    val remoteHeaderValue: String = "",
    val cfAccessClientId: String = "",
    val cfAccessClientSecret: String = ""
)

data class NetworkDirtyDiff(
    val localChanged: Boolean,
    val netDeviceChanged: Boolean,
    val mqttDeviceChanged: Boolean,
    val deviceAttemptedWhileUnsynced: Boolean
) {
    val hasAnyChange: Boolean
        get() = localChanged || netDeviceChanged || mqttDeviceChanged || deviceAttemptedWhileUnsynced
}

object NetworkDirtyChecker {
    fun compute(
        initialProfile: GateDeviceProfile,
        loadedNet: NetConfigModel?,
        loadedMqtt: MqttConfigModel?,
        initialFormSnapshot: NetworkFormState,
        current: NetworkFormState
    ): NetworkDirtyDiff {
        val cleanIp = current.ip.trim()
        val expectedStaticIp = if (!current.dhcp && cleanIp.isNotEmpty()) cleanIp else initialProfile.staticIp.trim()
        val localChanged =
            (expectedStaticIp != initialProfile.staticIp.trim()) ||
                (current.mdns.trim().ifBlank { "mjgate.local" } != initialProfile.mdnsHost.trim().ifBlank { "mjgate.local" }) ||
                (current.apSsid.trim().isNotEmpty() && current.apSsid.trim() != initialProfile.apSsid.trim()) ||
                (current.apPass.length >= 8 && current.apPass != initialProfile.apPass) ||
                (current.remoteUrl.trim() != initialProfile.remoteUrl.trim()) ||
                (current.remoteHeaderName.trim().ifBlank { GateDeviceProfile.DEFAULT_REMOTE_HEADER } !=
                    initialProfile.remoteHeaderName.trim().ifBlank { GateDeviceProfile.DEFAULT_REMOTE_HEADER }) ||
                (current.remoteHeaderValue.trim() != initialProfile.remoteHeaderValue.trim()) ||
                (current.cfAccessClientId.trim() != initialProfile.cfAccessClientId.trim()) ||
                (current.cfAccessClientSecret.trim() != initialProfile.cfAccessClientSecret.trim())

        val netDiffFromSnapshot =
            current.wifiEnabled != initialFormSnapshot.wifiEnabled ||
                current.wifiSsid.trim() != initialFormSnapshot.wifiSsid.trim() ||
                current.wifiPass.isNotEmpty() ||
                current.dhcp != initialFormSnapshot.dhcp ||
                current.ip.trim() != initialFormSnapshot.ip.trim() ||
                current.gw.trim() != initialFormSnapshot.gw.trim() ||
                current.mask.trim() != initialFormSnapshot.mask.trim() ||
                current.mdns.trim() != initialFormSnapshot.mdns.trim() ||
                current.apSsid.trim() != initialFormSnapshot.apSsid.trim() ||
                current.apPass.isNotEmpty() ||
                current.apAlwaysOn != initialFormSnapshot.apAlwaysOn ||
                current.apOfflineDelaySec != initialFormSnapshot.apOfflineDelaySec ||
                current.bleName.trim() != initialFormSnapshot.bleName.trim()

        val mqttDiffFromSnapshot =
            current.mqttEnabled != initialFormSnapshot.mqttEnabled ||
                current.mqttHost.trim() != initialFormSnapshot.mqttHost.trim() ||
                current.mqttPort != initialFormSnapshot.mqttPort ||
                current.mqttUser.trim() != initialFormSnapshot.mqttUser.trim() ||
                current.mqttPass.isNotEmpty() ||
                current.mqttPrefix.trim() != initialFormSnapshot.mqttPrefix.trim()

        if (loadedNet == null || loadedMqtt == null) {
            val unsyncedAttempt =
                (loadedNet == null && netDiffFromSnapshot) ||
                    (loadedMqtt == null && mqttDiffFromSnapshot)
            val netChanged = if (loadedNet != null) computeNetChanged(loadedNet, current) else false
            val mqttChanged = if (loadedMqtt != null) computeMqttChanged(loadedMqtt, current) else false
            return NetworkDirtyDiff(
                localChanged = localChanged,
                netDeviceChanged = netChanged,
                mqttDeviceChanged = mqttChanged,
                deviceAttemptedWhileUnsynced = unsyncedAttempt
            )
        }

        return NetworkDirtyDiff(
            localChanged = localChanged,
            netDeviceChanged = computeNetChanged(loadedNet, current),
            mqttDeviceChanged = computeMqttChanged(loadedMqtt, current),
            deviceAttemptedWhileUnsynced = false
        )
    }

    private fun computeNetChanged(loaded: NetConfigModel, cur: NetworkFormState): Boolean {
        return cur.wifiEnabled != loaded.wifiEnabled ||
            cur.wifiSsid.trim() != loaded.staSsid.trim() ||
            cur.wifiPass.isNotEmpty() ||
            cur.dhcp != (!loaded.useStaticIp) ||
            cur.ip.trim() != loaded.staticIp.trim() ||
            cur.gw.trim() != loaded.staticGw.trim() ||
            cur.mask.trim() != loaded.staticMask.trim() ||
            cur.mdns.trim().ifBlank { "mjgate.local" } != loaded.mdnsHost.trim().ifBlank { "mjgate.local" } ||
            cur.apSsid.trim() != loaded.apSsid.trim() ||
            cur.apPass.isNotEmpty() ||
            cur.apAlwaysOn != loaded.apAlwaysOn ||
            cur.apOfflineDelaySec != loaded.apOfflineDelaySec ||
            cur.bleName.trim() != loaded.bleName.trim()
    }

    private fun computeMqttChanged(loaded: MqttConfigModel, cur: NetworkFormState): Boolean {
        return cur.mqttEnabled != loaded.enabled ||
            cur.mqttHost.trim() != loaded.host.trim() ||
            cur.mqttPort != loaded.port ||
            cur.mqttUser.trim() != loaded.user.trim() ||
            cur.mqttPass.isNotEmpty() ||
            cur.mqttPrefix.trim().ifBlank { "mjgate" } != loaded.topicPrefix.trim().ifBlank { "mjgate" }
    }
}

data class RelayDirtyDiff(
    val ch1Changed: Boolean,
    val ch2Changed: Boolean,
    val linkageChanged: Boolean,
    val iconChanged: Boolean,
    val deviceAttemptedWhileUnsynced: Boolean
) {
    val hasAnyChange: Boolean
        get() = ch1Changed || ch2Changed || linkageChanged || iconChanged || deviceAttemptedWhileUnsynced
}

object RelayDirtyChecker {
    fun compute(
        loadedConfig: RelayAllConfig?,
        loadedIcons: Pair<String, String>,
        loadedStyles: Pair<ButtonCircleStyle, ButtonCircleStyle>,
        initialFormChannels: List<RelayChannelConfig>,
        initialFormLinkage: LinkageConfig,
        currentChannels: List<RelayChannelConfig>,
        currentLinkage: LinkageConfig,
        currentIcons: Pair<String, String>,
        currentStyles: Pair<ButtonCircleStyle, ButtonCircleStyle>
    ): RelayDirtyDiff {
        val iconChanged = (currentIcons != loadedIcons) || (currentStyles != loadedStyles)
        if (loadedConfig == null) {
            val hwTouched = (currentChannels != initialFormChannels) || (currentLinkage != initialFormLinkage)
            return RelayDirtyDiff(
                ch1Changed = false,
                ch2Changed = false,
                linkageChanged = false,
                iconChanged = iconChanged,
                deviceAttemptedWhileUnsynced = hwTouched
            )
        }
        val ch1Changed = currentChannels.getOrNull(0) != loadedConfig.channels.getOrNull(0)
        val ch2Changed = currentChannels.getOrNull(1) != loadedConfig.channels.getOrNull(1)
        val linkageChanged = currentLinkage != loadedConfig.linkage
        return RelayDirtyDiff(
            ch1Changed = ch1Changed,
            ch2Changed = ch2Changed,
            linkageChanged = linkageChanged,
            iconChanged = iconChanged,
            deviceAttemptedWhileUnsynced = false
        )
    }
}
