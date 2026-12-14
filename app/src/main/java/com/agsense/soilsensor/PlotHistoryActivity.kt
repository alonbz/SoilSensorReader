package com.agsense.soilsensor

import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.Spinner
import android.widget.TableLayout
import android.widget.TableRow
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.github.mikephil.charting.charts.LineChart
import com.github.mikephil.charting.components.Legend
import com.github.mikephil.charting.data.Entry
import com.github.mikephil.charting.data.LineData
import com.github.mikephil.charting.data.LineDataSet
import com.github.mikephil.charting.formatter.ValueFormatter
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Shows every saved visit to one plot (Plot Mode), aggregated across however many different
 * days the worker measured that plot - a table plus one combined chart, same style as the
 * per-sensor History screen but keyed by plot name instead of by sensor + date range.
 */
class PlotHistoryActivity : AppCompatActivity() {

    private lateinit var dbHelper: SensorHistoryDbHelper
    private lateinit var spinnerPlotName: Spinner
    private lateinit var tvPlotHistoryStatus: TextView
    private lateinit var tablePlotHistory: TableLayout
    private lateinit var chartPlotHistory: LineChart

    private var plotNames: List<String> = emptyList()
    private val rowDateFormat = SimpleDateFormat("dd/MM/yy HH:mm", Locale.getDefault())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_plot_history)
        applySystemBarInsets()

        dbHelper = SensorHistoryDbHelper(this)

        spinnerPlotName = findViewById(R.id.spinnerPlotName)
        tvPlotHistoryStatus = findViewById(R.id.tvPlotHistoryStatus)
        tablePlotHistory = findViewById(R.id.tablePlotHistory)
        chartPlotHistory = findViewById(R.id.chartPlotHistory)

        findViewById<Button>(R.id.btnBackHomePlot).setOnClickListener { finish() }
        findViewById<Button>(R.id.btnRefreshPlotHistory).setOnClickListener { loadSelectedPlot() }
        findViewById<Button>(R.id.btnClearPlotHistory).setOnClickListener { confirmClearPlotHistory() }

        setupChartAppearance()
        reloadPlotNames()
    }

    private fun reloadPlotNames() {
        plotNames = dbHelper.getDistinctPlotNames()
        if (plotNames.isEmpty()) {
            spinnerPlotName.adapter = ArrayAdapter(
                this, android.R.layout.simple_spinner_dropdown_item, listOf("אין עדיין חלקות שמורות")
            )
            tvPlotHistoryStatus.text = "לא נשמרו עדיין מדידות במצב חלקות"
            tablePlotHistory.let { while (it.childCount > 1) it.removeViewAt(1) }
            chartPlotHistory.clear()
            chartPlotHistory.invalidate()
            return
        }
        spinnerPlotName.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, plotNames
        )
        loadSelectedPlot()
    }

    private fun loadSelectedPlot() {
        if (plotNames.isEmpty()) return
        val plotName = plotNames.getOrNull(spinnerPlotName.selectedItemPosition) ?: return
        val visits = dbHelper.queryPlotVisits(plotName)
        tvPlotHistoryStatus.text = if (visits.isEmpty()) {
            "אין ביקורים שמורים לחלקה זו"
        } else {
            "${visits.size} ביקורים שמורים לחלקה \"$plotName\""
        }
        populateTable(visits)
        populateChart(visits)
    }

    private fun populateTable(visits: List<PlotVisitRow>) {
        while (tablePlotHistory.childCount > 1) {
            tablePlotHistory.removeViewAt(1)
        }
        for ((index, visit) in visits.withIndex()) {
            val tableRow = TableRow(this).apply {
                if (index % 2 == 1) setBackgroundColor(Color.parseColor("#F5F5F5"))
            }

            fun cell(text: String, minWidthDp: Int): TextView = TextView(this).apply {
                this.text = text
                textSize = 12f
                setPadding(dp(6), dp(6), dp(6), dp(6))
                minWidth = dp(minWidthDp)
                gravity = Gravity.CENTER
            }

            tableRow.addView(cell(rowDateFormat.format(visit.startMillis), 130))
            tableRow.addView(cell(visit.sampleCount.toString(), 50))
            tableRow.addView(cell("%.1f".format(visit.temperatureC), 60))
            tableRow.addView(cell("%.1f".format(visit.moisturePercent), 60))
            tableRow.addView(cell("%.0f".format(visit.ecUsCm), 60))
            tableRow.addView(cell("%.0f".format(visit.salinityMgL), 60))
            tableRow.addView(cell("%.0f".format(visit.nitrogenMgKg), 50))
            tableRow.addView(cell("%.0f".format(visit.phosphorusMgKg), 50))
            tableRow.addView(cell("%.0f".format(visit.potassiumMgKg), 50))
            tableRow.addView(cell("%.2f".format(visit.ph), 60))

            tablePlotHistory.addView(tableRow)
        }
    }

    private fun setupChartAppearance() {
        chartPlotHistory.description.isEnabled = false
        chartPlotHistory.legend.apply {
            isEnabled = true
            verticalAlignment = Legend.LegendVerticalAlignment.BOTTOM
            horizontalAlignment = Legend.LegendHorizontalAlignment.CENTER
            orientation = Legend.LegendOrientation.HORIZONTAL
            textSize = 9f
        }
        chartPlotHistory.axisRight.isEnabled = false
        chartPlotHistory.xAxis.granularity = 1f
    }

    /** X-axis is just the visit index (1 point per visit, however many days apart), not raw time. */
    private fun populateChart(visits: List<PlotVisitRow>) {
        if (visits.isEmpty()) {
            chartPlotHistory.clear()
            chartPlotHistory.invalidate()
            return
        }

        fun series(label: String, colorHex: String, extractor: (PlotVisitRow) -> Float): LineDataSet {
            val entries = visits.mapIndexed { i, visit -> Entry(i.toFloat(), extractor(visit)) }
            return LineDataSet(entries, label).apply {
                color = Color.parseColor(colorHex)
                setCircleColor(Color.parseColor(colorHex))
                circleRadius = 3f
                lineWidth = 1.5f
                setDrawValues(false)
            }
        }

        val dataSets = listOf(
            series("Temp", "#F5A328") { it.temperatureC.toFloat() },
            series("Moisture", "#50A0F0") { it.moisturePercent.toFloat() },
            series("EC", "#AA8CE1") { it.ecUsCm.toFloat() },
            series("Salinity", "#78909C") { it.salinityMgL.toFloat() },
            series("N", "#8BC34A") { it.nitrogenMgKg.toFloat() },
            series("P", "#29BED2") { it.phosphorusMgKg.toFloat() },
            series("K", "#5B7CE1") { it.potassiumMgKg.toFloat() },
            series("pH", "#FDC618") { it.ph.toFloat() }
        )

        chartPlotHistory.xAxis.valueFormatter = object : ValueFormatter() {
            override fun getFormattedValue(value: Float): String {
                val i = value.toInt()
                return visits.getOrNull(i)?.let { rowDateFormat.format(it.startMillis) } ?: ""
            }
        }

        chartPlotHistory.data = LineData(dataSets)
        chartPlotHistory.invalidate()
    }

    private fun confirmClearPlotHistory() {
        if (plotNames.isEmpty()) return
        val plotName = plotNames.getOrNull(spinnerPlotName.selectedItemPosition) ?: return
        AlertDialog.Builder(this)
            .setTitle("מחיקת היסטוריית חלקה")
            .setMessage("האם למחוק לצמיתות את כל הביקורים השמורים של חלקה \"$plotName\"? לא ניתן לשחזר פעולה זו.")
            .setPositiveButton("מחק") { _, _ ->
                val removed = dbHelper.clearPlotVisits(plotName)
                Toast.makeText(this, "נמחקו $removed ביקורים", Toast.LENGTH_SHORT).show()
                reloadPlotNames()
            }
            .setNegativeButton("ביטול", null)
            .show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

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
