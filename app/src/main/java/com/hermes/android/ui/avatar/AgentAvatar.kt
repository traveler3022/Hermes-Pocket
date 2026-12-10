package com.hermes.android.ui.avatar

import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.view.Surface
import android.view.TextureView
import androidx.annotation.DrawableRes
import androidx.annotation.RawRes
import androidx.annotation.StringRes
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.hermes.android.R
import com.hermes.android.domain.avatar.AgentMood
import com.hermes.android.domain.avatar.AvatarPreset
import com.hermes.android.domain.avatar.AvatarSize
import com.hermes.android.domain.avatar.PetSpriteLayout
import com.hermes.android.domain.avatar.PetSpriteSheet
import com.hermes.android.domain.avatar.ProfileAvatarState
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

private const val HAPPY_AFTERGLOW_MS = 3_000L
private const val ERROR_AFTERGLOW_MS = 4_000L

/** How far the name pill rides up over the chin of the face disc. */
val AVATAR_PILL_OVERLAP: Dp = 10.dp

@DrawableRes
fun AgentMood.defaultDrawable(): Int = when (this) {
    AgentMood.IDLE, AgentMood.WAKING, AgentMood.CONNECTING -> R.drawable.avatar_default_idle
    AgentMood.WORKING, AgentMood.MAKING -> R.drawable.avatar_default_working
    AgentMood.WAITING -> R.drawable.avatar_default_waiting
    AgentMood.HAPPY -> R.drawable.avatar_default_happy
    AgentMood.ERROR -> R.drawable.avatar_default_error
}

@RawRes
fun AgentMood.defaultMotion(): Int? = when (this) {
    AgentMood.IDLE, AgentMood.WAKING, AgentMood.CONNECTING -> R.raw.avatar_motion_idle
    AgentMood.WORKING, AgentMood.MAKING -> R.raw.avatar_motion_working
    AgentMood.WAITING -> R.raw.avatar_motion_waiting
    AgentMood.HAPPY -> R.raw.avatar_motion_happy
    AgentMood.ERROR -> null
}

@StringRes
fun AgentMood.labelRes(): Int = when (this) {
    AgentMood.IDLE -> R.string.avatar_mood_idle
    AgentMood.WAKING -> R.string.avatar_mood_waking
    AgentMood.CONNECTING -> R.string.avatar_mood_connecting
    AgentMood.WORKING -> R.string.avatar_mood_working
    AgentMood.MAKING -> R.string.avatar_mood_making
    AgentMood.WAITING -> R.string.avatar_mood_waiting
    AgentMood.HAPPY -> R.string.avatar_mood_happy
    AgentMood.ERROR -> R.string.avatar_mood_error
}

@StringRes
fun AvatarSize.labelRes(): Int = when (this) {
    AvatarSize.SMALL -> R.string.avatar_size_small
    AvatarSize.MEDIUM -> R.string.avatar_size_medium
    AvatarSize.LARGE -> R.string.avatar_size_large
    AvatarSize.EXTRA_LARGE -> R.string.avatar_size_extra_large
    AvatarSize.HIDDEN -> R.string.avatar_size_hidden
}

@DrawableRes
fun AvatarPreset.drawableFor(mood: AgentMood): Int = when (this) {
    AvatarPreset.MOSS_COURIER -> when (mood) {
        AgentMood.IDLE, AgentMood.WAKING, AgentMood.CONNECTING -> R.drawable.avatar_preset_moss_courier_idle
        AgentMood.WORKING, AgentMood.MAKING -> R.drawable.avatar_preset_moss_courier_working
        AgentMood.WAITING -> R.drawable.avatar_preset_moss_courier_waiting
        AgentMood.HAPPY -> R.drawable.avatar_preset_moss_courier_happy
        AgentMood.ERROR -> R.drawable.avatar_preset_moss_courier_error
    }
    AvatarPreset.TIDE_TINKER -> when (mood) {
        AgentMood.IDLE, AgentMood.WAKING, AgentMood.CONNECTING -> R.drawable.avatar_preset_tide_tinker_idle
        AgentMood.WORKING, AgentMood.MAKING -> R.drawable.avatar_preset_tide_tinker_working
        AgentMood.WAITING -> R.drawable.avatar_preset_tide_tinker_waiting
        AgentMood.HAPPY -> R.drawable.avatar_preset_tide_tinker_happy
        AgentMood.ERROR -> R.drawable.avatar_preset_tide_tinker_error
    }
    AvatarPreset.DUSK_MOTH -> when (mood) {
        AgentMood.IDLE, AgentMood.WAKING, AgentMood.CONNECTING -> R.drawable.avatar_preset_dusk_moth_idle
        AgentMood.WORKING, AgentMood.MAKING -> R.drawable.avatar_preset_dusk_moth_working
        AgentMood.WAITING -> R.drawable.avatar_preset_dusk_moth_waiting
        AgentMood.HAPPY -> R.drawable.avatar_preset_dusk_moth_happy
        AgentMood.ERROR -> R.drawable.avatar_preset_dusk_moth_error
    }
    AvatarPreset.COPPER_ACORN -> when (mood) {
        AgentMood.IDLE, AgentMood.WAKING, AgentMood.CONNECTING -> R.drawable.avatar_preset_copper_acorn_idle
        AgentMood.WORKING, AgentMood.MAKING -> R.drawable.avatar_preset_copper_acorn_working
        AgentMood.WAITING -> R.drawable.avatar_preset_copper_acorn_waiting
        AgentMood.HAPPY -> R.drawable.avatar_preset_copper_acorn_happy
        AgentMood.ERROR -> R.drawable.avatar_preset_copper_acorn_error
    }
}

@StringRes
fun AvatarPreset.nameRes(): Int = when (this) {
    AvatarPreset.MOSS_COURIER -> R.string.avatar_preset_moss_name
    AvatarPreset.TIDE_TINKER -> R.string.avatar_preset_tide_name
    AvatarPreset.DUSK_MOTH -> R.string.avatar_preset_dusk_name
    AvatarPreset.COPPER_ACORN -> R.string.avatar_preset_copper_name
}

/**
 * Derives the avatar's live mood from chat state without adding server traffic:
 * waiting on approval/input -> WAITING, active turn -> WORKING, short smile/wince after
 * a turn completes -> HAPPY/ERROR, otherwise IDLE.
 */
@Composable
fun rememberAgentMood(
    isWorking: Boolean,
    isMaking: Boolean = false,
    isWaiting: Boolean,
    isWaking: Boolean = false,
    isConnecting: Boolean = false,
    hasError: Boolean,
): AgentMood {
    var afterglow by remember { mutableStateOf<AgentMood?>(null) }
    var previousWorking by remember { mutableStateOf(isWorking) }
    LaunchedEffect(isWorking, hasError) {
        if (previousWorking && !isWorking) {
            afterglow = if (hasError) AgentMood.ERROR else AgentMood.HAPPY
            delay(if (hasError) ERROR_AFTERGLOW_MS else HAPPY_AFTERGLOW_MS)
            afterglow = null
        }
        previousWorking = isWorking
    }
    return when {
        isWaiting -> AgentMood.WAITING
        isMaking -> AgentMood.MAKING
        isWorking -> AgentMood.WORKING
        isWaking -> AgentMood.WAKING
        isConnecting -> AgentMood.CONNECTING
        hasError -> AgentMood.ERROR
        else -> afterglow ?: AgentMood.IDLE
    }
}

/** Soft pale disc behind the character. */
@Composable
fun avatarDiscColor(): Color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)

/**
 * Circular animated agent avatar: slow breath at rest, quicker bob while working,
 * gentle tilt while waiting, spring pop on happy, and quick horizontal shake on error.
 * Plays bundled looping motion clips or the user's own clip(s) over the still frame.
 */
@Composable
fun AgentAvatar(
    state: ProfileAvatarState,
    mood: AgentMood,
    size: Dp,
    petSprite: PetSpriteSheet? = null,
    serverAvatarBytes: ByteArray? = null,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
    onClick: (() -> Unit)? = null,
) {
    val density = LocalDensity.current
    val motion = rememberInfiniteTransition(label = "avatarMotion")

    val isActiveWork = mood == AgentMood.WORKING || mood == AgentMood.MAKING
    val breath by motion.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            tween(
                durationMillis = if (isActiveWork) 700 else 2600,
                easing = FastOutSlowInEasing,
            ),
            RepeatMode.Reverse,
        ),
        label = "breath",
    )
    val tilt by motion.animateFloat(
        initialValue = -1f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            tween(durationMillis = 1100, easing = FastOutSlowInEasing),
            RepeatMode.Reverse,
        ),
        label = "tilt",
    )

    val pop = remember { Animatable(1f) }
    val shake = remember { Animatable(0f) }
    LaunchedEffect(mood) {
        when (mood) {
            AgentMood.HAPPY -> {
                pop.snapTo(1f)
                pop.animateTo(
                    1.14f,
                    spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium),
                )
                pop.animateTo(
                    1f,
                    spring(dampingRatio = Spring.DampingRatioLowBouncy, stiffness = Spring.StiffnessLow),
                )
            }
            AgentMood.ERROR -> {
                shake.snapTo(0f)
                shake.animateTo(
                    0f,
                    keyframes {
                        durationMillis = 420
                        -1f at 60 using LinearEasing
                        1f at 140 using LinearEasing
                        -0.6f at 220 using LinearEasing
                        0.6f at 300 using LinearEasing
                        0f at 420
                    },
                )
            }
            else -> {
                pop.snapTo(1f)
                shake.snapTo(0f)
            }
        }
    }

    val scale = when (mood) {
        AgentMood.WORKING, AgentMood.MAKING -> 1f + 0.045f * breath
        AgentMood.HAPPY -> pop.value
        else -> 1f + 0.018f * breath
    }
    val bobPx = if (isActiveWork) with(density) { (-2.5).dp.toPx() } * breath else 0f
    val shakePx = with(density) { 3.dp.toPx() } * shake.value
    val rotation = if (mood == AgentMood.WAITING || mood == AgentMood.CONNECTING) 4f * tilt else 0f

    val customBitmap = remember(state.customBasePath, state.customBaseModified) {
        state.customBasePath?.let { decodeFileBitmap(it) }
    }
    val serverBitmap = remember(serverAvatarBytes) {
        serverAvatarBytes?.let { bytes ->
            runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap() }.getOrNull()
        }
    }
    val ownPoster = remember(state.ownPosterPath, state.ownClip?.modified) {
        state.ownPosterPath?.let { decodeFileBitmap(it) }
    }

    val baseModifier = modifier
        .size(size)
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
            translationY = bobPx
            translationX = shakePx
            rotationZ = rotation
        }
        .clip(CircleShape)

    val own = state.ownClip
    Box(if (onClick != null) baseModifier.clickable(onClick = onClick) else baseModifier) {
        Crossfade(
            targetState = mood,
            animationSpec = tween(durationMillis = 260),
            label = "avatarMood",
            modifier = Modifier.size(size),
        ) { current ->
            val (moodOwn, moodPosterPath) = state.resolveOwnMoodClip(current)
            val moodPoster = remember(moodPosterPath, moodOwn?.modified) {
                moodPosterPath?.let { decodeFileBitmap(it) }
            }
            val poster = moodPoster ?: ownPoster

            when {
                petSprite != null && moodOwn == null && own == null -> {
                    PetSpriteCanvas(
                        sheet = petSprite,
                        mood = current,
                        modifier = Modifier.size(size),
                    )
                }
                customBitmap != null -> {
                    Image(
                        bitmap = customBitmap,
                        contentDescription = contentDescription,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.size(size),
                    )
                }
                (moodOwn != null || own != null) && poster != null -> {
                    Image(
                        bitmap = poster,
                        contentDescription = contentDescription,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.size(size),
                    )
                }
                state.preset != null -> {
                    Image(
                        painter = painterResource(state.preset.drawableFor(current)),
                        contentDescription = contentDescription,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.size(size),
                    )
                }
                !state.preferBuiltIn && serverBitmap != null -> {
                    Image(
                        bitmap = serverBitmap,
                        contentDescription = contentDescription,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.size(size),
                    )
                }
                else -> {
                    Image(
                        painter = painterResource(current.defaultDrawable()),
                        contentDescription = contentDescription,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.size(size),
                    )
                    val motionRes = if (own == null && moodOwn == null) current.defaultMotion() else null
                    if (motionRes != null) {
                        val context = LocalContext.current
                        key(motionRes) {
                            LoopingClip(key = "raw:$motionRes", modifier = Modifier.size(size)) { player ->
                                context.resources.openRawResourceFd(motionRes).use { fd ->
                                    player.setDataSource(fd.fileDescriptor, fd.startOffset, fd.length)
                                }
                            }
                        }
                    }
                }
            }
            if (moodOwn != null) {
                key(moodOwn.key) {
                    LoopingClip(key = moodOwn.key, modifier = Modifier.size(size)) { player ->
                        player.setDataSource(moodOwn.path)
                    }
                }
            }
        }
        // A global user clip stays outside the mood crossfade so it keeps looping continuously.
        if (own != null && state.resolveOwnMoodClip(mood).first == null) {
            key(own.key) {
                LoopingClip(key = own.key, modifier = Modifier.size(size)) { player ->
                    player.setDataSource(own.path)
                }
            }
        }
    }
}

/** The avatar face seated on a circular disc. */
@Composable
fun AgentAvatarDisc(
    state: ProfileAvatarState,
    mood: AgentMood,
    discSize: Dp,
    petSprite: PetSpriteSheet? = null,
    serverAvatarBytes: ByteArray? = null,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
    onClick: (() -> Unit)? = null,
) {
    Box(
        modifier = modifier
            .size(discSize)
            .clip(CircleShape)
            .background(avatarDiscColor()),
        contentAlignment = Alignment.Center,
    ) {
        AgentAvatar(
            state = state,
            mood = mood,
            size = discSize,
            petSprite = petSprite,
            serverAvatarBytes = serverAvatarBytes,
            contentDescription = contentDescription,
            onClick = onClick,
        )
    }
}

/**
 * Renders a Hermes `pet.info` spritesheet smoothly frame-by-frame for [mood],
 * matching Hermes Desktop's row/frame resolution and high-quality scaling.
 */
@Composable
fun PetSpriteCanvas(
    sheet: PetSpriteSheet,
    mood: AgentMood,
    modifier: Modifier = Modifier,
) {
    val bitmap = remember(sheet.slug, sheet.revision, sheet.spritesheetBytes.size) {
        runCatching {
            BitmapFactory.decodeByteArray(sheet.spritesheetBytes, 0, sheet.spritesheetBytes.size)?.asImageBitmap()
        }.getOrNull()
    }
    if (bitmap == null) return

    val (row, frameCount) = remember(sheet, mood) {
        PetSpriteLayout.resolveRowAndFrames(
            mood = mood,
            stateRows = sheet.stateRows,
            framesPerState = sheet.framesPerState,
            framesByState = sheet.framesByState,
            framesByRow = sheet.framesByRow,
        )
    }
    var frame by remember(sheet.slug, sheet.revision, row, frameCount) { mutableIntStateOf(0) }
    LaunchedEffect(sheet.slug, sheet.revision, row, frameCount, sheet.loopMs) {
        frame = 0
        if (frameCount <= 1) return@LaunchedEffect
        val stepMs = (sheet.loopMs / frameCount).coerceIn(60, 1000).toLong()
        while (true) {
            delay(stepMs)
            frame = (frame + 1) % frameCount
        }
    }

    Canvas(modifier = modifier) {
        val fw = sheet.frameW.coerceAtLeast(1)
        val fh = sheet.frameH.coerceAtLeast(1)
        val maxCols = (bitmap.width / fw).coerceAtLeast(1)
        val maxRows = (bitmap.height / fh).coerceAtLeast(1)
        val safeFrame = frame.coerceIn(0, maxCols - 1)
        val safeRow = row.coerceIn(0, maxRows - 1)
        val scale = minOf(size.width / fw.toFloat(), size.height / fh.toFloat())
        val dstW = (fw * scale).roundToInt().coerceAtLeast(1)
        val dstH = (fh * scale).roundToInt().coerceAtLeast(1)
        val dstX = ((size.width - dstW) / 2f).roundToInt()
        val dstY = ((size.height - dstH) / 2f).roundToInt()
        drawImage(
            image = bitmap,
            srcOffset = IntOffset(safeFrame * fw, safeRow * fh),
            srcSize = IntSize(fw, fh),
            dstOffset = IntOffset(dstX, dstY),
            dstSize = IntSize(dstW, dstH),
            filterQuality = FilterQuality.High,
        )
    }
}

/**
 * Compact name tag hanging off the chin of the avatar disc, with an optional second
 * line for connection or working status.
 */
@Composable
fun AvatarNamePill(
    name: String,
    statusLine: String? = null,
    statusColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    overlapDisc: Boolean = false,
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(14.dp)
    val pillModifier = modifier
        .then(if (overlapDisc) Modifier.offset(y = -AVATAR_PILL_OVERLAP) else Modifier)
        .shadow(
            elevation = 2.dp,
            shape = shape,
            clip = false,
            ambientColor = Color.Black.copy(alpha = 0.16f),
            spotColor = Color.Black.copy(alpha = 0.16f),
        )
    Surface(
        modifier = pillModifier,
        shape = shape,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = (if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
                .padding(horizontal = 12.dp, vertical = 4.dp),
        ) {
            Text(
                text = name,
                fontSize = 14.sp,
                lineHeight = 18.sp,
                fontWeight = FontWeight.Normal,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = false)),
            )
            if (!statusLine.isNullOrBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = statusLine,
                    fontSize = 11.5.sp,
                    lineHeight = 14.sp,
                    fontWeight = FontWeight.Normal,
                    color = statusColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = false)),
                )
            }
        }
    }
}

/**
 * Muted, looping MP4 rendered on a TextureView using Android's platform MediaPlayer.
 * Stays transparent until the first video frame renders so transitions never flash black,
 * pauses in the background, and releases cleanly on dispose.
 */
@Composable
internal fun LoopingClip(
    key: String,
    modifier: Modifier = Modifier,
    open: (MediaPlayer) -> Unit,
) {
    var ready by remember(key) { mutableStateOf(false) }
    val player = remember(key) { MediaPlayer() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle

    DisposableEffect(key) {
        val observer = LifecycleEventObserver { _, event ->
            runCatching {
                when (event) {
                    Lifecycle.Event.ON_PAUSE -> if (player.isPlaying) player.pause()
                    Lifecycle.Event.ON_RESUME -> if (ready && !player.isPlaying) player.start()
                    else -> Unit
                }
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            runCatching { player.release() }
        }
    }

    AndroidView(
        factory = { ctx ->
            TextureView(ctx).apply {
                isOpaque = false
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    private var boundSurface: Surface? = null

                    override fun onSurfaceTextureAvailable(
                        surface: SurfaceTexture,
                        width: Int,
                        height: Int,
                    ) {
                        runCatching {
                            boundSurface?.release()
                            val s = Surface(surface)
                            boundSurface = s
                            player.reset()
                            open(player)
                            player.setSurface(s)
                            player.isLooping = true
                            player.setVolume(0f, 0f)
                            player.setVideoScalingMode(MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING)
                            player.setOnPreparedListener { it.start() }
                            player.setOnInfoListener { _, what, _ ->
                                if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) ready = true
                                false
                            }
                            player.setOnErrorListener { _, _, _ -> true }
                            player.prepareAsync()
                        }
                    }

                    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit
                    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
                    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                        runCatching { player.setSurface(null) }
                        boundSurface?.release()
                        boundSurface = null
                        return true
                    }
                }
            }
        },
        modifier = modifier.graphicsLayer { alpha = if (ready) 1f else 0f },
    )
}

private fun decodeFileBitmap(path: String): ImageBitmap? = runCatching {
    BitmapFactory.decodeFile(path)?.asImageBitmap()
}.getOrNull()
