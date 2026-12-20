package com.ret.hdrbooster

import android.content.ContentValues
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.layout.ContentScale
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.*
import androidx.media3.effect.Presentation
import androidx.media3.effect.Brightness
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.compose.ui.viewinterop.AndroidView
import java.io.File
import java.io.FileInputStream
import java.io.IOException

private val Gold = Color(0xFFFFC84A)
private val DeepGold = Color(0xFFB87812)
private val Panel = Color(0xFF151515)
private val Ink = Color(0xFF050505)

/**
 * SDR-display preview of the same Rec.709 -> BT.2020 luminance mapping used by
 * sdr_to_hdr10_external.frag. The final display preview is tone-mapped to SDR;
 * exported pixels are encoded as PQ by the GPU shader.
 */
private fun applyHdrPreviewGrade(source: Bitmap, brightnessPercent: Float): Bitmap {
    val width = source.width
    val height = source.height
    val pixels = IntArray(width * height)
    source.getPixels(pixels, 0, width, 0, 0, width, height)
    val peak = (100f + brightnessPercent * 9f).coerceIn(100f, 1000f)
    val exposure = Math.pow(2.0, (brightnessPercent / 100f * 2f).coerceIn(0f, 2f).toDouble()).toFloat()
    fun decode709(v: Float): Float =
        if (v < 0.081f) v / 4.5f else Math.pow(((v + 0.099f) / 1.099f).coerceAtLeast(0f).toDouble(), 1.0 / 0.45).toFloat()
    fun encodeSrgb(v: Float): Int {
        val x = v.coerceIn(0f, 1f)
        val encoded = if (x <= 0.0031308f) 12.92f * x else 1.055f * Math.pow(x.toDouble(), 1.0 / 2.4).toFloat() - 0.055f
        return (encoded * 255f + 0.5f).toInt().coerceIn(0, 255)
    }
    for (i in pixels.indices) {
        val p = pixels[i]
        val r = decode709(android.graphics.Color.red(p) / 255f) * 100f * exposure
        val g = decode709(android.graphics.Color.green(p) / 255f) * 100f * exposure
        val b = decode709(android.graphics.Color.blue(p) / 255f) * 100f * exposure
        fun map(v: Float): Float = v + (peak - 100f) * (v * v / (v * v + 10000f))
        val rr = map(r).coerceIn(0f, peak)
        val gg = map(g).coerceIn(0f, peak)
        val bb = map(b).coerceIn(0f, peak)
        // Convert Rec.709 primaries to BT.2020, then make a viewable SDR monitor preview.
        val r2020 = 0.627404f * rr + 0.329282f * gg + 0.043314f * bb
        val g2020 = 0.069097f * rr + 0.919540f * gg + 0.011361f * bb
        val b2020 = 0.016391f * rr + 0.088013f * gg + 0.895595f * bb
        // SDR preview mapping only; the export path retains full PQ luminance.
        fun preview(v: Float): Float {
            val normalized = (2f * v / (v + 100f)).coerceIn(0f, 1f)
            return (normalized * (0.65f + 0.35f * (peak / 1000f))).coerceIn(0f, 1f)
        }
        pixels[i] = android.graphics.Color.argb(
            android.graphics.Color.alpha(p),
            encodeSrgb(preview(r2020)),
            encodeSrgb(preview(g2020)),
            encodeSrgb(preview(b2020))
        )
    }
    return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
        it.setPixels(pixels, 0, width, 0, 0, width, height)
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = android.graphics.Color.BLACK
        window.navigationBarColor = android.graphics.Color.BLACK
        setContent { HDRBoosterApp() }
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun HDRBoosterApp() {
    val context = LocalContext.current
    val hdrCapability = remember { Hdr10CapabilityProbe.findEncoder() }
    val renderCapability = remember { HdrRenderPreflight.inspect() }
    var video by remember { mutableStateOf<Uri?>(null) }
    var durationMs by remember { mutableLongStateOf(0L) }
    var previewFrame by remember { mutableStateOf<Bitmap?>(null) }
    var sourcePreviewFrame by remember { mutableStateOf<Bitmap?>(null) }
    var sourceInfo by remember { mutableStateOf("Source video properties not inspected") }
    var sourceWidth by remember { mutableIntStateOf(0) }
    var sourceFps by remember { mutableIntStateOf(0) }
    var bitrate by remember { mutableFloatStateOf(35f) }
    val brightness = 100f
    var is4k by remember { mutableStateOf(true) }
    var status by remember { mutableStateOf("Select a video to inspect") }
    var exporting by remember { mutableStateOf(false) }
    var exportProgress by remember { mutableFloatStateOf(0f) }
    val scope = rememberCoroutineScope()
    val previewPlayer = remember(context) { ExoPlayer.Builder(context).build() }
    DisposableEffect(previewPlayer) {
        onDispose { previewPlayer.release() }
    }
    LaunchedEffect(video) {
        val selected = video
        if (selected != null) {
            previewPlayer.setMediaItem(MediaItem.fromUri(selected))
            previewPlayer.setVideoEffects(listOf(Brightness((brightness / 100f).coerceIn(0f, 1f))))
            previewPlayer.prepare()
            previewPlayer.playWhenReady = true
        } else {
            previewPlayer.stop()
            previewPlayer.clearMediaItems()
        }
    }
    LaunchedEffect(brightness) {
        if (video != null) previewPlayer.setVideoEffects(listOf(Brightness((brightness / 100f).coerceIn(0f, 1f))))
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        video = uri
        previewFrame = null
        sourcePreviewFrame = null
        sourceInfo = "Inspecting source video…"
        durationMs = 0L
        if (uri != null) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, uri)
                durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                sourcePreviewFrame = retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                previewFrame = sourcePreviewFrame
                val inspected = SourceVideoAnalyzer.inspect(context, uri)
                sourceInfo = inspected?.description ?: "Could not inspect video track"
                if (inspected != null) {
                    sourceWidth = inspected.width
                    sourceFps = inspected.frameRate ?: 0
                    is4k = inspected.width >= 3000
                    bitrate = if (inspected.width >= 3000) 65f else 28f
                }
                status = "Video selected · ready for HDR10 capability check"
            } catch (_: Exception) {
                sourceInfo = "Could not inspect source video"
                status = "Could not read this video"
            } finally { retriever.release() }
        } else status = "No video selected"
    }
    LaunchedEffect(sourcePreviewFrame, brightness) {
        val source = sourcePreviewFrame
        if (source != null) {
            previewFrame = withContext(Dispatchers.Default) {
                applyHdrPreviewGrade(source, brightness)
            }
        }
    }
    LaunchedEffect(Unit) {
        picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
    }
    val estimatedMb = if (durationMs > 0) bitrate * (durationMs / 1000f) / 8f * 1.05f else 0f

    MaterialTheme(colorScheme = darkColorScheme(primary = Gold, background = Ink, surface = Panel)) {
        Column(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color(0xFF111111), Color.Black))).verticalScroll(rememberScrollState()).padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                Text("RET ◈", color = Gold, fontSize = 23.sp, fontWeight = FontWeight.Black)
                Spacer(Modifier.width(10.dp))
                Text("HDR", color = Gold, fontSize = 29.sp, fontWeight = FontWeight.ExtraBold)
                Spacer(Modifier.width(5.dp))
                Text("Booster", color = Color.White, fontSize = 27.sp, fontWeight = FontWeight.Bold)
            }
            Surface(Modifier.fillMaxWidth().height(210.dp).clickable {
                picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
            }, shape = RoundedCornerShape(18.dp), color = Color(0xFF202020), border = BorderStroke(1.dp, DeepGold)) {
                Box(contentAlignment = Alignment.Center) {
                    if (video != null) {
                        AndroidView(
                            factory = { viewContext -> PlayerView(viewContext).apply {
                                player = previewPlayer
                                useController = true
                            } },
                            update = { it.player = previewPlayer },
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        Text("Opening Video Gallery…", color = Color.White, fontSize = 17.sp)
                    }
                }
            }
            GoldPanel {
                Text("◆ Source Video", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Text(sourceInfo, color = Gold, fontSize = 12.sp)
                if (sourceFps == 60) Text("Native 60 FPS source detected · output remains 60 FPS.", color = Color(0xFF8FE3B0), fontSize = 11.sp)
                Text("SDR frames are converted to BT.2020 PQ and encoded as HEVC Main10.", color = Color.Gray, fontSize = 10.sp)
            }
            GoldPanel {
                Text("◆ Export Settings", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Brightness Adjustment", color = Color.White)
                    Text("MAX · 100%", color = Gold, fontWeight = FontWeight.Bold)
                }
                Text("Brightness is fixed at maximum. Preview is an SDR display approximation; exported HDR10 uses the HDR conversion shader.", color = Color.Gray, fontSize = 10.sp)
                Text("Quality priority: source 4K stays 4K; source 1080p stays 1080p by default. 60 FPS output.", color = Gold, fontSize = 10.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ResolutionChoice("4K · 60FPS", is4k, Modifier.weight(1f)) { is4k = true }
                    ResolutionChoice("1080p · 60FPS", !is4k, Modifier.weight(1f)) { is4k = false }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Bitrate (Mbps)", color = Color.White)
                    Text("%.1f Mbps".format(bitrate), color = Gold, fontWeight = FontWeight.Bold)
                }
                Slider(bitrate, { bitrate = it }, valueRange = 1f..100f,
                    colors = SliderDefaults.colors(thumbColor = Gold, activeTrackColor = Gold))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("1 Mbps", color = Color.LightGray); Text("100 Mbps", color = Color.LightGray)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Estimated File Size", color = Color.White, fontWeight = FontWeight.SemiBold)
                    Text(if (durationMs > 0) "%.1f MB".format(estimatedMb) else "— MB", color = Gold, fontWeight = FontWeight.Bold)
                }
                Text("High-quality re-encode: " + (if (is4k) "4K" else "1080p") + " at fixed 60 FPS. High bitrate minimizes compression loss.", color = Color(0xFFFFB45C), fontSize = 11.sp)
            }
            GoldPanel {
                Text("◆ Device Compatibility", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                val deviceSupported = hdrCapability.supported && renderCapability.supported
                Text(
                    if (deviceSupported) "DEVICE SUPPORTED" else "DEVICES NOT SUPPORTED",
                    color = if (deviceSupported) Color(0xFF8FE3B0) else Color(0xFFFF6B6B),
                    fontWeight = FontWeight.ExtraBold,
                    fontSize = 16.sp
                )
                Text(
                    if (deviceSupported) "This device supports the HDR10 export requirements."
                    else "HDR10 export is unavailable on this device. No video will be exported.",
                    color = Color.Gray,
                    fontSize = 11.sp
                )
                Text(
                    if (hdrCapability.supported) "HEVC Main10 encoder: Available" else "HEVC Main10 encoder: Not available",
                    color = if (hdrCapability.supported) Gold else Color(0xFFFF6B6B),
                    fontSize = 11.sp
                )
                Text(
                    if (renderCapability.supported) "10-bit BT.2020 PQ GPU path: Available" else "10-bit BT.2020 PQ GPU path: Not available",
                    color = if (renderCapability.supported) Gold else Color(0xFFFF6B6B),
                    fontSize = 11.sp
                )
            }
            Button(onClick = {
                val inputUri = video
                if (inputUri != null && !exporting) {
                    exporting = true
                    exportProgress = 0f
                    status = "Starting high-quality SDR → HDR10 conversion at 60 FPS..."
                    val outFile = File(context.cacheDir, "hdr_booster_" + System.currentTimeMillis() + ".mp4")
                    val outWidth = if (is4k) 3840 else 1920
                    val outHeight = if (is4k) 2160 else 1080
                    require(sourceWidth == 0 || (is4k && sourceWidth >= 3000) || (!is4k && sourceWidth < 3000)) {
                        "Choose the source-matching resolution to avoid unnecessary upscaling or downscaling."
                    }
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                SdrToHdr10Pipeline.render(
                                    context, inputUri, outFile, outWidth, outHeight,
                                    (bitrate * 1_000_000f).toInt(),
                                    (100f + brightness * 9f).coerceIn(100f, 1000f),
                                    (brightness / 100f * 2f).coerceIn(0f, 2f)
                                ) { value -> exportProgress = value }
                            }
                            val values = ContentValues().apply {
                                put(MediaStore.Video.Media.DISPLAY_NAME, "HDR_Booster_" + System.currentTimeMillis() + ".mp4")
                                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/HDR Booster")
                                put(MediaStore.Video.Media.IS_PENDING, 1)
                            }
                            val destination = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                                ?: error("Could not create Gallery output")
                            try {
                                withContext(Dispatchers.IO) {
                                    context.contentResolver.openOutputStream(destination)?.use { output ->
                                        outFile.inputStream().use { it.copyTo(output) }
                                    } ?: error("Could not write Gallery output")
                                }
                                context.contentResolver.update(destination, ContentValues().apply {
                                    put(MediaStore.Video.Media.IS_PENDING, 0)
                                }, null, null)
                                status = "HDR10 video saved to Movies/HDR Booster"
                            } catch (failure: Throwable) {
                                context.contentResolver.delete(destination, null, null)
                                throw failure
                            }
                        } catch (failure: Throwable) {
                            status = "HDR10 export failed: " + (failure.message ?: "Unknown error")
                        } finally {
                            outFile.delete()
                            exporting = false
                        }
                    }
                }
            }, enabled = video != null && !exporting && hdrCapability.supported && renderCapability.supported,
                modifier = Modifier.fillMaxWidth().height(58.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Gold, contentColor = Color.Black, disabledContainerColor = Color(0xFF4B3A1B), disabledContentColor = Gold),
                shape = RoundedCornerShape(18.dp)) {
                Text(if (exporting) "CONVERTING HDR10 " + (exportProgress * 100).toInt() + "%" else "CONVERT TO HDR10", fontSize = 15.sp, fontWeight = FontWeight.ExtraBold)
            }
            if (exporting) LinearProgressIndicator(progress = { exportProgress }, modifier = Modifier.fillMaxWidth(), color = Gold)
            Text(status, color = Color.LightGray, modifier = Modifier.align(Alignment.CenterHorizontally), fontSize = 13.sp)
        }
    }
}

@Composable
private fun GoldPanel(content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), color = Panel, shape = RoundedCornerShape(20.dp), border = BorderStroke(1.dp, Color(0xFF6F552B))) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

@Composable
private fun ResolutionChoice(label: String, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Surface(modifier.clickable { onClick() }, color = if (selected) Color(0xFF49300A) else Color(0xFF242424),
        shape = RoundedCornerShape(12.dp), border = BorderStroke(if (selected) 2.dp else 1.dp, if (selected) Gold else Color.DarkGray)) {
        Box(Modifier.padding(vertical = 15.dp, horizontal = 6.dp), contentAlignment = Alignment.Center) {
            Text(label, color = if (selected) Gold else Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp)
        }
    }
}
