package com.example.photoid

import android.graphics.Bitmap
import android.graphics.Color as AColor
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.SegmentationMask
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

const val CROP_W_IN = 0.75f
const val CROP_H_IN = 2.0f
val BLUE = AColor.rgb(0, 114, 198)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { AdjustScreen() } }
    }
}

suspend fun loadBitmap(ctx: android.content.Context, uri: Uri, maxSide: Int = 1600): Bitmap =
    withContext(Dispatchers.IO) {
        val src = ImageDecoder.createSource(ctx.contentResolver, uri)
        ImageDecoder.decodeBitmap(src) { dec, info, _ ->
            val s = maxSide.toFloat() / maxOf(info.size.width, info.size.height)
            if (s < 1f) dec.setTargetSize(
                (info.size.width * s).toInt(), (info.size.height * s).toInt()
            )
            dec.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }.copy(Bitmap.Config.ARGB_8888, true)
    }

suspend fun replaceBackground(bmp: Bitmap): Bitmap {
    val opts = SelfieSegmenterOptions.Builder()
        .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
        .enableRawSizeMask()
        .build()
    val segmenter = Segmentation.getClient(opts)
    val mask: SegmentationMask? = suspendCancellableCoroutine<SegmentationMask?> { c ->
        segmenter.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener { c.resume(it) }
            .addOnFailureListener { c.resume(null) }
    }
    if (mask == null) return bmp
    return withContext(Dispatchers.Default) {
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val buf = mask.buffer
        buf.rewind()
        val mw = mask.width
        val mh = mask.height
        val conf = FloatArray(mw * mh) { buf.getFloat() }
        for (y in 0 until h) for (x in 0 until w) {
            val a = conf[(y * mh / h) * mw + (x * mw / w)].coerceIn(0f, 1f)
            val p = px[y * w + x]
            val r = (AColor.red(p) * a + AColor.red(BLUE) * (1 - a)).toInt()
            val g = (AColor.green(p) * a + AColor.green(BLUE) * (1 - a)).toInt()
            val b = (AColor.blue(p) * a + AColor.blue(BLUE) * (1 - a)).toInt()
            px[y * w + x] = AColor.rgb(r, g, b)
        }
        Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AdjustScreen() {
    val ctx = LocalContext.current
    var image by remember { mutableStateOf<ImageBitmap?>(null) }
    var busy by remember { mutableStateOf(false) }
    var pendingUri by remember { mutableStateOf<Uri?>(null) }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri -> pendingUri = uri }

    LaunchedEffect(pendingUri) {
        val uri = pendingUri ?: return@LaunchedEffect
        busy = true
        val original = loadBitmap(ctx, uri)
        image = replaceBackground(original).asImageBitmap()
        scale = 1f
        offset = Offset.Zero
        busy = false
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Adjust") },
                actions = {
                    Button(onClick = { }, enabled = image != null) { Text("Next") }
                }
            )
        },
        bottomBar = {
            Row(
                Modifier.fillMaxWidth().padding(16.dp),
                horizontalArrangement = Arrangement.Center
            ) {
                Button(onClick = {
                    picker.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                    )
                }) { Text("Image") }
            }
        }
    ) { pad ->
        Box(
            Modifier.padding(pad).fillMaxSize().background(Color(0xFF0B1B3A)),
            contentAlignment = Alignment.Center
        ) {
            BoxWithConstraints(Modifier.fillMaxSize().padding(24.dp)) {
                val maxW = constraints.maxWidth.toFloat()
                val maxH = constraints.maxHeight.toFloat()
                val ratio = CROP_W_IN / CROP_H_IN
                val frameH = minOf(maxH, maxW / ratio)
                val frameW = frameH * ratio
                val frame = Rect(
                    Offset((maxW - frameW) / 2, (maxH - frameH) / 2),
                    Size(frameW, frameH)
                )

                Canvas(
                    Modifier.fillMaxSize().pointerInput(Unit) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            scale = (scale * zoom).coerceIn(0.3f, 6f)
                            offset += pan
                        }
                    }
                ) {
                    image?.let { img ->
                        val fit = maxOf(frame.width / img.width, frame.height / img.height)
                        val s = fit * scale
                        val dw = img.width * s
                        val dh = img.height * s
                        val tlx = frame.center.x - dw / 2 + offset.x
                        val tly = frame.center.y - dh / 2 + offset.y
                        drawImage(
                            img,
                            dstOffset = IntOffset(tlx.toInt(), tly.toInt()),
                            dstSize = IntSize(dw.toInt(), dh.toInt())
                        )
                    }
                    val dim = Color(0xCC0B1B3A)
                    drawRect(dim, Offset.Zero, Size(size.width, frame.top))
                    drawRect(dim, Offset(0f, frame.bottom), Size(size.width, size.height - frame.bottom))
                    drawRect(dim, Offset(0f, frame.top), Size(frame.left, frame.height))
                    drawRect(dim, Offset(frame.right, frame.top), Size(size.width - frame.right, frame.height))

                    drawRect(Color.White, frame.topLeft, frame.size, style = Stroke(2.dp.toPx()))
                    for (i in 1..2) {
                        val x = frame.left + frame.width * i / 3
                        val y = frame.top + frame.height * i / 3
                        drawLine(Color.White.copy(alpha = 0.5f), Offset(x, frame.top), Offset(x, frame.bottom), 1.dp.toPx())
                        drawLine(Color.White.copy(alpha = 0.5f), Offset(frame.left, y), Offset(frame.right, y), 1.dp.toPx())
                    }

                    val fx = frame.left
                    val fy = frame.top
                    val w = frame.width
                    val h = frame.height
                    val guide = Path().apply {
                        moveTo(fx + w * .32f, fy + h * .62f)
                        cubicTo(fx + w * .18f, fy + h * .45f, fx + w * .22f, fy + h * .08f, fx + w * .50f, fy + h * .08f)
                        cubicTo(fx + w * .78f, fy + h * .08f, fx + w * .82f, fy + h * .45f, fx + w * .68f, fy + h * .62f)
                        lineTo(fx + w * .80f, fy + h * .70f)
                        lineTo(fx + w * .88f, fy + h * .82f)
                        moveTo(fx + w * .32f, fy + h * .62f)
                        lineTo(fx + w * .20f, fy + h * .70f)
                        lineTo(fx + w * .12f, fy + h * .82f)
                    }
                    drawPath(
                        guide, Color.White,
                        style = Stroke(
                            2.dp.toPx(),
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(18f, 12f))
                        )
                    )
                }
            }
            if (busy) CircularProgressIndicator()
            if (image == null && !busy) Text("Tap Image to select a photo", color = Color.White)
        }
    }
}
