package com.touchwallpaper.app

import android.Manifest
import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.ProgressBar
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import java.util.concurrent.Executors

/**
 * Minimal single-screen setup UI for selecting the wallpaper video,
 * an optional static wallpaper image, and activating the live wallpaper.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var selectVideoButton: MaterialButton
    private lateinit var selectStaticButton: MaterialButton
    private lateinit var applyWallpaperButton: MaterialButton
    private lateinit var triggerRadioGroup: RadioGroup

    private var hasCustomStaticPhoto = false

    private val ioExecutor = Executors.newSingleThreadExecutor()

    private val requestWallpaperPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                captureSystemWallpaperAsync { openLiveWallpaperPicker() }
            } else {
                openLiveWallpaperPicker()
            }
        }

    private val pickVideoLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri == null) return@registerForActivityResult
            setBusy(true, getString(R.string.saving_video))
            ioExecutor.execute {
                val ok = WallpaperStorage.saveVideoFromUri(this, uri)
                runOnUiThread {
                    setBusy(false, null)
                    if (ok) {
                        Toast.makeText(this, R.string.video_saved, Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this, R.string.save_failed, Toast.LENGTH_SHORT).show()
                    }
                    refreshStatus()
                }
            }
        }

    private val pickStaticImageLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri == null) return@registerForActivityResult
            setBusy(true, getString(R.string.saving_static))
            ioExecutor.execute {
                val ok = WallpaperStorage.saveStaticImageFromUri(this, uri)
                runOnUiThread {
                    setBusy(false, null)
                    if (ok) {
                        hasCustomStaticPhoto = true
                        Toast.makeText(this, R.string.static_saved, Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this, R.string.save_failed, Toast.LENGTH_SHORT).show()
                    }
                    refreshStatus()
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        progressBar = findViewById(R.id.progressBar)
        selectVideoButton = findViewById(R.id.selectVideoButton)
        selectStaticButton = findViewById(R.id.selectStaticButton)
        applyWallpaperButton = findViewById(R.id.applyWallpaperButton)
        triggerRadioGroup = findViewById(R.id.triggerRadioGroup)

        when (WallpaperStorage.getTriggerMode(this)) {
            WallpaperStorage.TRIGGER_TRIPLE_TAP -> triggerRadioGroup.check(R.id.radioTripleTap)
            WallpaperStorage.TRIGGER_DOUBLE_TAP -> triggerRadioGroup.check(R.id.radioDoubleTap)
            else -> triggerRadioGroup.check(R.id.radioTwoFinger)
        }
        triggerRadioGroup.setOnCheckedChangeListener { _, checkedId ->
            val mode = when (checkedId) {
                R.id.radioTripleTap -> WallpaperStorage.TRIGGER_TRIPLE_TAP
                R.id.radioDoubleTap -> WallpaperStorage.TRIGGER_DOUBLE_TAP
                else -> WallpaperStorage.TRIGGER_TWO_FINGER
            }
            WallpaperStorage.setTriggerMode(this, mode)
        }

        selectVideoButton.setOnClickListener {
            pickVideoLauncher.launch("video/*")
        }

        selectStaticButton.setOnClickListener {
            pickStaticImageLauncher.launch("image/*")
        }

        applyWallpaperButton.setOnClickListener {
            if (!WallpaperStorage.hasVideo(this)) {
                Toast.makeText(this, R.string.pick_video_first, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!hasCustomStaticPhoto) {
                ensureSystemWallpaperCapturedThenApply()
            } else {
                openLiveWallpaperPicker()
            }
        }

        if (hasReadImagesPermission()) {
            captureSystemWallpaperAsync(onDone = null)
        }

        refreshStatus()
    }

    private fun readImagesPermission(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_IMAGES
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }

    private fun hasReadImagesPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, readImagesPermission()) ==
            PackageManager.PERMISSION_GRANTED

    private fun ensureSystemWallpaperCapturedThenApply() {
        if (hasReadImagesPermission()) {
            captureSystemWallpaperAsync { openLiveWallpaperPicker() }
        } else {
            requestWallpaperPermissionLauncher.launch(readImagesPermission())
        }
    }

    private fun captureSystemWallpaperAsync(onDone: (() -> Unit)?) {
        ioExecutor.execute {
            try {
                WallpaperStorage.captureSystemWallpaper(this)
            } catch (_: SecurityException) {
                // Handled by permission prompt when user taps Set as Wallpaper.
            }
            runOnUiThread {
                refreshStatus()
                onDone?.invoke()
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        ioExecutor.shutdown()
    }

    private fun setBusy(busy: Boolean, message: String?) {
        progressBar.visibility = if (busy) View.VISIBLE else View.GONE
        selectVideoButton.isEnabled = !busy
        selectStaticButton.isEnabled = !busy
        applyWallpaperButton.isEnabled = !busy
        if (message != null) {
            statusText.text = message
        }
    }

    private fun refreshStatus() {
        val hasVideo = WallpaperStorage.hasVideo(this)
        val hasStatic = WallpaperStorage.hasStaticImage(this)

        statusText.text = when {
            hasVideo && hasStatic -> getString(R.string.status_ready)
            hasVideo -> getString(R.string.status_video_only)
            else -> getString(R.string.status_no_video)
        }
        applyWallpaperButton.isEnabled = hasVideo
    }

    private fun openLiveWallpaperPicker() {
        val component = ComponentName(this, VideoWallpaperService::class.java)
        val directIntent = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER).apply {
            putExtra(WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT, component)
        }
        try {
            startActivity(directIntent)
        } catch (_: Exception) {
            try {
                startActivity(Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER))
            } catch (_: Exception) {
                Toast.makeText(this, R.string.picker_unavailable, Toast.LENGTH_LONG).show()
            }
        }
    }
}
