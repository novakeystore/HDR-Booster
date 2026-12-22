package com.ret.hdrbooster

import android.content.ContentValues
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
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
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import android.content.Intent
import android.net.Uri as AndroidUri
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.layout.ContentScale
import java.io.File

private val Gold = Color(0xFFFFE600)
private val DeepGold = Color(0xFFFF9800)
private val Panel = Color(0xFF111111)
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
        val r2020 = 0.627404f * rr + 0.329282f * gg + 0.043314f * bb
        val g2020 = 0.069097f * rr + 0.919540f * gg + 0.011361f * bb
        val b2020 = 0.016391f * rr + 0.088013f * gg + 0.895595f * bb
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

@Composable
private fun HDRBoosterApp() {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val buttonInteractions = remember { MutableInteractionSource() }
    var preflightComplete by remember { mutableStateOf(false) }
    var hdrCapability by remember { mutableStateOf(Hdr10EncoderCapability(null, false, false, false, false, "Compatibility check has not completed")) }
    var renderCapability by remember { mutableStateOf(HdrRenderCapability(false, false, false, "Compatibility check has not completed")) }
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(5_000)
        val result = withContext(Dispatchers.Default) {
            Hdr10CapabilityProbe.findEncoder() to HdrRenderPreflight.inspect()
        }
        hdrCapability = result.first
        renderCapability = result.second
        preflightComplete = true
    }
    var video by remember { mutableStateOf<Uri?>(null) }
    var durationMs by remember { mutableLongStateOf(0L) }
    var previewFrame by remember { mutableStateOf<Bitmap?>(null) }
    var sourcePreviewFrame by remember { mutableStateOf<Bitmap?>(null) }
    var sourceInfo by remember { mutableStateOf("Source video properties not inspected") }
    var sourceWidth by remember { mutableIntStateOf(0) }
    var sourceHeight by remember { mutableIntStateOf(0) }
    var sourceFps by remember { mutableIntStateOf(0) }
    var bitrate by remember { mutableFloatStateOf(35f) }
    var peakBrightnessNits by remember { mutableFloatStateOf(1000f) }
    val brightness = ((peakBrightnessNits - 100f) / 9f).coerceIn(0f, 100f)
    var status by remember { mutableStateOf("Select a video to inspect") }
    val preferences = remember { context.getSharedPreferences("hdr_booster", android.content.Context.MODE_PRIVATE) }
    var activeCode by remember { mutableStateOf(preferences.getString("active_code", "") ?: "") }
    var codeInput by remember { mutableStateOf(activeCode) }
    var coinBalance by remember { mutableIntStateOf(-1) }
    var codeBusy by remember { mutableStateOf(false) }
    var codeMessage by remember { mutableStateOf("") }
    var exporting by remember { mutableStateOf(false) }
    var exportProgress by remember { mutableFloatStateOf(0f) }
    var showExportSuccess by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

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
                    sourceHeight = inspected.height
                    sourceFps = inspected.frameRate ?: 0
                    bitrate = when {
                        inspected.width >= 3800 -> 65f
                        inspected.width >= 1900 -> 28f
                        else -> 12f
                    }
                }
                status = "Video selected · adjust HDR brightness and export"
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
    val deviceSupported = preflightComplete && hdrCapability.supported && renderCapability.supported

    MaterialTheme(colorScheme = darkColorScheme(primary = Gold, background = Ink, surface = Panel)) {
        Column(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color(0xFF111111), Color.Black))).verticalScroll(rememberScrollState()).padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                Text("◉", color = Gold, fontSize = 23.sp, fontWeight = FontWeight.Black)
                Spacer(Modifier.width(10.dp))
                Text("Make", color = Color.White, fontSize = 27.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.width(5.dp))
                Text("HDR", color = Gold, fontSize = 29.sp, fontWeight = FontWeight.ExtraBold)
            }
            Surface(Modifier.fillMaxWidth().height(210.dp).clickable {
                picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
            }, shape = RoundedCornerShape(18.dp), color = Color(0xFF202020), border = BorderStroke(1.dp, DeepGold)) {
                Box(contentAlignment = Alignment.Center) {
                    val still = previewFrame
                    if (still != null) {
                        Image(
                            bitmap = still.asImageBitmap(),
                            contentDescription = "Selected video thumbnail",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize()
                        )
                        Surface(
                            modifier = Modifier.align(Alignment.TopEnd).padding(10.dp),
                            color = Color(0xCC111111),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text("VIDEO SELECTED", color = Gold, fontSize = 10.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp))
                        }
                    } else {
                        Text(if (video != null) "Loading video thumbnail…" else "Opening Video Gallery…", color = Color.White, fontSize = 17.sp)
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
                    Text("HDR Peak Brightness", color = Color.White)
                    Text("${peakBrightnessNits.toInt()} nits", color = Gold, fontWeight = FontWeight.Bold)
                }
                Slider(
                    value = peakBrightnessNits,
                    onValueChange = { peakBrightnessNits = it },
                    valueRange = 100f..1000f,
                    colors = SliderDefaults.colors(thumbColor = Gold, activeTrackColor = Gold)
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("100 nits", color = Color.LightGray, fontSize = 11.sp)
                    Text("1,000 nits", color = Color.LightGray, fontSize = 11.sp)
                }
                Text("Move the slider to update the video preview. The selected peak brightness is also used for export.", color = Color.Gray, fontSize = 10.sp)
                Text("Automatic output: original resolution and original FPS. No upscaling or frame-rate conversion.", color = Gold, fontSize = 11.sp)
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
                Text("Output follows the source video resolution and FPS. Bitrate controls compression quality only.", color = Color(0xFFFFB45C), fontSize = 11.sp)
            }
            GoldPanel {
                Text("◆ Device Compatibility", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Text(
                    when {
                        !preflightComplete -> "CHECKING HDR10 COMPATIBILITY..."
                        deviceSupported -> "HDR10 SUPPORTED"
                        else -> "HDR10 NOT SUPPORTED"
                    },
                    color = if (!preflightComplete) Gold else if (deviceSupported) Color(0xFF8FE3B0) else Color(0xFFFF6B6B),
                    fontWeight = FontWeight.ExtraBold,
                    fontSize = 16.sp
                )
                Text(
                    when {
                        !preflightComplete -> "Please wait while Make HDR checks this device. This usually takes about 5 seconds."
                        deviceSupported -> "Your device passed the HDR10 capability checks. HDR10 export can be attempted."
                        else -> "Your device did not pass the required HDR10 checks. HDR10 export is unavailable."
                    },
                    color = Color.Gray,
                    fontSize = 11.sp
                )
                Text(
                    if (hdrCapability.supported) "HEVC Main10 encoder: Available" else "HEVC Main10 encoder: Not available",
                    color = if (hdrCapability.supported) Gold else Color(0xFFFF6B6B),
                    fontSize = 11.sp
                )
                if (!hdrCapability.supported) {
                    Text(hdrCapability.explanation, color = Color(0xFFFFB45C), fontSize = 11.sp)
                } else {
                    Text("Encoder: " + (hdrCapability.codecName ?: "Detected"), color = Gold, fontSize = 11.sp)
                }
                Text(
                    if (renderCapability.supported) "10-bit BT.2020 PQ GPU path: Available" else "10-bit BT.2020 PQ GPU path: Not available",
                    color = if (renderCapability.supported) Gold else Color(0xFFFF6B6B),
                    fontSize = 11.sp
                )
            }
            if (video != null) {
                GoldPanel {
                    Text("◆ Active Code", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    if (coinBalance < 0) {
                    OutlinedTextField(
                        value = codeInput,
                        onValueChange = { codeInput = it.uppercase().filter { ch -> ch.isLetterOrDigit() || ch == '-' || ch == '#' } },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        placeholder = { Text("Enter Active Code") },
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, keyboardType = KeyboardType.Ascii),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = Gold, unfocusedBorderColor = DeepGold,
                            focusedTextColor = Color.White, unfocusedTextColor = Color.White,
                            cursorColor = Gold
                        )
                    )
                    Button(
                        onClick = { haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove);
                            if (!codeBusy && codeInput.isNotBlank()) {
                                codeBusy = true
                                codeMessage = "Checking code online…"
                                scope.launch {
                                    val result = withContext(Dispatchers.IO) { CoinApi.request("activate", codeInput.trim()) }
                                    if (result.success) {
                                        activeCode = codeInput.trim().uppercase()
                                        preferences.edit().putString("active_code", activeCode).apply()
                                        coinBalance = result.balance
                                        codeMessage = "Activation successful"
                                    } else {
                                        coinBalance = -1
                                        codeMessage = when (result.error) {
                                            "invalid_code_format" -> "Invalid code format"
                                            "invalid_or_revoked_code" -> "Invalid or revoked code"
                                            else -> "Could not verify code. Check your internet."
                                        }
                                    }
                                    codeBusy = false
                                }
                            }
                        },
                        enabled = !codeBusy && codeInput.isNotBlank(),
                        modifier = Modifier.fillMaxWidth().height(52.dp).pressFeel(buttonInteractions),
                        interactionSource = buttonInteractions,
                        colors = ButtonDefaults.buttonColors(containerColor = Gold, contentColor = Color.Black)
                    ) {
                        Text(if (codeBusy) "CHECKING..." else "ACTIVATE CODE", fontWeight = FontWeight.ExtraBold)
                    }
                    }
                    if (coinBalance >= 0) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("COIN BALANCE", color = Color.White, fontWeight = FontWeight.Bold)
                            Text("$coinBalance COINS", color = Gold, fontSize = 20.sp, fontWeight = FontWeight.ExtraBold)
                        }
                    }
                    if (codeMessage.isNotBlank()) Text(codeMessage, color = if (coinBalance >= 0) Color(0xFF8FE3B0) else Color(0xFFFFB45C), fontSize = 11.sp)
                    if (coinBalance == 0) {
                        OutlinedButton(
                            onClick = {
                                activeCode = ""
                                codeInput = ""
                                coinBalance = -1
                                codeMessage = "Enter your next Active Code"
                                preferences.edit().remove("active_code").apply()
                            },
                            modifier = Modifier.fillMaxWidth().pressFeel(buttonInteractions),
                            interactionSource = buttonInteractions,
                            border = BorderStroke(1.dp, Gold),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = Gold)
                        ) { Text("CHANGE CODE", fontWeight = FontWeight.Bold) }
                    }
                    Button(
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            val intent = Intent(Intent.ACTION_VIEW, AndroidUri.parse("https://t.me/qualityvdatPP"))
                            context.startActivity(intent)
                        },
                        modifier = Modifier.fillMaxWidth(0.78f).height(48.dp).pressFeel(buttonInteractions),
                        interactionSource = buttonInteractions,
                        colors = ButtonDefaults.buttonColors(containerColor = Gold, contentColor = Color.Black),
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Canvas(Modifier.size(23.dp)) {
                                drawCircle(Color(0xFF229ED9))
                                val plane = Path().apply {
                                    moveTo(size.width * 0.18f, size.height * 0.48f)
                                    lineTo(size.width * 0.82f, size.height * 0.22f)
                                    lineTo(size.width * 0.65f, size.height * 0.82f)
                                    lineTo(size.width * 0.48f, size.height * 0.62f)
                                    lineTo(size.width * 0.39f, size.height * 0.73f)
                                    lineTo(size.width * 0.40f, size.height * 0.56f)
                                    close()
                                }
                                drawPath(plane, Color.White)
                                drawLine(
                                    Color(0xFF229ED9),
                                    androidx.compose.ui.geometry.Offset(size.width * 0.40f, size.height * 0.56f),
                                    androidx.compose.ui.geometry.Offset(size.width * 0.68f, size.height * 0.36f),
                                    strokeWidth = 1.2.dp.toPx()
                                )
                            }
                            Spacer(Modifier.width(10.dp))
                            Box(Modifier.width(1.dp).height(23.dp).background(Color.Black.copy(alpha = 0.65f)))
                            Spacer(Modifier.width(10.dp))
                            Text("BUY CODE", fontSize = 16.sp, fontWeight = FontWeight.Black)
                            Spacer(Modifier.width(5.dp))
                            Text("›", fontSize = 25.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }

            Button(onClick = {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                val inputUri = video
                if (inputUri != null && !exporting && coinBalance > 0 && activeCode.isNotBlank()) {
                    exporting = true
                    exportProgress = 0f
                    status = "Starting genuine HDR10 export..."
                    val outFile = File(context.cacheDir, "make_hdr_" + System.currentTimeMillis() + ".mp4")
                    // Keep the detected source dimensions. Encoder requires even dimensions.
                    val outWidth = sourceWidth - (sourceWidth % 2)
                    val outHeight = sourceHeight - (sourceHeight % 2)
                    val outputFps = sourceFps.takeIf { it in 1..120 } ?: 30
                    scope.launch {
                        try {
                            val onlineBalance = withContext(Dispatchers.IO) { CoinApi.request("balance", activeCode) }
                            if (!onlineBalance.success) error("Internet connection required. Activate your code again.")
                            if (onlineBalance.balance < 1) { coinBalance = 0; error("0 Coin. Change Code to continue.") }
                            coinBalance = onlineBalance.balance
                            withContext(Dispatchers.IO) {
                                SdrToHdr10Pipeline.render(
                                    context = context,
                                    input = inputUri,
                                    output = outFile,
                                    width = outWidth,
                                    height = outHeight,
                                    bitrate = (bitrate * 1_000_000f).toInt(),
                                    peakLuminanceNits = peakBrightnessNits,
                                    exposure = ((brightness / 100f) * 2f).coerceIn(0f, 2f),
                                    targetFrameRate = outputFps,
                                    onProgress = { value -> exportProgress = value },
                                    onStage = { stage -> status = "HDR10: $stage..." }
                                )
                            }
                            val values = ContentValues().apply {
                                put(MediaStore.Video.Media.DISPLAY_NAME, "Make_HDR_" + System.currentTimeMillis() + ".mp4")
                                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Make HDR")
                                put(MediaStore.Video.Media.IS_PENDING, 1)
                            }
                            val savedUri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                                ?: error("Could not create Gallery output")
                            try {
                                val expectedBytes = outFile.length()
                                check(expectedBytes > 0L) { "HDR10 output file is empty" }
                                val hdrValidation = withContext(Dispatchers.IO) {
                                    Hdr10OutputValidator.inspect(outFile)
                                }
                                check(hdrValidation.valid) {
                                    "HDR10 validation failed: ${hdrValidation.message}"
                                }
                                val copiedBytes = withContext(Dispatchers.IO) {
                                    context.contentResolver.openOutputStream(savedUri, "w")?.use { output ->
                                        outFile.inputStream().use { input -> input.copyTo(output) }
                                    } ?: error("Could not open Gallery output")
                                }
                                check(copiedBytes == expectedBytes) {
                                    "Gallery copy incomplete: $copiedBytes / $expectedBytes bytes"
                                }
                                val publishedRows = context.contentResolver.update(savedUri, ContentValues().apply {
                                    put(MediaStore.Video.Media.IS_PENDING, 0)
                                }, null, null)
                                check(publishedRows == 1) { "Could not publish video to Gallery" }
                                // Re-query MediaStore after publishing; do not report success
                                // until the visible Gallery item has the complete file size.
                                val galleryVerified = withContext(Dispatchers.IO) {
                                    context.contentResolver.query(
                                        savedUri,
                                        arrayOf(MediaStore.Video.Media.SIZE, MediaStore.Video.Media.IS_PENDING),
                                        null, null, null
                                    )?.use { cursor ->
                                        if (!cursor.moveToFirst()) false else {
                                            val size = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE))
                                            val pending = cursor.getInt(cursor.getColumnIndexOrThrow(MediaStore.Video.Media.IS_PENDING))
                                            size == expectedBytes && pending == 0
                                        }
                                    } ?: false
                                }
                                check(galleryVerified) { "Gallery verification failed. The video was not fully published." }
                                val publishedHdrValidation = withContext(Dispatchers.IO) {
                                    Hdr10OutputValidator.inspect(context, savedUri)
                                }
                                check(publishedHdrValidation.valid) {
                                    "Saved Gallery video failed HDR10 validation: ${publishedHdrValidation.message}"
                                }
                                status = "Confirming genuine HDR10 video in Gallery..."
                                val exportId = java.util.UUID.randomUUID().toString()
                                val charged = withContext(Dispatchers.IO) { CoinApi.request("consume_export", activeCode, exportId) }
                                if (!charged.success) {
                                    context.contentResolver.delete(savedUri, null, null)
                                    error("Internet or coin verification failed. Export was removed.")
                                }
                                coinBalance = charged.balance
                                status = "HDR10 exported · Saved in Movies / Make HDR"
                                showExportSuccess = true
                            } catch (failure: Throwable) {
                                context.contentResolver.delete(savedUri, null, null)
                                throw failure
                            }
                        } catch (failure: Throwable) {
                            status = "Make HDR export failed: " + (failure.message ?: "Unknown error")
                        } finally {
                            outFile.delete()
                            exporting = false
                        }
                    }
                }
            }, enabled = video != null && !exporting && deviceSupported && coinBalance > 0 && activeCode.isNotBlank(),
                modifier = Modifier.fillMaxWidth().height(58.dp).pressFeel(buttonInteractions),
                interactionSource = buttonInteractions,
                colors = ButtonDefaults.buttonColors(containerColor = Gold, contentColor = Color.Black, disabledContainerColor = Color(0xFF4B3A1B), disabledContentColor = Gold),
                shape = RoundedCornerShape(18.dp)) {
                Text(if (exporting) "MAKING HDR " + (exportProgress * 100).toInt() + "%" else if (coinBalance < 0) "ACTIVATE CODE TO EXPORT" else if (coinBalance == 0) "0 COIN · CHANGE CODE" else "MAKE HDR · 1 COIN", fontSize = 15.sp, fontWeight = FontWeight.ExtraBold)
            }
            if (exporting) LinearProgressIndicator(progress = { exportProgress }, modifier = Modifier.fillMaxWidth(), color = Gold)
            if (showExportSuccess) {
                AlertDialog(
                    onDismissRequest = { showExportSuccess = false },
                    title = { Text("EXPORT SUCCESSFUL", color = Gold, fontWeight = FontWeight.ExtraBold) },
                    text = { Text("Your verified HDR10 video has been saved to Gallery → Movies → Make HDR.\n\nCoins remaining: $coinBalance") },
                    confirmButton = {
                        TextButton(onClick = { haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove); showExportSuccess = false }, modifier = Modifier.pressFeel(buttonInteractions), interactionSource = buttonInteractions) {
                            Text("OK", color = Gold, fontWeight = FontWeight.Bold)
                        }
                    },
                    containerColor = Panel,
                    titleContentColor = Gold,
                    textContentColor = Color.White
                )
            }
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


@Composable
private fun Modifier.pressFeel(source: MutableInteractionSource): Modifier {
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.96f else 1f,
        animationSpec = spring(dampingRatio = 0.55f, stiffness = 650f),
        label = "buttonPressScale"
    )
    return this.graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}
