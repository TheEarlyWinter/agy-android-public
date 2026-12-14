package com.example.agyandroid.compose.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.example.agyandroid.compose.data.AppController
import com.example.agyandroid.compose.data.parsePairText
import com.google.zxing.BinaryBitmap
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The camera page for `agy-bridge pair -qr`: a live preview with a frame to
 * aim at, the hint, and a way out. A code that is not a pairing code leaves
 * the camera running and says why, with the six digits one tap away.
 */
@Composable
fun ScanScreen(controller: AppController, palette: Palette) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var granted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var asked by remember { mutableStateOf(false) }
    var scanErr by remember { mutableStateOf("") }
    val handled = remember { AtomicBoolean(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        granted = isGranted
        if (!isGranted) {
            scanErr = scanHint("permission denied")
        }
    }

    LaunchedEffect(Unit) {
        if (!granted && !asked) {
            asked = true
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    val darkBg = Color(0xFF0C0B12)
    val onDark = Color(0xFFF4F1FA)
    val mutedOnDark = Color(0xFFC9C2DA)
    val faintOnDark = Color(0xFF8B8399)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(darkBg)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(start = 12.dp, end = 12.dp, top = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .height(36.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(Color(0xFFF4F1FA))
                    .clickable {
                        controller.haptic()
                        controller.leaveScan()
                    }
                    .padding(horizontal = 14.dp),
                contentAlignment = Alignment.Center
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = AppIcons.Back, contentDescription = null,
                        tint = Color(0xFF111114), modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.size(4.dp))
                    Text(text = "关闭", fontSize = 14.sp, color = Color(0xFF111114))
                }
            }
            Text(
                text = "对准电脑上 agy-bridge pair -qr 打印的二维码",
                fontSize = 12.sp, color = mutedOnDark,
                modifier = Modifier.weight(1f)
            )
        }

        if (granted) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) {
                CameraPreview(
                    lifecycleOwner = lifecycleOwner,
                    modifier = Modifier.fillMaxSize(),
                    onCode = { text ->
                        if (handled.compareAndSet(false, true)) {
                            runCatching { parsePairText(text) }
                                .onSuccess { target ->
                                    controller.haptic()
                                    controller.leaveScan()
                                    controller.pairWithTarget(target)
                                }
                                .onFailure { error ->
                                    handled.set(false)
                                    scanErr = "这个码不是配对码：${error.message}"
                                }
                        }
                    },
                    onError = { message ->
                        if (scanErr.isEmpty()) scanErr = scanHint(message)
                    }
                )
                Box(
                    modifier = Modifier.align(Alignment.Center),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(220.dp)
                            .clip(RoundedCornerShape(20.dp))
                            .border(2.dp, palette.accent.copy(alpha = 0.95f), RoundedCornerShape(20.dp))
                    )
                }
                if (scanErr.isNotEmpty()) {
                    Text(
                        text = scanErr,
                        fontSize = 12.sp, color = onDark,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .background(darkBg.copy(alpha = 0.72f))
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        textAlign = TextAlign.Center
                    )
                }
            }
        } else if (!asked) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(horizontal = 24.dp, vertical = 40.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically)
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(22.dp),
                    strokeWidth = 2.dp,
                    color = mutedOnDark
                )
                Text(text = "正在打开相机…", fontSize = 13.sp, color = mutedOnDark)
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(horizontal = 24.dp, vertical = 40.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically)
            ) {
                Text(text = "相机没打开", fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = onDark)
                if (scanErr.isNotEmpty()) {
                    Text(
                        text = scanErr,
                        fontSize = 13.sp, color = mutedOnDark,
                        textAlign = TextAlign.Center
                    )
                }
                PillButton(label = "允许相机", height = 40.dp, bg = palette.accent, fg = palette.accentFG) {
                    controller.haptic()
                    permissionLauncher.launch(Manifest.permission.CAMERA)
                }
                PillButton(label = "用配对码", height = 40.dp, bg = Color(0xFFF4F1FA), fg = Color(0xFF111114)) {
                    controller.haptic()
                    controller.leaveScan()
                }
            }
        }

        Text(
            text = "读到一个准的码就直接配对，相机随手关掉",
            fontSize = 11.sp, color = faintOnDark,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 12.dp, bottom = 16.dp, top = 8.dp)
        )
    }
}

/** Why the camera would not open, translated into what the user can do. */
private fun scanHint(message: String): String {
    val lower = message.lowercase()
    return when {
        lower.contains("permission") || lower.contains("denied") ->
            "相机权限被拒了 —— 去系统的应用设置里允许相机，或者直接用下面的 6 位配对码。"
        lower.contains("unsupported") || lower.contains("no plugin") ->
            "这台设备没有可用的相机预览，用下面的 6 位配对码或粘贴配对链接。"
        else -> "相机打不开：$message。用下面的 6 位配对码或粘贴配对链接。"
    }
}

@Composable
private fun CameraPreview(
    lifecycleOwner: androidx.lifecycle.LifecycleOwner,
    modifier: Modifier = Modifier,
    onCode: (String) -> Unit,
    onError: (String) -> Unit
) {
    val context = LocalContext.current
    var provider by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    val executor = remember { Executors.newSingleThreadExecutor() }

    DisposableEffect(lifecycleOwner) {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            runCatching {
                val cameraProvider = future.get()
                provider = cameraProvider
            }.onFailure { onError(it.message ?: "相机不可用") }
        }, ContextCompat.getMainExecutor(context))
        onDispose {
            runCatching { provider?.unbindAll() }
            executor.shutdownNow()
        }
    }

    AndroidView(
        factory = { ctx ->
            val previewView = PreviewView(ctx).apply {
                implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                scaleType = PreviewView.ScaleType.FILL_CENTER
            }
            previewView
        },
        update = { previewView ->
            val cameraProvider = provider ?: return@AndroidView
            val preview = Preview.Builder().build().also {
                it.surfaceProvider = previewView.surfaceProvider
            }
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                .build()
            analysis.setAnalyzer(executor) { proxy ->
                try {
                    decodeQr(proxy)?.let { onCode(it) }
                } catch (_: Exception) {
                    // A frame the reader cannot use is just the next frame.
                } finally {
                    proxy.close()
                }
            }
            runCatching {
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(
                    lifecycleOwner,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    analysis
                )
            }.onFailure { onError(it.message ?: "相机不可用") }
        },
        modifier = modifier
    )
}

private fun decodeQr(proxy: ImageProxy): String? {
    val image = proxy.image ?: return null
    val plane = image.planes.firstOrNull() ?: return null
    val buffer = plane.buffer
    val width = proxy.width
    val height = proxy.height
    val data = ByteArray(buffer.remaining())
    buffer.get(data)
    val source = PlanarYUVLuminanceSource(data, width, height, 0, 0, width, height, false)
    val bitmap = BinaryBitmap(HybridBinarizer(source))
    val result = QRCodeReader().decode(bitmap)
    return result?.text
}
