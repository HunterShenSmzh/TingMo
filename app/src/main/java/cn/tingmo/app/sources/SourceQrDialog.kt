package cn.tingmo.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.google.zxing.BarcodeFormat
import com.google.zxing.client.android.Intents
import com.journeyapps.barcodescanner.BarcodeView
import com.journeyapps.barcodescanner.CameraPreview
import com.journeyapps.barcodescanner.DefaultDecoderFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun SourceQrDialog(vm: Reader, dismiss: () -> Unit, onFound: (ScannedSource) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    fun allowed() =
        context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    var camera by remember { mutableStateOf(allowed()) }
    var denied by remember { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    fun read(getText: () -> String) {
        if (reading) return
        camera = false
        reading = true
        error = ""
        val secrets = vm.apiSecrets.filter { it.isNotBlank() }
        scope.launch {
            try {
                onFound(vm.io { parseSourceQr(getText(), secrets) })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.sourceMessage()
            } finally {
                reading = false
            }
        }
    }

    val permission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
            denied = !ok
            camera = ok
            if (!ok) error = "未获得相机权限，仍可从相册识别"
        }
    val album =
        rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (uri != null) read { vm.app.contentResolver.readSourceQr(uri) }
        }

    Modal("扫码导入", dismiss) {
        Hint("支持书源链接、阅读一键导入码和书源 JSON。图片只在本机识别。")
        if (reading) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Hint("正在识别二维码…")
        } else {
            if (camera) {
                QrCamera(
                    onText = { text -> read { text } },
                    onError = {
                        camera = false
                        error = "相机暂时不可用，请重试或从相册识别"
                    },
                )
                Hint("把一个二维码放进取景框，识别成功后会自动停止。")
            } else {
                MainButton(
                    if (error.isBlank()) "相机扫码" else "重新扫码",
                    Modifier.fillMaxWidth(),
                    icon = Icons.Rounded.QrCodeScanner,
                ) {
                    error = ""
                    if (
                        !context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
                    ) {
                        error = "此设备没有可用相机，请从相册识别"
                    } else if (allowed()) {
                        denied = false
                        camera = true
                    } else permission.launch(Manifest.permission.CAMERA)
                }
            }
            OutlinedButton(
                {
                    camera = false
                    error = ""
                    try {
                        album.launch(
                            PickVisualMediaRequest(
                                ActivityResultContracts.PickVisualMedia.ImageOnly
                            )
                        )
                    } catch (_: android.content.ActivityNotFoundException) {
                        error = "无法打开图片选择器，请重试"
                    }
                },
                Modifier.fillMaxWidth(),
                shape = small,
            ) {
                Icon(Icons.Rounded.PhotoLibrary, null, Modifier.size(20.dp))
                Spacer(Modifier.width(6.dp))
                Text("从相册识别")
            }
            if (error.isNotBlank()) Hint(error, tint = colors.error)
            if (denied && !allowed())
                TextButton({
                    runCatching {
                        context.startActivity(
                            Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", context.packageName, null),
                            )
                        )
                    }
                        .onFailure { error = "请在系统设置中为听墨开启相机权限" }
                }) {
                    Text("前往权限设置")
                }
        }
    }
}

internal fun sourceQrDecoderFactory() =
    DefaultDecoderFactory(listOf(BarcodeFormat.QR_CODE), null, null, Intents.Scan.MIXED_SCAN)

@Composable
private fun QrCamera(onText: (String) -> Unit, onError: () -> Unit) {
    val context = LocalContext.current
    val found by rememberUpdatedState(onText)
    val failed by rememberUpdatedState(onError)
    var light by remember { mutableStateOf(false) }
    val scanner =
        remember(context) {
            BarcodeView(context).apply {
                decoderFactory = sourceQrDecoderFactory()
                cameraSettings.isContinuousFocusEnabled = true
                marginFraction = 0.1
                addStateListener(
                    object : CameraPreview.StateListener {
                        override fun previewSized() = Unit

                        override fun previewStarted() = Unit

                        override fun previewStopped() = Unit

                        override fun cameraClosed() = Unit

                        override fun cameraError(error: Exception) = failed()
                    }
                )
            }
        }
    Box(
        Modifier.fillMaxWidth().aspectRatio(1f).clip(small).background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        AndroidView(factory = { scanner }, modifier = Modifier.fillMaxSize())
        Box(Modifier.fillMaxSize(0.8f).border(2.dp, Color.White.copy(alpha = 0.88f), small))
        if (context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH)) {
            FilledTonalIconToggleButton(
                light,
                {
                    light = it
                    scanner.setTorch(it)
                },
                Modifier.align(Alignment.BottomCenter),
            ) {
                Icon(
                    if (light) Icons.Rounded.FlashlightOn else Icons.Rounded.FlashlightOff,
                    if (light) "关闭手电筒" else "打开手电筒",
                )
            }
        }
    }
    LifecycleResumeEffect(scanner) {
        try {
            scanner.decodeSingle { found(it.text) }
            scanner.resume()
            scanner.setTorch(light)
        } catch (_: RuntimeException) {
            failed()
        }
        onPauseOrDispose {
            scanner.stopDecoding()
            scanner.pause()
        }
    }
}
