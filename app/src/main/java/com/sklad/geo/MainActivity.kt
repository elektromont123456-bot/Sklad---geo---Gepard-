package com.sklad.geo

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.*
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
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
    val yard: String,
    val lat: Double,
    val lon: Double,
    var lastSpokenMs: Long = 0L
)

class MainActivity : AppCompatActivity(), LocationListener, TextToSpeech.OnInitListener {

    private lateinit var locationManager: LocationManager
    private lateinit var tts: TextToSpeech
    private var ttsReady = false

    private val points = mutableListOf<CargoPoint>()
    private var currentLocation: Location? = null

    private lateinit var statusText: TextView
    private lateinit var radarView: RadarView
    private lateinit var listContainer: LinearLayout

    private val speakRadiusMeters = 5.0 // Дистанция срабатывания голоса
    private val speakCooldownMs = 30_000L // Пауза перед повтором (30 сек)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        tts = TextToSpeech(this, this)
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        loadPoints()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 32, 24, 24)
            setBackgroundColor(Color.parseColor("#F5F7FA"))
        }

        val header = TextView(this).apply {
            text = "Склад-Гео (Метки на площадках)"
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#1E293B"))
        }
        root.addView(header)

        statusText = TextView(this).apply {
            text = "Ожидание GPS..."
            textSize = 14f
            setTextColor(Color.parseColor("#475569"))
            setPadding(0, 8, 0, 16)
        }
        root.addView(statusText)

        radarView = RadarView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 420
            ).apply { bottomMargin = 16 }
        }
        root.addView(radarView)

        val addBtn = Button(this).apply {
            text = "+ Добавить метку здесь"
            setBackgroundColor(Color.parseColor("#2563EB"))
            setTextColor(Color.WHITE)
            setOnClickListener { showAddDialog() }
        }
        root.addView(addBtn)

        val scrollView = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = 16 }
        }
        listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        scrollView.addView(listContainer)
        root.addView(scrollView)

        setContentView(root)
        checkPermissionsAndStartGps()
        refreshUI()
    }

    private fun checkPermissionsAndStartGps() {
        val fine = ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
        if (fine != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                1001
            )
        } else {
            startGps()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001 && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            startGps()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startGps() {
        try {
            locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1500L, 1f, this)
            locationManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 3000L, 2f, this)
            val last = locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
            if (last != null) onLocationChanged(last)
        } catch (e: Exception) {
            statusText.text = "Ошибка GPS: ${e.message}"
        }
    }

    override fun onLocationChanged(location: Location) {
        currentLocation = location
        val acc = location.accuracy.roundToInt()
        statusText.text = "GPS активен | Точность: ±$acc м | Меток: ${points.size}"
        checkProximityAndSpeak(location)
        refreshUI()
    }

    private fun checkProximityAndSpeak(loc: Location) {
        if (!ttsReady) return
        val now = System.currentTimeMillis()
        for (p in points) {
            val dist = distanceMeters(loc.latitude, loc.longitude, p.lat, p.lon)
            if (dist <= speakRadiusMeters && (now - p.lastSpokenMs > speakCooldownMs)) {
                p.lastSpokenMs = now
                val phrase = "Рядом: ${p.client}, ${p.itemType}, площадка ${p.yard}"
                tts.speak(phrase, TextToSpeech.QUEUE_ADD, null, p.id)
            }
        }
    }

    private fun showAddDialog() {
        val loc = currentLocation
        if (loc == null) {
            Toast.makeText(this, "Сначала дождитесь сигнала GPS (выйдите на открытое место)", Toast.LENGTH_SHORT).show()
            return
        }

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 20, 40, 10)
        }

        val clientInput = EditText(this).apply { hint = "Фамилия клиента (напр. Петренко)" }
        val typeInput = EditText(this).apply { hint = "Тип товара (напр. Металлочерепица)" }
        val yardInput = EditText(this).apply { hint = "Площадка (напр. 1, 2, 3 или 4)" }

        layout.addView(clientInput)
        layout.addView(typeInput)
        layout.addView(yardInput)

        AlertDialog.Builder(this)
            .setTitle("Новая метка (точность ±${loc.accuracy.roundToInt()} м)")
            .setView(layout)
            .setPositiveButton("Сохранить") { _, _ ->
                val client = clientInput.text.toString().trim().ifEmpty { "Без фамилии" }
                val type = typeInput.text.toString().trim().ifEmpty { "Товар" }
                val yard = yardInput.text.toString().trim().ifEmpty { "?" }

                points.add(
                    CargoPoint(
                        id = UUID.randomUUID().toString(),
                        client = client,
                        itemType = type,
                        yard = yard,
                        lat = loc.latitude,
                        lon = loc.longitude
                    )
                )
                savePoints()
                refreshUI()
                Toast.makeText(this, "Метка сохранена!", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun refreshUI() {
        radarView.updateData(currentLocation, points)
        listContainer.removeAllViews()

        val sorted = if (currentLocation != null) {
            points.sortedBy { distanceMeters(currentLocation!!.latitude, currentLocation!!.longitude, it.lat, it.lon) }
        } else {
            points
        }

        if (sorted.isEmpty()) {
            val emptyTv = TextView(this).apply {
                text = "Пока нет меток. Встаньте у товара и нажмите «+ Добавить метку здесь»."
                gravity = Gravity.CENTER
                setPadding(24, 48, 24, 24)
                setTextColor(Color.parseColor("#64748B"))
            }
            listContainer.addView(emptyTv)
            return
        }

        for (p in sorted) {
            val distText = currentLocation?.let {
                val d = distanceMeters(it.latitude, it.longitude, p.lat, p.lon)
                if (d < 1000) "${d.roundToInt()} м" else String.format(Locale.US, "%.2f км", d / 1000.0)
            } ?: "— м"

            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setBackgroundColor(Color.WHITE)
                setPadding(24, 20, 24, 20)
                elevation = 2f
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 12 }
            }

            val info = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }

            val title = TextView(this).apply {
                text = "${p.client} — ${p.itemType}"
                textSize = 16f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#0F172A"))
            }
            val sub = TextView(this).apply {
                text = "Площадка: ${p.yard}  •  До него: $distText"
                textSize = 14f
                setTextColor(Color.parseColor("#2563EB"))
            }
            info.addView(title)
            info.addView(sub)

            val delBtn = Button(this).apply {
                text = "✕"
                setBackgroundColor(Color.TRANSPARENT)
                setTextColor(Color.parseColor("#DC2626"))
                setOnClickListener {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Удалить метку?")
                        .setMessage("${p.client} (${p.itemType})")
                        .setPositiveButton("Удалить") { _, _ ->
                            points.removeAll { it.id == p.id }
                            savePoints()
                            refreshUI()
                        }
                        .setNegativeButton("Нет", null)
                        .show()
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
            val obj = JSONObject()
            obj.put("id", p.id)
            obj.put("client", p.client)
            obj.put("itemType", p.itemType)
            obj.put("yard", p.yard)
            obj.put("lat", p.lat)
            obj.put("lon", p.lon)
            arr.put(obj)
        }
        getSharedPreferences("sklad_geo_prefs", Context.MODE_PRIVATE)
            .edit().putString("points", arr.toString()).apply()
    }

    private fun loadPoints() {
        val raw = getSharedPreferences("sklad_geo_prefs", Context.MODE_PRIVATE).getString("points", null) ?: return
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
                        yard = o.getString("yard"),
                        lat = o.getDouble("lat"),
                        lon = o.getDouble("lon")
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
            val res = tts.setLanguage(Locale("ru", "RU"))
            ttsReady = res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED
        }
    }

    override fun onDestroy() {
        if (::tts.isInitialized) {
            tts.stop()
            tts.shutdown()
        }
        super.onDestroy()
    }
}

class RadarView(context: Context) : View(context) {
    private var userLoc: Location? = null
    private var points: List<CargoPoint> = emptyList()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#0F172A") }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#334155")
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val centerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#22C55E") }
    private val pointPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#38BDF8") }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 26f
    }

    fun updateData(loc: Location?, pts: List<CargoPoint>) {
        userLoc = loc
        points = pts
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w / 2f
        val cy = h / 2f
        val maxR = min(w, h) / 2f - 28f

        canvas.drawRoundRect(0f, 0f, w, h, 24f, 24f, bgPaint)
        canvas.drawCircle(cx, cy, maxR, ringPaint)
        canvas.drawCircle(cx, cy, maxR * 0.5f, ringPaint)
        canvas.drawCircle(cx, cy, 10f, centerPaint) // Вы в центре

        val loc = userLoc ?: return
        val maxMeters = 80f // Масштаб радара: 80 метров от центра до края

        for (p in points) {
            val dy = (p.lat - loc.latitude) * 111320.0
            val dx = (p.lon - loc.longitude) * 111320.0 * cos(Math.toRadians(loc.latitude))

            val dist = hypot(dx, dy).toFloat()
            val scale = if (dist > maxMeters) maxR / dist else maxR / maxMeters

            val px = cx + (dx * scale).toFloat()
            val py = cy - (dy * scale).toFloat()

            canvas.drawCircle(px, py, 9f, pointPaint)
            canvas.drawText(p.client, px + 12f, py + 8f, textPaint)
        }
    }
}
