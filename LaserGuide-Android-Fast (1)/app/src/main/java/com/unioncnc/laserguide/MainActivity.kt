package com.unioncnc.laserguide

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.hardware.usb.UsbDevice
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Surface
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
import com.serenegiant.usb.IFrameCallback
import com.serenegiant.usb.UVCCamera
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var settings: AppSettings
    private val detector = LaserDetector()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val isProcessing = AtomicBoolean(false)
    private var reusableNv21 = ByteArray(0)

    private var cameraHelper: ICameraHelper? = null
    private var offscreenTexture: SurfaceTexture? = null
    private var offscreenSurface: Surface? = null
    private val attachedDevices = ArrayList<UsbDevice>()
    private var currentDevice: UsbDevice? = null
    private var settingsVisible = false
    private var settingsUnlocked = false
    private var wasCentered = false
    private var toneGen: ToneGenerator? = null
    private var previewW = 640
    private var previewH = 480

    // UI references
    private lateinit var cameraImageView: ImageView
    private lateinit var maskPreview: ImageView
    private lateinit var txtLiveInfo: TextView
    private lateinit var lblHeader: TextView
    private lateinit var lblLang: TextView
    private lateinit var lblCamera: TextView
    private lateinit var lblImageSize: TextView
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

    private val sliderLabelViews = ArrayList<Pair<TextView, String>>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Keep screen on and never dim while running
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

        cameraImageView = findViewById(R.id.cameraImageView)
        maskPreview = findViewById(R.id.maskPreview)
        txtLiveInfo = findViewById(R.id.txtLiveInfo)
        lblHeader = findViewById(R.id.lblHeader)
        lblLang = findViewById(R.id.lblLang)
        lblCamera = findViewById(R.id.lblCamera)
        lblImageSize = findViewById(R.id.lblImageSize)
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

        val rgLang = findViewById<RadioGroup>(R.id.rgLang)
        val rbEn = findViewById<RadioButton>(R.id.rbEn)
        val rbAr = findViewById<RadioButton>(R.id.rbAr)

        chkZoom.isChecked = settings.enlargeCircle
        chkWhiteCore.isChecked = settings.useWhiteCore
        chkRoundness.isChecked = settings.filterShape
        if (settings.lang == "ar") rbAr.isChecked = true else rbEn.isChecked = true

        chkZoom.setOnCheckedChangeListener { _, checked -> settings.enlargeCircle = checked }
        chkWhiteCore.setOnCheckedChangeListener { _, checked -> settings.useWhiteCore = checked }
        chkRoundness.setOnCheckedChangeListener { _, checked -> settings.filterShape = checked }

        rgLang.setOnCheckedChangeListener { _, checkedId ->
            settings.lang = if (checkedId == R.id.rbAr) "ar" else "en"
            applyTranslations()
        }

        // Image Size / Speed selector
        val sizeLabels = AppSettings.IMAGE_PRESETS.map { it.label }
        val sizeAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, sizeLabels)
        sizeAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spnImageSize.adapter = sizeAdapter
        spnImageSize.setSelection(settings.imageSizeIndex.coerceIn(0, AppSettings.IMAGE_PRESETS.lastIndex))
        spnImageSize.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (settings.imageSizeIndex != position) {
                    settings.imageSizeIndex = position
                    // Re-select current USB device so camera negotiates matching fast resolution
                    currentDevice?.let { dev ->
                        try {
                            cameraHelper?.closeCamera()
                            cameraHelper?.openCamera()
                        } catch (_: Exception) {
                            cameraHelper?.selectDevice(dev)
                        }
                    }
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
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
        }

        buildSliders()
        applyTranslations()
        showWaitingFrame()
        initUsbCamera()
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
        addIntSlider("center_x", 0, AppSettings.LOGICAL_W, settings.centerX) { settings.centerX = it }
        addIntSlider("center_y", 0, AppSettings.LOGICAL_H, settings.centerY) { settings.centerY = it }
        addIntSlider("roi_radius", 30, 400, settings.roiRadius) { settings.roiRadius = it }
        addIntSlider("deadband", 0, 100, settings.centerTol) { settings.centerTol = it }
    }

    private fun applyTranslations() {
        val l = settings.lang
        lblHeader.text = Texts.get(l, "header")
        lblLang.text = Texts.get(l, "language")
        lblCamera.text = Texts.get(l, "camera")
        lblImageSize.text = Texts.get(l, "image_size")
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
                val entered = input.text.toString()
                if (SerialSystem.sha256Hex(entered) == SerialSystem.sha256Hex("1254")) {
                    settingsUnlocked = true
                    toggleSettings()
                } else {
                    Toast.makeText(this, Texts.get(l, "pwd_wrong"), Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(Texts.get(l, "pwd_cancel"), null)
            .show()
    }

    // ==================== USB OTG CAMERA ====================
    private fun showWaitingFrame() {
        val bmp = Bitmap.createBitmap(480, 360, Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(bmp)
        c.drawColor(Color.BLACK)
        val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(220, 60, 60)
            textSize = 24f
            isFakeBoldText = true
            textAlign = android.graphics.Paint.Align.CENTER
        }
        c.drawText("No USB OTG Camera", 240f, 175f, p)
        p.color = Color.rgb(160, 160, 160)
        p.textSize = 14f
        c.drawText("Plug in your OTG camera and grant permission", 240f, 205f, p)
        cameraImageView.setImageBitmap(bmp)
        txtLiveInfo.text = Texts.get(settings.lang, "waiting_cam")
    }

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
                if (position in attachedDevices.indices) {
                    currentDevice = attachedDevices[position]
                    cameraHelper?.selectDevice(attachedDevices[position])
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    private fun initUsbCamera() {
        offscreenTexture = SurfaceTexture(10)
        offscreenSurface = Surface(offscreenTexture)

        cameraHelper = CameraHelper().apply {
            setStateCallback(object : ICameraHelper.StateCallback {
                override fun onAttach(device: UsbDevice) {
                    runOnUiThread {
                        if (attachedDevices.none { it.deviceName == device.deviceName }) {
                            attachedDevices.add(device)
                            refreshCameraSpinner()
                        }
                        currentDevice = device
                        selectDevice(device)
                    }
                }

                override fun onDeviceOpen(device: UsbDevice, isFirstOpen: Boolean) {
                    openCamera()
                }

                override fun onCameraOpen(device: UsbDevice) {
                    val preset = settings.currentPreset()
                    val supported = supportedSizeList ?: emptyList()

                    // Pick MJPEG mode closest to user's selected fast size (preferring smaller for speed)
                    val mjpeg = supported.filter { it.type == UVCCamera.FRAME_FORMAT_MJPEG }
                    val pool = if (mjpeg.isNotEmpty()) mjpeg else supported
                    val preferred = pool.minByOrNull {
                        val dw = abs(it.width - preset.width)
                        val dh = abs(it.height - preset.height)
                        // Small bonus for true 4:3 resolutions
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

                    offscreenTexture?.setDefaultBufferSize(previewW, previewH)
                    offscreenSurface?.let { addSurface(it, false) }
                    setFrameCallback(frameCallback, UVCCamera.PIXEL_FORMAT_NV21)
                    startPreview()
                }

                override fun onCameraClose(device: UsbDevice) {
                    runOnUiThread { showWaitingFrame() }
                }

                override fun onDeviceClose(device: UsbDevice) {}

                override fun onDetach(device: UsbDevice) {
                    runOnUiThread {
                        attachedDevices.removeAll { it.deviceName == device.deviceName }
                        refreshCameraSpinner()
                        if (attachedDevices.isEmpty()) showWaitingFrame()
                    }
                }

                override fun onCancel(device: UsbDevice) {}
            })
        }

        val existing = cameraHelper?.deviceList ?: emptyList()
        for (dev in existing) {
            attachedDevices.add(dev)
        }
        refreshCameraSpinner()
        if (attachedDevices.isNotEmpty()) {
            currentDevice = attachedDevices[0]
            cameraHelper?.selectDevice(attachedDevices[0])
        }
    }

    private val frameCallback = IFrameCallback { buffer: ByteBuffer ->
        if (!isProcessing.compareAndSet(false, true)) return@IFrameCallback
        val size = buffer.remaining()
        if (reusableNv21.size != size) {
            reusableNv21 = ByteArray(size)
        }
        buffer.get(reusableNv21)
        val w = previewW
        val h = previewH

        worker.execute {
            try {
                val (annotated, maskBmp, det) = detector.processNv21(reusableNv21, w, h, settings)

                if (det.found && det.centered && !wasCentered) {
                    toneGen?.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
                }
                wasCentered = det.found && det.centered

                val infoText = formatLiveInfo(det)
                mainHandler.post {
                    cameraImageView.setImageBitmap(annotated)
                    maskPreview.setImageBitmap(maskBmp)
                    txtLiveInfo.text = infoText
                }
            } catch (_: Exception) {
            } finally {
                isProcessing.set(false)
            }
        }
    }

    private fun formatLiveInfo(det: DetectionResult): String {
        val l = settings.lang
        val preset = settings.currentPreset()
        val mode = if (settings.useWhiteCore) "White+Red" else "Red only"
        val zoomTxt = if (settings.enlargeCircle) " (Zoom 2x)" else ""
        val roiDisp = if (settings.enlargeCircle) settings.roiRadius * 2 else settings.roiRadius

        return if (det.found) {
            val dirLocal = Texts.get(l, "dir_${det.dirState}")
            val coreTxt = if (det.coreFound) "✓ halo ${det.coverage.toInt()}%" else "✗ red only"
            buildString {
                appendLine("Mode: $mode | ${"%.0f".format(det.fps)} FPS")
                appendLine("Size: ${preset.width}x${preset.height} (cam ${previewW}x${previewH})")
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
                appendLine("Size: ${preset.width}x${preset.height} (cam ${previewW}x${previewH})")
                appendLine(msg)
                appendLine("ROI : $roiDisp px$zoomTxt")
                append("${Texts.get(l, "blobs")}: ${det.nTotal} (✓ ${det.nArea} | ✗ ${det.nShape})")
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            offscreenSurface?.let { cameraHelper?.removeSurface(it) }
            cameraHelper?.release()
            cameraHelper = null
            offscreenSurface?.release()
            offscreenTexture?.release()
            toneGen?.release()
        } catch (_: Exception) {
        }
        worker.shutdownNow()
    }
}
