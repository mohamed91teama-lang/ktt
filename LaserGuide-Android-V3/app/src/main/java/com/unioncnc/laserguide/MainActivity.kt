package com.unioncnc.laserguide

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.usb.UsbDevice
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.herohan.uvcapp.CameraHelper
import com.herohan.uvcapp.ICameraHelper
import com.serenegiant.usb.UVCCamera
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.min

class MainActivity : AppCompatActivity() {

    private lateinit var settings: AppSettings
    private val detector = LaserDetector()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val isProcessing = AtomicBoolean(false)

    private var cameraHelper: ICameraHelper? = null
    private var previewSurface: Surface? = null
    private var isCameraOpened = false
    private val attachedDevices = ArrayList<UsbDevice>()
    private var currentDevice: UsbDevice? = null
    private var settingsVisible = false
    private var settingsUnlocked = false
    private var wasCentered = false
    private var toneGen: ToneGenerator? = null

    private var previewW = 640
    private var previewH = 480
    private var lastAnalyzeMs = 0L
    private var cameraStatus = "Waiting for USB OTG camera..."
    private var lastDet: DetectionResult? = null

    // UI references
    private lateinit var cameraTextureView: TextureView
    private lateinit var overlayView: OverlayView
    private lateinit var maskPreview: ImageView
    private lateinit var txtLiveInfo: TextView
    private lateinit var lblHeader: TextView
    private lateinit var lblLang: TextView
    private lateinit var lblCamera: TextView
    private lateinit var lblImageSize: TextView
    private lateinit var lblDetectSpeed: TextView
    private lateinit var lblDetectRate: TextView
    private lateinit var lblMaskPreview: TextView
    private lateinit var lblLiveData: TextView
    private lateinit var btnSettings: Button
    private lateinit var btnSaveSettings: Button
    private lateinit var btnResetCenter: Button
    private lateinit var chkZoom: CheckBox
    private lateinit var chkWhiteCore: CheckBox
    private lateinit var chkRoundness: CheckBox
    private lateinit var settingsScroll: ScrollView
    private lateinit var bottomSpacer: View
    private lateinit var spnCamera: Spinner
    private lateinit var spnImageSize: Spinner
    private lateinit var spnSpeed: Spinner
    private lateinit var spnRate: Spinner

    private val sliderLabelViews = ArrayList<Pair<TextView, String>>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Keep screen on & never dim while running
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        if (!SerialSystem.checkStartup(this)) {
            showActivationUI()
        } else {
            showMainAppUI()
        }
    }

    // ==================== ACTIVATION UI ====================
    private fun showActivationUI() {
        setContentView(R.layout.activity_activation)
        val hwid = SerialSystem.getHwid(this)
        val txtHwid = findViewById<TextView>(R.id.txtHwid)
        val btnCopy = findViewById<Button>(R.id.btnCopyHwid)
        val edtSerial = findViewById<EditText>(R.id.edtSerial)
        val txtStatus = findViewById<TextView>(R.id.txtActStatus)
        val btnActivate = findViewById<Button>(R.id.btnActivate)

        txtHwid.text = hwid

        btnCopy.setOnClickListener {
            val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cb.setPrimaryClip(ClipData.newPlainText("HWID", hwid))
            btnCopy.text = "✓"
            mainHandler.postDelayed({ btnCopy.text = "Copy" }, 1200)
        }

        btnActivate.setOnClickListener {
            val serial = edtSerial.text.toString().trim()
            if (serial.isEmpty()) {
                txtStatus.setTextColor(getColor(R.color.err_red))
                txtStatus.text = "Enter serial key first"
                return@setOnClickListener
            }
            if (SerialSystem.verifySerial(this, serial)) {
                SerialSystem.saveSerial(this, serial)
                txtStatus.setTextColor(getColor(R.color.ok_green))
                txtStatus.text = "Activated successfully!"
                btnActivate.isEnabled = false
                mainHandler.postDelayed({ showMainAppUI() }, 600)
            } else {
                txtStatus.setTextColor(getColor(R.color.err_red))
                txtStatus.text = "Invalid serial key for this device"
            }
        }
    }

    // ==================== MAIN APP UI ====================
    private fun showMainAppUI() {
        settings = AppSettings.load(this)
        setContentView(R.layout.activity_main)

        toneGen = try {
            ToneGenerator(AudioManager.STREAM_NOTIFICATION, 85)
        } catch (_: Exception) {
            null
        }

        cameraTextureView = findViewById(R.id.cameraTextureView)
        overlayView = findViewById(R.id.overlayView)
        maskPreview = findViewById(R.id.maskPreview)
        txtLiveInfo = findViewById(R.id.txtLiveInfo)
        lblHeader = findViewById(R.id.lblHeader)
        lblLang = findViewById(R.id.lblLang)
        lblCamera = findViewById(R.id.lblCamera)
        lblImageSize = findViewById(R.id.lblImageSize)
        lblDetectSpeed = findViewById(R.id.lblDetectSpeed)
        lblDetectRate = findViewById(R.id.lblDetectRate)
        lblMaskPreview = findViewById(R.id.lblMaskPreview)
        lblLiveData = findViewById(R.id.lblLiveData)
        btnSettings = findViewById(R.id.btnSettings)
        btnSaveSettings = findViewById(R.id.btnSaveSettings)
        btnResetCenter = findViewById(R.id.btnResetCenter)
        chkZoom = findViewById(R.id.chkZoom)
        chkWhiteCore = findViewById(R.id.chkWhiteCore)
        chkRoundness = findViewById(R.id.chkRoundness)
        settingsScroll = findViewById(R.id.settingsScroll)
        bottomSpacer = findViewById(R.id.bottomSpacer)
        spnCamera = findViewById(R.id.spnCamera)
        spnImageSize = findViewById(R.id.spnImageSize)
        spnSpeed = findViewById(R.id.spnSpeed)
        spnRate = findViewById(R.id.spnRate)

        val rgLang = findViewById<RadioGroup>(R.id.rgLang)
        val rbEn = findViewById<RadioButton>(R.id.rbEn)
        val rbAr = findViewById<RadioButton>(R.id.rbAr)

        chkZoom.isChecked = settings.enlargeCircle
        chkWhiteCore.isChecked = settings.useWhiteCore
        chkRoundness.isChecked = settings.filterShape
        if (settings.lang == "ar") rbAr.isChecked = true else rbEn.isChecked = true

        chkZoom.setOnCheckedChangeListener { _, checked ->
            settings.enlargeCircle = checked
            applyTextureTransform()
            overlayView.updateState(lastDet, settings, cameraStatus, !isCameraOpened)
        }
        chkWhiteCore.setOnCheckedChangeListener { _, checked -> settings.useWhiteCore = checked }
        chkRoundness.setOnCheckedChangeListener { _, checked -> settings.filterShape = checked }

        rgLang.setOnCheckedChangeListener { _, checkedId ->
            settings.lang = if (checkedId == R.id.rbAr) "ar" else "en"
            applyTranslations()
        }

        // Camera Size selector
        setupSpinner(spnImageSize, AppSettings.IMAGE_PRESETS.map { it.label }, settings.imageSizeIndex) { pos ->
            if (settings.imageSizeIndex != pos) {
                settings.imageSizeIndex = pos
                reopenCurrentCamera()
            }
        }

        // Detection Grid (Speed) selector
        setupSpinner(spnSpeed, AppSettings.SPEED_PRESETS.map { it.label }, settings.speedIndex) { pos ->
            settings.speedIndex = pos
        }

        // Scan Rate selector
        setupSpinner(spnRate, AppSettings.RATE_PRESETS.map { it.label }, settings.rateIndex) { pos ->
            settings.rateIndex = pos
        }

        btnSettings.setOnClickListener { toggleSettings() }
        btnSaveSettings.setOnClickListener {
            val ok = settings.save(this)
            btnSaveSettings.text = Texts.get(settings.lang, if (ok) "settings_saved" else "settings_save_fail")
            btnSaveSettings.setTextColor(getColor(if (ok) R.color.ok_green else R.color.err_red))
            mainHandler.postDelayed({
                btnSaveSettings.text = Texts.get(settings.lang, "save_settings")
                btnSaveSettings.setTextColor(getColor(R.color.accent))
            }, 1400)
        }

        btnResetCenter.setOnClickListener {
            settings.centerX = AppSettings.LOGICAL_W / 2
            settings.centerY = AppSettings.LOGICAL_H / 2
            buildSliders()
            applyTextureTransform()
            overlayView.updateState(lastDet, settings, cameraStatus, !isCameraOpened)
        }

        buildSliders()
        applyTranslations()
        overlayView.updateState(null, settings, cameraStatus, true)

        // Start USB camera ONLY AFTER TextureView has a real hardware SurfaceTexture!
        cameraTextureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                previewSurface?.release()
                previewSurface = Surface(surface)
                initUsbCamera()
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                applyTextureTransform()
            }

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                try {
                    previewSurface?.let { cameraHelper?.removeSurface(it) }
                    previewSurface?.release()
                    previewSurface = null
                } catch (_: Exception) {}
                return true
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
                // Hardware preview is live on GPU! Run fast laser analysis on background thread.
                if (!isCameraOpened) return
                val now = System.currentTimeMillis()
                val minInterval = settings.currentRate().minIntervalMs
                if (now - lastAnalyzeMs < minInterval) return
                if (!isProcessing.compareAndSet(false, true)) return
                lastAnalyzeMs = now

                val sp = settings.currentSpeed()
                val bmp = try {
                    cameraTextureView.getBitmap(sp.procW, sp.procH)
                } catch (_: Exception) {
                    null
                }
                if (bmp == null) {
                    isProcessing.set(false)
                    return
                }

                worker.execute {
                    try {
                        val (maskBmp, det) = detector.analyzeBitmap(bmp, settings)
                        bmp.recycle()
                        lastDet = det

                        if (det.found && det.centered && !wasCentered) {
                            toneGen?.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
                        }
                        wasCentered = det.found && det.centered

                        val infoText = formatLiveInfo(det)
                        mainHandler.post {
                            overlayView.updateState(det, settings, cameraStatus, false)
                            maskPreview.setImageBitmap(maskBmp)
                            txtLiveInfo.text = infoText
                        }
                    } catch (e: Exception) {
                        mainHandler.post {
                            txtLiveInfo.text = "Analyze error: ${e.message}"
                        }
                    } finally {
                        isProcessing.set(false)
                    }
                }
            }
        }

        if (cameraTextureView.isAvailable && cameraTextureView.surfaceTexture != null) {
            previewSurface = Surface(cameraTextureView.surfaceTexture)
            initUsbCamera()
        }
    }

    private fun setupSpinner(spinner: Spinner, items: List<String>, initialIndex: Int, onPick: (Int) -> Unit) {
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, items)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spinner.adapter = adapter
        spinner.setSelection(initialIndex.coerceIn(0, items.lastIndex))
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                onPick(position)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    /**
     * Uniform fit-center matrix + optional 2x digital zoom around (centerX, centerY).
     * Guarantees circles STAY TRUE CIRCLES regardless of USB camera aspect ratio (16:9, 4:3, etc.).
     */
    private fun applyTextureTransform() {
        val viewW = cameraTextureView.width.toFloat()
        val viewH = cameraTextureView.height.toFloat()
        if (viewW <= 0f || viewH <= 0f || previewW <= 0 || previewH <= 0) return

        val fitScale = min(viewW / previewW, viewH / previewH)
        val sx = (previewW * fitScale) / viewW
        val sy = (previewH * fitScale) / viewH

        val matrix = Matrix()
        matrix.setScale(sx, sy, viewW * 0.5f, viewH * 0.5f)

        if (settings.enlargeCircle) {
            val pivotX = settings.centerX.toFloat() * (viewW / AppSettings.LOGICAL_W)
            val pivotY = settings.centerY.toFloat() * (viewH / AppSettings.LOGICAL_H)
            matrix.postScale(2f, 2f, pivotX, pivotY)
        }

        cameraTextureView.setTransform(matrix)
    }

    private fun setStatus(msg: String, showOnOverlay: Boolean = !isCameraOpened) {
        cameraStatus = msg
        runOnUiThread {
            overlayView.updateState(lastDet, settings, msg, showOnOverlay)
            if (!isCameraOpened) {
                txtLiveInfo.text = msg
            }
        }
    }

    private fun buildSliders() {
        val container = findViewById<LinearLayout>(R.id.slidersContainer)
        container.removeAllViews()
        sliderLabelViews.clear()

        fun addIntSlider(key: String, minVal: Int, maxVal: Int, current: Int, onChange: (Int) -> Unit) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 6, 0, 2)
            }
            val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val lbl = TextView(this).apply {
                text = Texts.get(settings.lang, key)
                setTextColor(getColor(R.color.text_dim))
                textSize = 11f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val valTxt = TextView(this).apply {
                text = current.toString()
                setTextColor(getColor(R.color.accent))
                textSize = 11f
                typeface = android.graphics.Typeface.MONOSPACE
            }
            sliderLabelViews.add(lbl to key)
            top.addView(lbl)
            top.addView(valTxt)

            val sb = SeekBar(this).apply {
                max = maxVal - minVal
                progress = (current - minVal).coerceIn(0, max)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        val v = minVal + progress
                        valTxt.text = v.toString()
                        onChange(v)
                    }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                    override fun onStopTrackingTouch(seekBar: SeekBar?) {}
                })
            }
            row.addView(top)
            row.addView(sb)
            container.addView(row)
        }

        addIntSlider("saturation", 0, 255, settings.sMin) { settings.sMin = it }
        addIntSlider("white_v", 100, 255, settings.whiteMin) { settings.whiteMin = it }
        addIntSlider("white_s", 0, 180, settings.whiteSMax) { settings.whiteSMax = it }
        addIntSlider("halo_r_min", 2, 40, settings.haloRMin) { settings.haloRMin = it }
        addIntSlider("halo_r_max", 10, 80, settings.haloRMax) { settings.haloRMax = it }
        addIntSlider("halo_coverage", 40, 100, settings.haloCoverage) { settings.haloCoverage = it }
        addIntSlider("min_area", 1, 200, settings.minArea) { settings.minArea = it }
        addIntSlider("roundness", 0, 100, (settings.aspectMin * 100).toInt()) { settings.aspectMin = it / 100f }
        addIntSlider("center_x", 0, AppSettings.LOGICAL_W, settings.centerX) { settings.centerX = it; applyTextureTransform() }
        addIntSlider("center_y", 0, AppSettings.LOGICAL_H, settings.centerY) { settings.centerY = it; applyTextureTransform() }
        addIntSlider("roi_radius", 30, 400, settings.roiRadius) { settings.roiRadius = it }
        addIntSlider("deadband", 0, 100, settings.centerTol) { settings.centerTol = it }
    }

    private fun applyTranslations() {
        val l = settings.lang
        lblHeader.text = Texts.get(l, "header")
        lblLang.text = Texts.get(l, "language")
        lblCamera.text = Texts.get(l, "camera")
        lblImageSize.text = Texts.get(l, "image_size")
        lblDetectSpeed.text = Texts.get(l, "detect_speed")
        lblDetectRate.text = Texts.get(l, "detect_rate")
        lblMaskPreview.text = Texts.get(l, "mask_preview")
        lblLiveData.text = Texts.get(l, "live_data")
        btnSaveSettings.text = Texts.get(l, "save_settings")
        btnResetCenter.text = Texts.get(l, "reset_center")
        chkZoom.text = Texts.get(l, "enlarge_circle")
        chkWhiteCore.text = Texts.get(l, "enable_white_chk")
        chkRoundness.text = Texts.get(l, "filter_check")
        btnSettings.text = Texts.get(l, if (settingsVisible) "settings_close" else "settings_btn")
        btnSettings.setTextColor(getColor(if (settingsVisible) R.color.accent else R.color.text_dim))
        for ((tv, key) in sliderLabelViews) {
            tv.text = Texts.get(l, key)
        }
    }

    private fun toggleSettings() {
        if (settingsVisible) {
            settingsScroll.visibility = View.GONE
            bottomSpacer.visibility = View.VISIBLE
            settingsVisible = false
            applyTranslations()
            return
        }
        if (!settingsUnlocked) {
            askPassword()
            return
        }
        settingsScroll.visibility = View.VISIBLE
        bottomSpacer.visibility = View.GONE
        settingsVisible = true
        applyTranslations()
    }

    private fun askPassword() {
        val l = settings.lang
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
        }
        AlertDialog.Builder(this)
            .setTitle(Texts.get(l, "pwd_title"))
            .setMessage(Texts.get(l, "pwd_prompt"))
            .setView(input)
            .setPositiveButton(Texts.get(l, "pwd_open")) { _, _ ->
                if (SerialSystem.sha256Hex(input.text.toString()) == SerialSystem.sha256Hex("1254")) {
                    settingsUnlocked = true
                    toggleSettings()
                } else {
                    Toast.makeText(this, Texts.get(l, "pwd_wrong"), Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(Texts.get(l, "pwd_cancel"), null)
            .show()
    }

    // ==================== USB OTG CAMERA (HARDWARE TEXTUREVIEW) ====================
    private fun refreshCameraSpinner() {
        val labels = if (attachedDevices.isEmpty()) {
            listOf("No USB camera")
        } else {
            attachedDevices.mapIndexed { idx, d -> "USB Cam $idx (${d.vendorId}:${d.productId})" }
        }
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spnCamera.adapter = adapter
        spnCamera.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (position in attachedDevices.indices && attachedDevices[position].deviceName != currentDevice?.deviceName) {
                    currentDevice = attachedDevices[position]
                    cameraHelper?.selectDevice(attachedDevices[position])
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    private fun reopenCurrentCamera() {
        val helper = cameraHelper ?: return
        val dev = currentDevice ?: return
        isCameraOpened = false
        setStatus("Switching resolution...", true)
        try {
            helper.closeCamera()
            mainHandler.postDelayed({
                try {
                    helper.openCamera()
                } catch (_: Exception) {
                    helper.selectDevice(dev)
                }
            }, 250)
        } catch (_: Exception) {
            helper.selectDevice(dev)
        }
    }

    private fun initUsbCamera() {
        if (cameraHelper != null) return

        cameraHelper = CameraHelper().apply {
            setStateCallback(object : ICameraHelper.StateCallback {
                override fun onAttach(device: UsbDevice) {
                    runOnUiThread {
                        if (attachedDevices.none { it.deviceName == device.deviceName }) {
                            attachedDevices.add(device)
                            refreshCameraSpinner()
                        }
                        currentDevice = device
                        setStatus("USB detected — requesting permission...", true)
                        selectDevice(device)
                    }
                }

                override fun onDeviceOpen(device: UsbDevice, isFirstOpen: Boolean) {
                    setStatus("USB granted — opening camera...", true)
                    try {
                        openCamera()
                    } catch (e: Exception) {
                        setStatus("Open error: ${e.message}", true)
                    }
                }

                override fun onCameraOpen(device: UsbDevice) {
                    try {
                        val preset = settings.currentPreset()
                        val supported = supportedSizeList ?: emptyList()

                        // Prefer MJPEG closest to user's selected size, fallback to YUYV/any
                        val mjpeg = supported.filter { it.type == UVCCamera.FRAME_FORMAT_MJPEG }
                        val pool = if (mjpeg.isNotEmpty()) mjpeg else supported
                        val preferred = pool.minByOrNull {
                            val dw = abs(it.width - preset.width)
                            val dh = abs(it.height - preset.height)
                            val ratioPenalty = if (abs(it.width * 3 - it.height * 4) <= 16) 0 else 200
                            dw + dh + ratioPenalty
                        }

                        if (preferred != null) {
                            previewW = preferred.width
                            previewH = preferred.height
                            previewSize = preferred
                        } else {
                            previewW = 640
                            previewH = 480
                        }

                        val surf = previewSurface
                        if (surf == null || !surf.isValid) {
                            setStatus("Preview surface not ready", true)
                            return
                        }

                        addSurface(surf, false)
                        startPreview()
                        isCameraOpened = true

                        runOnUiThread {
                            applyTextureTransform()
                            setStatus("Live: ${previewW}x${previewH}", false)
                        }
                    } catch (e: Exception) {
                        isCameraOpened = false
                        setStatus("Start preview failed: ${e.message}", true)
                    }
                }

                override fun onCameraClose(device: UsbDevice) {
                    isCameraOpened = false
                    setStatus("Camera closed", true)
                }

                override fun onDeviceClose(device: UsbDevice) {
                    isCameraOpened = false
                }

                override fun onDetach(device: UsbDevice) {
                    isCameraOpened = false
                    runOnUiThread {
                        attachedDevices.removeAll { it.deviceName == device.deviceName }
                        if (currentDevice?.deviceName == device.deviceName) currentDevice = null
                        refreshCameraSpinner()
                        if (attachedDevices.isEmpty()) setStatus("Waiting for USB OTG camera...", true)
                    }
                }

                override fun onCancel(device: UsbDevice) {
                    isCameraOpened = false
                    setStatus("USB permission denied", true)
                }
            })
        }

        val existing = cameraHelper?.deviceList ?: emptyList()
        for (dev in existing) {
            if (attachedDevices.none { it.deviceName == dev.deviceName }) {
                attachedDevices.add(dev)
            }
        }
        refreshCameraSpinner()
        if (attachedDevices.isNotEmpty()) {
            currentDevice = attachedDevices[0]
            setStatus("Found USB camera — connecting...", true)
            cameraHelper?.selectDevice(attachedDevices[0])
        } else {
            setStatus("Waiting for USB OTG camera...", true)
        }
    }

    private fun formatLiveInfo(det: DetectionResult): String {
        val l = settings.lang
        val speed = settings.currentSpeed()
        val mode = if (settings.useWhiteCore) "White+Red" else "Red only"
        val zoomTxt = if (settings.enlargeCircle) " (Zoom 2x)" else ""
        val roiDisp = if (settings.enlargeCircle) settings.roiRadius * 2 else settings.roiRadius

        return if (det.found) {
            val dirLocal = Texts.get(l, "dir_${det.dirState}")
            val coreTxt = if (det.coreFound) "✓ halo ${det.coverage.toInt()}%" else "✗ red only"
            buildString {
                appendLine("Mode: $mode | ${"%.0f".format(det.fps)} FPS")
                appendLine("Cam : ${previewW}x${previewH} | Grid: ${speed.procW}x${speed.procH}")
                appendLine("${Texts.get(l, "dir_label")}: $dirLocal")
                appendLine("dx  : ${"%+.1f".format(det.ex)} px")
                appendLine("dy  : ${"%+.1f".format(det.ey)} px")
                appendLine("Dist: ${"%.1f".format(det.dist)} px")
                appendLine("Area: ${det.area.toInt()} px²")
                appendLine("ROI : $roiDisp px$zoomTxt")
                appendLine("Core: $coreTxt")
                append("${Texts.get(l, "blobs")}: ${det.nTotal} (✓ ${det.nArea} | ✗ ${det.nShape})")
            }
        } else {
            val msg = if (settings.useWhiteCore && det.nArea > 0) {
                Texts.get(l, "no_white_in_red")
            } else {
                Texts.get(l, "no_laser")
            }
            buildString {
                appendLine("Mode: $mode | ${"%.0f".format(det.fps)} FPS")
                appendLine("Cam : ${previewW}x${previewH} | Grid: ${speed.procW}x${speed.procH}")
                appendLine(msg)
                appendLine("ROI : $roiDisp px$zoomTxt")
                append("${Texts.get(l, "blobs")}: ${det.nTotal} (✓ ${det.nArea} | ✗ ${det.nShape})")
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        isCameraOpened = false
        try {
            previewSurface?.let { cameraHelper?.removeSurface(it) }
            cameraHelper?.release()
            cameraHelper = null
            previewSurface?.release()
            previewSurface = null
            toneGen?.release()
        } catch (_: Exception) {}
        worker.shutdownNow()
    }
}
