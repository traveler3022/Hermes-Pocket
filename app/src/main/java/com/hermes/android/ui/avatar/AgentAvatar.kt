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
    AvatarPreset.FOXY -> when (mood) {
        AgentMood.IDLE, AgentMood.CONNECTING, AgentMood.ERROR -> R.drawable.avatar_foxy_idle
        AgentMood.WAKING -> R.drawable.avatar_foxy_waking
        AgentMood.WORKING, AgentMood.WAITING -> R.drawable.avatar_foxy_working
        AgentMood.MAKING -> R.drawable.avatar_foxy_making
        AgentMood.HAPPY -> R.drawable.avatar_foxy_milestone
    }
    AvatarPreset.ROBO -> when (mood) {
        AgentMood.IDLE, AgentMood.CONNECTING, AgentMood.ERROR -> R.drawable.avatar_robo_idle
        AgentMood.WAKING -> R.drawable.avatar_robo_waking
        AgentMood.WORKING, AgentMood.WAITING -> R.drawable.avatar_robo_working
        AgentMood.MAKING -> R.drawable.avatar_robo_making
        AgentMood.HAPPY -> R.drawable.avatar_robo_milestone
    }
    AvatarPreset.SKY -> when (mood) {
        AgentMood.IDLE, AgentMood.CONNECTING, AgentMood.ERROR -> R.drawable.avatar_sky_idle
        AgentMood.WAKING -> R.drawable.avatar_sky_waking
        AgentMood.WORKING, AgentMood.MAKING, AgentMood.WAITING -> R.drawable.avatar_sky_working
        AgentMood.HAPPY -> R.drawable.avatar_sky_milestone
    }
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

@RawRes
fun AvatarPreset.motionFor(mood: AgentMood): Int? = when (this) {
    AvatarPreset.FOXY -> when (mood) {
        AgentMood.IDLE, AgentMood.CONNECTING -> R.raw.avatar_foxy_idle
        AgentMood.WAKING -> R.raw.avatar_foxy_waking
        AgentMood.WORKING, AgentMood.WAITING -> R.raw.avatar_foxy_working
        AgentMood.MAKING -> R.raw.avatar_foxy_making
        AgentMood.HAPPY -> R.raw.avatar_foxy_milestone
        AgentMood.ERROR -> null
    }
    AvatarPreset.ROBO -> when (mood) {
        AgentMood.IDLE, AgentMood.CONNECTING -> R.raw.avatar_robo_idle
        AgentMood.WAKING -> R.raw.avatar_robo_waking
        AgentMood.WORKING, AgentMood.WAITING -> R.raw.avatar_robo_working
        AgentMood.MAKING -> R.raw.avatar_robo_making
        AgentMood.HAPPY -> R.raw.avatar_robo_milestone
        AgentMood.ERROR -> null
    }
    AvatarPreset.SKY -> when (mood) {
        AgentMood.IDLE, AgentMood.CONNECTING -> R.raw.avatar_sky_idle
        AgentMood.WAKING -> R.raw.avatar_sky_waking
        AgentMood.WORKING, AgentMood.MAKING, AgentMood.WAITING -> R.raw.avatar_sky_working
        AgentMood.HAPPY -> R.raw.avatar_sky_milestone
        AgentMood.ERROR -> null
    }
    AvatarPreset.MOSS_COURIER,
    AvatarPreset.TIDE_TINKER,
    AvatarPreset.DUSK_MOTH,
    AvatarPreset.COPPER_ACORN -> null
}

@StringRes
fun AvatarPreset.nameRes(): Int = when (this) {
    AvatarPreset.FOXY -> R.string.avatar_preset_foxy_name
    AvatarPreset.ROBO -> R.string.avatar_preset_robo_name
    AvatarPreset.SKY -> R.string.avatar_preset_sky_name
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
                }
            }
        }

        // Keep at most ONE active MediaPlayer outside Crossfade so overlapping mood fades
        // never race two TextureViews/MediaPlayers or tear down shared clips on mood switches.
        val activeMoodClip = state.resolveOwnMoodClip(mood).first
        val isBuiltInDefault = petSprite == null &&
            customBitmap == null &&
            state.preset == null &&
            (state.preferBuiltIn || serverBitmap == null)
        val presetMotionRes = if (petSprite == null && customBitmap == null && own == null && activeMoodClip == null) {
            state.preset?.motionFor(mood)
        } else {
            null
        }
        val builtInMotionRes = when {
            presetMotionRes != null -> presetMotionRes
            isBuiltInDefault && own == null && activeMoodClip == null -> mood.defaultMotion()
            else -> null
        }
        when {
            activeMoodClip != null -> {
                key(activeMoodClip.key) {
                    LoopingClip(key = activeMoodClip.key, modifier = Modifier.size(size)) { player ->
                        player.setDataSource(activeMoodClip.path)
                    }
                }
            }
            own != null -> {
                key(own.key) {
                    LoopingClip(key = own.key, modifier = Modifier.size(size)) { player ->
                        player.setDataSource(own.path)
                    }
                }
            }
            builtInMotionRes != null -> {
                val context = LocalContext.current
                key(builtInMotionRes) {
                    LoopingClip(key = "raw:$builtInMotionRes", modifier = Modifier.size(size)) { player ->
                        context.resources.openRawResourceFd(builtInMotionRes).use { fd ->
                            player.setDataSource(fd.fileDescriptor, fd.startOffset, fd.length)
                        }
                    }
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
        if (bitmap.width <= 0 || bitmap.height <= 0 || size.width <= 0f || size.height <= 0f) return@Canvas
        val fw = sheet.frameW.coerceIn(1, bitmap.width)
        val fh = sheet.frameH.coerceIn(1, bitmap.height)
        val maxCols = (bitmap.width / fw).coerceAtLeast(1)
        val maxRows = (bitmap.height / fh).coerceAtLeast(1)
        val safeFrame = frame.coerceIn(0, maxCols - 1)
        val safeRow = row.coerceIn(0, maxRows - 1)
        val srcX = (safeFrame * fw).coerceIn(0, (bitmap.width - fw).coerceAtLeast(0))
        val srcY = (safeRow * fh).coerceIn(0, (bitmap.height - fh).coerceAtLeast(0))
        val scale = minOf(size.width / fw.toFloat(), size.height / fh.toFloat())
        val dstW = (fw * scale).roundToInt().coerceAtLeast(1)
        val dstH = (fh * scale).roundToInt().coerceAtLeast(1)
        val dstX = ((size.width - dstW) / 2f).roundToInt()
        val dstY = ((size.height - dstH) / 2f).roundToInt()
        drawImage(
            image = bitmap,
            srcOffset = IntOffset(srcX, srcY),
            srcSize = IntSize(fw, fh),
            dstOffset = IntOffset(dstX, dstY),
            dstSize = IntSize(dstW, dstH),
            filterQuality = FilterQuality.High,
        )
    }
}

/**
 * Compact status/name pill hanging off the chin of the avatar disc.
 * When [name] is null, renders only the concise status line so the chat header stays minimal.
 */
@Composable
fun AvatarNamePill(
    name: String? = null,
    statusLine: String? = null,
    statusColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    overlapDisc: Boolean = false,
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    if (name.isNullOrBlank() && statusLine.isNullOrBlank()) return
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
            if (!name.isNullOrBlank()) {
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
            }
            if (!statusLine.isNullOrBlank()) {
                if (!name.isNullOrBlank()) Spacer(Modifier.height(2.dp))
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

private class ClipPlayerHolder {
    val player: MediaPlayer = MediaPlayer()
    @Volatile var released: Boolean = false
    @Volatile var prepared: Boolean = false
    @Volatile var paused: Boolean = false
    var boundSurface: Surface? = null

    fun safePause() {
        paused = true
        if (released || !prepared) return
        runCatching { if (player.isPlaying) player.pause() }
    }

    fun safeResume() {
        paused = false
        if (released || !prepared || boundSurface == null) return
        runCatching { if (!player.isPlaying) player.start() }
    }

    fun detachSurface() {
        prepared = false
        if (!released) {
            runCatching { if (player.isPlaying) player.pause() }
            runCatching { player.setSurface(null) }
        }
        runCatching { boundSurface?.release() }
        boundSurface = null
    }

    fun release() {
        if (released) return
        released = true
        prepared = false
        runCatching {
            player.setOnPreparedListener(null)
            player.setOnInfoListener(null)
            player.setOnErrorListener(null)
        }
        runCatching { player.setSurface(null) }
        runCatching { player.release() }
        runCatching { boundSurface?.release() }
        boundSurface = null
    }
}

/**
 * Muted, looping MP4 rendered on a TextureView using Android's platform MediaPlayer.
 * Stays transparent until the first video frame renders so transitions never flash black,
 * pauses in the background, and guards every async callback against post-dispose races.
 */
@Composable
internal fun LoopingClip(
    key: String,
    modifier: Modifier = Modifier,
    open: (MediaPlayer) -> Unit,
) {
    var ready by remember(key) { mutableStateOf(false) }
    val holder = remember(key) { ClipPlayerHolder() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle

    DisposableEffect(key) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> holder.safePause()
                Lifecycle.Event.ON_RESUME -> holder.safeResume()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            holder.release()
        }
    }

    AndroidView(
        factory = { ctx ->
            TextureView(ctx).apply {
                isOpaque = false
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(
                        surface: SurfaceTexture,
                        width: Int,
                        height: Int,
                    ) {
                        if (holder.released || width <= 0 || height <= 0) return
                        runCatching {
                            holder.detachSurface()
                            if (holder.released) return
                            val s = Surface(surface)
                            holder.boundSurface = s
                            val p = holder.player
                            p.reset()
                            open(p)
                            p.setSurface(s)
                            p.isLooping = true
                            p.setVolume(0f, 0f)
                            p.setVideoScalingMode(MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING)
                            p.setOnPreparedListener { mp ->
                                if (holder.released || holder.boundSurface == null) return@setOnPreparedListener
                                holder.prepared = true
                                if (!holder.paused) {
                                    runCatching { mp.start() }
                                }
                            }
                            p.setOnInfoListener { _, what, _ ->
                                if (!holder.released && what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                                    ready = true
                                }
                                false
                            }
                            p.setOnErrorListener { _, _, _ ->
                                holder.prepared = false
                                true
                            }
                            p.prepareAsync()
                        }
                    }

                    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit
                    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
                    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                        holder.detachSurface()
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
