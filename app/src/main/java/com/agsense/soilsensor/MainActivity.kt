package com.agsense.soilsensor

import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    companion object {
        private const val KEY_SAVE_INTERVAL_SUFFIX = ":interval_minutes"
        private const val DEFAULT_SAVE_INTERVAL_MINUTES = 5

        private const val DEFAULT_CONTINUOUS_POLL_MS = 2000L
        private const val KEY_PLOT_SAMPLE_INTERVAL_MS = "plot_mode_sample_interval_ms"
        private const val DEFAULT_PLOT_SAMPLE_INTERVAL_MS = 5000L
    }

    private lateinit var usbHelper: UsbSerialHelper
    private lateinit var prefs: SharedPreferences
    private lateinit var dbHelper: SensorHistoryDbHelper

    private lateinit var tvStatus: TextView
    private lateinit var tvTemperature: TextView
    private lateinit var tvMoisture: TextView
    private lateinit var tvEc: TextView
    private lateinit var tvSalinity: TextView
    private lateinit var tvN: TextView
    private lateinit var tvP: TextView
    private lateinit var tvK: TextView
    private lateinit var tvPh: TextView
    private lateinit var tvLastUpdate: TextView
    private lateinit var tvSensorId: TextView

    private lateinit var switchPlotMode: Switch
    private lateinit var layoutPlotPanel: View
    private lateinit var etPlotName: AutoCompleteTextView
    private lateinit var btnStartPlot: Button
    private lateinit var btnStopPlot: Button
    private lateinit var btnCancelPlot: Button
    private lateinit var tvPlotStatus: TextView

    /** Stable key (VID:PID + serial) of whichever sensor is currently connected, or null if none. */
    private var currentDeviceKey: String? = null
    private var currentDeviceDisplayInfo: String = ""

    /** Per-sensor throttling: last time (millis) we actually persisted a sample for that sensor. */
    private val lastSavedAt = mutableMapOf<String, Long>()

    // --- Plot Mode: multi-plot fieldwork (see showAppMenu -> menu_plot_* and the plot panel) ---
    private var plotModeEnabled = false
    private var plotSessionActive = false
    private var plotSessionStartMillis = 0L
    private val plotSamples = mutableListOf<SoilSensorReading>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        applySystemBarInsets()

        prefs = getSharedPreferences("sensor_names", MODE_PRIVATE)
        dbHelper = SensorHistoryDbHelper(this)

        tvStatus = findViewById(R.id.tvStatus)
        tvTemperature = findViewById(R.id.tvTemperature)
        tvMoisture = findViewById(R.id.tvMoisture)
        tvEc = findViewById(R.id.tvEc)
        tvSalinity = findViewById(R.id.tvSalinity)
        tvN = findViewById(R.id.tvN)
        tvP = findViewById(R.id.tvP)
        tvK = findViewById(R.id.tvK)
        tvPh = findViewById(R.id.tvPh)
        tvLastUpdate = findViewById(R.id.tvLastUpdate)
        tvSensorId = findViewById(R.id.tvSensorId)

        switchPlotMode = findViewById(R.id.switchPlotMode)
        layoutPlotPanel = findViewById(R.id.layoutPlotPanel)
        etPlotName = findViewById(R.id.etPlotName)
        btnStartPlot = findViewById(R.id.btnStartPlot)
        btnStopPlot = findViewById(R.id.btnStopPlot)
        btnCancelPlot = findViewById(R.id.btnCancelPlot)
        tvPlotStatus = findViewById(R.id.tvPlotStatus)
        setupPlotModeUi()

        findViewById<View>(R.id.btnMenu).setOnClickListener { showAppMenu(it) }

        usbHelper = UsbSerialHelper(
            context = this,
            slaveAddress = 1,
            baudRate = 9600,
            initialPollIntervalMs = DEFAULT_CONTINUOUS_POLL_MS,
            onReadingReceived = { reading ->
                runOnUiThread {
                    updateUi(reading)
                    if (plotModeEnabled) {
                        if (plotSessionActive) {
                            plotSamples.add(reading)
                            updatePlotStatusText()
                        }
                    } else {
                        maybeSaveReading(reading)
                    }
                }
            },
            onStatus = { message -> runOnUiThread { tvStatus.text = message } },
            onDeviceInfo = { deviceKey, displayInfo ->
                runOnUiThread {
                    currentDeviceKey = deviceKey.ifEmpty { null }
                    currentDeviceDisplayInfo = displayInfo
                    refreshSensorIdDisplay()
                }
            }
        )
        usbHelper.register()

        findViewById<Button>(R.id.btnConnect).setOnClickListener {
            tvStatus.text = "מחפש חיישן..."
            usbHelper.findAndConnect()
        }

        // Try to auto-connect on launch, in case the sensor is already plugged in.
        usbHelper.findAndConnect()
    }

    /** Persists a reading for the currently connected sensor, throttled to that sensor's own configured save interval. */
    private fun maybeSaveReading(reading: SoilSensorReading) {
        val key = currentDeviceKey ?: return
        val intervalMs = getSaveIntervalMinutes(key) * 60_000L
        val last = lastSavedAt[key] ?: 0L
        if (reading.timestampMillis - last >= intervalMs) {
            dbHelper.insertReading(key, reading)
            lastSavedAt[key] = reading.timestampMillis
        }
    }

    private fun getSaveIntervalMinutes(key: String): Int =
        prefs.getInt(key + KEY_SAVE_INTERVAL_SUFFIX, DEFAULT_SAVE_INTERVAL_MINUTES)

    private fun showAppMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.inflate(R.menu.main_menu)
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.menu_sensor_settings -> showSensorSettingsDialog()
                R.id.menu_history -> openHistory()
                R.id.menu_plot_sampling_settings -> showPlotSamplingSettingsDialog()
                R.id.menu_plot_history -> startActivity(Intent(this, PlotHistoryActivity::class.java))
                R.id.menu_version_info -> showVersionInfoDialog()
            }
            true
        }
        popup.show()
    }

    // ----------------------------------------------------------------------------------
    // Plot Mode: a worker walks between many plots in the field, pushing the same probe
    // into the ground at each one. "Start" begins a measurement window at the current plot
    // name; "Stop & Save" ends it and stores the AVERAGE of only the readings collected
    // during that window. The brief readings taken in the air while walking to the next
    // plot are never part of any window, so they are automatically excluded - the worker
    // never has to manually mark them.
    // ----------------------------------------------------------------------------------

    private fun setupPlotModeUi() {
        switchPlotMode.setOnCheckedChangeListener { _, isChecked ->
            plotModeEnabled = isChecked
            layoutPlotPanel.visibility = if (isChecked) View.VISIBLE else View.GONE
            if (isChecked) {
                refreshPlotNameSuggestions()
                usbHelper.setPollIntervalMs(getPlotSampleIntervalMs())
            } else {
                if (plotSessionActive) cancelPlotSession(silent = true)
                usbHelper.setPollIntervalMs(DEFAULT_CONTINUOUS_POLL_MS)
            }
        }
        etPlotName.setOnFocusChangeListener { _, hasFocus -> if (hasFocus) etPlotName.showDropDown() }
        btnStartPlot.setOnClickListener { startPlotSession() }
        btnStopPlot.setOnClickListener { stopAndSavePlotSession() }
        btnCancelPlot.setOnClickListener { cancelPlotSession(silent = false) }
    }

    private fun refreshPlotNameSuggestions() {
        val names = dbHelper.getDistinctPlotNames()
        etPlotName.setAdapter(ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, names))
    }

    private fun startPlotSession() {
        val name = etPlotName.text.toString().trim()
        if (name.isEmpty()) {
            Toast.makeText(this, "הזן שם חלקה לפני תחילת המדידה", Toast.LENGTH_SHORT).show()
            return
        }
        if (currentDeviceKey == null) {
            Toast.makeText(this, "חבר חיישן לפני תחילת המדידה", Toast.LENGTH_SHORT).show()
            return
        }
        plotSamples.clear()
        plotSessionStartMillis = System.currentTimeMillis()
        plotSessionActive = true
        etPlotName.isEnabled = false
        btnStartPlot.isEnabled = false
        btnStopPlot.isEnabled = true
        btnCancelPlot.isEnabled = true
        updatePlotStatusText()
    }

    private fun stopAndSavePlotSession() {
        if (!plotSessionActive) return
        plotSessionActive = false
        val name = etPlotName.text.toString().trim()
        val sensorKeyAtSave = currentDeviceKey

        if (plotSamples.isEmpty()) {
            Toast.makeText(this, "לא התקבלו נתונים מהחיישן במהלך המדידה - לא נשמר", Toast.LENGTH_LONG).show()
        } else {
            val n = plotSamples.size.toDouble()
            dbHelper.insertPlotVisit(
                plotName = name,
                sensorKey = sensorKeyAtSave,
                startMillis = plotSessionStartMillis,
                endMillis = System.currentTimeMillis(),
                sampleCount = plotSamples.size,
                temperatureC = plotSamples.sumOf { it.temperatureC } / n,
                moisturePercent = plotSamples.sumOf { it.moisturePercent } / n,
                ecUsCm = plotSamples.sumOf { it.ecUsCm } / n,
                salinityMgL = plotSamples.sumOf { it.salinityMgL } / n,
                nitrogenMgKg = plotSamples.sumOf { it.nitrogenMgKg } / n,
                phosphorusMgKg = plotSamples.sumOf { it.phosphorusMgKg } / n,
                potassiumMgKg = plotSamples.sumOf { it.potassiumMgKg } / n,
                ph = plotSamples.sumOf { it.ph } / n
            )
            Toast.makeText(this, "נשמר: \"$name\" (${plotSamples.size} דגימות)", Toast.LENGTH_SHORT).show()
            refreshPlotNameSuggestions()
        }
        resetPlotSessionUi()
    }

    private fun cancelPlotSession(silent: Boolean) {
        plotSessionActive = false
        plotSamples.clear()
        resetPlotSessionUi()
        if (!silent) Toast.makeText(this, "המדידה בוטלה - לא נשמר", Toast.LENGTH_SHORT).show()
    }

    private fun resetPlotSessionUi() {
        etPlotName.isEnabled = true
        btnStartPlot.isEnabled = true
        btnStopPlot.isEnabled = false
        btnCancelPlot.isEnabled = false
        tvPlotStatus.text = "מוכן למדידה חדשה"
    }

    private fun updatePlotStatusText() {
        if (!plotSessionActive) return
        val elapsedSec = (System.currentTimeMillis() - plotSessionStartMillis) / 1000
        tvPlotStatus.text = "מודד... $elapsedSec שניות · ${plotSamples.size} דגימות"
    }

    private fun getPlotSampleIntervalMs(): Long =
        prefs.getLong(KEY_PLOT_SAMPLE_INTERVAL_MS, DEFAULT_PLOT_SAMPLE_INTERVAL_MS)

    /** Global (not per-sensor) setting: how often to sample the sensor while a plot measurement is running. */
    private fun showPlotSamplingSettingsDialog() {
        val currentMs = getPlotSampleIntervalMs()
        val (prefillValue, prefillUnitIndex) = when {
            currentMs % 3_600_000L == 0L -> Pair(currentMs / 3_600_000L, 2)
            currentMs % 60_000L == 0L -> Pair(currentMs / 60_000L, 1)
            else -> Pair(currentMs / 1000L, 0)
        }

        val valueInput = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(prefillValue.toString())
        }
        val unitNames = arrayOf("שניות", "דקות", "שעות")
        val unitSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, unitNames)
            setSelection(prefillUnitIndex)
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        container.addView(TextView(this).apply {
            text = "קצב דגימת החיישן בזמן מדידת חלקה (כל כמה זמן לקחת מדידה):"
        })
        container.addView(valueInput)
        container.addView(unitSpinner.apply {
            (layoutParams as? LinearLayout.LayoutParams)?.topMargin = dp(8)
        })

        AlertDialog.Builder(this)
            .setTitle("קצב דגימה - מצב חלקות")
            .setView(container)
            .setPositiveButton("שמור") { _, _ ->
                val value = valueInput.text.toString().toLongOrNull()
                if (value == null || value <= 0) {
                    Toast.makeText(this, "ערך לא תקין - נשאר ללא שינוי", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val multiplier = when (unitSpinner.selectedItemPosition) {
                    0 -> 1_000L
                    1 -> 60_000L
                    else -> 3_600_000L
                }
                val ms = (value * multiplier).coerceAtLeast(500L)
                prefs.edit().putLong(KEY_PLOT_SAMPLE_INTERVAL_MS, ms).apply()
                if (plotModeEnabled) usbHelper.setPollIntervalMs(ms)
                Toast.makeText(this, "נשמר", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("ביטול", null)
            .show()
    }

    /** Per-sensor dialog: name, plus this specific sensor's own save interval. */
    private fun showSensorSettingsDialog() {
        val key = currentDeviceKey
        if (key == null) {
            AlertDialog.Builder(this)
                .setTitle("הגדרות חיישן")
                .setMessage("אין חיישן מחובר כרגע - חבר חיישן לפני שמגדירים שם או מרווח שמירה (שניהם פרטניים לכל חיישן).")
                .setPositiveButton("חזרה למסך הראשי", null)
                .show()
            return
        }

        val nameInput = EditText(this).apply {
            hint = "לדוגמה: חממה 1, חלקה צפונית..."
            setText(prefs.getString(key, ""))
        }
        val intervalInput = EditText(this).apply {
            hint = "מרווח שמירה (דקות)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(getSaveIntervalMinutes(key).toString())
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }

        // Full technical details are shown here (where the name is set), not on the main screen once a name exists.
        container.addView(TextView(this).apply {
            text = "פרטי החיישן: $currentDeviceDisplayInfo"
            textSize = 12f
            setTextColor(android.graphics.Color.parseColor("#888888"))
            setPadding(0, 0, 0, dp(12))
        })

        container.addView(TextView(this).apply { text = "שם החיישן:" })
        container.addView(nameInput)

        container.addView(TextView(this).apply {
            text = "מרווח שמירת היסטוריה לחיישן הזה (בדקות):"
            setPadding(0, dp(12), 0, 0)
        })
        container.addView(intervalInput)

        AlertDialog.Builder(this)
            .setTitle("הגדרות חיישן")
            .setView(container)
            .setPositiveButton("שמור") { _, _ ->
                prefs.edit().putString(key, nameInput.text.toString().trim()).apply()
                refreshSensorIdDisplay()

                val minutes = intervalInput.text.toString().toIntOrNull()
                if (minutes != null && minutes > 0) {
                    prefs.edit().putInt(key + KEY_SAVE_INTERVAL_SUFFIX, minutes).apply()
                } else {
                    Toast.makeText(this, "מרווח השמירה לא תקין - נשאר ללא שינוי", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("חזרה למסך הראשי", null)
            .show()
    }

    private fun openHistory() {
        val key = currentDeviceKey
        if (key == null) {
            Toast.makeText(this, "חבר חיישן לפני שפותחים היסטוריה", Toast.LENGTH_SHORT).show()
            return
        }
        val savedName = prefs.getString(key, null)
        val label = if (!savedName.isNullOrBlank()) {
            "$savedName  ·  $currentDeviceDisplayInfo"
        } else {
            currentDeviceDisplayInfo
        }
        startActivity(
            Intent(this, HistoryActivity::class.java)
                .putExtra(HistoryActivity.EXTRA_SENSOR_KEY, key)
                .putExtra(HistoryActivity.EXTRA_SENSOR_LABEL, label)
                .putExtra(HistoryActivity.EXTRA_SENSOR_NAME, savedName ?: "")
        )
    }

    private fun showVersionInfoDialog() {
        AlertDialog.Builder(this)
            .setTitle("גרסה ותאריך עדכון")
            .setMessage("גרסה: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})\nתאריך בנייה: ${BuildConfig.BUILD_DATE}")
            .setPositiveButton("חזרה למסך הראשי", null)
            .show()
    }

    /**
     * Once a name is saved, the main screen shows only the name; the technical details
     * (VID/PID/ID) are shown only if no name was saved yet, and always in the sensor settings dialog.
     */
    private fun refreshSensorIdDisplay() {
        val key = currentDeviceKey
        if (key == null) {
            tvSensorId.text = ""
            return
        }
        val savedName = prefs.getString(key, null)
        tvSensorId.text = if (!savedName.isNullOrBlank()) {
            "שם החיישן: $savedName"
        } else {
            currentDeviceDisplayInfo
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun updateUi(reading: SoilSensorReading) {
        tvTemperature.text = "%.1f°C".format(reading.temperatureC)
        tvMoisture.text = "%.1f%%".format(reading.moisturePercent)
        tvEc.text = "${reading.ecUsCm} µS/cm"
        tvSalinity.text = "${reading.salinityMgL} mg/L"
        tvN.text = "${reading.nitrogenMgKg} mg/kg"
        tvP.text = "${reading.phosphorusMgKg} mg/kg"
        tvK.text = "${reading.potassiumMgKg} mg/kg"
        tvPh.text = "%.2f".format(reading.ph)

        val timeFormat = SimpleDateFormat("dd/MM/yyyy HH:mm:ss", Locale.getDefault())
        tvLastUpdate.text = "עדכון אחרון: ${timeFormat.format(Date(reading.timestampMillis))}"
    }

    override fun onDestroy() {
        usbHelper.unregister()
        super.onDestroy()
    }
    /** targetSdk 35+ forces edge-to-edge: pad the content so it doesn't sit under the status/navigation bars. */
    private fun applySystemBarInsets() {
        val content = findViewById<View>(android.R.id.content)
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(content) { v, insets ->
            val bars = insets.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.systemBars() or
                    androidx.core.view.WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }
}
