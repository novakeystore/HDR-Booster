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
import androidx.compose.ui.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.asImageBitmap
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
import com.google.common.collect.ImmutableList
import java.io.File
import java.io.FileInputStream
import java.io.IOException

private val Gold = Color(0xFFFFC84A)
private val DeepGold = Color(0xFFB87812)
private val Panel = Color(0xFF151515)
private val Ink = Color(0xFF050505)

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
    var sourceInfo by remember { mutableStateOf("Source video properties not inspected") }
    var bitrate by remember { mutableFloatStateOf(35f) }
    var brightness by remember { mutableFloatStateOf(0f) }
    var is4k by remember { mutableStateOf(true) }
    var status by remember { mutableStateOf("Select a video to begin") }
    var exporting by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        video = uri
        previewFrame = null
        sourceInfo = "Inspecting source video…"
        durationMs = 0L
        if (uri != null) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, uri)
                durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                previewFrame = retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                sourceInfo = SourceVideoAnalyzer.inspect(context, uri)?.description ?: "Could not inspect video track"
                status = "Video selected"
            } catch (_: Exception) { sourceInfo = "Could not inspect source video"; status = "Could not read this video" }
            finally { retriever.release() }
        } else status = "No video selected"
    }
    LaunchedEffect(Unit) {
        picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
    }
    val estimatedMb = if (durationMs > 0) bitrate * (durationMs / 1000f) / 8f * 1.05f else 0f

    fun startExport() {
        val input = video
        if (input == null || exporting) return
        exporting = true
        progress = 0f
        status = "Preparing export…"
        val tempFile = File(context.cacheDir, "hdrbooster_${System.currentTimeMillis()}.mp4")
        try {
            val encoderSettings = VideoEncoderSettings.Builder()
                .setBitrate((bitrate * 1_000_000f).toInt())
                .build()
            val encoderFactory = DefaultEncoderFactory.Builder(context)
                .setRequestedVideoEncoderSettings(encoderSettings)
                .build()
            val transformer = Transformer.Builder(context)
                .setVideoMimeType(MimeTypes.VIDEO_H265)
                .setEncoderFactory(encoderFactory)
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: androidx.media3.transformer.Composition, exportResult: ExportResult) {
                        try {
                            val values = ContentValues().apply {
                                put(MediaStore.Video.Media.DISPLAY_NAME, "HDRBooster_${System.currentTimeMillis()}.mp4")
                                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/HDR Booster")
                                put(MediaStore.Video.Media.IS_PENDING, 1)
                            }
                            val outputUri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                                ?: throw IOException("Could not create Gallery item")
                            try {
                                val output = context.contentResolver.openOutputStream(outputUri)
                                    ?: throw IOException("Could not open Gallery output")
                                output.use { out -> FileInputStream(tempFile).use { src -> src.copyTo(out) } }
                                val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                                if (context.contentResolver.update(outputUri, done, null, null) <= 0)
                                    throw IOException("Could not finalize Gallery video")
                                status = "HEVC export saved to Gallery / Movies / HDR Booster (not HDR10)"
                                progress = 1f
                            } catch (e: Exception) {
                                context.contentResolver.delete(outputUri, null, null)
                                throw e
                            }
                        } catch (e: Exception) {
                            status = "Gallery save failed: ${e.message ?: "unknown error"}"
                        } finally {
                            tempFile.delete()
                            exporting = false
                        }
                    }
                    override fun onError(composition: androidx.media3.transformer.Composition, exportResult: ExportResult, exportException: ExportException) {
                        tempFile.delete()
                        exporting = false
                        status = "Export failed: ${exportException.errorCodeName}"
                    }
                })
                .build()
            val w = if (is4k) 3840 else 1920
            val h = if (is4k) 2160 else 1080
            val videoEffects = mutableListOf<androidx.media3.common.Effect>(
                Brightness(brightness / 100f),
                Presentation.createForWidthAndHeight(w, h, Presentation.LAYOUT_SCALE_TO_FIT)
            )
            val edited = EditedMediaItem.Builder(MediaItem.fromUri(input))
                .setFrameRate(60)
                .setEffects(Effects(mutableListOf(), videoEffects))
                .build()
            transformer.start(edited, tempFile.absolutePath)
            status = "Exporting HEVC · SDR-to-HDR10 tone mapping is not yet implemented"
        } catch (e: Exception) {
            tempFile.delete()
            exporting = false
            status = "Cannot start export: ${e.message ?: "format not supported"}"
        }
    }

    MaterialTheme(colorScheme = darkColorScheme(primary = Gold, background = Ink, surface = Panel)) {
        Column(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color(0xFF111111), Color.Black))).verticalScroll(rememberScrollState()).padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                Text("RET ◈", color = Gold, fontSize = 23.sp, fontWeight = FontWeight.Black)
                Spacer(Modifier.width(10.dp))
                Text("HDR", color = Gold, fontSize = 29.sp, fontWeight = FontWeight.ExtraBold)
                Spacer(Modifier.width(5.dp))
                Text("Booster", color = Color.White, fontSize = 27.sp, fontWeight = FontWeight.Bold)
            }
            Surface(Modifier.fillMaxWidth().height(210.dp).clickable(enabled = !exporting) {
                picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
            }, shape = RoundedCornerShape(18.dp), color = Color(0xFF202020), border = BorderStroke(1.dp, DeepGold)) {
                Box(contentAlignment = Alignment.Center) {
                    val frame = previewFrame
                    if (frame != null) Image(frame.asImageBitmap(), "Selected video preview", Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                    else Text(if (video == null) "Opening Video Gallery…" else "Video selected · Tap to change", color = Color.White, fontSize = 17.sp)
                }
            }
            GoldPanel {
                Text("◆ Source Video", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Text(sourceInfo, color = Gold, fontSize = 12.sp)
                Text("Source metadata is inspected before export. SDR input will need pixel-level HDR conversion; changing metadata alone is not conversion.", color = Color.Gray, fontSize = 10.sp)
            }
            GoldPanel {
                Text("◆ Export Settings", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Brightness Adjustment", color = Color.White)
                    Text("${brightness.toInt()}%", color = Gold, fontWeight = FontWeight.Bold)
                }
                Slider(brightness, { brightness = it }, valueRange = 0f..100f, enabled = !exporting,
                    colors = SliderDefaults.colors(thumbColor = Gold, activeTrackColor = Gold))
                Text("0% = Original · 100% = Maximum brightness lift", color = Color.Gray, fontSize = 10.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ResolutionChoice("4K · 60FPS", is4k, Modifier.weight(1f)) { is4k = true }
                    ResolutionChoice("1080p · 60FPS", !is4k, Modifier.weight(1f)) { is4k = false }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Bitrate (Mbps)", color = Color.White)
                    Text("%.1f Mbps".format(bitrate), color = Gold, fontWeight = FontWeight.Bold)
                }
                Slider(bitrate, { bitrate = it }, valueRange = 1f..100f, enabled = !exporting,
                    colors = SliderDefaults.colors(thumbColor = Gold, activeTrackColor = Gold))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("1 Mbps", color = Color.LightGray); Text("100 Mbps", color = Color.LightGray)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Estimated File Size", color = Color.White, fontWeight = FontWeight.SemiBold)
                    Text(if (durationMs > 0) "%.1f MB".format(estimatedMb) else "— MB", color = Gold, fontWeight = FontWeight.Bold)
                }
                Text("HEVC export is enabled. True SDR-to-HDR10 conversion is still in development.", color = Color.Gray, fontSize = 10.sp)
            }
            GoldPanel {
                Text("◆ Device HDR10 Capability", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Text(
                    if (hdrCapability.supported) "HDR10 Main10 encoder detected: ${hdrCapability.codecName}" else "HDR10 conversion hardware not fully confirmed",
                    color = if (hdrCapability.supported) Gold else Color(0xFFFFB45C),
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp
                )
                Text(hdrCapability.explanation, color = Color.Gray, fontSize = 11.sp)
                Text("This is a hardware capability check only; it does not mean SDR-to-HDR10 conversion is active yet.", color = Color.Gray, fontSize = 10.sp)
                Divider(color = Color(0xFF3A3020))
                Text("GPU 10-bit HDR Render Path", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                Text(if (renderCapability.supported) "EGL preflight passed" else "EGL preflight incomplete", color = if (renderCapability.supported) Gold else Color(0xFFFFB45C), fontSize = 12.sp)
                Text(renderCapability.explanation, color = Color.Gray, fontSize = 10.sp)
            }
            Button(onClick = { startExport() }, enabled = video != null && !exporting,
                modifier = Modifier.fillMaxWidth().height(58.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Gold, contentColor = Color.Black),
                shape = RoundedCornerShape(18.dp)) {
                Text(if (exporting) "Exporting…" else "Export HEVC Test", fontSize = 19.sp, fontWeight = FontWeight.ExtraBold)
            }
            if (exporting) LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth(), color = Gold)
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

private fun hasHdrVideoTrack(context: android.content.Context, uri: Uri): Boolean {
    val extractor = MediaExtractor()
    try {
        extractor.setDataSource(context, uri, null)
        for (i in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(i)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
            if (!mime.startsWith("video/")) continue
            val transfer = if (format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) format.getInteger(MediaFormat.KEY_COLOR_TRANSFER) else -1
            val standard = if (format.containsKey(MediaFormat.KEY_COLOR_STANDARD)) format.getInteger(MediaFormat.KEY_COLOR_STANDARD) else -1
            return transfer == MediaFormat.COLOR_TRANSFER_ST2084 && standard == MediaFormat.COLOR_STANDARD_BT2020
        }
        return false
    } finally { extractor.release() }
}
