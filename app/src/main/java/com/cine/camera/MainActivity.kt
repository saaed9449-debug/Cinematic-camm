package com.cine.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.*
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.effect.SingleColorLut
import androidx.media3.transformer.*
import java.io.File
import kotlin.random.Random

/** One colour grade shared by preview, photos and video (measured from the reference clip). */
object Grade {
    private const val S = 1.2f      // contrast
    private const val O = -15f      // crushes blacks
    val matrix = ColorMatrix(floatArrayOf(
        S * 1.04f, 0f, 0f, 0f, O + 6f,   // warm shadows/skin
        0f, S, 0f, 0f, O,
        0f, 0f, S, 0f, O + 4f,           // slightly cool lift
        0f, 0f, 0f, 1f, 0f
    )).apply { postConcat(ColorMatrix().apply { setSaturation(1.18f) }) }

    fun filter() = ColorMatrixColorFilter(matrix)

    fun lut(n: Int = 33): Array<Array<IntArray>> {
        val m = matrix.array
        return Array(n) { r -> Array(n) { g -> IntArray(n) { b ->
            val x = r * 255f / (n - 1); val y = g * 255f / (n - 1); val z = b * 255f / (n - 1)
            fun ch(k: Int) = (m[k * 5] * x + m[k * 5 + 1] * y + m[k * 5 + 2] * z + m[k * 5 + 4]).coerceIn(0f, 255f).toInt()
            Color.rgb(ch(0), ch(1), ch(2))
        } } }
    }

    /** Photo: grade + vignette + film grain. */
    fun style(src: Bitmap): Bitmap {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val c = Canvas(out); val w = src.width.toFloat(); val h = src.height.toFloat()
        c.drawBitmap(src, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG).apply { colorFilter = filter() })
        c.drawRect(0f, 0f, w, h, Paint().apply {
            shader = RadialGradient(w / 2, h / 2, maxOf(w, h) * .75f, intArrayOf(0, 0, 0x99000000.toInt()), floatArrayOf(0f, .45f, 1f), Shader.TileMode.CLAMP)
        })
        val noise = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
        noise.setPixels(IntArray(256 * 256) { val v = Random.nextInt(256); Color.rgb(v, v, v) }, 0, 256, 0, 0, 256, 256)
        c.drawRect(0f, 0f, w, h, Paint().apply {
            shader = BitmapShader(noise, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
            xfermode = PorterDuffXfermode(PorterDuff.Mode.OVERLAY); alpha = 22
        })
        return out
    }
}

class MainActivity : ComponentActivity() {
    private lateinit var preview: PreviewView
    private lateinit var shutter: Button
    private lateinit var modeBtn: Button
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var selector = CameraSelector.DEFAULT_BACK_CAMERA
    private var videoMode = false
    private val mainExec by lazy { ContextCompat.getMainExecutor(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        preview = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE   // TextureView, so the grade can be applied live
            scaleType = PreviewView.ScaleType.FIT_CENTER
            setLayerType(View.LAYER_TYPE_HARDWARE, Paint().apply { colorFilter = Grade.filter() })
        }
        val vignette = View(this)
        vignette.post {
            vignette.background = GradientDrawable().apply {
                gradientType = GradientDrawable.RADIAL_GRADIENT
                colors = intArrayOf(0, 0, 0x99000000.toInt())
                gradientRadius = maxOf(vignette.width, vignette.height) * .75f
                setGradientCenter(.5f, .5f)
            }
        }
        shutter = Button(this).apply { text = "●"; textSize = 28f; setOnClickListener { onShutter() } }
        modeBtn = Button(this).apply { text = "صورة"; setOnClickListener { setMode(!videoMode) } }
        val flip = Button(this).apply { text = "⟲"; setOnClickListener {
            selector = if (selector == CameraSelector.DEFAULT_BACK_CAMERA) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
            bind()
        } }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            addView(modeBtn); addView(shutter); addView(flip)
        }
        root.addView(preview, FrameLayout.LayoutParams(-1, -1))
        root.addView(vignette, FrameLayout.LayoutParams(-1, -1))
        root.addView(bar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { bottomMargin = 48 })
        setContentView(root)

        val need = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (need.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }) bind()
        else registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
            if (r[Manifest.permission.CAMERA] == true) bind() else toast("لازم تسمح بالكاميرا")
        }.launch(need)
    }

    private fun setMode(v: Boolean) { if (recording != null) return; videoMode = v; modeBtn.text = if (v) "فيديو" else "صورة" }
    private fun toast(t: String) = runOnUiThread { Toast.makeText(this, t, Toast.LENGTH_SHORT).show() }

    private fun bind() {
        val f = ProcessCameraProvider.getInstance(this)
        f.addListener({
            try {
                val prov = f.get()
                val pv = Preview.Builder().build().also { it.setSurfaceProvider(preview.surfaceProvider) }
                imageCapture = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY).build()
                videoCapture = VideoCapture.withOutput(Recorder.Builder().setQualitySelector(
                    QualitySelector.fromOrderedList(listOf(Quality.UHD, Quality.FHD, Quality.HD))).build())
                prov.unbindAll()
                prov.bindToLifecycle(this, selector, pv, imageCapture, videoCapture)
            } catch (e: Exception) { toast("تعذر تشغيل الكاميرا: ${e.message}") }
        }, mainExec)
    }

    private fun onShutter() = if (videoMode) toggleRec() else takePhoto()

    private fun takePhoto() {
        val ic = imageCapture ?: return
        val f = File(cacheDir, "p_${System.currentTimeMillis()}.jpg")
        ic.takePicture(ImageCapture.OutputFileOptions.Builder(f).build(), mainExec, object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(r: ImageCapture.OutputFileResults) { Thread { processPhoto(f) }.start() }
            override fun onError(e: ImageCaptureException) { toast("فشل التصوير") }
        })
    }

    private fun processPhoto(f: File) {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, o)
        val opts = BitmapFactory.Options().apply { inSampleSize = if (maxOf(o.outWidth, o.outHeight) > 4500) 2 else 1 }
        var bmp = BitmapFactory.decodeFile(f.path, opts) ?: return
        val deg = when (ExifInterface(f.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f; ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f; else -> 0f }
        if (deg != 0f) bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(deg) }, true)
        val styled = Grade.style(bmp)
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "CINE_${System.currentTimeMillis()}.jpg")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= 29) put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/CineCamera")
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv) ?: return
        contentResolver.openOutputStream(uri)?.use { styled.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        f.delete(); toast("تم حفظ الصورة")
    }

    @SuppressLint("MissingPermission")
    private fun toggleRec() {
        val vc = videoCapture ?: return
        recording?.let { it.stop(); recording = null; shutter.text = "●"; return }
        val f = File(cacheDir, "raw_${System.currentTimeMillis()}.mp4")
        recording = vc.output.prepareRecording(this, FileOutputOptions.Builder(f).build()).withAudioEnabled()
            .start(mainExec) { ev -> if (ev is VideoRecordEvent.Finalize) { if (!ev.hasError()) applyGrade(f) else toast("فشل التسجيل") } }
        shutter.text = "■"
    }

    private fun applyGrade(raw: File) {
        toast("بطبّق الفلتر على الفيديو...")
        val out = File(cacheDir, "cine_${System.currentTimeMillis()}.mp4")
        val item = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(raw)))
            .setEffects(Effects(listOf(), listOf<Effect>(SingleColorLut.createFromCube(Grade.lut())))).build()
        Transformer.Builder(this).addListener(object : Transformer.Listener {
            override fun onCompleted(c: Composition, r: ExportResult) { Thread { saveVideo(out); raw.delete() }.start() }
            override fun onError(c: Composition, r: ExportResult, e: ExportException) { toast("الفلتر فشل، اتحفظ الفيديو الأصلي"); Thread { saveVideo(raw) }.start() }
        }).build().start(item, out.absolutePath)
    }

    private fun saveVideo(f: File) {
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "CINE_${System.currentTimeMillis()}.mp4")
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= 29) put(MediaStore.MediaColumns.RELATIVE_PATH, "Movies/CineCamera")
        }
        val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv) ?: return
        contentResolver.openOutputStream(uri)?.use { o -> f.inputStream().use { it.copyTo(o) } }
        f.delete(); toast("تم حفظ الفيديو")
    }
}
