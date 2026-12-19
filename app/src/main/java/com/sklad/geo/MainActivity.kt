package com.sklad.geo

import android.app.Dialog
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.*
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.FileProvider
import androidx.exifinterface.media.ExifInterface
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.*
import java.net.URL
import java.io.FileOutputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import java.util.concurrent.Executors
import com.googlecode.tesseract.android.TessBaseAPI
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sqrt

private fun decodeOrientedScaled(path: String, maxDim: Int): Bitmap? {
    if (path.isEmpty() || !File(path).exists()) return null
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, options)
    if (options.outWidth <= 0 || options.outHeight <= 0) return null
    var sample = 1
    while (options.outWidth / sample > maxDim || options.outHeight / sample > maxDim) sample *= 2
    val decoded = BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
    return try {
        val orientation = ExifInterface(path).getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL
        )
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.preScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.preScale(1f, -1f)
        }
        if (matrix.isIdentity) decoded else Bitmap.createBitmap(
            decoded, 0, 0, decoded.width, decoded.height, matrix, true
        ).also { if (it !== decoded) decoded.recycle() }
    } catch (_: Exception) {
        decoded
    }
}

data class PhotoPin(
    val id: String,
    val yard: Int,
    val side: Int,
    val nx: Float,
    val ny: Float,
    var client: String,
    var itemType: String,
    var talonPath: String = "",
    var talonText: String = ""
)

data class PhotoComparison(
    val path: String,
    val timestamp: Long,
    val pinPositions: Map<String, Pair<Float, Float>> = emptyMap(),
    val matchScores: Map<String, Float> = emptyMap(),
    val baselinePath: String = ""
)

private enum class CaptureTarget {
    NONE, YARD_SIDE, TALON_NEW, TALON_EXISTING, COMPARISON
}

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private lateinit var tts: TextToSpeech
    private var ttsReady = false

    private var activeYard = 1
    private var activeSide = 0
    private var placePinMode = false
    private var selectedPinId: String? = null

    private val sidePhotos = Array(5) { MutableList(4) { "" } }
    private val pins = mutableListOf<PhotoPin>()
    private val comparisonPhotos = Array(5) { Array(4) { mutableListOf<PhotoComparison>() } }
    private val ocrExecutor = Executors.newSingleThreadExecutor()
    private val comparisonExecutor = Executors.newSingleThreadExecutor()

    private var captureTarget = CaptureTarget.NONE
    private var captureYard = 1
    private var captureSide = 0
    private var pendingPhotoPath = ""
    private var pendingPhotoUri: Uri? = null
    private var pendingTalonPinId: String? = null
    private var onNewTalonCaptured: ((String) -> Unit)? = null

    private lateinit var statusText: TextView
    private val yardButtons = mutableListOf<Button>()
    private val sideButtons = mutableListOf<Button>()
    private lateinit var placeModeBtn: Button
    private lateinit var photoPinView: PhotoPinView
    private lateinit var pinListContainer: LinearLayout

    private val takePictureLauncher = registerForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        handleCaptureResult(success)
    }

    private val legacyCameraLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        handleCaptureResult(result.resultCode == RESULT_OK)
    }
    private val exportBackupLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) exportBackup(uri)
    }
    private val importBackupLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            AlertDialog.Builder(this)
                .setTitle("Заменить текущие данные?")
                .setMessage("Импорт заменит сохранённые площадки, фотографии, метки и талоны данными из архива. Перед продолжением убедитесь, что текущие данные сохранены в резервный ZIP.")
                .setPositiveButton("Импортировать") { _, _ -> importBackup(uri) }
                .setNegativeButton("Отмена", null)
                .show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        savedInstanceState?.let { state ->
            activeYard = state.getInt("active_yard", 1).coerceIn(1, 4)
            activeSide = state.getInt("active_side", 0).coerceIn(0, 3)
            captureTarget = runCatching { CaptureTarget.valueOf(state.getString("capture_target", "NONE") ?: "NONE") }.getOrDefault(CaptureTarget.NONE)
            captureYard = state.getInt("capture_yard", activeYard).coerceIn(1, 4)
            captureSide = state.getInt("capture_side", activeSide).coerceIn(0, 3)
            pendingPhotoPath = state.getString("pending_photo_path", "") ?: ""
            pendingPhotoUri = state.getString("pending_photo_uri")?.let { Uri.parse(it) }
            pendingTalonPinId = state.getString("pending_talon_pin_id")
        }
        tts = TextToSpeech(this, this)
        loadState()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(14, 20, 14, 14)
            setBackgroundColor(Color.parseColor("#E2E8F0"))
        }

        root.addView(TextView(this).apply {
            text = "Склад Гепард — Фото-метки"
            textSize = 19f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#0F172A"))
        })

        statusText = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#334155"))
            setPadding(0, 4, 0, 8)
        }
        root.addView(statusText)

        val yardRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (y in 1..4) {
            val btn = Button(this).apply {
                text = "Пл. $y"
                textSize = 12f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (y < 4) rightMargin = 4
                }
                setOnClickListener {
                    activeYard = y
                    selectedPinId = null
                    placePinMode = false
                    refreshUI()
                }
            }
            yardButtons.add(btn)
            yardRow.addView(btn)
        }
        root.addView(yardRow)

        val sideRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 4; bottomMargin = 6 }
        }
        for (s in 0..3) {
            val btn = Button(this).apply {
                text = "Стор. ${s + 1}"
                textSize = 11f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (s < 3) rightMargin = 4
                }
                setOnClickListener {
                    activeSide = s
                    selectedPinId = null
                    placePinMode = false
                    refreshUI()
                }
            }
            sideButtons.add(btn)
            sideRow.addView(btn)
        }
        root.addView(sideRow)

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 8 }
        }

        val shootSideBtn = Button(this).apply {
            text = "📷 Фото / новое"
            textSize = 12f
            setBackgroundColor(Color.parseColor("#0F766E"))
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = 4
            }
            setOnClickListener {
                launchCamera(CaptureTarget.YARD_SIDE, "yard_${activeYard}_side_${activeSide + 1}")
            }
        }

        placeModeBtn = Button(this).apply {
            text = "+ Метка"
            textSize = 12f
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = 4
            }
            setOnClickListener {
                if (sidePhotos[activeYard][activeSide].isEmpty()) {
                    Toast.makeText(this@MainActivity, "Сначала сделайте фото этой стороны", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                placePinMode = !placePinMode
                refreshUI()
                if (placePinMode) {
                    Toast.makeText(this@MainActivity, "Нажмите на товар на фото", Toast.LENGTH_SHORT).show()
                }
            }
        }

        val compareBtn = Button(this).apply {
            text = "⇄ Сравнить"
            textSize = 11f
            setBackgroundColor(Color.parseColor("#7C3AED"))
            setTextColor(Color.WHITE)
            setOnClickListener {
                val baseline = sidePhotos[activeYard][activeSide]
                if (baseline.isEmpty()) {
                    Toast.makeText(this@MainActivity, "Сначала сделайте основное фото стороны", Toast.LENGTH_SHORT).show()
                } else {
                    launchCamera(CaptureTarget.COMPARISON, "compare_${activeYard}_${activeSide + 1}")
                }
            }
        }

        val speakBtn = Button(this).apply {
            text = "🔊 Голос"
            textSize = 12f
            setBackgroundColor(Color.parseColor("#334155"))
            setTextColor(Color.WHITE)
            setOnClickListener { speakSelectedOrSummary() }
        }

        actionRow.addView(shootSideBtn)
        actionRow.addView(placeModeBtn)
        actionRow.addView(compareBtn)
        actionRow.addView(speakBtn)
        root.addView(actionRow)

        val transferRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        transferRow.addView(Button(this).apply {
            text = "⬆ Экспорт площадок"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = 4 }
            setOnClickListener { exportBackupLauncher.launch("gepard_backup_${System.currentTimeMillis()}.zip") }
        })
        transferRow.addView(Button(this).apply {
            text = "⬇ Импорт площадок"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { importBackupLauncher.launch(arrayOf("application/zip", "application/octet-stream")) }
        })
        root.addView(transferRow)

        photoPinView = PhotoPinView(
            context = this,
            onPhotoTapForNewPin = { nx, ny -> showCreatePinDialog(nx, ny) },
            onPinClick = { pin ->
                selectedPinId = pin.id
                refreshUI()
                showPinActionsDialog(pin)
            }
        ).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.35f)
        }
        root.addView(photoPinView)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 0.85f).apply {
                topMargin = 8
            }
        }
        pinListContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(pinListContainer)
        root.addView(scroll)

        setContentView(root)
        ensureCameraPermission()
        refreshUI()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("active_yard", activeYard)
        outState.putInt("active_side", activeSide)
        outState.putString("capture_target", captureTarget.name)
        outState.putInt("capture_yard", captureYard)
        outState.putInt("capture_side", captureSide)
        outState.putString("pending_photo_path", pendingPhotoPath)
        outState.putString("pending_photo_uri", pendingPhotoUri?.toString())
        outState.putString("pending_talon_pin_id", pendingTalonPinId)
        super.onSaveInstanceState(outState)
    }

    private fun ensureCameraPermission() {
        val perms = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.READ_MEDIA_IMAGES)
        }
        val missing = perms.filter {
            ActivityCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 2001)
        }
    }

    private fun launchCamera(target: CaptureTarget, prefix: String) {
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            ensureCameraPermission()
            Toast.makeText(this, "Разрешите камеру и повторите нажатие", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val dir = File(filesDir, "gepard_photos").apply { if (!exists()) mkdirs() }
            val file = File(dir, "${prefix}_${System.currentTimeMillis()}.jpg")
            pendingPhotoPath = file.absolutePath
            captureTarget = target
            captureYard = activeYard
            captureSide = activeSide

            val uri: Uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
            pendingPhotoUri = uri

            val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
                putExtra(MediaStore.EXTRA_OUTPUT, uri)
                addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val resInfoList = packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            for (info in resInfoList) {
                grantUriPermission(
                    info.activityInfo.packageName,
                    uri,
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            if (resInfoList.isEmpty()) {
                throw IllegalStateException("Камера не найдена на устройстве")
            }

            takePictureLauncher.launch(uri)
        } catch (e: Exception) {
            val fallbackUri = pendingPhotoUri
            if (fallbackUri != null) {
                try {
                    val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
                        putExtra(MediaStore.EXTRA_OUTPUT, fallbackUri)
                        addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    legacyCameraLauncher.launch(intent)
                    return
                } catch (_: Exception) {}
            }
            captureTarget = CaptureTarget.NONE
            pendingPhotoPath = ""
            pendingPhotoUri = null
            Toast.makeText(this, "Ошибка камеры: ${e.localizedMessage ?: e.javaClass.simpleName}", Toast.LENGTH_LONG).show()
        }
    }

    private fun handleCaptureResult(success: Boolean) {
        val path = pendingPhotoPath
        val uri = pendingPhotoUri
        val target = captureTarget
        captureTarget = CaptureTarget.NONE
        pendingPhotoPath = ""
        pendingPhotoUri = null

        if (uri != null) {
            try {
                revokeUriPermission(uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {}
        }

        if (!success || path.isEmpty() || !File(path).exists() || File(path).length() == 0L) {
            if (path.isNotEmpty()) File(path).delete()
            Toast.makeText(this, "Камера не вернула фото", Toast.LENGTH_SHORT).show()
            return
        }

        when (target) {
            CaptureTarget.YARD_SIDE -> {
                val yard = captureYard
                val side = captureSide
                val oldPath = sidePhotos[yard][side]
                sidePhotos[yard][side] = path
                val baselineStillUsed = comparisonPhotos[yard][side].any { it.baselinePath == oldPath }
                if (oldPath.isNotEmpty() && oldPath != path && !baselineStillUsed) File(oldPath).delete()
                if (activeYard == yard && activeSide == side) {
                    placePinMode = pins.none { it.yard == yard && it.side == side }
                }
                saveState()
                refreshUI()
                Toast.makeText(this, "Новое фото Пл.$yard (Сторона ${side + 1}) сохранено и показано.", Toast.LENGTH_LONG).show()
            }
            CaptureTarget.TALON_NEW -> {
                onNewTalonCaptured?.invoke(path)
                onNewTalonCaptured = null
            }
            CaptureTarget.COMPARISON -> {
                val yard = captureYard
                val side = captureSide
                val baseline = sidePhotos[yard][side]
                val sidePins = pins.filter { it.yard == yard && it.side == side }.toList()
                Toast.makeText(this, "Ищу товары на новом фото…", Toast.LENGTH_LONG).show()
                comparisonExecutor.execute {
                    val detected = try {
                        findPinPositions(baseline, path, sidePins)
                    } catch (_: Exception) {
                        emptyMap<String, Pair<Float, Float>>() to emptyMap<String, Float>()
                    }
                    runOnUiThread {
                        val item = PhotoComparison(
                            path = path,
                            timestamp = System.currentTimeMillis(),
                            pinPositions = detected.first,
                            matchScores = detected.second,
                            baselinePath = baseline
                        )
                        comparisonPhotos[yard][side].add(item)
                        saveState()
                        refreshUI()
                        showComparisonDialog(baseline, item, yard, side)
                    }
                }
            }
            CaptureTarget.TALON_EXISTING -> {
                val pin = pins.firstOrNull { it.id == pendingTalonPinId }
                pendingTalonPinId = null
                if (pin != null) {
                    if (pin.talonPath.isNotEmpty() && pin.talonPath != path) File(pin.talonPath).delete()
                    pin.talonPath = path
                    showCropAndRecognizeDialog(path) { text ->
                        pin.talonText = text
                        saveState()
                        refreshUI()
                    }
                    saveState()
                    refreshUI()
                    Toast.makeText(this, "Талон прикреплён к метке ${pin.client}", Toast.LENGTH_SHORT).show()
                }
            }
            CaptureTarget.NONE -> Unit
        }
    }

    private fun showCreatePinDialog(nx: Float, ny: Float) {
        var tempTalonPath = ""
        var tempTalonText = ""
        var previewRef: ImageView? = null
        var talonTextRef: EditText? = null

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 20, 40, 10)
        }
        val clientInput = EditText(this).apply { hint = "Фамилия клиента (с талона)" }
        val itemInput = EditText(this).apply { hint = "Тип товара (напр. Металлочерепица)" }
        val talonTextInput = EditText(this).apply { hint = "Распознанный текст талона (можно исправить)"; minLines = 3; gravity = Gravity.TOP }
        talonTextRef = talonTextInput
        val talonBtn = Button(this).apply {
            text = "📷 Фото талона (необязательно)"
            setBackgroundColor(Color.parseColor("#D97706"))
            setTextColor(Color.WHITE)
            setOnClickListener {
                onNewTalonCaptured = { path ->
                    tempTalonPath = path
                    previewRef?.setImageBitmap(decodeScaled(path, 480))
                    previewRef?.visibility = View.VISIBLE
                    showCropAndRecognizeDialog(path) { text ->
                        tempTalonText = text
                        talonTextRef?.setText(text)
                    }
                }
                launchCamera(CaptureTarget.TALON_NEW, "talon")
            }
        }
        val preview = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 200).apply {
                topMargin = 10
            }
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
        }
        previewRef = preview

        layout.addView(clientInput)
        layout.addView(itemInput)
        layout.addView(talonTextInput)
        layout.addView(talonBtn)
        layout.addView(preview)

        AlertDialog.Builder(this)
            .setTitle("Новая метка — Пл.$activeYard, Стор.${activeSide + 1}")
            .setView(layout)
            .setPositiveButton("Сохранить") { _, _ ->
                val client = clientInput.text.toString().trim().ifEmpty { "Без фамилии" }
                val item = itemInput.text.toString().trim().ifEmpty { "Товар" }
                val pin = PhotoPin(
                    id = UUID.randomUUID().toString(),
                    yard = activeYard,
                    side = activeSide,
                    nx = nx,
                    ny = ny,
                    client = client,
                    itemType = item,
                    talonPath = tempTalonPath,
                    talonText = talonTextInput.text.toString().trim().ifEmpty { tempTalonText }
                )
                pins.add(pin)
                selectedPinId = pin.id
                placePinMode = false
                saveState()
                refreshUI()
                speakText("Склад Гепард. Метка добавлена: $client, $item, площадка $activeYard, сторона ${activeSide + 1}.")
            }
            .setNegativeButton("Отмена") { _, _ ->
                if (tempTalonPath.isNotEmpty()) File(tempTalonPath).delete()
                onNewTalonCaptured = null
            }
            .show()
    }

    private fun showPinActionsDialog(pin: PhotoPin) {
        val dialog = Dialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(18, 12, 18, 12)
            setBackgroundColor(Color.WHITE)
        }
        root.addView(TextView(this).apply {
            text = "МЕТКА • Пл.${pin.yard}, сторона ${pin.side + 1}\n${pin.client} — ${pin.itemType}"
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.BLACK)
            setPadding(4, 4, 4, 10)
        })
        val talonText = TextView(this).apply {
            text = pin.talonText.ifBlank { "Текст талона пока не распознан. Можно увеличить фотографию и прочитать вручную." }
            textSize = 25f
            setTextColor(Color.BLACK)
            setTypeface(null, Typeface.BOLD)
            setLineSpacing(9f, 1.12f)
            setTextIsSelectable(true)
            setPadding(16, 16, 16, 16)
            setBackgroundColor(Color.rgb(255, 251, 235))
        }
        root.addView(ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.15f).apply { topMargin = 6; bottomMargin = 6 }
            isFillViewport = true
            addView(talonText)
        })
        if (pin.talonPath.isNotEmpty() && File(pin.talonPath).exists()) {
            root.addView(TextView(this).apply {
                text = "ФОТО ТАЛОНА — нажмите для увеличения"
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
            })
            root.addView(ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
                scaleType = ImageView.ScaleType.FIT_CENTER
                setImageBitmap(decodeScaled(pin.talonPath, 1600))
                setOnClickListener { showTalonImageFullScreen(pin.talonPath) }
            })
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(Button(this).apply {
            text = "Фото талона"
            textSize = 11f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                dialog.dismiss()
                pendingTalonPinId = pin.id
                launchCamera(CaptureTarget.TALON_EXISTING, "talon_${pin.id.take(6)}")
            }
        })
        row.addView(Button(this).apply {
            text = "OCR повторно"
            textSize = 11f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            isEnabled = pin.talonPath.isNotEmpty() && File(pin.talonPath).exists()
            setOnClickListener {
                showCropAndRecognizeDialog(pin.talonPath) { recognized ->
                    pin.talonText = recognized
                    talonText.text = recognized
                    saveState()
                }
            }
        })
        root.addView(row)
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        actions.addView(Button(this).apply {
            text = "Копировать текст"
            textSize = 11f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Талон", pin.talonText))
                Toast.makeText(this@MainActivity, "Текст скопирован", Toast.LENGTH_SHORT).show()
            }
        })
        actions.addView(Button(this).apply {
            text = "Удалить метку"
            textSize = 11f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                dialog.dismiss()
                if (pin.talonPath.isNotEmpty()) File(pin.talonPath).delete()
                pins.removeAll { it.id == pin.id }
                if (selectedPinId == pin.id) selectedPinId = null
                saveState()
                refreshUI()
            }
        })
        root.addView(actions)
        root.addView(Button(this).apply { text = "Закрыть"; setOnClickListener { dialog.dismiss() } })
        dialog.setContentView(root)
        dialog.show()
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        dialog.window?.setBackgroundDrawableResource(android.R.color.white)
    }

    private fun showTalonImageFullScreen(path: String) {
        val bitmap = decodeScaled(path, 3000) ?: return
        val dialog = Dialog(this)
        val image = ImageView(this).apply {
            setBackgroundColor(Color.BLACK)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageBitmap(bitmap)
            setOnClickListener { dialog.dismiss() }
        }
        dialog.setContentView(image)
        dialog.show()
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        dialog.window?.setBackgroundDrawableResource(android.R.color.black)
    }

    private fun speakSelectedOrSummary() {
        val currentPins = pins.filter { it.yard == activeYard && it.side == activeSide }
        val chosen = currentPins.firstOrNull { it.id == selectedPinId }
        if (chosen != null) {
            speakText("Склад Гепард. Клиент ${chosen.client}. Товар: ${chosen.itemType}. Площадка ${chosen.yard}, сторона ${chosen.side + 1}.")
        } else if (currentPins.isNotEmpty()) {
            val names = currentPins.joinToString(", ") { "${it.client} — ${it.itemType}" }
            speakText("Склад Гепард. Площадка $activeYard, сторона ${activeSide + 1}. Меток ${currentPins.size}: $names.")
        } else {
            speakText("Склад Гепард. Площадка $activeYard, сторона ${activeSide + 1}. Меток пока нет.")
        }
    }

    private fun speakText(text: String) {
        if (!ttsReady) return
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, UUID.randomUUID().toString())
    }

    private fun refreshUI() {
        for (y in 1..4) {
            val active = y == activeYard
            val count = pins.count { it.yard == y }
            yardButtons[y - 1].text = "Пл.$y ($count)"
            yardButtons[y - 1].setBackgroundColor(Color.parseColor(if (active) "#1D4ED8" else "#CBD5E1"))
            yardButtons[y - 1].setTextColor(Color.parseColor(if (active) "#FFFFFF" else "#0F172A"))
        }

        for (s in 0..3) {
            val active = s == activeSide
            val hasPhoto = sidePhotos[activeYard][s].isNotEmpty()
            val mark = if (hasPhoto) "✓" else "·"
            sideButtons[s].text = "$mark С.${s + 1}"
            sideButtons[s].setBackgroundColor(Color.parseColor(if (active) "#0F766E" else "#CBD5E1"))
            sideButtons[s].setTextColor(Color.parseColor(if (active) "#FFFFFF" else "#0F172A"))
        }

        placeModeBtn.text = if (placePinMode) "Нажмите фото" else "+ Метка"
        placeModeBtn.setBackgroundColor(Color.parseColor(if (placePinMode) "#DC2626" else "#2563EB"))

        val currentPins = pins.filter { it.yard == activeYard && it.side == activeSide }
        val photoPath = sidePhotos[activeYard][activeSide]
        val photosDone = sidePhotos[activeYard].count { it.isNotEmpty() }
        statusText.text = "Пл.$activeYard | Ракурсов: $photosDone/4 | Меток на стороне: ${currentPins.size}"

        photoPinView.setData(
            photoPath = photoPath,
            pins = currentPins,
            selectedId = selectedPinId,
            placingMode = placePinMode
        )

        pinListContainer.removeAllViews()
        if (currentPins.isEmpty()) {
            pinListContainer.addView(TextView(this).apply {
                text = "На этом ракурсе меток нет. Сделайте фото стороны и нажмите «+ Метка»."
                gravity = Gravity.CENTER
                setPadding(12, 18, 12, 18)
                setTextColor(Color.parseColor("#475569"))
            })
            return
        }

        currentPins.forEachIndexed { idx, pin ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(Color.parseColor(if (pin.id == selectedPinId) "#DBEAFE" else "#FFFFFF"))
                setPadding(16, 12, 12, 12)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 6 }
                setOnClickListener {
                    selectedPinId = pin.id
                    refreshUI()
                    speakText("Склад Гепард. ${pin.client}. ${pin.itemType}.")
                }
            }

            if (pin.talonPath.isNotEmpty() && File(pin.talonPath).exists()) {
                card.addView(ImageView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(84, 84).apply { rightMargin = 12 }
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    setImageBitmap(decodeScaled(pin.talonPath, 160))
                })
            }

            card.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                addView(TextView(this@MainActivity).apply {
                    text = "#${idx + 1} ${pin.client} — ${pin.itemType}"
                    textSize = 15f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor("#0F172A"))
                })
                addView(TextView(this@MainActivity).apply {
                    text = if (pin.talonPath.isNotEmpty()) "Есть фото талона" else "Без фото талона"
                    textSize = 12f
                    setTextColor(Color.parseColor("#2563EB"))
                })
            })

            card.addView(Button(this).apply {
                text = "⋮"
                setBackgroundColor(Color.TRANSPARENT)
                setOnClickListener { showPinActionsDialog(pin) }
            })

            pinListContainer.addView(card)
        }
    }

    private fun decodeScaled(path: String, maxDim: Int): Bitmap? =
        decodeOrientedScaled(path, maxDim)


    private fun exportBackup(uri: Uri) {
        Toast.makeText(this, "Создаю архив данных и фотографий…", Toast.LENGTH_LONG).show()
        Thread {
            try {
                val media = linkedMapOf<String, String>()
                fun addMedia(path: String) {
                    if (path.isNotBlank() && File(path).isFile && !media.containsKey(path)) {
                        media[path] = "media/${media.size}_${File(path).name}"
                    }
                }
                for (y in 1..4) for (side in 0..3) {
                    addMedia(sidePhotos[y][side])
                    comparisonPhotos[y][side].forEach { addMedia(it.path); addMedia(it.baselinePath) }
                }
                pins.forEach { addMedia(it.talonPath) }

                val state = JSONObject()
                val photoJson = JSONObject()
                for (y in 1..4) {
                    val arr = JSONArray()
                    for (side in 0..3) arr.put(media[sidePhotos[y][side]] ?: "")
                    photoJson.put(y.toString(), arr)
                }
                state.put("side_photos", photoJson)

                val pinJson = JSONArray()
                pins.forEach { p ->
                    pinJson.put(JSONObject()
                        .put("id", p.id).put("yard", p.yard).put("side", p.side)
                        .put("nx", p.nx.toDouble()).put("ny", p.ny.toDouble())
                        .put("client", p.client).put("itemType", p.itemType)
                        .put("talonPath", media[p.talonPath] ?: "").put("talonText", p.talonText))
                }
                state.put("pins", pinJson)

                val compareJson = JSONObject()
                for (y in 1..4) for (side in 0..3) {
                    val arr = JSONArray()
                    comparisonPhotos[y][side].forEach { item ->
                        val positions = JSONObject()
                        item.pinPositions.forEach { (id, point) ->
                            positions.put(id, JSONArray().put(point.first.toDouble()).put(point.second.toDouble()))
                        }
                        val scores = JSONObject()
                        item.matchScores.forEach { (id, score) -> scores.put(id, score.toDouble()) }
                        arr.put(JSONObject().put("path", media[item.path] ?: "")
                            .put("timestamp", item.timestamp).put("positions", positions)
                            .put("scores", scores).put("baselinePath", media[item.baselinePath] ?: ""))
                    }
                    compareJson.put("${y}_${side}", arr)
                }
                state.put("comparison_photos", compareJson)

                contentResolver.openOutputStream(uri)?.use { stream ->
                    ZipOutputStream(stream).use { zip ->
                        zip.putNextEntry(ZipEntry("state.json"))
                        zip.write(state.toString().toByteArray(Charsets.UTF_8))
                        zip.closeEntry()
                        media.forEach { (source, entry) ->
                            zip.putNextEntry(ZipEntry(entry))
                            File(source).inputStream().use { it.copyTo(zip) }
                            zip.closeEntry()
                        }
                    }
                } ?: throw IllegalStateException("Не удалось записать архив")
                runOnUiThread {
                    Toast.makeText(this, "Архив готов. Выберите Bluetooth или Quick Share, чтобы отправить его.", Toast.LENGTH_LONG).show()
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "application/zip"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    try {
                        startActivity(Intent.createChooser(shareIntent, "Передать архив Склад Гепард"))
                    } catch (_: Exception) { }
                }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "Экспорт не выполнен: ${e.message}", Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    private fun importBackup(uri: Uri) {
        Toast.makeText(this, "Загружаю архив…", Toast.LENGTH_LONG).show()
        Thread {
            val temp = File(cacheDir, "gepard_import_${System.currentTimeMillis()}").apply { mkdirs() }
            try {
                var stateText: String? = null
                contentResolver.openInputStream(uri)?.use { input ->
                    ZipInputStream(input).use { zip ->
                        while (true) {
                            val entry = zip.nextEntry ?: break
                            val name = entry.name.replace("\\", "/")
                            if (name == "state.json") {
                                val bytes = ByteArrayOutputStream()
                                zip.copyTo(bytes)
                                stateText = bytes.toString("UTF-8")
                            } else if (name.startsWith("media/") && !name.contains("..") && !entry.isDirectory) {
                                val target = File(temp, name.substringAfter("media/"))
                                target.parentFile?.mkdirs()
                                target.outputStream().use { zip.copyTo(it) }
                            }
                            zip.closeEntry()
                        }
                    }
                } ?: throw IllegalStateException("Не удалось открыть архив")
                val state = JSONObject(stateText ?: throw IllegalStateException("В архиве отсутствует state.json"))
                val destination = File(filesDir, "gepard_photos/import_${System.currentTimeMillis()}").apply { mkdirs() }
                fun restore(path: String): String {
                    if (path.isBlank()) return ""
                    val source = File(temp, path.substringAfter("media/"))
                    if (!source.isFile) return ""
                    val target = File(destination, source.name)
                    source.copyTo(target, overwrite = true)
                    return target.absolutePath
                }

                val newPhotos = Array(5) { MutableList(4) { "" } }
                val photosJson = state.optJSONObject("side_photos") ?: JSONObject()
                for (y in 1..4) {
                    val arr = photosJson.optJSONArray(y.toString()) ?: continue
                    for (side in 0..3) newPhotos[y][side] = restore(arr.optString(side, ""))
                }

                val newPins = mutableListOf<PhotoPin>()
                val pinsJson = state.optJSONArray("pins") ?: JSONArray()
                for (i in 0 until pinsJson.length()) {
                    val p = pinsJson.getJSONObject(i)
                    newPins.add(PhotoPin(
                        p.optString("id", UUID.randomUUID().toString()),
                        p.optInt("yard", 1).coerceIn(1, 4),
                        p.optInt("side", 0).coerceIn(0, 3),
                        p.optDouble("nx", 0.5).toFloat().coerceIn(0f, 1f),
                        p.optDouble("ny", 0.5).toFloat().coerceIn(0f, 1f),
                        p.optString("client", ""), p.optString("itemType", ""),
                        restore(p.optString("talonPath", "")), p.optString("talonText", "")
                    ))
                }

                val newComparisons = Array(5) { Array(4) { mutableListOf<PhotoComparison>() } }
                val compareRoot = state.optJSONObject("comparison_photos") ?: JSONObject()
                for (y in 1..4) for (side in 0..3) {
                    val arr = compareRoot.optJSONArray("${y}_${side}") ?: continue
                    for (i in 0 until arr.length()) {
                        val item = arr.getJSONObject(i)
                        val photoPath = restore(item.optString("path", ""))
                        if (photoPath.isBlank()) continue
                        val positions = linkedMapOf<String, Pair<Float, Float>>()
                        val posJson = item.optJSONObject("positions") ?: JSONObject()
                        val keys = posJson.keys()
                        while (keys.hasNext()) {
                            val id = keys.next()
                            val pair = posJson.optJSONArray(id) ?: continue
                            if (pair.length() >= 2) positions[id] = pair.optDouble(0).toFloat() to pair.optDouble(1).toFloat()
                        }
                        val scores = linkedMapOf<String, Float>()
                        val scoreJson = item.optJSONObject("scores") ?: JSONObject()
                        val scoreKeys = scoreJson.keys()
                        while (scoreKeys.hasNext()) {
                            val id = scoreKeys.next()
                            scores[id] = scoreJson.optDouble(id).toFloat()
                        }
                        newComparisons[y][side].add(PhotoComparison(
                            photoPath, item.optLong("timestamp", 0L), positions, scores,
                            restore(item.optString("baselinePath", ""))
                        ))
                    }
                }

                runOnUiThread {
                    for (y in 1..4) for (side in 0..3) {
                        sidePhotos[y][side] = newPhotos[y][side]
                        comparisonPhotos[y][side].clear()
                        comparisonPhotos[y][side].addAll(newComparisons[y][side])
                    }
                    pins.clear()
                    pins.addAll(newPins)
                    selectedPinId = null
                    placePinMode = false
                    activeYard = 1
                    activeSide = 0
                    saveState()
                    refreshUI()
                    Toast.makeText(this, "Импорт завершён: фотографии, метки и талоны перенесены.", Toast.LENGTH_LONG).show()
                    temp.deleteRecursively()
                }
            } catch (e: Exception) {
                temp.deleteRecursively()
                runOnUiThread { Toast.makeText(this, "Импорт не выполнен: ${e.message}", Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    private fun saveState() {
        val photosJson = JSONObject()
        for (y in 1..4) {
            val arr = JSONArray()
            for (s in 0..3) arr.put(sidePhotos[y][s])
            photosJson.put(y.toString(), arr)
        }

        val pinsArr = JSONArray()
        for (p in pins) {
            pinsArr.put(JSONObject().apply {
                put("id", p.id)
                put("yard", p.yard)
                put("side", p.side)
                put("nx", p.nx.toDouble())
                put("ny", p.ny.toDouble())
                put("client", p.client)
                put("itemType", p.itemType)
                put("talonPath", p.talonPath)
                put("talonText", p.talonText)
            })
        }

        getSharedPreferences("sklad_gepard_photo_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("side_photos", photosJson.toString())
            .putString("pins", pinsArr.toString())
            .putString("comparison_photos", buildComparisonJson().toString())
            .apply()
    }


    private fun buildComparisonJson(): JSONObject {
        val root = JSONObject()
        for (y in 1..4) for (s in 0..3) {
            val arr = JSONArray()
            comparisonPhotos[y][s].forEach { item ->
                val positions = JSONObject()
                item.pinPositions.forEach { (id, point) ->
                    positions.put(id, JSONArray().put(point.first.toDouble()).put(point.second.toDouble()))
                }
                val scores = JSONObject()
                item.matchScores.forEach { (id, score) -> scores.put(id, score.toDouble()) }
                arr.put(JSONObject().put("path", item.path).put("timestamp", item.timestamp)
                    .put("positions", positions).put("scores", scores).put("baselinePath", item.baselinePath))
            }
            root.put("${y}_${s}", arr)
        }
        return root
    }


    private fun showComparisonHistory(baselinePath: String, history: List<PhotoComparison>) {
        if (history.isEmpty()) {
            launchCamera(CaptureTarget.COMPARISON, "compare_${activeYard}_${activeSide + 1}")
            return
        }
        val formatter = java.text.SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault())
        val labels = history.mapIndexed { index, item -> "${index + 1}. ${formatter.format(Date(item.timestamp))}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("История фотографий — ${history.size}")
            .setItems(labels) { _, which ->
                val item = history[which]
                val itemBaseline = item.baselinePath.takeIf { it.isNotEmpty() && File(it).exists() } ?: baselinePath
                showComparisonDialog(itemBaseline, item, activeYard, activeSide)
            }
            .setPositiveButton("Снять новое фото") { _, _ ->
                launchCamera(CaptureTarget.COMPARISON, "compare_${activeYard}_${activeSide + 1}")
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun showComparisonDialog(baselinePath: String, comparison: PhotoComparison, yard: Int, side: Int) {
        val oldBitmap = decodeScaled(baselinePath, 1100)
        val newBitmap = decodeScaled(comparison.path, 1100)
        if (oldBitmap == null || newBitmap == null) {
            oldBitmap?.recycle()
            newBitmap?.recycle()
            Toast.makeText(this, "Не удалось открыть обе фотографии", Toast.LENGTH_SHORT).show()
            return
        }
        val currentPins = pins.filter { it.yard == yard && it.side == side }
        val moved = currentPins.count { pin ->
            val point = comparison.pinPositions[pin.id]
            point != null && hypot(point.first - pin.nx, point.second - pin.ny) > 0.015f
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(14, 8, 14, 8)
        }
        box.addView(TextView(this).apply {
            text = "Найдено товаров: ${comparison.pinPositions.size} из ${currentPins.size}. Переместилось: $moved."
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, 8)
        })
        box.addView(TextView(this).apply {
            text = "Наложение исходного и нового снимка. Ползунок меняет прозрачность; тепловая карта подсвечивает различия."
            textSize = 12f
        })
        val compareView = PhotoCompareView(this, oldBitmap, newBitmap).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 300)
        }
        box.addView(compareView)
        box.addView(SeekBar(this).apply {
            max = 100
            progress = 50
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    compareView.newPhotoAlpha = progress / 100f
                    compareView.invalidate()
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        })
        box.addView(Button(this).apply {
            text = "Показать тепловую карту отличий"
            setOnClickListener {
                compareView.showDifference = !compareView.showDifference
                text = if (compareView.showDifference) "Вернуться к наложению фото" else "Показать тепловую карту отличий"
                invalidate()
                compareView.invalidate()
            }
        })
        box.addView(TextView(this).apply {
            text = "Метки на новом фото:"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 8, 0, 4)
        })
        box.addView(PhotoComparisonPinView(this, newBitmap, currentPins, comparison.pinPositions).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 360)
        })
        currentPins.forEach { pin ->
            val point = comparison.pinPositions[pin.id]
            box.addView(TextView(this).apply {
                text = if (point == null) {
                    "• ${pin.client} — ${pin.itemType}: не удалось уверенно найти"
                } else {
                    val shift = hypot(point.first - pin.nx, point.second - pin.ny)
                    val score = ((comparison.matchScores[pin.id] ?: 0f) * 100).toInt()
                    val state = if (shift > 0.015f) "ПЕРЕМЕЩЁН" else "на прежнем месте"
                    "• ${pin.client} — ${pin.itemType}: $state; сдвиг ${"%.1f".format(Locale.US, shift * 100)}% кадра; совпадение $score%"
                }
                textSize = 13f
                setPadding(2, 4, 2, 4)
            })
        }
        box.addView(TextView(this).apply {
            text = "Важно: для точного поиска снимайте с того же места и расстояния. При другом ракурсе или сильном перекрытии товара автоматическая метка может не найтись."
            textSize = 11f
            setPadding(0, 8, 0, 0)
        })
        AlertDialog.Builder(this).setTitle("Подробное сравнение")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Готово", null)
            .setNeutralButton("История") { _, _ ->
                showComparisonHistory(baselinePath, comparisonPhotos[yard][side])
            }
            .setNegativeButton("Снять ещё") { _, _ ->
                launchCamera(CaptureTarget.COMPARISON, "compare_${yard}_${side + 1}")
            }.show()
    }

    private fun findPinPositions(
        baselinePath: String,
        currentPath: String,
        sidePins: List<PhotoPin>
    ): Pair<Map<String, Pair<Float, Float>>, Map<String, Float>> {
        if (sidePins.isEmpty()) return emptyMap<String, Pair<Float, Float>>() to emptyMap()
        val base = decodeScaled(baselinePath, 1400) ?: return emptyMap<String, Pair<Float, Float>>() to emptyMap()
        val current = decodeScaled(currentPath, 1400) ?: run {
            base.recycle()
            return emptyMap<String, Pair<Float, Float>>() to emptyMap()
        }
        val bw = base.width
        val bh = base.height
        val nw = current.width
        val nh = current.height
        if (bw < 100 || bh < 100 || nw < 100 || nh < 100) {
            base.recycle()
            current.recycle()
            return emptyMap<String, Pair<Float, Float>>() to emptyMap()
        }

        val basePixels = IntArray(bw * bh)
        val currentPixels = IntArray(nw * nh)
        base.getPixels(basePixels, 0, bw, 0, 0, bw, bh)
        current.getPixels(currentPixels, 0, nw, 0, 0, nw, nh)
        fun gray(pixel: Int): Int =
            (0.299 * Color.red(pixel) + 0.587 * Color.green(pixel) + 0.114 * Color.blue(pixel)).toInt()
        val baseGray = ByteArray(basePixels.size) { gray(basePixels[it]).toByte() }
        val currentGray = ByteArray(currentPixels.size) { gray(currentPixels[it]).toByte() }

        // A broad 13x13 visual fingerprint is much more distinctive than the old 7x7 sample.
        val offsets = (-36..36 step 6).toList()
        val sampleCount = offsets.size * offsets.size
        val imageScale = min(nw.toFloat() / bw, nh.toFloat() / bh)
        val scaleCandidates = floatArrayOf(0.80f, 0.92f, 1.0f, 1.08f, 1.20f)
        val searchStep = maxOf(5, minOf(nw, nh) / 180)
        val positions = linkedMapOf<String, Pair<Float, Float>>()
        val scores = linkedMapOf<String, Float>()

        for (pin in sidePins) {
            val centerX = (pin.nx * bw).toInt()
            val centerY = (pin.ny * bh).toInt()
            if (centerX < 40 || centerY < 40 || centerX >= bw - 40 || centerY >= bh - 40) continue

            val template = IntArray(sampleCount)
            var index = 0
            var templateSum = 0.0
            var templateSq = 0.0
            for (dy in offsets) for (dx in offsets) {
                val value = baseGray[(centerY + dy) * bw + centerX + dx].toInt() and 0xff
                template[index++] = value
                templateSum += value
                templateSq += value * value
            }
            val templateVariance = templateSq - templateSum * templateSum / sampleCount
            if (templateVariance < 700.0) continue
            val templateMean = templateSum / sampleCount

            val maxOffset = (36f * imageScale * 1.20f).toInt() + 2
            if (nw <= maxOffset * 2 + 2 || nh <= maxOffset * 2 + 2) continue
            var bestScore = -1.0
            var bestX = -1
            var bestY = -1

            fun scoreAt(x: Int, y: Int, scale: Float): Double {
                var sum = 0.0
                var sumSq = 0.0
                var dot = 0.0
                var k = 0
                for (dy in offsets) for (dx in offsets) {
                    val tx = (dx * imageScale * scale).toInt()
                    val ty = (dy * imageScale * scale).toInt()
                    val value = currentGray[(y + ty) * nw + x + tx].toInt() and 0xff
                    val sample = template[k++]
                    sum += value
                    sumSq += value * value
                    dot += value * sample
                }
                val variance = sumSq - sum * sum / sampleCount
                if (variance < 700.0) return -1.0
                val covariance = dot - sum * templateMean
                return covariance / sqrt(templateVariance * variance)
            }

            var y = maxOffset
            while (y < nh - maxOffset) {
                var x = maxOffset
                while (x < nw - maxOffset) {
                    for (scale in scaleCandidates) {
                        val score = scoreAt(x, y, scale)
                        if (score > bestScore) {
                            bestScore = score
                            bestX = x
                            bestY = y
                        }
                    }
                    x += searchStep
                }
                y += searchStep
            }

            // Refine the best coarse match to single-pixel precision.
            if (bestX >= 0) {
                val coarseX = bestX
                val coarseY = bestY
                for (yy in (coarseY - searchStep).coerceAtLeast(maxOffset)..(coarseY + searchStep).coerceAtMost(nh - maxOffset - 1)) {
                    for (xx in (coarseX - searchStep).coerceAtLeast(maxOffset)..(coarseX + searchStep).coerceAtMost(nw - maxOffset - 1)) {
                        for (scale in scaleCandidates) {
                            val score = scoreAt(xx, yy, scale)
                            if (score > bestScore) {
                                bestScore = score
                                bestX = xx
                                bestY = yy
                            }
                        }
                    }
                }
            }

            // Reject weak matches rather than placing a marker on a random similar patch.
            if (bestX >= 0 && bestScore >= 0.68) {
                positions[pin.id] = (bestX.toFloat() / nw) to (bestY.toFloat() / nh)
                scores[pin.id] = bestScore.toFloat()
            }
        }
        base.recycle()
        current.recycle()
        return positions to scores
    }

    private fun showCropAndRecognizeDialog(path: String, onText: (String) -> Unit) {
        val source = decodeScaled(path, 3000)
        if (source == null) {
            Toast.makeText(this, "Не удалось открыть фото талона", Toast.LENGTH_SHORT).show()
            return
        }
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(12, 8, 12, 8) }
        content.addView(TextView(this).apply {
            text = "Обведите рамкой только область с печатным текстом, затем нажмите «Распознать»."
            textSize = 13f
        })
        val cropView = CropSelectionView(this, source).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 340)
        }
        content.addView(cropView)
        AlertDialog.Builder(this).setTitle("Выбор текста талона").setView(content)
            .setPositiveButton("Распознать") { _, _ ->
                val cropped = cropView.getCroppedBitmap()
                if (cropped == null) Toast.makeText(this, "Сначала выделите область текста", Toast.LENGTH_SHORT).show()
                else recognizeTicketText(cropped, onText)
            }
            .setNegativeButton("Пропустить", null)
            .show()
    }

    private fun recognizeTicketText(bitmap: Bitmap, onText: (String) -> Unit) {
        Toast.makeText(this, "Распознаю талон: русский, украинский, английский…", Toast.LENGTH_LONG).show()
        ocrExecutor.execute {
            var api: TessBaseAPI? = null
            var binary: Bitmap? = null
            var gray: Bitmap? = null
            try {
                val dataDir = File(filesDir, "tesseract").apply { mkdirs() }
                val tessdata = File(dataDir, "tessdata").apply { mkdirs() }
                for (lang in listOf("rus", "ukr", "eng")) {
                    val model = File(tessdata, "$lang.traineddata")
                    if (!model.exists() || model.length() < 500_000L) {
                        // Prefer models bundled in the APK so OCR also works without mobile internet.
                        try {
                            assets.open("tessdata/$lang.traineddata").use { input ->
                                FileOutputStream(model).use { output -> input.copyTo(output) }
                            }
                        } catch (_: Exception) { }
                    }
                    if (!model.exists() || model.length() < 500_000L) {
                        val temp = File(tessdata, "$lang.traineddata.part")
                        val connection = URL("https://raw.githubusercontent.com/tesseract-ocr/tessdata_fast/main/$lang.traineddata")
                            .openConnection() as java.net.HttpURLConnection
                        try {
                            connection.connectTimeout = 30000
                            connection.readTimeout = 90000
                            connection.instanceFollowRedirects = true
                            connection.setRequestProperty("User-Agent", "SkladGepard-Android")
                            if (connection.responseCode != 200) {
                                throw IllegalStateException("Не удалось загрузить модель $lang (HTTP ${connection.responseCode})")
                            }
                            connection.inputStream.use { input ->
                                FileOutputStream(temp).use { output -> input.copyTo(output) }
                            }
                        } finally {
                            connection.disconnect()
                        }
                        if (temp.length() < 500_000L) {
                            temp.delete()
                            throw IllegalStateException("Модель $lang загружена не полностью")
                        }
                        if (model.exists()) model.delete()
                        if (!temp.renameTo(model)) {
                            temp.copyTo(model, overwrite = true)
                            temp.delete()
                        }
                    }
                }

                val scale = maxOf(1f, 1800f / bitmap.width).coerceAtMost(2.5f)
                val targetWidth = (bitmap.width * scale).toInt().coerceAtMost(2600)
                val targetHeight = (bitmap.height * (targetWidth.toFloat() / bitmap.width))
                    .toInt().coerceAtMost(3600)
                val enlarged = Bitmap.createScaledBitmap(bitmap, targetWidth, targetHeight, true)
                val histogram = IntArray(256)
                val row = IntArray(targetWidth)
                for (y in 0 until targetHeight) {
                    enlarged.getPixels(row, 0, targetWidth, 0, y, targetWidth, 1)
                    for (pixel in row) {
                        val value = (0.299 * Color.red(pixel) + 0.587 * Color.green(pixel) + 0.114 * Color.blue(pixel)).toInt()
                        histogram[value]++
                    }
                }
                var sum = 0.0
                for (i in 0..255) sum += i * histogram[i]
                var sumBackground = 0.0
                var weightBackground = 0
                var bestVariance = -1.0
                var threshold = 150
                for (i in 0..255) {
                    weightBackground += histogram[i]
                    if (weightBackground == 0) continue
                    val weightForeground = targetWidth * targetHeight - weightBackground
                    if (weightForeground == 0) break
                    sumBackground += i * histogram[i]
                    val meanBackground = sumBackground / weightBackground
                    val meanForeground = (sum - sumBackground) / weightForeground
                    val variance = weightBackground.toDouble() * weightForeground *
                        (meanBackground - meanForeground) * (meanBackground - meanForeground)
                    if (variance > bestVariance) {
                        bestVariance = variance
                        threshold = i
                    }
                }
                gray = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
                binary = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
                val grayRow = IntArray(targetWidth)
                val binaryRow = IntArray(targetWidth)
                for (y in 0 until targetHeight) {
                    enlarged.getPixels(row, 0, targetWidth, 0, y, targetWidth, 1)
                    for (x in 0 until targetWidth) {
                        val pixel = row[x]
                        val value = (0.299 * Color.red(pixel) + 0.587 * Color.green(pixel) + 0.114 * Color.blue(pixel)).toInt()
                        grayRow[x] = Color.rgb(value, value, value)
                        binaryRow[x] = if (value < threshold) Color.BLACK else Color.WHITE
                    }
                    gray!!.setPixels(grayRow, 0, targetWidth, 0, y, targetWidth, 1)
                    binary!!.setPixels(binaryRow, 0, targetWidth, 0, y, targetWidth, 1)
                }
                if (enlarged !== bitmap) enlarged.recycle()

                val tessApi = TessBaseAPI()
                api = tessApi
                if (!tessApi.init(dataDir.absolutePath, "rus+ukr+eng")) {
                    throw IllegalStateException("Tesseract не запустился. Проверьте загрузку языковых моделей.")
                }
                tessApi.setVariable("user_defined_dpi", "300")
                tessApi.setVariable("preserve_interword_spaces", "1")
                var result = ""
                val imageVariants = listOf(binary!!, gray!!, bitmap)
                val languages = listOf("rus+ukr+eng", "rus", "ukr", "eng")
                val pageModes = listOf(6, 11, 4, 3)
                search@ for (language in languages) {
                    if (language != "rus+ukr+eng") {
                        tessApi.end()
                        if (!tessApi.init(dataDir.absolutePath, language)) continue
                    }
                    for (candidate in imageVariants) {
                        for (mode in pageModes) {
                            tessApi.setPageSegMode(mode)
                            tessApi.setImage(candidate)
                            val attempt = tessApi.getUTF8Text().orEmpty().trim()
                            if (attempt.length > result.length) result = attempt
                            if (result.length >= 18 && result.count { it.isLetterOrDigit() } >= 10) break@search
                        }
                    }
                }

                runOnUiThread {
                    if (result.isBlank()) {
                        Toast.makeText(this, "Текст не найден. Поднесите камеру ближе, уберите блики и выделите только текст.", Toast.LENGTH_LONG).show()
                    } else {
                        onText(result)
                        Toast.makeText(this, "Текст распознан. Проверьте его перед сохранением.", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "Ошибка распознавания: ${e.message ?: e.javaClass.simpleName}", Toast.LENGTH_LONG).show()
                }
            } finally {
                try { api?.recycle() } catch (_: Exception) {}
                try { binary?.recycle() } catch (_: Exception) {}
                try { gray?.recycle() } catch (_: Exception) {}
                if (!bitmap.isRecycled) bitmap.recycle()
            }
        }
    }

    private fun loadState() {
        val prefs = getSharedPreferences("sklad_gepard_photo_prefs", Context.MODE_PRIVATE)
        prefs.getString("side_photos", null)?.let { raw ->
            try {
                val obj = JSONObject(raw)
                for (y in 1..4) {
                    val arr = obj.optJSONArray(y.toString()) ?: continue
                    for (s in 0..3) {
                        sidePhotos[y][s] = arr.optString(s, "")
                    }
                }
            } catch (_: Exception) {}
        }

        prefs.getString("comparison_photos", null)?.let { raw ->
            try {
                val root = JSONObject(raw)
                for (y in 1..4) for (s in 0..3) {
                    val arr = root.optJSONArray("${y}_${s}") ?: continue
                    for (i in 0 until arr.length()) {
                        val item = arr.getJSONObject(i)
                        val path = item.optString("path", "")
                        if (path.isNotEmpty() && File(path).exists()) {
                            val positionObject = item.optJSONObject("positions") ?: JSONObject()
                            val positions = linkedMapOf<String, Pair<Float, Float>>()
                            val keys = positionObject.keys()
                            while (keys.hasNext()) {
                                val id = keys.next()
                                val pair = positionObject.optJSONArray(id) ?: continue
                                if (pair.length() >= 2) {
                                    positions[id] = pair.optDouble(0).toFloat() to pair.optDouble(1).toFloat()
                                }
                            }
                            val scoreObject = item.optJSONObject("scores") ?: JSONObject()
                            val scores = linkedMapOf<String, Float>()
                            val scoreKeys = scoreObject.keys()
                            while (scoreKeys.hasNext()) {
                                val id = scoreKeys.next()
                                scores[id] = scoreObject.optDouble(id).toFloat()
                            }
                            comparisonPhotos[y][s].add(
                                PhotoComparison(
                                    path, item.optLong("timestamp", 0L), positions, scores,
                                    item.optString("baselinePath", "")
                                )
                            )
                        }
                    }
                }
            } catch (_: Exception) {}
        }
        prefs.getString("pins", null)?.let { raw ->
            try {
                val arr = JSONArray(raw)
                pins.clear()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    pins.add(
                        PhotoPin(
                            id = o.getString("id"),
                            yard = o.optInt("yard", 1),
                            side = o.optInt("side", 0),
                            nx = o.optDouble("nx", 0.5).toFloat(),
                            ny = o.optDouble("ny", 0.5).toFloat(),
                            client = o.optString("client", ""),
                            itemType = o.optString("itemType", ""),
                            talonPath = o.optString("talonPath", ""),
                            talonText = o.optString("talonText", "")
                        )
                    )
                }
            } catch (_: Exception) {}
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts.language = Locale("ru", "RU")
            tts.setSpeechRate(0.92f)
            val best = tts.voices?.firstOrNull {
                it.locale.language == "ru" && !it.isNetworkConnectionRequired && it.quality >= 400
            } ?: tts.voices?.firstOrNull { it.locale.language == "ru" }
            if (best != null) tts.voice = best
            ttsReady = true
        }
    }

    override fun onDestroy() {
        ocrExecutor.shutdown()
        comparisonExecutor.shutdown()
        if (::tts.isInitialized) {
            tts.stop()
            tts.shutdown()
        }
        super.onDestroy()
    }
}


class PhotoCompareView(context: Context, private val oldBitmap: Bitmap, private val newBitmap: Bitmap) : View(context) {
    var newPhotoAlpha: Float = 0.5f
    var showDifference: Boolean = false
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val rect = RectF()
    private var differenceBitmap: Bitmap? = null
    private var alignedNewBitmap: Bitmap? = null

    private fun getAlignedNewBitmap(): Bitmap {
        alignedNewBitmap?.let { return it }
        val w = 800
        val h = (w * oldBitmap.height.toFloat() / oldBitmap.width).toInt().coerceIn(300, 1200)
        val baseSmall = Bitmap.createScaledBitmap(oldBitmap, 160, 120, true)
        val newSmall = Bitmap.createScaledBitmap(newBitmap, 160, 120, true)
        val basePixels = IntArray(160 * 120)
        val newPixels = IntArray(160 * 120)
        baseSmall.getPixels(basePixels, 0, 160, 0, 0, 160, 120)
        newSmall.getPixels(newPixels, 0, 160, 0, 0, 160, 120)
        var bestDx = 0
        var bestDy = 0
        var bestError = Double.MAX_VALUE
        // Estimate small camera shifts from the warehouse background before highlighting moved stock.
        for (dy in -12..12) for (dx in -12..12) {
            var error = 0.0
            var samples = 0
            for (y in 14..106 step 3) {
                val yy = y + dy
                if (yy !in 0..119) continue
                for (x in 14..146 step 3) {
                    val xx = x + dx
                    if (xx !in 0..159) continue
                    val a = basePixels[y * 160 + x]
                    val b = newPixels[yy * 160 + xx]
                    val ga = (Color.red(a) * 30 + Color.green(a) * 59 + Color.blue(a) * 11) / 100
                    val gb = (Color.red(b) * 30 + Color.green(b) * 59 + Color.blue(b) * 11) / 100
                    error += kotlin.math.abs(ga - gb)
                    samples++
                }
            }
            if (samples > 0 && error / samples < bestError) {
                bestError = error / samples
                bestDx = dx
                bestDy = dy
            }
        }
        if (baseSmall !== oldBitmap) baseSmall.recycle()
        if (newSmall !== newBitmap) newSmall.recycle()

        val scaledNew = Bitmap.createScaledBitmap(newBitmap, w, h, true)
        val aligned = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(aligned)
        canvas.drawColor(Color.BLACK)
        canvas.drawBitmap(
            scaledNew,
            -bestDx * (w / 160f),
            -bestDy * (h / 120f),
            paint
        )
        if (scaledNew !== newBitmap) scaledNew.recycle()
        alignedNewBitmap = aligned
        return aligned
    }

    private fun getDifferenceBitmap(): Bitmap {
        differenceBitmap?.let { return it }
        val w = 800
        val h = (w * oldBitmap.height.toFloat() / oldBitmap.width).toInt().coerceIn(300, 1200)
        val first = Bitmap.createScaledBitmap(oldBitmap, w, h, true)
        val second = getAlignedNewBitmap()
        val a = IntArray(w * h)
        val b = IntArray(w * h)
        first.getPixels(a, 0, w, 0, 0, w, h)
        second.getPixels(b, 0, w, 0, 0, w, h)
        val diff = IntArray(w * h)
        for (i in diff.indices) {
            val delta = (
                kotlin.math.abs(Color.red(a[i]) - Color.red(b[i])) +
                kotlin.math.abs(Color.green(a[i]) - Color.green(b[i])) +
                kotlin.math.abs(Color.blue(a[i]) - Color.blue(b[i]))
            ) / 3
            val intensity = ((delta - 8).coerceAtLeast(0) * 3).coerceAtMost(255)
            diff[i] = Color.rgb(intensity, intensity / 10, 0)
        }
        if (first !== oldBitmap) first.recycle()
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
            it.setPixels(diff, 0, w, 0, 0, w, h)
            differenceBitmap = it
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.BLACK)
        val scale = min(width / oldBitmap.width.toFloat(), height / oldBitmap.height.toFloat())
        val w = oldBitmap.width * scale
        val h = oldBitmap.height * scale
        rect.set((width - w) / 2f, (height - h) / 2f, (width + w) / 2f, (height + h) / 2f)
        if (showDifference) {
            paint.alpha = 255
            canvas.drawBitmap(getDifferenceBitmap(), null, rect, paint)
        } else {
            paint.alpha = 255
            canvas.drawBitmap(oldBitmap, null, rect, paint)
            paint.alpha = (newPhotoAlpha * 255).toInt()
            canvas.drawBitmap(getAlignedNewBitmap(), null, rect, paint)
            paint.alpha = 255
        }
    }
}

class PhotoComparisonPinView(
    context: Context,
    private val photo: Bitmap,
    private val pins: List<PhotoPin>,
    private val positions: Map<String, Pair<Float, Float>>
) : View(context) {
    private val imageRect = RectF()
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(220, 38, 38); style = Paint.Style.FILL }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 4f }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 23f; typeface = Typeface.DEFAULT_BOLD }
    private val labelBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCC111827.toInt() }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.BLACK)
        val scale = min(width / photo.width.toFloat(), height / photo.height.toFloat())
        val w = photo.width * scale
        val h = photo.height * scale
        imageRect.set((width - w) / 2f, (height - h) / 2f, (width + w) / 2f, (height + h) / 2f)
        canvas.drawBitmap(photo, null, imageRect, bitmapPaint)
        pins.forEachIndexed { index, pin ->
            val point = positions[pin.id] ?: return@forEachIndexed
            val x = imageRect.left + point.first * imageRect.width()
            val y = imageRect.top + point.second * imageRect.height()
            canvas.drawCircle(x, y, 22f, markerPaint)
            canvas.drawCircle(x, y, 22f, ringPaint)
            val label = "${index + 1}. ${pin.client.take(12)}"
            val labelWidth = labelPaint.measureText(label)
            val left = (x + 26f).coerceAtMost(width - labelWidth - 12f)
            val top = y.coerceIn(32f, height - 10f)
            canvas.drawRoundRect(left - 5f, top - 25f, left + labelWidth + 6f, top + 7f, 6f, 6f, labelBg)
            canvas.drawText(label, left, top, labelPaint)
        }
    }
}

class CropSelectionView(context: Context, private val source: Bitmap) : View(context) {
    private val imageRect = RectF()
    private val selection = RectF()
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val shadePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x66000000 }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.YELLOW; style = Paint.Style.STROKE; strokeWidth = 4f }
    private var startX = 0f
    private var startY = 0f
    private var dragging = false

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.BLACK)
        val scale = min(width / source.width.toFloat(), height / source.height.toFloat())
        val w = source.width * scale
        val h = source.height * scale
        imageRect.set((width - w) / 2f, (height - h) / 2f, (width + w) / 2f, (height + h) / 2f)
        canvas.drawBitmap(source, null, imageRect, bitmapPaint)
        if (!selection.isEmpty) {
            canvas.drawRect(imageRect.left, imageRect.top, imageRect.right, selection.top, shadePaint)
            canvas.drawRect(imageRect.left, selection.bottom, imageRect.right, imageRect.bottom, shadePaint)
            canvas.drawRect(imageRect.left, selection.top, selection.left, selection.bottom, shadePaint)
            canvas.drawRect(selection.right, selection.top, imageRect.right, selection.bottom, shadePaint)
            canvas.drawRect(selection, borderPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                startX = event.x.coerceIn(imageRect.left, imageRect.right)
                startY = event.y.coerceIn(imageRect.top, imageRect.bottom)
                selection.set(startX, startY, startX, startY)
                dragging = true
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> if (dragging) {
                selection.set(min(startX, event.x), min(startY, event.y), maxOf(startX, event.x), maxOf(startY, event.y))
                selection.intersect(imageRect)
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> {
                dragging = false
                selection.intersect(imageRect)
                invalidate()
                return true
            }
        }
        return true
    }

    fun getCroppedBitmap(): Bitmap? {
        if (selection.width() < 20f || selection.height() < 20f || imageRect.isEmpty) return null
        val sx = source.width / imageRect.width()
        val sy = source.height / imageRect.height()
        val left = ((selection.left - imageRect.left) * sx).toInt().coerceIn(0, source.width - 1)
        val top = ((selection.top - imageRect.top) * sy).toInt().coerceIn(0, source.height - 1)
        val right = ((selection.right - imageRect.left) * sx).toInt().coerceIn(left + 1, source.width)
        val bottom = ((selection.bottom - imageRect.top) * sy).toInt().coerceIn(top + 1, source.height)
        return Bitmap.createBitmap(source, left, top, right - left, bottom - top)
    }
}

class PhotoPinView(
    context: Context,
    private val onPhotoTapForNewPin: (nx: Float, ny: Float) -> Unit,
    private val onPinClick: (PhotoPin) -> Unit
) : View(context) {

    private var bitmap: Bitmap? = null
    private var pins: List<PhotoPin> = emptyList()
    private var selectedId: String? = null
    private var placingMode = false
    private val imageRect = RectF()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#0F172A") }
    private val emptyTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CBD5E1")
        textSize = 28f
        textAlign = Paint.Align.CENTER
    }
    private val pinPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(220, 25, 25); style = Paint.Style.STROKE; strokeWidth = 8f; strokeCap = Paint.Cap.ROUND }
    private val selectedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 110, 0); style = Paint.Style.STROKE; strokeWidth = 10f; strokeCap = Paint.Cap.ROUND }
    private val arrowHeadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(220, 25, 25); style = Paint.Style.FILL }
    private val selectedArrowHeadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 110, 0); style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val tagBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#CC0F172A") }
    private val tagTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 22f
        typeface = Typeface.DEFAULT_BOLD
    }

    fun setData(photoPath: String, pins: List<PhotoPin>, selectedId: String?, placingMode: Boolean) {
        this.bitmap = decodeOrientedScaled(photoPath, 1600)
        this.pins = pins
        this.selectedId = selectedId
        this.placingMode = placingMode
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawRoundRect(0f, 0f, w, h, 16f, 16f, bgPaint)

        val bmp = bitmap
        if (bmp == null) {
            canvas.drawText("Нажмите «📷 Фото стороны» для съёмки", w / 2f, h / 2f, emptyTextPaint)
            imageRect.setEmpty()
            return
        }

        val scale = min(w / bmp.width.toFloat(), h / bmp.height.toFloat())
        val dw = bmp.width * scale
        val dh = bmp.height * scale
        val left = (w - dw) / 2f
        val top = (h - dh) / 2f
        imageRect.set(left, top, left + dw, top + dh)
        canvas.drawBitmap(bmp, null, imageRect, null)

        pins.forEachIndexed { idx, pin ->
            val px = imageRect.left + pin.nx * imageRect.width()
            val py = imageRect.top + pin.ny * imageRect.height()
            val selected = pin.id == selectedId
            val shaft = if (selected) selectedPaint else pinPaint
            val head = if (selected) selectedArrowHeadPaint else arrowHeadPaint
            val tipY = py
            val topY = (py - 72f).coerceAtLeast(10f)
            canvas.drawLine(px, topY, px, tipY - 4f, shaft)
            val arrow = Path().apply {
                moveTo(px, tipY + 1f)
                lineTo(px - 15f, tipY - 20f)
                lineTo(px + 15f, tipY - 20f)
                close()
            }
            canvas.drawPath(arrow, head)

            val label = "${idx + 1}. ${pin.client.take(10)}"
            val textW = tagTextPaint.measureText(label)
            val tx = (px + 24f).coerceAtMost(w - textW - 18f)
            val ty = py.coerceIn(34f, h - 14f)
            canvas.drawRoundRect(tx - 6f, ty - 24f, tx + textW + 10f, ty + 8f, 8f, 8f, tagBgPaint)
            canvas.drawText(label, tx, ty, tagTextPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action != MotionEvent.ACTION_UP || bitmap == null || imageRect.isEmpty()) return true

        val hit = pins.firstOrNull { pin ->
            val px = imageRect.left + pin.nx * imageRect.width()
            val py = imageRect.top + pin.ny * imageRect.height()
            hypot(event.x - px, event.y - (py - 34f)) <= 58f
        }
        if (hit != null) {
            onPinClick(hit)
            performClick()
            return true
        }

        if (placingMode && imageRect.contains(event.x, event.y)) {
            val nx = ((event.x - imageRect.left) / imageRect.width()).coerceIn(0f, 1f)
            val ny = ((event.y - imageRect.top) / imageRect.height()).coerceIn(0f, 1f)
            onPhotoTapForNewPin(nx, ny)
            performClick()
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()
}
