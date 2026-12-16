package mby.selfpush.ui

import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.IntOffset
import androidx.navigation3.scene.Scene
import androidx.navigation3.ui.LocalNavAnimatedContentScope

/** The scope shared elements move in; null where there is none, such as in previews. */
val LocalSharedTransitionScope = compositionLocalOf<SharedTransitionScope?> { null }

/** The shared-element key of a push, so its card in the inbox can grow into its own screen. */
fun pushContainerKey(id: String): Any = "push-container-$id"

/**
 * Marks this as one end of a container transform: the same [key] on the
 * other screen grows out of or shrinks back into it when one screen opens
 * the other. Does nothing outside a navigation transition.
 */
@Composable
fun Modifier.sharedContainer(key: Any, shape: Shape): Modifier {
    val shared = LocalSharedTransitionScope.current ?: return this
    val visibility = LocalNavAnimatedContentScope.current
    return with(shared) {
        this@sharedContainer.sharedBounds(
            sharedContentState = rememberSharedContentState(key),
            animatedVisibilityScope = visibility,
            enter = fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()),
            exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()),
            resizeMode = SharedTransitionScope.ResizeMode.RemeasureToBounds,
            clipInOverlayDuringTransition = OverlayClip(shape),
        )
    }
}

/**
 * The transitions between screens, following Material motion:
 * a shared-axis slide deeper into a tab and back out of it, a fade-through
 * between tabs, and a plain fade under a container transform (the opened
 * screen grows out of the card that was tapped).
 */
class ScreenTransitions<T : Any>(motion: MotionScheme, private val tabOf: (Scene<T>) -> Any?, private val grows: (Scene<T>) -> Boolean) {
    private val slide: FiniteAnimationSpec<IntOffset> = motion.defaultSpatialSpec()
    private val fadeInSpec: FiniteAnimationSpec<Float> = motion.defaultEffectsSpec()
    private val fadeOutSpec: FiniteAnimationSpec<Float> = motion.fastEffectsSpec()
    private val scaleSpec: FiniteAnimationSpec<Float> = motion.defaultSpatialSpec()

    /** A small offset reads as direction without the whole screen sweeping across. */
    private fun offset(width: Int) = width / 10

    private fun AnimatedContentTransitionScope<Scene<T>>.betweenTabs() =
        tabOf(initialState) != tabOf(targetState)

    private fun fadeThrough(): ContentTransform =
        (fadeIn(fadeInSpec) + scaleIn(scaleSpec, initialScale = 0.96f)) togetherWith fadeOut(fadeOutSpec)

    val forward: AnimatedContentTransitionScope<Scene<T>>.() -> ContentTransform = {
        when {
            betweenTabs() -> fadeThrough()
            grows(targetState) -> fadeIn(fadeInSpec) togetherWith ExitTransition.KeepUntilTransitionsFinished
            else -> (slideInHorizontally(slide, ::offset) + fadeIn(fadeInSpec)) togetherWith
                (slideOutHorizontally(slide) { -offset(it) } + fadeOut(fadeOutSpec))
        }
    }

    val back: AnimatedContentTransitionScope<Scene<T>>.() -> ContentTransform = {
        when {
            betweenTabs() -> fadeThrough()
            grows(initialState) -> EnterTransition.None togetherWith fadeOut(fadeOutSpec)
            else -> (slideInHorizontally(slide) { -offset(it) } + fadeIn(fadeInSpec)) togetherWith
                (slideOutHorizontally(slide, ::offset) + fadeOut(fadeOutSpec))
        }
    }

    /** Predictive back follows the finger with the same motion as back. */
    val predictiveBack: AnimatedContentTransitionScope<Scene<T>>.(Int) -> ContentTransform = { back() }
}

/** How a list row arrives, moves and leaves: it fades in and out, and slides when rows around it change. */
@Composable
fun LazyItemScope.listItemMotion(): Modifier {
    val motion = MaterialTheme.motionScheme
    return Modifier.animateItem(
        fadeInSpec = motion.defaultEffectsSpec(),
        placementSpec = motion.defaultSpatialSpec(),
        fadeOutSpec = motion.fastEffectsSpec(),
    )
}
