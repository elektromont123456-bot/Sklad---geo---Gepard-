package com.sklad.geo

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.*
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.*
import kotlin.math.*

data class CargoPoint(
    val id: String,
    val client: String,
    val itemType: String,
    val yard: Int,
    val lat: Double,
    val lon: Double,
    val photoPath: String = "",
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

    // Переменные для съёмки талона
    private var pendingPhotoPath: String = ""
    private var pendingPhotoUri: Uri? = null
    private var dialogPhotoPreview: ImageView? = null

    private val takePictureLauncher = registerForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        if (success && pendingPhotoPath.isNotEmpty()) {
            val bmp = decodeScaledBitmap(pendingPhotoPath, 400)
            dialogPhotoPreview?.setImageBitmap(bmp)
            dialogPhotoPreview?.visibility = View.VISIBLE
            Toast.makeText(this, "Талон сфотографирован", Toast.LENGTH_SHORT).show()
        } else {
            pendingPhotoPath = ""
        }
    }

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
            text = "Склад Гепард: 4 площадки"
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
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 300)
        }
        val gridRow2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 300).apply {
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
            text = "+ Метка / Талон"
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
            setOnClickListener { speakText("Проверка голоса. Склад Гепард готов к работе.") }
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
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.CAMERA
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
                totalSteps = if (totalSteps == 0) 1 else count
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

    private fun launchTalonCamera() {
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), 1002)
            Toast.makeText(this, "Разрешите доступ к камере и нажмите ещё раз", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val dir = File(filesDir, "talons").apply { if (!exists()) mkdirs() }
            val photoFile = File(dir, "talon_${System.currentTimeMillis()}.jpg")
            pendingPhotoPath = photoFile.absolutePath
            pendingPhotoUri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", photoFile)
            takePictureLauncher.launch(pendingPhotoUri!!)
        } catch (e: Exception) {
            Toast.makeText(this, "Ошибка камеры: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun checkProximityAndSpeak() {
        if (!hasLocation || !ttsReady) return
        val now = System.currentTimeMillis()
        for (p in points) {
            val dist = distanceMeters(fusedLat, fusedLon, p.lat, p.lon)
            if (dist <= speakRadiusMeters && (now - p.lastSpokenMs > speakCooldownMs)) {
                p.lastSpokenMs = now
                speakText("Склад Гепард. Клиент ${p.client}. Товар: ${p.itemType}. Площадка номер ${p.yard}.")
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

        pendingPhotoPath = ""

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 20, 40, 10)
        }

        val clientInput = EditText(this).apply { hint = "Фамилия клиента (с талона)" }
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

        val camBtn = Button(this).apply {
            text = "📷 Сфотографировать талон"
            setBackgroundColor(Color.parseColor("#D97706"))
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 16 }
            setOnClickListener { launchTalonCamera() }
        }

        val preview = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 240
            ).apply { topMargin = 12 }
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
        }
        dialogPhotoPreview = preview

        layout.addView(clientInput)
        layout.addView(typeInput)
        layout.addView(yardLabel)
        layout.addView(yardSpinner)
        layout.addView(camBtn)
        layout.addView(preview)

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
                        lon = fusedLon,
                        photoPath = pendingPhotoPath
                    )
                )
                savePoints()
                refreshUI()
                Toast.makeText(this, "Сохранено на Площадку $yard", Toast.LENGTH_SHORT).show()
                dialogPhotoPreview = null
            }
            .setNegativeButton("Отмена") { _, _ -> dialogPhotoPreview = null }
            .show()
    }

    private fun showFullPhotoDialog(point: CargoPoint) {
        if (point.photoPath.isEmpty()) return
        val file = File(point.photoPath)
        if (!file.exists()) {
            Toast.makeText(this, "Фото талона не найдено", Toast.LENGTH_SHORT).show()
            return
        }
        val bmp = decodeScaledBitmap(point.photoPath, 1024)
        val img = ImageView(this).apply {
            setImageBitmap(bmp)
            adjustViewBounds = true
            setPadding(16, 16, 16, 16)
        }
        AlertDialog.Builder(this)
            .setTitle("${point.client} — ${point.itemType} (Пл.${point.yard})")
            .setView(img)
            .setPositiveButton("Закрыть", null)
            .show()
    }

    private fun decodeScaledBitmap(path: String, maxSize: Int): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, opts)
        var sample = 1
        while (opts.outWidth / sample > maxSize || opts.outHeight / sample > maxSize) {
            sample *= 2
        }
        return BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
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

        listContain
