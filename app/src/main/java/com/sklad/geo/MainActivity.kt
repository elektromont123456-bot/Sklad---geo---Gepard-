package com.sklad.geo

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.*
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.*
import kotlin.math.*

data class CargoPoint(
    val id: String,
    val client: String,
    val itemType: String,
    val yard: Int,
    val lat: Double,
    val lon: Double,
    var lastSpokenMs: Long = 0L
)

class MainActivity : AppCompatActivity(), LocationListener, SensorEventListener, TextToSpeech.OnInitListener {

    private lateinit var locationManager: LocationManager
    private lateinit var sensorManager: SensorManager
    private lateinit var tts: TextToSpeech
    private var ttsReady = false

    private val points = mutableListOf<CargoPoint>()

    private var fusedLat = 0.0
    private var fusedLon = 0.0
    private var hasLocation = false
    private var lastGpsAccuracy = 999f
    private var lastProvider = "нет"

    private var stepSensor: Sensor? = null
    private var rotationSensor: Sensor? = null
    private var hasStepPermission = false
    private var currentAzimuthRad = 0f
    private var totalSteps = 0
    private val stepLengthMeters = 0.72

    private lateinit var statusText: TextView
    private val yardMaps = mutableListOf<YardMapView>()
    private lateinit var listContainer: LinearLayout

    private val speakRadiusMeters = 1.0
    private val speakCooldownMs = 15_000L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        tts = TextToSpeech(this, this)
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        stepSensor = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)
        rotationSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

        loadPoints()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 24, 16, 16)
            setBackgroundColor(Color.parseColor("#E2E8F0"))
        }

        val header = TextView(this).apply {
            text = "Склад-Гео: 4 площадки"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#0F172A"))
        }
        root.addView(header)

        statusText = TextView(this).apply {
            text = "Запуск датчиков..."
            textSize = 12f
            setTextColor(Color.parseColor("#334155"))
            setPadding(0, 4, 0, 8)
            setOnLongClickListener {
                showManualCoordDialog()
                true
            }
        }
        root.addView(statusText)

        val gridRow1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 310)
        }
        val gridRow2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 310).apply {
                topMargin = 8
            }
        }

        for (i in 1..4) {
            val mapView = YardMapView(this, i).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (i == 1 || i == 3) rightMargin = 8
                }
            }
            yardMaps.add(mapView)
            if (i <= 2) gridRow1.addView(mapView) else gridRow2.addView(mapView)
        }
        root.addView(gridRow1)
        root.addView(gridRow2)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = 10
                bottomMargin = 8
            }
        }

        val addBtn = Button(this).apply {
            text = "+ Добавить метку"
            setBackgroundColor(Color.parseColor("#2563EB"))
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = 6 }
            setOnClickListener { showAddDialog() }
        }

        val testVoiceBtn = Button(this).apply {
            text = "Тест голоса"
            setBackgroundColor(Color.parseColor("#0F766E"))
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setOnClickListener { speakText("Проверка голоса. Склад Гео готов к работе.") }
        }
        btnRow.addView(addBtn)
        btnRow.addView(testVoiceBtn)
        root.addView(btnRow)

        val scrollView = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        listContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scrollView.addView(listContainer)
        root.addView(scrollView)

        setContentView(root)
        checkPermissions()
        refreshUI()
    }

    private fun checkPermissions() {
        val perms = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            perms.add(Manifest.permission.ACTIVITY_RECOGNITION)
        }
        val missing = perms.filter {
            ActivityCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 1001)
        } else {
            startSensorsAndGps()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        startSensorsAndGps()
    }

    @SuppressLint("MissingPermission")
    private fun startSensorsAndGps() {
        val fineOk = ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarseOk = ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        hasStepPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ActivityCompat.checkSelfPermission(this, Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED
        } else true

        if (!fineOk && !coarseOk) {
            statusText.text = "Нет прав на гео! Выдайте разрешение в настройках."
            return
        }

        val providers = listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER
        )

        var bestLast: Location? = null
        for (provider in providers) {
            try {
                if (locationManager.isProviderEnabled(provider) || provider == LocationManager.PASSIVE_PROVIDER) {
                    val minTime = if (provider == LocationManager.GPS_PROVIDER) 500L else 1500L
                    locationManager.requestLocationUpdates(provider, minTime, 0.5f, this)
                    val last = locationManager.getLastKnownLocation(provider)
                    if (last != null && (bestLast == null || last.time > bestLast.time)) {
                        bestLast = last
                    }
                }
            } catch (_: Exception) {}
        }

        if (bestLast != null) {
            onLocationChanged(bestLast)
        }

        if (hasStepPermission) {
            stepSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
        }
        rotationSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }

        updateStatusAndCheck()
    }

    override fun onLocationChanged(location: Location) {
        lastGpsAccuracy = if (location.hasAccuracy()) location.accuracy else 50f
        lastProvider = location.provider ?: "geo"
        if (!hasLocation) {
            fusedLat = location.latitude
            fusedLon = location.longitude
            hasLocation = true
        } else {
            val weight = when {
                lastGpsAccuracy <= 3f -> 0.65
                lastGpsAccuracy <= 10f -> 0.35
                else -> 0.15
            }
            fusedLat += (location.latitude - fusedLat) * weight
            fusedLon += (location.longitude - fusedLon) * weight
        }
        updateStatusAndCheck()
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ROTATION_VECTOR -> {
                val rotMatrix = FloatArray(9)
                SensorManager.getRotationMatrixFromVector(rotMatrix, event.values)
                val orientation = FloatArray(3)
                SensorManager.getOrientation(rotMatrix, orientation)
                currentAzimuthRad = orientation[0]
            }
            Sensor.TYPE_STEP_DETECTOR -> {
                totalSteps++
                applyStepOffset()
            }
            Sensor.TYPE_STEP_COUNTER -> {
                val count = event.values.firstOrNull()?.toInt() ?: return
                if (totalSteps == 0) {
                    totalSteps = 1
                } else {
                    totalSteps = count
                }
                applyStepOffset()
            }
        }
    }

    private fun applyStepOffset() {
        if (hasLocation) {
            val dNorth = stepLengthMeters * cos(currentAzimuthRad.toDouble())
            val dEast = stepLengthMeters * sin(currentAzimuthRad.toDouble())
            fusedLat += dNorth / 111320.0
            fusedLon += dEast / (111320.0 * cos(Math.toRadians(fusedLat)))
        }
        updateStatusAndCheck()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun updateStatusAndCheck() {
        val gpsEnabled = locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)
        val netEnabled = locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        val deg = ((Math.toDegrees(currentAzimuthRad.toDouble()) + 360) % 360).roundToInt()

        val locPart = if (hasLocation) {
            "$lastProvider ±${lastGpsAccuracy.roundToInt()} м"
        } else {
            "нет фикса (GPS:${if (gpsEnabled) "вкл" else "выкл"}, Сеть:${if (netEnabled) "вкл" else "выкл"})"
        }
        val stepPart = when {
            stepSensor == null -> "шагомера нет"
            !hasStepPermission -> "нет прав шагов"
            else -> "шагов: $totalSteps"
        }
        statusText.text = "$locPart | $stepPart | Азимут: $deg° | Меток: ${points.size}"
        checkProximityAndSpeak()
        refreshUI()
    }

    private fun showManualCoordDialog() {
        val latInput = EditText(this).apply { hint = "Широта (напр. 45.35)" }
        val lonInput = EditText(this).apply { hint = "Долгота (напр. 28.83)" }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 20, 40, 10)
            addView(latInput)
            addView(lonInput)
        }
        AlertDialog.Builder(this)
            .setTitle("Задать точку вручную")
            .setView(box)
            .setPositiveButton("Применить") { _, _ ->
                val lat = latInput.text.toString().toDoubleOrNull()
                val lon = lonInput.text.toString().toDoubleOrNull()
                if (lat != null && lon != null) {
                    fusedLat = lat
                    fusedLon = lon
                    lastGpsAccuracy = 10f
                    lastProvider = "ручной"
                    hasLocation = true
                    updateStatusAndCheck()
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun checkProximityAndSpeak() {
        if (!hasLocation || !ttsReady) return
        val now = System.currentTimeMillis()
        for (p in points) {
            val dist = distanceMeters(fusedLat, fusedLon, p.lat, p.lon)
            if (dist <= speakRadiusMeters && (now - p.lastSpokenMs > speakCooldownMs)) {
                p.lastSpokenMs = now
                speakText("Найдено. Клиент ${p.client}. Товар: ${p.itemType}. Площадка номер ${p.yard}.")
            }
        }
    }

    private fun speakText(text: String) {
        if (!ttsReady) return
        tts.speak(text, TextToSpeech.QUEUE_ADD, null, UUID.randomUUID().toString())
    }

    private fun showAddDialog() {
        if (!hasLocation) {
            Toast.makeText(this, "Нет координат. Включите сеть/GPS или зажмите строку статуса.", Toast.LENGTH_LONG).show()
            return
        }

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 20, 40, 10)
        }

        val clientInput = EditText(this).apply { hint = "Фамилия клиента" }
        val typeInput = EditText(this).apply { hint = "Тип товара (напр. Металлочерепица)" }

        val yardLabel = TextView(this).apply {
            text = "Выберите площадку (1–4):"
            setPadding(0, 12, 0, 4)
        }
        val yardSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("Площадка 1", "Площадка 2", "Площадка 3", "Площадка 4")
            )
        }

        layout.addView(clientInput)
        layout.addView(typeInput)
        layout.addView(yardLabel)
        layout.addView(yardSpinner)

        AlertDialog.Builder(this)
            .setTitle("Новая метка (точность ±${lastGpsAccuracy.roundToInt()} м)")
            .setView(layout)
            .setPositiveButton("Сохранить") { _, _ ->
                val client = clientInput.text.toString().trim().ifEmpty { "Без фамилии" }
                val type = typeInput.text.toString().trim().ifEmpty { "Товар" }
                val yard = yardSpinner.selectedItemPosition + 1

                points.add(
                    CargoPoint(
                        id = UUID.randomUUID().toString(),
                        client = client,
                        itemType = type,
                        yard = yard,
                        lat = fusedLat,
                        lon = fusedLon
                    )
                )
                savePoints()
                refreshUI()
                Toast.makeText(this, "Сохранено на Площадку $yard", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun refreshUI() {
        for (i in 0..3) {
            val yardNum = i + 1
            yardMaps[i].updateData(
                hasLoc = hasLocation,
                userLat = fusedLat,
                userLon = fusedLon,
                pts = points.filter { it.yard == yardNum }
            )
        }

        listContainer.removeAllViews()
        val sorted = if (hasLocation) {
            points.sortedBy { distanceMeters(fusedLat, fusedLon, it.lat, it.lon) }
        } else points

        if (sorted.isEmpty()) {
            listContainer.addView(TextView(this).apply {
                text = "Нет меток. Встаньте у товара и нажмите «+ Добавить метку»."
                gravity = Gravity.CENTER
                setPadding(16, 24, 16, 16)
            })
            return
        }

        for (p in sorted) {
            val distStr = if (hasLocation) {
                val d = distanceMeters(fusedLat, fusedLon, p.lat, p.lon)
                if (d < 10) String.format(Locale.US, "%.1f м", d) else "${d.roundToInt()} м"
            } else "— м"

            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setBackgroundColor(Color.WHITE)
                setPadding(20, 14, 20, 14)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 8 }
            }

            val info = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            info.addView(TextView(this).apply {
                text = "[Пл.${p.yard}] ${p.client} — ${p.itemType}"
                textSize = 15f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#0F172A"))
            })
            info.addView(TextView(this).apply {
                text = "До товара: $distStr"
                textSize = 13f
                setTextColor(Color.parseColor("#2563EB"))
            })

            val delBtn = Button(this).apply {
                text = "✕"
                setBackgroundColor(Color.TRANSPARENT)
                setTextColor(Color.parseColor("#DC2626"))
                setOnClickListener {
                    points.removeAll { it.id == p.id }
                    savePoints()
                    refreshUI()
                }
            }
            card.addView(info)
            card.addView(delBtn)
            listContainer.addView(card)
        }
    }

    private fun savePoints() {
        val arr = JSONArray()
        for (p in points) {
            arr.put(JSONObject().apply {
                put("id", p.id)
                put("client", p.client)
                put("itemType", p.itemType)
                put("yard", p.yard)
                put("lat", p.lat)
                put("lon", p.lon)
            })
        }
        getSharedPreferences("sklad_geo_4", Context.MODE_PRIVATE).edit().putString("points", arr.toString()).apply()
    }

    private fun loadPoints() {
        val raw = getSharedPreferences("sklad_geo_4", Context.MODE_PRIVATE).getString("points", null) ?: return
        try {
            val arr = JSONArray(raw)
            points.clear()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                points.add(CargoPoint(
                    id = o.getString("id"),
                    client = o.getString("client"),
                    itemType = o.getString("itemType"),
                    yard = o.optInt("yard", 1),
                    lat = o.getDouble("lat"),
                    lon = o.getDouble("lon")
                ))
            }
        } catch (_: Exception) {}
    }

    private fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val res = FloatArray(1)
        Location.distanceBetween(lat1, lon1, lat2, lon2, res)
        return res[0].toDouble()
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val locale = Locale("ru", "RU")
            tts.language = locale
            tts.setSpeechRate(0.90f)
            tts.setPitch
