package com.mjgate.model

import androidx.annotation.DrawableRes
import com.mjgate.R

data class GateIconItem(
    val id: String,
    val label: String,
    @DrawableRes val resId: Int
)

/**
 * Circle background style for CH1/CH2 gate buttons across Home, Car Dashboard,
 * Camera Fullscreen, System Floating Ball, and 4x1 Widget.
 * Both CH1 and CH2 default to WHITE ("W").
 */
enum class ButtonCircleStyle(val wireCode: String, val label: String) {
    WHITE("W", "白底黑图标"),
    DARK("D", "深灰底白图标");

    companion object {
        fun parse(raw: String?): ButtonCircleStyle = when (raw?.trim()?.uppercase()) {
            "D", "DARK", "TONAL" -> DARK
            else -> WHITE
        }
    }
}

/**
 * Built-in 12-icon monochrome vector library matching MJGate Calm Monochrome (4x3 grid).
 * Short stable IDs are serialized into ShareToken (MJG1:) and local device profiles.
 */
object GateIconCatalog {
    const val DEFAULT_CH1_ICON = "gate_double"
    const val DEFAULT_CH2_ICON = "gate_single"

    val items: List<GateIconItem> = listOf(
        GateIconItem("gate_double", "双开门", R.drawable.ic_gate_double),
        GateIconItem("gate_single", "单扇门", R.drawable.ic_gate_single),
        GateIconItem("gate_iron", "铁门", R.drawable.ic_gate_iron),
        GateIconItem("gate_courtyard", "庭院大门", R.drawable.ic_gate_courtyard),
        GateIconItem("garage", "车库门", R.drawable.ic_garage),
        GateIconItem("barrier", "道闸", R.drawable.ic_barrier),
        GateIconItem("lock", "门锁", R.drawable.ic_lock),
        GateIconItem("light", "庭院灯", R.drawable.ic_light),
        GateIconItem("power", "电源", R.drawable.ic_power),
        GateIconItem("car", "车辆", R.drawable.ic_car),
        GateIconItem("stop", "停止", R.drawable.ic_stop),
        GateIconItem("bell", "铃铛", R.drawable.ic_bell)
    )

    private val byId = items.associateBy { it.id }

    fun normalize(iconId: String?, defaultChannel: Int = 1): String {
        val clean = iconId?.trim()?.lowercase()
        if (!clean.isNullOrEmpty() && byId.containsKey(clean)) return clean
        return if (defaultChannel == 2) DEFAULT_CH2_ICON else DEFAULT_CH1_ICON
    }

    @DrawableRes
    fun resolveResId(iconId: String?, defaultChannel: Int = 1): Int {
        val normalized = normalize(iconId, defaultChannel)
        return byId[normalized]?.resId
            ?: if (defaultChannel == 2) R.drawable.ic_gate_single else R.drawable.ic_gate_double
    }

    fun labelOf(iconId: String?, defaultChannel: Int = 1): String {
        val normalized = normalize(iconId, defaultChannel)
        return byId[normalized]?.label ?: if (defaultChannel == 2) "单扇门" else "双开门"
    }
}
