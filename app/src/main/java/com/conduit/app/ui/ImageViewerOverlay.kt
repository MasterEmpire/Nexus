package com.conduit.nexus

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun ImageViewerOverlay(viewModel: ConduitViewModel) {
    val context = LocalContext.current
    val imageFile = viewModel.viewingImageFile
    val title = viewModel.viewingImageTitle ?: "Image"
    val gallery = viewModel.viewingImageGallery
    val currentIdx = viewModel.viewingImageIndex

    var bitmap by remember(imageFile?.absolutePath) { mutableStateOf<ImageBitmap?>(null) }
    var isLoading by remember(imageFile?.absolutePath) { mutableStateOf(true) }
    var loadError by remember(imageFile?.absolutePath) { mutableStateOf<String?>(null) }

    var scale by remember(imageFile?.absolutePath) { mutableFloatStateOf(1f) }
    var offsetX by remember(imageFile?.absolutePath) { mutableFloatStateOf(0f) }
    var offsetY by remember(imageFile?.absolutePath) { mutableFloatStateOf(0f) }

    BackHandler {
        viewModel.closeImageViewer()
    }

    LaunchedEffect(imageFile?.absolutePath) {
        if (imageFile == null) {
            isLoading = true
            return@LaunchedEffect
        }
        isLoading = true
        loadError = null
        val loaded = withContext(Dispatchers.IO) {
            decodeSafeBitmap(imageFile, maxDim = 2048)
        }
        if (loaded != null) {
            bitmap = loaded.asImageBitmap()
            loadError = null
        } else {
            bitmap = null
            loadError = "Unable to decode image"
        }
        isLoading = false
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        if (isLoading) {
            CircularProgressIndicator(
                color = Color(0xFF00E5FF),
                modifier = Modifier.align(Alignment.Center)
            )
        } else if (bitmap != null) {
            Image(
                bitmap = bitmap!!,
                contentDescription = title,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(imageFile?.absolutePath) {
                        detectTapGestures(
                            onDoubleTap = {
                                if (scale > 1.2f) {
                                    scale = 1f
                                    offsetX = 0f
                                    offsetY = 0f
                                } else {
                                    scale = 2.5f
                                }
                            }
                        )
                    }
                    .pointerInput(imageFile?.absolutePath) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            val newScale = (scale * zoom).coerceIn(1f, 5f)
                            scale = newScale
                            if (newScale > 1f) {
                                offsetX += pan.x
                                offsetY += pan.y
                            } else {
                                offsetX = 0f
                                offsetY = 0f
                            }
                        }
                    }
                    .graphicsLayer(
                        scaleX = scale,
                        scaleY = scale,
                        translationX = offsetX,
                        translationY = offsetY
                    )
            )
        } else {
            Column(
                modifier = Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(Icons.Default.BrokenImage, null, tint = Color.Gray, modifier = Modifier.size(48.dp))
                Spacer(Modifier.height(8.dp))
                Text(loadError ?: "Cannot open image", color = Color.Gray, fontSize = 14.sp)
            }
        }

        // Top Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.Black.copy(alpha = 0.65f))
                .padding(horizontal = 8.dp, vertical = 10.dp)
                .align(Alignment.TopCenter),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = { viewModel.closeImageViewer() }) {
                Icon(Icons.Default.ArrowBack, contentDescription = "Close", tint = Color.White)
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (gallery.size > 1) {
                    Text(
                        text = "${currentIdx + 1} / ${gallery.size}",
                        color = Color(0xFF00E5FF),
                        fontSize = 11.sp
                    )
                }
            }
            if (imageFile != null) {
                IconButton(onClick = {
                    viewModel.askAiAboutFile(imageFile)
                    viewModel.closeImageViewer()
                }) {
                    Icon(Icons.Default.AutoAwesome, contentDescription = "Ask AI", tint = Color(0xFF00E5FF))
                }
                IconButton(onClick = {
                    viewModel.openFileWithChooser(context, imageFile, forceChooser = true)
                }) {
                    Icon(Icons.Default.OpenInNew, contentDescription = "Open with", tint = Color.White)
                }
            }
        }

        // Gallery Prev / Next Controls
        if (gallery.size > 1) {
            if (currentIdx > 0) {
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .padding(start = 10.dp)
                        .size(42.dp)
                        .background(Color.Black.copy(alpha = 0.55f), CircleShape)
                        .clickable { viewModel.stepImageViewer(context, -1) },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Default.ChevronLeft, contentDescription = "Previous", tint = Color.White)
                }
            }
            if (currentIdx < gallery.lastIndex) {
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = 10.dp)
                        .size(42.dp)
                        .background(Color.Black.copy(alpha = 0.55f), CircleShape)
                        .clickable { viewModel.stepImageViewer(context, 1) },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Default.ChevronRight, contentDescription = "Next", tint = Color.White)
                }
            }
        }

        if (scale > 1.05f) {
            Surface(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 20.dp),
                color = Color.Black.copy(alpha = 0.7f),
                shape = RoundedCornerShape(16.dp)
            ) {
                Text(
                    text = "${String.format("%.1f", scale)}x • Double-tap to reset",
                    color = Color.White,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                )
            }
        }
    }
}

private fun decodeSafeBitmap(file: File, maxDim: Int): Bitmap? {
    return try {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, opts)
        var sample = 1
        while (opts.outWidth / sample > maxDim || opts.outHeight / sample > maxDim) {
            sample *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val raw = BitmapFactory.decodeFile(file.absolutePath, decodeOpts) ?: return null
        val orientation = try {
            ExifInterface(file.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
        val degrees = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        if (degrees == 0f) return raw
        val matrix = Matrix().apply { postRotate(degrees) }
        val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
        if (rotated !== raw) raw.recycle()
        rotated
    } catch (_: Throwable) {
        null
    }
}