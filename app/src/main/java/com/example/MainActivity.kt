package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.Coil
import coil.ImageLoader
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.example.data.network.NetworkClientProvider
import com.example.ui.AnimeViewModel
import com.example.ui.Screen
import com.example.ui.components.NimekoNavigationBar
import com.example.ui.components.NimekoNavigationRail
import com.example.ui.screens.*
import com.example.ui.theme.MyApplicationTheme
import java.io.File

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        NetworkClientProvider.initialize(applicationContext)
        Coil.setImageLoader {
            ImageLoader.Builder(applicationContext)
                .okHttpClient { NetworkClientProvider.getImageClient(applicationContext) }
                .memoryCache {
                    MemoryCache.Builder(applicationContext)
                        .maxSizePercent(0.25)
                        .build()
                }
                .diskCache {
                    DiskCache.Builder()
                        .directory(File(cacheDir, "image_cache"))
                        .maxSizeBytes(50L * 1024L * 1024L)
                        .build()
                }
                .crossfade(true)
                .build()
        }
        try {
            val cacheJs = File(cacheDir, "WebView/Default/HTTP Cache/Code Cache/js")
            if (!cacheJs.exists()) cacheJs.mkdirs()
            val cacheWasm = File(cacheDir, "WebView/Default/HTTP Cache/Code Cache/wasm")
            if (!cacheWasm.exists()) cacheWasm.mkdirs()
        } catch (e: Exception) {
            android.util.Log.w("MainActivity", "Failed creating WebView cache dirs: ${e.message}")
        }

        enableEdgeToEdge()

        setContent {
            MyApplicationTheme {
                val viewModel: AnimeViewModel = viewModel()
                val activeScreen by viewModel.activeScreen.collectAsStateWithLifecycle()

                BackHandler(enabled = activeScreen != Screen.Home) {
                    viewModel.goBack()
                }

                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.background)
                ) {
                    val isWideLayout = maxWidth >= 600.dp
                    val showNavChrome = activeScreen != Screen.Episode

                    Scaffold(
                        bottomBar = {
                            if (!isWideLayout && showNavChrome) {
                                NimekoNavigationBar(
                                    activeScreen = activeScreen,
                                    onNavigate = { viewModel.navigateTo(it) }
                                )
                            }
                        },
                        containerColor = MaterialTheme.colorScheme.background,
                        contentWindowInsets = WindowInsets(0, 0, 0, 0)
                    ) { innerPadding ->
                        Row(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(bottom = innerPadding.calculateBottomPadding())
                        ) {
                            if (isWideLayout && showNavChrome) {
                                NimekoNavigationRail(
                                    activeScreen = activeScreen,
                                    onNavigate = { viewModel.navigateTo(it) }
                                )
                                VerticalDivider(
                                    color = MaterialTheme.colorScheme.outline,
                                    thickness = 0.75.dp
                                )
                            }

                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                            ) {
                                AnimatedContent(
                                    targetState = activeScreen,
                                    transitionSpec = {
                                        fadeIn(animationSpec = tween(220)) togetherWith
                                            fadeOut(animationSpec = tween(160))
                                    },
                                    label = "screen_transition"
                                ) { screen ->
                                    when (screen) {
                                        Screen.Home -> HomeScreen(viewModel = viewModel)
                                        Screen.Search -> SearchScreen(viewModel = viewModel)
                                        Screen.Catalog -> CatalogScreen(viewModel = viewModel)
                                        Screen.Detail -> DetailScreen(viewModel = viewModel)
                                        Screen.Episode -> EpisodeScreen(viewModel = viewModel)
                                        Screen.MyList, Screen.Library -> MyListScreen(viewModel = viewModel)
                                        Screen.Schedule -> ScheduleScreen(viewModel = viewModel)
                                        Screen.Profile -> ProfileScreen(viewModel = viewModel)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
