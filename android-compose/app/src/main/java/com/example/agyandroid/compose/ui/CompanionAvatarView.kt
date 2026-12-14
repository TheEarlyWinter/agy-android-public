package com.example.agyandroid.compose.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.example.agyandroid.compose.R
import com.example.agyandroid.compose.data.BLINK_HOLD_MS
import com.example.agyandroid.compose.data.CompanionFrame
import com.example.agyandroid.compose.data.nextBlinkDelayMs
import com.example.agyandroid.compose.data.resolveCompanionAvatarFrame
import com.example.agyandroid.compose.data.shouldBlink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicLong

// Phase 10, step 10.2.2: the companion avatar. Four transparent frames, the
// pure state machine in data/CompanionAvatar.kt picking one, a blink timer
// that only runs while this frame is idle and on screen, and an optional
// user picture that wins over all four. The blinking flag is local state:
// nothing above this composable is recomposed by it, and the timer is one
// coroutine flip every four-odd seconds — no blur, no per-frame redraw.

/** The drawable behind one frame, in the name the resource file carries. */
fun companionFrameDrawableName(frame: CompanionFrame): String = when (frame) {
    CompanionFrame.Alert -> "avatar_companion_alert"
    CompanionFrame.Thinking -> "avatar_companion_thinking"
    CompanionFrame.Blink -> "avatar_companion_blink"
    CompanionFrame.Idle -> "avatar_companion_idle"
}

/**
 * The same table as real resource ids, so a frame that went missing or was
 * renamed fails the build instead of drawing an empty circle on a phone.
 */
fun companionFrameResId(frame: CompanionFrame): Int = when (frame) {
    CompanionFrame.Alert -> R.drawable.avatar_companion_alert
    CompanionFrame.Thinking -> R.drawable.avatar_companion_thinking
    CompanionFrame.Blink -> R.drawable.avatar_companion_blink
    CompanionFrame.Idle -> R.drawable.avatar_companion_idle
}

/** The user's own picture, if the saved path still names a readable file. */
fun customAvatarFile(path: String): File? =
    path.trim().takeIf { it.isNotEmpty() }?.let { File(it) }?.takeIf { it.isFile }

/** The private copy a picked picture lives in, named from its mime type. */
fun customAvatarFileName(mime: String?): String = "companion_avatar.${avatarExtForMime(mime)}"

/** Shared extension mapping for both avatar slots (audit A01/A09). */
fun avatarExtForMime(mime: String?): String =
    when (mime?.lowercase()?.substringAfter('/', "")?.substringBefore('+')) {
        "gif" -> "gif"
        "webp" -> "webp"
        "png" -> "png"
        "jpeg", "jpg" -> "jpg"
        else -> "img"
    }

private val avatarNameStamp = AtomicLong(0L)

/** Monotonically increasing stamp so consecutive same-extension picks
 * always produce distinct file paths, triggering StateFlow/Coil refresh. */
internal fun nextAvatarStamp(): Long = avatarNameStamp.updateAndGet { prev ->
    val now = System.currentTimeMillis()
    if (now > prev) now else prev + 1L
}

/** Versioned home-avatar copy name (`companion_avatar.<stamp>.<ext>`). */
fun versionedCompanionAvatarFileName(mime: String?, stamp: Long = nextAvatarStamp()): String =
    "companion_avatar.$stamp.${avatarExtForMime(mime)}"

/** Versioned chat-avatar copy name (`chat_avatar.<stamp>.<ext>`). */
fun versionedChatAvatarFileName(mime: String?, stamp: Long = nextAvatarStamp()): String =
    "chat_avatar.$stamp.${avatarExtForMime(mime)}"

/** Avatar size ceiling (the picker's existing read limit), enforced
 * while streaming so an oversized pick can never fill private storage. */
const val AVATAR_MAX_BYTES: Long = 8L shl 20

/**
 * Verifies a saved avatar file can actually decode within sane dimension
 * bounds before replacing the active slot. Tries BitmapFactory first; on
 * failure falls back to ImageDecoder (minSdk 28) so animated WebP/GIF
 * frames that BitmapFactory declines are still accepted.
 */
internal fun avatarReadable(file: File): Boolean {
    val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
    android.graphics.BitmapFactory.decodeFile(file.path, opts)
    if (opts.outWidth in 1..16384 && opts.outHeight in 1..16384) {
        while (maxOf(opts.outWidth, opts.outHeight) / opts.inSampleSize.coerceAtLeast(1) > 256) {
            opts.inSampleSize = opts.inSampleSize.coerceAtLeast(1) * 2
        }
        opts.inJustDecodeBounds = false
        val preview = android.graphics.BitmapFactory.decodeFile(file.path, opts)
        if (preview != null) {
            preview.recycle()
            return true
        }
    }
    return runCatching {
        val source = android.graphics.ImageDecoder.createSource(file)
        var sizeOk = false
        val drawable = android.graphics.ImageDecoder.decodeDrawable(source) { decoder, info, _ ->
            val w = info.size.width
            val h = info.size.height
            sizeOk = w in 1..16384 && h in 1..16384
            if (!sizeOk) throw IllegalArgumentException("avatar dimensions out of bounds")
            val maxDim = maxOf(w, h)
            if (maxDim > 256) {
                val scale = 256f / maxDim
                decoder.setTargetSize(
                    (w * scale).toInt().coerceAtLeast(1),
                    (h * scale).toInt().coerceAtLeast(1)
                )
            }
        }
        sizeOk && drawable.intrinsicWidth > 0 && drawable.intrinsicHeight > 0
    }.getOrDefault(false)
}

internal val homeAvatarMutex = kotlinx.coroutines.sync.Mutex()
internal val chatAvatarMutex = kotlinx.coroutines.sync.Mutex()

private val avatarSaveLock = Any()

/**
 * The atomic replace at the heart of every avatar save (audit A01/A09):
 * streams [openInput] into a same-directory temp file under
 * [AVATAR_MAX_BYTES], then moves it over [target] in one rename. Any
 * failure before the rename — null stream, oversized input, IO error
 * mid-copy — leaves [target] byte-identical and removes the temp file.
 * The previous code wrote streams straight into the target, so a
 * failed copy destroyed the working avatar. Blocking: call from IO.
 */
internal fun writeAvatarFileAtomic(dir: File, target: File, validate: (File) -> Boolean = { true }, openInput: () -> InputStream?): Boolean {
    synchronized(avatarSaveLock) {
        val tmp = File(dir, target.name + ".tmp-" + System.nanoTime())
        try {
            val input = openInput() ?: return false
            var total = 0L
            input.use { ins ->
                tmp.outputStream().use { outs ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > AVATAR_MAX_BYTES) return false
                        outs.write(buf, 0, n)
                    }
                }
            }
            if (total <= 0L || !validate(tmp)) return false
            try {
                Files.move(
                    tmp.toPath(), target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING
                )
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            return true
        } catch (e: Exception) {
            return false
        } finally {
            runCatching { if (tmp.exists()) tmp.delete() }
        }
    }
}

/** Removes every file in [dir] matching [isAvatar] (all but [keep]). The
 * file-level core behind both slots' clearers, so the two cleanups can
 * never drift into each other's namespace. */
internal fun clearAvatarFilesIn(dir: File, keep: String, isAvatar: (String) -> Boolean) {
    val files = runCatching { dir.listFiles() }.getOrNull() ?: return
    for (file in files) {
        if (!isAvatar(file.name)) continue
        if (file.name == keep) continue
        runCatching { file.delete() }
    }
}

/**
 * Copies a picked picture into this app's private files and returns the new
 * path. A content:// URI is only valid for the picker's own lifetime, so the
 * preference must never hold one: the bytes come across, the URI does not.
 * The copy is streamed under the size cap into a temp file and renamed
 * over the previous avatar (audit A01/A09), on the IO dispatcher; a
 * failed copy leaves the previous avatar untouched and returns null.
 */
suspend fun saveCompanionAvatar(context: android.content.Context, uri: android.net.Uri): String? = withContext(Dispatchers.IO) {
    val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull()
    val target = File(context.filesDir, versionedCompanionAvatarFileName(mime))
    val saved = writeAvatarFileAtomic(context.filesDir, target, ::avatarReadable) {
        context.contentResolver.openInputStream(uri)
    }
    if (saved) target.absolutePath else null
}

/** True when [name] is one of the home-picture (companion) avatar copies. */
fun isCompanionAvatarFile(name: String): Boolean = name.startsWith("companion_avatar.")

/** True when [name] is one of the chat-row avatar copies. The two prefixes
 * are disjoint by construction, so clearing one avatar can never delete
 * the other picture's file. */
fun isChatAvatarFile(name: String): Boolean = name.startsWith("chat_avatar.")

/** Removes every stored home picture (all but [keep] when given). */
fun clearCompanionAvatarFiles(context: android.content.Context, keep: String = "") {
    clearAvatarFilesIn(context.filesDir, keep, ::isCompanionAvatarFile)
}

/** The chat avatar's private-copy name for a mime type (see [customAvatarFileName]). */
fun chatAvatarFileName(mime: String?): String = "chat_avatar.${avatarExtForMime(mime)}"

/**
 * The chat-row counterpart of [saveCompanionAvatar]: copies the picked
 * picture into its OWN private file (`chat_avatar.*`), never the home
 * picture's slot, atomically and on the IO dispatcher (audit A01/A09);
 * returns the new path, or null when the copy failed (previous chat
 * avatar untouched).
 */
suspend fun saveChatAvatar(context: android.content.Context, uri: android.net.Uri): String? = withContext(Dispatchers.IO) {
    val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull()
    val target = File(context.filesDir, versionedChatAvatarFileName(mime))
    val saved = writeAvatarFileAtomic(context.filesDir, target, ::avatarReadable) {
        context.contentResolver.openInputStream(uri)
    }
    if (saved) target.absolutePath else null
}

/** Removes every stored chat avatar picture (all but [keep] when given). */
fun clearChatAvatarFiles(context: android.content.Context, keep: String = "") {
    clearAvatarFilesIn(context.filesDir, keep, ::isChatAvatarFile)
}

/**
 * The companion avatar.
 *
 * [hasPending] puts the alert frame (and a faint danger halo) up,
 * [streaming] the thinking frame with a slowly turning accent arc, and
 * [foreground] gates the idle blink so a backgrounded or covered home
 * screen paints exactly one frame and stops. When [avatarPath] names a
 * readable picture, that picture wins — animated GIF and animated WebP
 * included, because minSdk 28 decoded them through the platform decoder.
 */
@Composable
fun CompanionAvatarView(
    palette: Palette,
    hasPending: Boolean,
    streaming: Boolean,
    foreground: Boolean,
    avatarPath: String = "",
    size: Dp = 64.dp,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null
) {
    var blinking by remember { mutableStateOf(false) }
    var pressed by remember { mutableStateOf(false) }
    var tapBlinkAt by remember { mutableLongStateOf(0L) }

    // The timer exists only while this frame is idle on screen: a pending
    // card, a running turn, another tab or a backgrounded app keys the
    // effect away and cancels the loop mid-delay.
    val blinkingAllowed = shouldBlink(foreground, hasPending, streaming)
    LaunchedEffect(blinkingAllowed) {
        if (!blinkingAllowed) {
            blinking = false
            return@LaunchedEffect
        }
        var seed = System.nanoTime()
        while (isActive) {
            delay(nextBlinkDelayMs(seed))
            blinking = true
            delay(BLINK_HOLD_MS)
            blinking = false
            seed = System.nanoTime()
        }
    }

    // A tap blinks at once, whether or not the timer is armed.
    LaunchedEffect(tapBlinkAt) {
        if (tapBlinkAt == 0L) return@LaunchedEffect
        blinking = true
        delay(BLINK_HOLD_MS)
        blinking = false
    }

    val frame = resolveCompanionAvatarFrame(
        hasPending = hasPending,
        streaming = streaming,
        blinking = blinking
    )
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.94f else 1f,
        animationSpec = tween(durationMillis = 160),
        label = "avatar-press"
    )
    val picture = remember(avatarPath) { customAvatarFile(avatarPath) }

    Box(
        modifier = modifier
            .size(size)
            .scale(pressScale)
            .pointerInput(onClick) {
                if (onClick == null) return@pointerInput
                detectTapGestures(
                    onPress = {
                        pressed = true
                        tryAwaitRelease()
                        pressed = false
                    },
                    onTap = {
                        tapBlinkAt = System.nanoTime()
                        onClick()
                    }
                )
            },
        contentAlignment = Alignment.Center
    ) {
        // The art: the user's own file when present, else the built-in
        // frame the state machine picked.
        Box(
            modifier = Modifier
                .size(size)
                .clip(CircleShape)
                .background(palette.subtle)
                .border(
                    width = if (frame == CompanionFrame.Alert) 1.5.dp else 0.5.dp,
                    color = if (frame == CompanionFrame.Alert) {
                        palette.danger.copy(alpha = 0.45f)
                    } else {
                        palette.borderFloat
                    },
                    shape = CircleShape
                ),
            contentAlignment = Alignment.Center
        ) {
            if (picture != null) {
                AsyncImage(
                    model = picture,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize().clip(CircleShape)
                )
            } else {
                Image(
                    painter = painterResource(companionFrameResId(frame)),
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize().clip(CircleShape)
                )
            }
        }

        // Thinking: one thin accent arc turning over the outer rim (drawn
        // after the opaque circle so it stays visible). Single draw call, no blur.
        if (frame == CompanionFrame.Thinking && picture == null) {
            val spin = rememberInfiniteTransition(label = "avatar-ring")
            val angle by spin.animateFloat(
                initialValue = 0f,
                targetValue = 360f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 2400, easing = LinearEasing)
                ),
                label = "avatar-ring-angle"
            )
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer(rotationZ = angle)
            ) {
                val stroke = 1.5.dp.toPx()
                val radius = this.size.minDimension / 2f - stroke / 2f
                drawCircle(
                    brush = Brush.sweepGradient(
                        colors = listOf(
                            Color.Transparent,
                            palette.accent,
                            palette.accent.copy(alpha = 0.35f),
                            Color.Transparent
                        ),
                        center = center
                    ),
                    radius = radius,
                    style = Stroke(width = stroke)
                )
            }
        }

        // Alert: a soft danger halo outside the rim, so a waiting card
        // reads at a glance without turning into a hard warning border.
        if (frame == CompanionFrame.Alert) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val halo = this.size.minDimension / 2f + 4.dp.toPx()
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(palette.danger.copy(alpha = 0.22f), Color.Transparent),
                        center = center,
                        radius = halo
                    ),
                    radius = halo
                )
            }
        }
    }
}
