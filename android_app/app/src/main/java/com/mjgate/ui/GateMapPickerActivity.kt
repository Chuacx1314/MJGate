package com.mjgate.ui

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.View
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mjgate.BuildConfig
import com.mjgate.MJGateApp
import com.mjgate.R
import com.mjgate.databinding.ActivityGateMapPickerBinding
import com.mjgate.model.GateDeviceProfile
import com.mjgate.model.GeofenceUiMath
import com.mjgate.transport.GeoMath
import com.mjgate.util.FeedbackKind
import com.mjgate.util.UiHelpers
import kotlinx.coroutines.launch
import org.osmdroid.config.Configuration
import org.osmdroid.events.MapEventsReceiver
import org.osmdroid.tileprovider.tilesource.OnlineTileSourceBase
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.util.MapTileIndex
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.overlay.MapEventsOverlay
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polygon
import java.io.File

class GateMapPickerActivity : AppCompatActivity() {
    private lateinit var binding: ActivityGateMapPickerBinding
    private val app by lazy { application as MJGateApp }

    private var initialLat: Double? = null
    private var initialLng: Double? = null
    private var initialRadiusM: Int = GateDeviceProfile.DEFAULT_GEOFENCE_RADIUS_M

    private var selectedLat: Double? = null
    private var selectedLng: Double? = null
    private var selectedRadiusM: Int = GateDeviceProfile.DEFAULT_GEOFENCE_RADIUS_M

    private var cachedPhoneLatLng: Pair<Double, Double>? = null
    private var activeLayer = MapLayer.DARK

    private var geofenceCircle: Polygon? = null
    private var centerMarker: Marker? = null
    private var phoneMarker: Marker? = null

    private enum class MapLayer { DARK, SAT, STREET }

    private val darkMapFilter: ColorMatrixColorFilter by lazy {
        val sat = ColorMatrix().apply { setSaturation(0.18f) }
        val invert = ColorMatrix(
            floatArrayOf(
                -0.88f, 0f, 0f, 0f, 240f,
                0f, -0.88f, 0f, 0f, 241f,
                0f, 0f, -0.88f, 0f, 243f,
                0f, 0f, 0f, 1f, 0f
            )
        )
        sat.postConcat(invert)
        ColorMatrixColorFilter(sat)
    }

    // Esri World Imagery uses {z}/{y}/{x} ordering (row before col)
    private val satTileSource = object : OnlineTileSourceBase(
        "EsriWorldImagery",
        2, 19, 256, "",
        arrayOf("https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/")
    ) {
        override fun getTileURLString(pMapTileIndex: Long): String {
            return "$baseUrl${MapTileIndex.getZoom(pMapTileIndex)}/${MapTileIndex.getY(pMapTileIndex)}/${MapTileIndex.getX(pMapTileIndex)}"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Configure osmdroid cache strictly in app-private cacheDir BEFORE MapView inflation
        val cfg = Configuration.getInstance()
        cfg.userAgentValue = "MJGate/${BuildConfig.VERSION_NAME} (Android)"
        val baseDir = File(cacheDir, "osmdroid")
        val tileDir = File(baseDir, "tiles")
        baseDir.mkdirs()
        tileDir.mkdirs()
        File(tileDir, "CartoDarkMatter").deleteRecursively()
        cfg.osmdroidBasePath = baseDir
        cfg.osmdroidTileCache = tileDir

        super.onCreate(savedInstanceState)
        binding = ActivityGateMapPickerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiHelpers.applySystemBarInsets(this, binding.root)

        val dev = app.repo.getActiveDevice()
        if (dev == null) {
            finish()
            return
        }

        initialLat = if (dev.hasGateLocation()) dev.gateLat else null
        initialLng = if (dev.hasGateLocation()) dev.gateLng else null
        initialRadiusM = GateDeviceProfile.clampGeofenceRadius(dev.geofenceRadiusM)

        selectedLat = initialLat
        selectedLng = initialLng
        selectedRadiusM = initialRadiusM
        cachedPhoneLatLng = app.router.geo.getCachedLatLng()

        setupMap()
        setupControls(dev)
        renderLayerButtons()
        renderRadiusUi()
        renderSelectionStatus()
        redrawOverlays()
        moveToInitialViewport()
    }

    private fun setupMap() {
        val map = binding.mapView
        map.setTileSource(TileSourceFactory.MAPNIK)
        map.overlayManager.tilesOverlay.loadingBackgroundColor = ContextCompat.getColor(this, R.color.mj_canvas)
        map.overlayManager.tilesOverlay.loadingLineColor = ContextCompat.getColor(this, R.color.mj_tonal)
        map.overlayManager.tilesOverlay.setColorFilter(darkMapFilter)
        map.setMultiTouchControls(true)
        map.zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
        map.minZoomLevel = 3.0
        map.maxZoomLevel = 19.5
        map.isTilesScaledToDpi = true

        val tapOverlay = MapEventsOverlay(object : MapEventsReceiver {
            override fun singleTapConfirmedHelper(p: GeoPoint): Boolean {
                selectedLat = GeoMath.roundCoord5(p.latitude)
                selectedLng = GeoMath.roundCoord5(p.longitude)
                UiHelpers.hapticTap(map)
                redrawOverlays()
                renderSelectionStatus()
                return true
            }

            override fun longPressHelper(p: GeoPoint): Boolean = false
        })
        // Add tap handler at bottom; overlays above return false so taps inside circle still relocate pin
        map.overlays.add(0, tapOverlay)
    }

    private fun setupControls(dev: GateDeviceProfile) {
        binding.btnBack.setOnClickListener { handleBack() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = handleBack()
        })

        binding.btnGeoHelp.setOnClickListener {
            UiHelpers.hapticTap(it)
            MaterialAlertDialogBuilder(this)
                .setTitle("GPS 围栏说明")
                .setMessage(
                    "轻触地图任意位置即可放置门控中心并实时预览电子围栏圈，也可点右下角定位按钮一键选取手机当前位置。\n\n" +
                        "当手机扣除定位误差后距离超过围栏半径时，自动模式将 0ms 跳过 BLE、SoftAP 与非 VPN 局域网，直接走远程加密通道。推荐半径 300m。"
                )
                .setPositiveButton("知道了", null)
                .show()
        }

        binding.btnSaveGeo.setOnClickListener {
            val latest = app.repo.getActiveDevice() ?: dev
            app.repo.updateGateLocation(latest.id, selectedLat, selectedLng, selectedRadiusM)
            app.router.invalidateProbes(latest.id)
            UiHelpers.hapticConfirm(it)
            val msg = if (selectedLat != null && selectedLng != null) {
                "已保存门控围栏（半径 ${selectedRadiusM}m）"
            } else {
                "已清除门控位置"
            }
            setResult(RESULT_OK)
            UiHelpers.showFeedback(this, msg, FeedbackKind.SUCCESS)
            finish()
        }

        binding.btnClearGeo.setOnClickListener {
            UiHelpers.hapticTap(it)
            selectedLat = null
            selectedLng = null
            redrawOverlays()
            renderSelectionStatus()
            UiHelpers.showFeedback(this, "已清除选点，点击右上角保存生效", FeedbackKind.INFO)
        }

        binding.btnLayerDark.setOnClickListener { switchLayer(MapLayer.DARK) }
        binding.btnLayerSat.setOnClickListener { switchLayer(MapLayer.SAT) }
        binding.btnLayerStreet.setOnClickListener { switchLayer(MapLayer.STREET) }

        binding.btnMyLocation.setOnClickListener { locateAndSelectCurrent() }

        binding.seekRadius.max = GeofenceUiMath.SLIDER_MAX
        binding.seekRadius.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                selectedRadiusM = GeofenceUiMath.progressToMeters(progress)
                renderRadiusUi(syncSeekBar = false)
                redrawOverlays()
                renderSelectionStatus()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                UiHelpers.hapticTap(binding.seekRadius)
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.tvRadiusValue.setOnClickListener {
            UiHelpers.hapticTap(it)
            UiHelpers.showTextInputDialog(
                this,
                "输入围栏半径 (100~5000m)",
                selectedRadiusM.toString(),
                numericOnly = true
            ) { s ->
                val v = s.toIntOrNull()
                if (v != null && v in GateDeviceProfile.MIN_GEOFENCE_RADIUS_M..GateDeviceProfile.MAX_GEOFENCE_RADIUS_M) {
                    applyRadius(v, animateZoom = true)
                    UiHelpers.hapticConfirm(binding.tvRadiusValue)
                } else {
                    UiHelpers.hapticReject(binding.tvRadiusValue)
                    UiHelpers.showFeedback(this, "请输入 100~5000 之间的整数米数", FeedbackKind.WARN)
                }
            }
        }

        presetButtons().forEach { (meters, btn) ->
            btn.setOnClickListener {
                UiHelpers.hapticTap(it)
                applyRadius(meters, animateZoom = true)
            }
        }
    }

    private fun presetButtons(): List<Pair<Int, TextView>> = listOf(
        150 to binding.preset150,
        300 to binding.preset300,
        500 to binding.preset500,
        1000 to binding.preset1000
    )

    private fun switchLayer(layer: MapLayer) {
        if (activeLayer == layer) return
        activeLayer = layer
        UiHelpers.hapticTap(binding.mapView)
        when (layer) {
            MapLayer.DARK -> {
                binding.mapView.setTileSource(TileSourceFactory.MAPNIK)
                binding.mapView.overlayManager.tilesOverlay.setColorFilter(darkMapFilter)
            }
            MapLayer.SAT -> {
                binding.mapView.setTileSource(satTileSource)
                binding.mapView.overlayManager.tilesOverlay.setColorFilter(null)
            }
            MapLayer.STREET -> {
                binding.mapView.setTileSource(TileSourceFactory.MAPNIK)
                binding.mapView.overlayManager.tilesOverlay.setColorFilter(null)
            }
        }
        binding.mapView.invalidate()
        renderLayerButtons()
    }

    private fun renderLayerButtons() {
        val entries = listOf(
            MapLayer.DARK to binding.btnLayerDark,
            MapLayer.SAT to binding.btnLayerSat,
            MapLayer.STREET to binding.btnLayerStreet
        )
        val onWhite = ContextCompat.getColor(this, R.color.mj_on_white)
        val muted = ContextCompat.getColor(this, R.color.mj_text_secondary)
        entries.forEach { (layer, tv) ->
            val active = layer == activeLayer
            tv.setBackgroundResource(if (active) R.drawable.bg_pill_white else R.drawable.bg_pill_tonal)
            tv.setTextColor(if (active) onWhite else muted)
        }
    }

    private fun applyRadius(meters: Int, animateZoom: Boolean) {
        selectedRadiusM = GateDeviceProfile.clampGeofenceRadius(meters)
        renderRadiusUi(syncSeekBar = true)
        redrawOverlays()
        renderSelectionStatus()
        if (animateZoom) {
            val lat = selectedLat
            val lng = selectedLng
            if (lat != null && lng != null) {
                binding.mapView.controller.animateTo(
                    GeoPoint(lat, lng),
                    GeofenceUiMath.recommendedZoomForRadius(selectedRadiusM),
                    320L
                )
            }
        }
    }

    private fun renderRadiusUi(syncSeekBar: Boolean = true) {
        binding.tvRadiusValue.text = "$selectedRadiusM m"
        if (syncSeekBar) {
            binding.seekRadius.progress = GeofenceUiMath.metersToProgress(selectedRadiusM)
        }
        val onWhite = ContextCompat.getColor(this, R.color.mj_on_white)
        val muted = ContextCompat.getColor(this, R.color.mj_text_secondary)
        presetButtons().forEach { (meters, tv) ->
            val active = meters == selectedRadiusM
            tv.setBackgroundResource(if (active) R.drawable.bg_pill_white else R.drawable.bg_pill_tonal)
            tv.setTextColor(if (active) onWhite else muted)
        }
    }

    private fun renderSelectionStatus() {
        val lat = selectedLat
        val lng = selectedLng
        if (lat == null || lng == null) {
            binding.tvGeoPickStatus.text = "点击地图任意位置设置门控中心"
            binding.tvGeoPickStatus.setTextColor(ContextCompat.getColor(this, R.color.mj_text_secondary))
            binding.vGeoStatusDot.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.mj_text_muted))
            binding.btnClearGeo.visibility = View.GONE
            return
        }

        val phone = cachedPhoneLatLng
        val distSuffix = if (phone != null) {
            val dist = GeoMath.haversineMeters(phone.first, phone.second, lat, lng)
            " · 距当前约 ${GeoMath.formatDistance(dist)}"
        } else {
            ""
        }
        binding.tvGeoPickStatus.text = "已选定门控位置$distSuffix"
        binding.tvGeoPickStatus.setTextColor(ContextCompat.getColor(this, R.color.mj_text_primary))
        binding.vGeoStatusDot.backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, R.color.mj_dot_online))
        binding.btnClearGeo.visibility = View.VISIBLE
    }

    private fun moveToInitialViewport() {
        val lat = selectedLat
        val lng = selectedLng
        val map = binding.mapView
        if (lat != null && lng != null) {
            map.controller.setZoom(GeofenceUiMath.recommendedZoomForRadius(selectedRadiusM))
            map.controller.setCenter(GeoPoint(lat, lng))
            return
        }

        val cached = cachedPhoneLatLng
        if (cached != null) {
            map.controller.setZoom(15.5)
            map.controller.setCenter(GeoPoint(cached.first, cached.second))
            return
        }

        // Neutral default camera while silently locating once (never auto-saves or auto-pins)
        map.controller.setZoom(11.0)
        map.controller.setCenter(GeoPoint(3.1390, 101.6869))
        if (app.router.geo.hasLocationPermission()) {
            lifecycleScope.launch {
                val fix = app.router.geo.captureGateLocation(5000L) ?: return@launch
                cachedPhoneLatLng = fix.first to fix.second
                if (selectedLat == null && selectedLng == null && !isFinishing && !isDestroyed) {
                    redrawOverlays()
                    binding.mapView.controller.animateTo(GeoPoint(fix.first, fix.second), 15.5, 450L)
                }
            }
        }
    }

    private fun locateAndSelectCurrent() {
        if (!app.router.geo.hasLocationPermission()) {
            UiHelpers.showFeedback(this, "请先授予位置权限后再定位当前位置", FeedbackKind.WARN)
            return
        }
        UiHelpers.hapticTap(binding.btnMyLocation)
        binding.btnMyLocation.isEnabled = false
        binding.btnMyLocation.alpha = 0.6f
        binding.tvGeoPickStatus.text = "正在获取当前定位..."

        lifecycleScope.launch {
            try {
                val fix = app.router.geo.captureGateLocation(6000L)
                if (fix == null) {
                    UiHelpers.hapticReject(binding.btnMyLocation)
                    renderSelectionStatus()
                    UiHelpers.showFeedback(this@GateMapPickerActivity, "获取定位超时，可直接点击地图选点", FeedbackKind.WARN)
                    return@launch
                }
                val (lat, lng, acc) = fix
                cachedPhoneLatLng = lat to lng
                selectedLat = lat
                selectedLng = lng
                redrawOverlays()
                renderSelectionStatus()
                binding.mapView.controller.animateTo(
                    GeoPoint(lat, lng),
                    GeofenceUiMath.recommendedZoomForRadius(selectedRadiusM),
                    420L
                )
                UiHelpers.hapticConfirm(binding.btnMyLocation)
                UiHelpers.showFeedback(
                    this@GateMapPickerActivity,
                    "已定位到当前位置（精度 ±${acc}m），可点地图微调",
                    FeedbackKind.SUCCESS
                )
            } finally {
                binding.btnMyLocation.isEnabled = true
                binding.btnMyLocation.alpha = 1f
            }
        }
    }

    private fun createDotDrawable(fillColor: Int, strokeColor: Int, sizeDp: Int): GradientDrawable {
        val sz = UiHelpers.dp(this, sizeDp)
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setSize(sz, sz)
            setColor(fillColor)
            setStroke(UiHelpers.dp(this@GateMapPickerActivity, 3), strokeColor)
        }
    }

    private fun redrawOverlays() {
        val map = binding.mapView

        geofenceCircle?.let { map.overlays.remove(it) }
        centerMarker?.let { map.overlays.remove(it) }
        phoneMarker?.let { map.overlays.remove(it) }
        geofenceCircle = null
        centerMarker = null
        phoneMarker = null

        val phone = cachedPhoneLatLng
        if (phone != null) {
            val pm = Marker(map).apply {
                position = GeoPoint(phone.first, phone.second)
                setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
                icon = createDotDrawable(
                    ContextCompat.getColor(this@GateMapPickerActivity, R.color.mj_ha_blue),
                    Color.argb(180, 19, 19, 20),
                    12
                )
                infoWindow = null
                setOnMarkerClickListener { _, _ -> false }
            }
            phoneMarker = pm
            map.overlays.add(pm)
        }

        val lat = selectedLat
        val lng = selectedLng
        if (lat != null && lng != null) {
            val center = GeoPoint(lat, lng)
            val circle = Polygon(map).apply {
                points = Polygon.pointsAsCircle(center, selectedRadiusM.toDouble())
                fillPaint.color = Color.argb(46, 109, 213, 140)
                outlinePaint.color = ContextCompat.getColor(this@GateMapPickerActivity, R.color.mj_dot_online)
                outlinePaint.strokeWidth = UiHelpers.dp(this@GateMapPickerActivity, 2).toFloat()
                infoWindow = null
                // Return false so tapping inside the circle still triggers MapEventsOverlay to move the pin
                setOnClickListener { _, _, _ -> false }
            }
            geofenceCircle = circle
            map.overlays.add(circle)

            val cm = Marker(map).apply {
                position = center
                setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
                icon = createDotDrawable(
                    ContextCompat.getColor(this@GateMapPickerActivity, R.color.mj_white),
                    ContextCompat.getColor(this@GateMapPickerActivity, R.color.mj_dot_online),
                    16
                )
                infoWindow = null
                setOnMarkerClickListener { _, _ -> false }
            }
            centerMarker = cm
            map.overlays.add(cm)
        }

        map.invalidate()
    }

    private fun handleBack() {
        val dirty = (selectedLat != initialLat) ||
            (selectedLng != initialLng) ||
            (selectedRadiusM != initialRadiusM)
        if (!dirty) {
            finish()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("放弃未保存的修改？")
            .setMessage("有未保存的围栏修改，确认放弃并返回？")
            .setNegativeButton("继续编辑", null)
            .setPositiveButton("放弃并返回") { _, _ -> finish() }
            .show()
    }

    override fun onResume() {
        super.onResume()
        binding.mapView.onResume()
    }

    override fun onPause() {
        binding.mapView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        binding.mapView.onDetach()
        super.onDestroy()
    }
}
