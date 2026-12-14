package com.agsense.soilsensor

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Stores historical sensor readings, keyed by the sensor's stable device
 * key (VID:PID [+ serial]), using a plain SQLite table (no Room/annotation
 * processing, to keep the build simple and dependency-light).
 *
 * One row per saved sample. Rows accumulate indefinitely across every field
 * visit to every sensor - there is currently no automatic cleanup/rotation
 * of old data, so storage will grow over time; worth revisiting if the
 * database gets large after months of use.
 */
class SensorHistoryDbHelper(context: Context) :
    SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    companion object {
        private const val DB_NAME = "sensor_history.db"
        private const val DB_VERSION = 2
        const val TABLE_READINGS = "readings"
        const val TABLE_PLOT_VISITS = "plot_visits"
    }

    override fun onCreate(db: SQLiteDatabase) {
        createReadingsTable(db)
        createPlotVisitsTable(db)
    }

    private fun createReadingsTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TABLE_READINGS (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                sensor_key TEXT NOT NULL,
                timestamp INTEGER NOT NULL,
                temperature REAL NOT NULL,
                moisture REAL NOT NULL,
                ec INTEGER NOT NULL,
                salinity INTEGER NOT NULL,
                nitrogen INTEGER NOT NULL,
                phosphorus INTEGER NOT NULL,
                potassium INTEGER NOT NULL,
                ph REAL NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_sensor_time ON $TABLE_READINGS(sensor_key, timestamp)")
    }

    /**
     * One row per plot "visit": the worker starts a measurement when the probe goes into the
     * ground at that plot and stops it (saving) right before pulling it out to walk to the next
     * plot. We store only the averaged values over that window, so the brief in-air readings
     * while walking between plots are never part of the saved numbers (they simply fall outside
     * any Start/Stop window and are never added to the average).
     */
    private fun createPlotVisitsTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TABLE_PLOT_VISITS (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                plot_name TEXT NOT NULL,
                sensor_key TEXT,
                start_timestamp INTEGER NOT NULL,
                end_timestamp INTEGER NOT NULL,
                sample_count INTEGER NOT NULL,
                temperature REAL NOT NULL,
                moisture REAL NOT NULL,
                ec REAL NOT NULL,
                salinity REAL NOT NULL,
                nitrogen REAL NOT NULL,
                phosphorus REAL NOT NULL,
                potassium REAL NOT NULL,
                ph REAL NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_plot_name_time ON $TABLE_PLOT_VISITS(plot_name, start_timestamp)")
    }

    /** Non-destructive: adding the new Plot Mode table must never wipe already-saved continuous history. */
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            createPlotVisitsTable(db)
        }
    }

    fun insertReading(sensorKey: String, reading: SoilSensorReading) {
        val values = ContentValues().apply {
            put("sensor_key", sensorKey)
            put("timestamp", reading.timestampMillis)
            put("temperature", reading.temperatureC)
            put("moisture", reading.moisturePercent)
            put("ec", reading.ecUsCm)
            put("salinity", reading.salinityMgL)
            put("nitrogen", reading.nitrogenMgKg)
            put("phosphorus", reading.phosphorusMgKg)
            put("potassium", reading.potassiumMgKg)
            put("ph", reading.ph)
        }
        writableDatabase.insert(TABLE_READINGS, null, values)
    }

    /** Returns saved readings for one sensor within [fromMillis, toMillis], oldest first. */
    fun queryReadings(sensorKey: String, fromMillis: Long, toMillis: Long): List<HistoryRow> {
        val results = mutableListOf<HistoryRow>()
        val cursor = readableDatabase.query(
            TABLE_READINGS,
            null,
            "sensor_key = ? AND timestamp BETWEEN ? AND ?",
            arrayOf(sensorKey, fromMillis.toString(), toMillis.toString()),
            null, null,
            "timestamp ASC"
        )
        cursor.use {
            while (it.moveToNext()) {
                results.add(
                    HistoryRow(
                        timestampMillis = it.getLong(it.getColumnIndexOrThrow("timestamp")),
                        temperatureC = it.getDouble(it.getColumnIndexOrThrow("temperature")),
                        moisturePercent = it.getDouble(it.getColumnIndexOrThrow("moisture")),
                        ecUsCm = it.getInt(it.getColumnIndexOrThrow("ec")),
                        salinityMgL = it.getInt(it.getColumnIndexOrThrow("salinity")),
                        nitrogenMgKg = it.getInt(it.getColumnIndexOrThrow("nitrogen")),
                        phosphorusMgKg = it.getInt(it.getColumnIndexOrThrow("phosphorus")),
                        potassiumMgKg = it.getInt(it.getColumnIndexOrThrow("potassium")),
                        ph = it.getDouble(it.getColumnIndexOrThrow("ph"))
                    )
                )
            }
        }
        return results
    }

    /** Deletes all saved history rows for one sensor. Returns the number of rows removed. */
    fun clearReadings(sensorKey: String): Int {
        return writableDatabase.delete(TABLE_READINGS, "sensor_key = ?", arrayOf(sensorKey))
    }

    /** Deletes all saved history rows for every sensor. Returns the number of rows removed. */
    fun clearAllReadings(): Int {
        return writableDatabase.delete(TABLE_READINGS, null, null)
    }

    /** Saves one averaged plot "visit" (see createPlotVisitsTable doc for what that means). */
    fun insertPlotVisit(
        plotName: String,
        sensorKey: String?,
        startMillis: Long,
        endMillis: Long,
        sampleCount: Int,
        temperatureC: Double,
        moisturePercent: Double,
        ecUsCm: Double,
        salinityMgL: Double,
        nitrogenMgKg: Double,
        phosphorusMgKg: Double,
        potassiumMgKg: Double,
        ph: Double
    ) {
        val values = ContentValues().apply {
            put("plot_name", plotName)
            put("sensor_key", sensorKey)
            put("start_timestamp", startMillis)
            put("end_timestamp", endMillis)
            put("sample_count", sampleCount)
            put("temperature", temperatureC)
            put("moisture", moisturePercent)
            put("ec", ecUsCm)
            put("salinity", salinityMgL)
            put("nitrogen", nitrogenMgKg)
            put("phosphorus", phosphorusMgKg)
            put("potassium", potassiumMgKg)
            put("ph", ph)
        }
        writableDatabase.insert(TABLE_PLOT_VISITS, null, values)
    }

    /** Every distinct plot name ever saved, most recently used first (for the autocomplete field). */
    fun getDistinctPlotNames(): List<String> {
        val names = mutableListOf<String>()
        val cursor = readableDatabase.rawQuery(
            "SELECT plot_name, MAX(start_timestamp) AS last_used FROM $TABLE_PLOT_VISITS " +
                "GROUP BY plot_name ORDER BY last_used DESC",
            null
        )
        cursor.use {
            while (it.moveToNext()) {
                names.add(it.getString(it.getColumnIndexOrThrow("plot_name")))
            }
        }
        return names
    }

    /** All saved visits to one plot, across every day it was measured, oldest first. */
    fun queryPlotVisits(plotName: String): List<PlotVisitRow> {
        val results = mutableListOf<PlotVisitRow>()
        val cursor = readableDatabase.query(
            TABLE_PLOT_VISITS,
            null,
            "plot_name = ?",
            arrayOf(plotName),
            null, null,
            "start_timestamp ASC"
        )
        cursor.use {
            while (it.moveToNext()) {
                results.add(
                    PlotVisitRow(
                        plotName = it.getString(it.getColumnIndexOrThrow("plot_name")),
                        startMillis = it.getLong(it.getColumnIndexOrThrow("start_timestamp")),
                        endMillis = it.getLong(it.getColumnIndexOrThrow("end_timestamp")),
                        sampleCount = it.getInt(it.getColumnIndexOrThrow("sample_count")),
                        temperatureC = it.getDouble(it.getColumnIndexOrThrow("temperature")),
                        moisturePercent = it.getDouble(it.getColumnIndexOrThrow("moisture")),
                        ecUsCm = it.getDouble(it.getColumnIndexOrThrow("ec")),
                        salinityMgL = it.getDouble(it.getColumnIndexOrThrow("salinity")),
                        nitrogenMgKg = it.getDouble(it.getColumnIndexOrThrow("nitrogen")),
                        phosphorusMgKg = it.getDouble(it.getColumnIndexOrThrow("phosphorus")),
                        potassiumMgKg = it.getDouble(it.getColumnIndexOrThrow("potassium")),
                        ph = it.getDouble(it.getColumnIndexOrThrow("ph"))
                    )
                )
            }
        }
        return results
    }

    /** Deletes all saved visits for one plot. Returns the number of rows removed. */
    fun clearPlotVisits(plotName: String): Int {
        return writableDatabase.delete(TABLE_PLOT_VISITS, "plot_name = ?", arrayOf(plotName))
    }
}

/** One historical row read back from storage (same shape as SoilSensorReading, plus its saved timestamp). */
data class HistoryRow(
    val timestampMillis: Long,
    val temperatureC: Double,
    val moisturePercent: Double,
    val ecUsCm: Int,
    val salinityMgL: Int,
    val nitrogenMgKg: Int,
    val phosphorusMgKg: Int,
    val potassiumMgKg: Int,
    val ph: Double
)

/**
 * One saved visit to a plot (Plot Mode): the averaged readings from one Start→Stop measurement
 * window at that plot, with the air-transit readings between plots already excluded (they were
 * simply never part of any window).
 */
data class PlotVisitRow(
    val plotName: String,
    val startMillis: Long,
    val endMillis: Long,
    val sampleCount: Int,
    val temperatureC: Double,
    val moisturePercent: Double,
    val ecUsCm: Double,
    val salinityMgL: Double,
    val nitrogenMgKg: Double,
    val phosphorusMgKg: Double,
    val potassiumMgKg: Double,
    val ph: Double
)
