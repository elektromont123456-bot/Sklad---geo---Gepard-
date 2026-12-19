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
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.view.MotionEvent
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
    val row: Int,
    val col: Int,
    val lat: Double,
    val lon: Double,
    val photoPath: String = "",
    var lastSpokenMs: Long = 0L
)

data class GridCellItem(
    val yard: Int,
    val row: Int,
    val col: Int,
    var client: String = "",
    var itemType: String = "",
    var photoPath: String = ""
) {
    val isOccupied: Boolean
        get() = client.isNotBlank() || itemType.isNotBlank() || photoPath.isNotBlank()
}

class MainActivity : AppCompatActivity(), LocationListener, SensorEventListener, TextToSpeech.OnInitListener {

    private lateinit var locationManager: LocationManager
    private lateinit var sensorManager: SensorManager
    private lateinit var tts: TextToSpeech
    private var ttsReady = false

    private val points = mutableListOf<CargoPoint>()
    private val gridRows = 4
    private val gridCols = 5
    private val gridCells = mutableListOf<GridCellItem>()
    private var activeGridYard = 1

    private var fusedLat = 0.0
    private var fusedLon = 0.0
    private var hasLocation = false
    private var lastGpsAccuracy = 999f
    private var lastProvider = "нет"
    private var lastGpsTimeMs = 0L
    private var lastUiUpdateMs = 0L
    private val recentFixes = ArrayDeque<Location>()

    private var stepSensor: Sensor? = null
    private var rotationSensor: Sensor? = null
    private var hasStepPermission = false
    private var currentAzimuthRad = 0f
    private var totalSteps = 0
    private val stepLengthMeters = 0.72

    private lateinit var statusText: TextView
    private val yardMaps = mutableListOf<YardMapView>()
    private val yardTabButtons = mutableListOf<Button>()
    private lateinit var mainGridView: YardGridView

    private val speakRadiusMeters = 1.0
    private val speakCooldownMs = 15_000L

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

        initEmptyGrid()
        loadPoints()
        loadGridCells()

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

        // 4 мини-карты сверху
        val gridRow1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 240)
        }
        val gridRow2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 240).apply {
                topMargin = 6
            }
        }

        for (i in 1..4) {
            val mapView = YardMapView(this, i).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (i == 1 || i == 3) rightMargin = 6
                }
                setOnClickListener {
                    activeGridYard = i
                    refreshUI()
                }
            }
            yardMaps.add(mapView)
            if (i <= 2) gridRow1.addView(mapView) else gridRow2.addView(mapView)
        }
        root.addView(gridRow1)
        root.addView(gridRow2)

        // Кнопки действий
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = 8
                bottomMargin = 6
            }
        }

        val addBtn = Button(this).apply {
            text = "+ Метка / Талон"
            setBackgroundColor(Color.parseColor("#2563EB"))
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = 6
            }
            setOnClickListener { showAddDialog(activeGridYard, 0, 0) }
        }

        val testVoiceBtn = Button(this).apply {
            text = "Тест голоса"
            setBackgroundColor(Color.parseColor("#0F766E"))
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { speakText("Проверка голоса. Склад Гепард готов к работе.") }
        }
        btnRow.addView(addBtn)
        btnRow.addView(testVoiceBtn)
        root.addView(btnRow)

        // Вкладки площадок над основной сеткой внизу
        val tabsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 6 }
        }
        for (yard in 1..4) {
            val tabBtn = Button(this).apply {
                text = "Пл. $yard"
                textSize = 12f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (yard < 4) rightMargin = 4
                }
                setOnClickListener {
                    activeGridYard = yard
                    refreshUI()
                }
            }
            yardTabButtons.add(tabBtn)
            tabsRow.addView(tabBtn)
        }
        root.addView(tabsRow)

        // Основной режим снизу: сетка ячеек выбранной площадки
        mainGridView = YardGridView(this, activeGridYard, gridRows, gridCols) { r, c ->
            showCellDialog(activeGridYard, r, c)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        root.addView(mainGridView)

        setContentView(root)
        checkPermissions()
        refreshUI()
    }

    private fun initEmptyGrid() {
        gridCells.clear()
        for (y in 1..4) {
            for (r in 0 until gridRows) {
                for (c in 0 until gridCols) {
                    gridCells.add(GridCellItem(y, r, c))
                }
            }
        }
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
            acceptGpsLocation(bestLast)
        }

        if (hasStepPermission) {
            stepSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
        }
        rotationSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }

        updateStatusAndCheck()
    }

    override fun onLocationChanged(location: Location) {
        acceptGpsLocation(location)
    }

    private fun acceptGpsLocation(loc: Location) {
        val acc = if (loc.hasAccuracy()) loc.accuracy else 99f
        if (loc.provider == LocationManager.NETWORK_PROVIDER && hasLocation) return
        if (hasLocation && acc > 15f && System.currentTimeMillis() - lastGpsTimeMs < 10_000L) return

        recentFixes.addLast(loc)
        if (recentFixes.size > 5) recentFixes.removeFirst()

        val medLat = recentFixes.map { it.latitude }.sorted()[recentFixes.size / 2]
        val medLon = recentFixes.map { it.longitude }.sorted()[recentFixes.size / 2]

        fusedLat = medLat
        fusedLon = medLon
        lastGpsAccuracy = acc
        lastProvider = loc.provider ?: "geo"
        lastGpsTimeMs = System.currentTimeMillis()
        hasLocation = true
        throttledRefresh()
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
        val gpsStale = System.currentTimeMillis() - lastGpsTimeMs > 3500L
        if (!hasLocation || (!gpsStale && lastGpsAccuracy <= 8f)) {
            throttledRefresh()
            return
        }
        val dNorth = stepLengthMeters * cos(currentAzimuthRad.toDouble())
        val dEast = stepLengthMeters * sin(currentAzimuthRad.toDouble())
        fusedLat += dNorth / 111320.0
        fusedLon += dEast / (111320.0 * cos(Math.toRadians(fusedLat)))
        throttledRefresh()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun throttledRefresh() {
        val now = System.currentTimeMillis()
        if (now - lastUiUpdateMs < 300L) return
        lastUiUpdateMs = now
        updateStatusAndCheck()
    }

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
        statusText.text = "$locPart | $stepPart | Азимут: $deg° | Пл.$activeGridYard"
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
                    lastGpsTimeMs = System.currentTimeMillis()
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

    private fun showAddDialog(defaultYard: Int, defaultRow: Int, defaultCol: Int) {
        pendingPhotoPath = ""

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 20, 40, 10)
        }

        val clientInput = EditText(this).apply { hint = "Фамилия клиента (с талона)" }
        val typeInput = EditText(this).apply { hint = "Тип товара (напр. Металлочерепица)" }

        val yardSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("Площадка 1", "Площадка 2", "Площадка 3", "Площадка 4")
            )
            setSelection((defaultYard - 1).coerceIn(0, 3))
        }

        val rowSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                (1..gridRows).map { "Ряд $it" }
            )
            setSelection(defaultRow.coerceIn(0, gridRows - 1))
        }

        val colSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                (1..gridCols).map { "Ячейка $it" }
            )
            setSelection(defaultCol.coerceIn(0, gridCols - 1))
        }

        val camBtn = Button(this).apply {
            text = "📷 Сфотографировать талон"
            setBackgroundColor(Color.parseColor("#D97706"))
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 14 }
           setOnClickListener { launchTalonCamera() }
        }

        val preview = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 220).apply {
                topMargin = 10
            }
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
        }
        dialogPhotoPreview = preview

        layout.addView(clientInput)
        layout.addView(typeInput)
        layout.addView(yardSpinner)
        layout.addView(rowSpinner)
        layout.addView(colSpinner)
        layout.addView(camBtn)
        layout.addView(preview)

        AlertDialog.Builder(this)
            .setTitle("Новая метка в сетке")
            .setView(layout)
            .setPositiveButton("Сохранить") { _, _ ->
                val client = clientInput.text.toString().trim().ifEmpty { "Без фамилии" }
                val type = typeInput.text.toString().trim().ifEmpty { "Товар" }
                val yard = yardSpinner.selectedItemPosition + 1
                val row = rowSpinner.selectedItemPosition
                val col = colSpinner.selectedItemPosition

                val cell = gridCells.first { it.yard == yard && it.row == row && it.col == col }
                if (cell.photoPath.isNotEmpty() && cell.photoPath != pendingPhotoPath) {
                    File(cell.photoPath).delete()
                }
                cell.client = client
                cell.itemType = type
                cell.photoPath = pendingPhotoPath

                if (hasLocation) {
                    points.add(
                        CargoPoint(
                            id = UUID.randomUUID().toString(),
                            client = client,
                            itemType = type,
                            yard = yard,
                            row = row,
                            col = col,
                            lat = fusedLat,
                            lon = fusedLon,
                            photoPath = pendingPhotoPath
                        )
                    )
                    savePoints()
                }

                activeGridYard = yard
                saveGridCells()
                refreshUI()
                dialogPhotoPreview = null
                Toast.makeText(this, "Пл.$yard, Р${row + 1}-Я${col + 1} сохранено", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Отмена") { _, _ -> dialogPhotoPreview = null }
            .show()
    }

    private fun showCellDialog(yard: Int, row: Int, col: Int) {
        val cell = gridCells.first { it.yard == yard && it.row == row && it.col == col }
        if (!cell.isOccupied) {
            showAddDialog(yard, row, col)
            return
        }

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 20, 40, 10)
        }
        layout.addView(TextView(this).apply {
            text = "Клиент: ${cell.client}\nТовар: ${cell.itemType}\nМесто: Пл.$yard, Ряд ${row + 1}, Ячейка ${col + 1}"
            textSize = 15f
        })

        if (cell.photoPath.isNotEmpty() && File(cell.photoPath).exists()) {
            val img = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 320).apply {
                    topMargin = 14
                }
                scaleType = ImageView.ScaleType.FIT_CENTER
                setImageBitmap(decodeScaledBitmap(cell.photoPath, 900))
            }
            layout.addView(img)
        }

        AlertDialog.Builder(this)
            .setTitle("Склад Гепард — Р${row + 1}-Я${col + 1}")
            .setView(layout)
            .setPositiveButton("Озвучить") { _, _ ->
                speakText("Склад Гепард. Клиент ${cell.client}. Товар: ${cell.itemType}. Площадка $yard, ряд ${row + 1}, ячейка ${col + 1}.")
            }
            .setNeutralButton("Освободить") { _, _ ->
                if (cell.photoPath.isNotEmpty()) File(cell.photoPath).delete()
                cell.client = ""
                cell.itemType = ""
                cell.photoPath = ""
                points.removeAll { it.yard == yard && it.row == row && it.col == col }
                savePoints()
                saveGridCells()
                refreshUI()
            }
            .setNegativeButton("Закрыть", null)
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
            val isActive = yardNum == activeGridYard
            yardTabButtons[i].setBackgroundColor(
                Color.parseColor(if (isActive) "#1D4ED8" else "#CBD5E1")
            )
            yardTabButtons[i].setTextColor(
                Color.parseColor(if (isActive) "#FFFFFF" else "#0F172A")
            )
        }

        mainGridView.setYardAndCells(
            yard = activeGridYard,
            items = gridCells.filter { it.yard == activeGridYard }
        )
    }

    private fun saveGridCells() {
        val arr = JSONArray()
        for (c in gridCells.filter { it.isOccupied }) {
            arr.put(JSONObject().apply {
                put("yard", c.yard)
                put("row", c.row)
                put("col", c.col)
                put("client", c.client)
                put("itemType", c.itemType)
                put("photoPath", c.photoPath)
            })
        }
        getSharedPreferences("sklad_gepard_prefs", Context.MODE_PRIVATE)
            .edit().putString("grid_cells", arr.toString()).apply()
    }

    private fun loadGridCells() {
        val raw = getSharedPreferences("sklad_gepard_prefs", Context.MODE_PRIVATE)
            .getString("grid_cells", null) ?: return
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val y = o.optInt("yard", 1)
                val r = o.optInt("row", 0)
                val c = o.optInt("col", 0)
                val cell = gridCells.firstOrNull { it.yard == y && it.row == r && it.col == c } ?: continue
                cell.client = o.optString("client", "")
                cell.itemType = o.optString("itemType", "")
                cell.photoPath = o.optString("photoPath", "")
            }
        } catch (_: Exception) {}
    }

    private fun savePoints() {
        val arr = JSONArray()
        for (p in points) {
            arr.put(JSONObject().apply {
                put("id", p.id)
                put("client", p.client)
                put("itemType", p.itemType)
                put("yard", p.yard)
                put("row", p.row)
                put("col", p.col)
                put("lat", p.lat)
                put("lon", p.lon)
                put("photoPath", p.photoPath)
            })
        }
        getSharedPreferences("sklad_gepard_prefs", Context.MODE_PRIVATE)
            .edit().putString("points", arr.toString()).apply()
    }

    private fun loadPoints() {
        val raw = getSharedPreferences("sklad_gepard_prefs", Context.MODE_PRIVATE)
            .getString("points", null) ?: return
        try {
            val arr = JSONArray(raw)
            points.clear()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                points.add(
                    CargoPoint(
                        id = o.getString("id"),
                        client = o.getString("client"),
                        itemType = o.getString("itemType"),
                        yard = o.optInt("yard", 1),
                        row = o.optInt("row", 0),
                        col = o.optInt("col", 0),
                        lat = o.getDouble("lat"),
                        lon = o.getDouble("lon"),
                        photoPath = o.optString("photoPath", "")
                    )
                )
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
            tts.setPitch(1.0f)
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

class YardGridView(
    context: Context,
    private var yardNumber: Int,
    private val rows: Int,
    private val cols: Int,
    private val onCellClick: (row: Int, col: Int) -> Unit
) : View(context) {

    private var cells: List<GridCellItem> = emptyList()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#0F172A") }
    private val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#1E293B") }
    private val busyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#1D4ED8") }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#475569")
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 26f
        typeface = Typeface.DEFAULT_BOLD
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 19f
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#DBEAFE")
        textSize = 16f
    }

    fun setYardAndCells(yard: Int, items: List<GridCellItem>) {
        yardNumber = yard
        cells = items
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawRoundRect(0f, 0f, w, h, 18f, 18f, bgPaint)

        val occupied = cells.count { it.isOccupied }
        canvas.drawText("Площадка $yardNumber — занято $occupied / ${rows * cols}", 16f, 34f, titlePaint)

        val topOffset = 48f
        val pad = 6f
        val cellW = (w - pad * (cols + 1)) / cols
        val cellH = (h - topOffset - pad * (rows + 1)) / rows

        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val left = pad + c * (cellW + pad)
                val top = topOffset + pad + r * (cellH + pad)
                val rect = RectF(left, top, left + cellW, top + cellH)

                val item = cells.firstOrNull { it.row == r && it.col == c }
                val busy = item?.isOccupied == true

                canvas.drawRoundRect(rect, 10f, 10f, if (busy) busyPaint else emptyPaint)
                canvas.drawRoundRect(rect, 10f, 10f, borderPaint)

                canvas.drawText("Р${r + 1}-Я${c + 1}", left + 6f, top + 20f, subPaint)
                if (busy && item != null) {
                    canvas.drawText(item.client.ifBlank { "Без ФИО" }.take(10), left + 6f, top + 42f, textPaint)
                    if (item.itemType.isNotBlank()) {
                        canvas.drawText(item.itemType.take(10), left + 6f, top + 62f, subPaint)
                    }
                }
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action != MotionEvent.ACTION_UP) return true
        val w = width.toFloat()
        val h = height.toFloat()
        val topOffset = 48f
        val pad = 6f
        val cellW = (w - pad * (cols + 1)) / cols
        val cellH = (h - topOffset - pad * (rows + 1)) / rows

        val col = ((event.x - pad) / (cellW + pad)).toInt()
        val row = ((event.y - topOffset - pad) / (cellH + pad)).toInt()
        if (row in 0 until rows && col in 0 until cols) {
            onCellClick(row, col)
            performClick()
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()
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
        textSize = 24f
        typeface = Typeface.DEFAULT_BOLD
    }
    private val pointPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#38BDF8") }
    private val userPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#22C55E") }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 20f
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
        canvas.drawLine(w / 2f, 0f, w / 2f, h, gridPaint)
        canvas.drawLine(0f, h / 2f, w, h / 2f, gridPaint)
        canvas.drawText("Пл. $yardNumber (${points.size})", 12f, 28f, titlePaint)

        if (points.isEmpty() && !hasLoc) return

        val centerLat = if (points.isNotEmpty()) points.map { it.lat }.average() else userLat
        val centerLon = if (points.isNotEmpty()) points.map { it.lon }.average() else userLon
        val scaleMeters = 45f
        val cx = w / 2f
        val cy = h / 2f + 10f
        val maxR = min(w, h) / 2f - 24f

        for (p in points) {
            val dy = (p.lat - centerLat) * 111320.0
            val dx = (p.lon - centerLon) * 111320.0 * cos(Math.toRadians(centerLat))
            val px = (cx + (dx / scaleMeters) * maxR).toFloat().coerceIn(14f, w - 14f)
            val py = (cy - (dy / scaleMeters) * maxR).toFloat().coerceIn(38f, h - 14f)

            canvas.drawCircle(px, py, 7f, pointPaint)
            canvas.drawText(p.client.take(10), px + 9f, py + 6f, labelPaint)
        }

        if (hasLoc) {
            val dy = (userLat - centerLat) * 111320.0
            val dx = (userLon - centerLon) * 111320.0 * cos(Math.toRadians(centerLat))
            if (hypot(dx, dy) <= scaleMeters * 1.4) {
                val ux = (cx + (dx / scaleMeters) * maxR).toFloat().coerceIn(10f, w - 10f)
                val uy = (cy - (dy / scaleMeters) * maxR).toFloat().coerceIn(36f, h - 10f)
                canvas.drawCircle(ux, uy, 7f, userPaint)
            }
        }
    }
}
