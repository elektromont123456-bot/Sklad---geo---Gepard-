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
    val yard: Int, // 1, 2, 3 или 4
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

    // Фильтрованные координаты (GPS + шагомер)
    private var fusedLat = 0.0
    private var fusedLon = 0.0
    private var hasLocation = false
    private var lastGpsAccuracy = 999f

    // Датчики шагомера и компаса
    private var stepSensor: Sensor? = null
    private var rotationSensor: Sensor? = null
    private var currentAzimuthRad = 0f
    private var totalSteps = 0
    private val stepLengthMeters = 0.72 // Длина шага в метрах

    // Элементы интерфейса
    private lateinit var statusText: TextView
    private val yardMaps = mutableListOf<YardMapView>()
    private lateinit var listContainer: LinearLayout

    // Настройки озвучки
    private val speakRadiusMeters = 1.0 // Срабатывание с 1 метра
    private val speakCooldownMs = 15_000L // Повтор не чаще чем раз в 15 сек

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        tts = TextToSpeech(this, this)
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        stepSensor = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)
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
            text = "Ожидание GPS и шагомера..."
            textSize = 12f
            setTextColor(Color.parseColor("#334155"))
            setPadding(0, 4, 0, 8)
        }
        root.addView(statusText)

        // Сетка 2x2: Четыре карты площадок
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

        // Кнопки управления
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

        // Список всех меток снизу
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
        try {
            locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 500L, 0.5f, this)
            val last = locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
            if (last != null) onLocationChanged(last)
        } catch (_: Exception) {}

        stepSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST) }
        rotationSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
    }

    override fun onLocationChanged(location: Location) {
        lastGpsAccuracy = location.accuracy
        // Фильтр: отбрасываем грубые скачки, если уже есть нормальная точка
        if (!hasLocation) {
            fusedLat = location.latitude
            fusedLon = location.longitude
            hasLocation = true
        } else {
            // Плавное сглаживание: чем выше точность GPS, тем больше ему верим
            val weight = when {
                location.accuracy <= 3f -> 0.65
                location.accuracy <= 6f -> 0.35
                else -> 0.12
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
                if (hasLocation) {
                    // Дублируем перемещение по шагомеру и направлению компаса
                    val dNorth = stepLengthMeters * cos(currentAzimuthRad.toDouble())
                    val dEast = stepLengthMeters * sin(currentAzimuthRad.toDouble())
                    fusedLat += dNorth / 111320.0
                    fusedLon += dEast / (111320.0 * cos(Math.toRadians(fusedLat)))
                    updateStatusAndCheck()
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun updateStatusAndCheck() {
        val deg = ((Math.toDegrees(currentAzimuthRad.toDouble()) + 360) % 360).roundToInt()
        statusText.text = "GPS ±${lastGpsAccuracy.roundToInt()} м | Шагов: $totalSteps | Азимут: $deg° | Меток: ${points.size}"
        checkProximityAndSpeak()
        refreshUI()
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
            Toast.makeText(this, "Дождитесь сигнала GPS на улице", Toast.LENGTH_SHORT).show()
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
            tts.setSpeechRate(0.90f) // Чуть медленнее для максимальной разборчивости на улице
            tts.setPitch(1.0f)
            // Выбор лучшего качественного голоса (если установлен пакет Google TTS)
            val bestVoice = tts.voices?.firstOrNull {
                it.locale.language == "ru" && !it.isNetworkConnectionRequired && it.quality >= 400
            } ?: tts.voices?.firstOrNull { it.locale.language == "ru" }
            if (bestVoice != null) tts.voice = bestVoice
            ttsReady = true
        }
    }

    override fun onDestroy() {
        sensorManager.unregisterListener(this)
        if (::tts.isInitialized) {
            tts.stop()
            tts.shutdown()
        }
        super.onDestroy()
    }
}

class YardMapView(context: Context, private val yardNumber: Int) : View(context) {
    private var hasLoc = false
    private var userLat = 0.0
    private var userLon = 0.0
    private var points: List<CargoPoint> = emptyList()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#0F172A") }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1E293B")
        strokeWidth = 2f
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F8FAFC")
        textSize = 26f
        typeface = Typeface.DEFAULT_BOLD
    }
    private val pointPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#38BDF8") }
    private val userPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#22C55E") }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 22f
    }

    fun updateData(hasLoc: Boolean, userLat: Double, userLon: Double, pts: List<CargoPoint>) {
        this.hasLoc = hasLoc
        this.userLat = userLat
        this.userLon = userLon
        this.points = pts
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()

        canvas.drawRoundRect(0f, 0f, w, h, 16f, 16f, bgPaint)
        // Сетка
        canvas.drawLine(w / 2f, 0f, w / 2f, h, gridPaint)
        canvas.drawLine(0f, h / 2f, w, h / 2f, gridPaint)

        canvas.drawText("Площадка $yardNumber (${points.size})", 14f, 30f, titlePaint)

        if (points.isEmpty() && !hasLoc) return

        // Центр карты: либо среднее между метками площадки, либо позиция пользователя
        val centerLat = if (points.isNotEmpty()) points.map { it.lat }.average() else userLat
        val centerLon = if (points.isNotEmpty()) points.map { it.lon }.average() else userLon
        val scaleMeters = 45f // Видимый радиус карты одной площадки (45 м)
        val cx = w / 2f
        val cy = h / 2f + 12f
        val maxR = min(w, h) / 2f - 28f

        for (p in points) {
            val dy = (p.lat - centerLat) * 111320.0
            val dx = (p.lon - centerLon) * 111320.0 * cos(Math.toRadians(centerLat))
            val px = (cx + (dx / scaleMeters) * maxR).toFloat().coerceIn(16f, w - 16f)
            val py = (cy - (dy / scaleMeters) * maxR).toFloat().coerceIn(44f, h - 16f)

            canvas.drawCircle(px, py, 8f, pointPaint)
            canvas.drawText(p.client.take(10), px + 10f, py + 7f, labelPaint)
        }

        if (hasLoc) {
            val dy = (userLat - centerLat) * 111320.0
            val dx = (userLon - centerLon) * 111320.0 * cos(Math.toRadians(centerLat))
            val dist = hypot(dx, dy)
            if (dist <= scaleMeters * 1.4) {
                val ux = (cx + (dx / scaleMeters) * maxR).toFloat().coerceIn(12f, w - 12f)
                val uy = (cy - (dy / scaleMeters) * maxR).toFloat().coerceIn(40f, h - 12f)
                canvas.drawCircle(ux, uy, 8f, userPaint)
            }
        }
    }
}
