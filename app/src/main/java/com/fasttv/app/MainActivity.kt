package com.fasttv.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import com.fasttv.app.fastlink.FastLinkService
import com.fasttv.app.ui.FastTvApp
import com.fasttv.app.ui.MainViewModel
import com.fasttv.app.ui.theme.FastTvTheme

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        // Foreground service runs regardless; permission only controls notification visibility.
    }

    private val mediaPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        viewModel.onMediaPermissionResult(granted)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        requestNotificationPermissionIfNeeded()
        FastLinkService.start(this)

        setContent {
            val state by viewModel.uiState.collectAsState()
            FastTvTheme(
                themeId = state.settings.themeId,
                ambientGlowEnabled = state.settings.ambientGlowEnabled
            ) {
                FastTvApp(
                    viewModel = viewModel,
                    onRequestMediaPermission = { requestMediaReadPermission() },
                    onExitApp = {
                        FastLinkService.stop(this)
                        finish()
                    }
                )
            }
        }
        window.decorView.isSoundEffectsEnabled = true
        findViewById<View>(android.R.id.content)?.isSoundEffectsEnabled = true
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshStorageAndLibrary()
    }

    private fun requestMediaReadPermission() {
        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_VIDEO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        val granted = ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            viewModel.onMediaPermissionResult(true)
            return
        }
        try {
            mediaPermissionLauncher.launch(permission)
        } catch (_: Exception) {
            viewModel.showToast("تعذّر فتح نافذة صلاحية قراءة الفيديو على هذا النظام")
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                try {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } catch (_: Exception) {
                }
            }
        }
    }
}
