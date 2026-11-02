package io.github.beeaann.dockos.profile

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Drawable
import android.net.Uri
import android.util.Log
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import com.google.android.gms.common.images.ImageManager
import com.google.android.gms.games.FriendsResolutionRequiredException
import com.google.android.gms.games.PlayGames
import com.google.android.gms.games.PlayGamesSdk
import com.google.android.gms.games.Player
import io.github.beeaann.dockos.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.tasks.await
import kotlin.coroutines.resume

data class GamerProfile(
    val playerId: String,
    val name: String,
    val title: String?,
    val level: Int?,
    val avatar: Uri?,
)

sealed interface ProfileState {
    /** No Play Games Services project ID was compiled in. See docs/PLAY_GAMES_SETUP.md. */
    data object NotConfigured : ProfileState
    data object Loading : ProfileState
    data object SignedOut : ProfileState
    data class SignedIn(val player: GamerProfile) : ProfileState
    data class Error(val message: String) : ProfileState
}

sealed interface FriendsResult {
    data class Loaded(val friends: List<GamerProfile>) : FriendsResult
    /** The user must consent to sharing their friends list; launch this with startIntentSenderForResult. */
    data class NeedsConsent(val exception: FriendsResolutionRequiredException) : FriendsResult
    data class Failed(val message: String) : FriendsResult
}

/**
 * The signed-in Google Play Games player shown at the top left of the dashboard.
 *
 * Play Games Services only works with a project registered in the Google Play Console, so
 * the integration is compiled in only when `dockos.pgsAppId` is set.
 */
object PlayGamesProfile {
    private const val TAG = "DockOS/PlayGames"

    private val _state = MutableStateFlow<ProfileState>(
        if (BuildConfig.PGS_CONFIGURED) ProfileState.Loading else ProfileState.NotConfigured
    )
    val state: StateFlow<ProfileState> = _state.asStateFlow()

    private var initialized = false
    private val players = mutableMapOf<String, Player>()

    fun init(context: Context) {
        if (!BuildConfig.PGS_CONFIGURED || initialized) return
        PlayGamesSdk.initialize(context)
        initialized = true
    }

    /** Uses Play Games' automatic sign-in; never shows UI. */
    suspend fun refresh(activity: Activity) {
        if (!initialized) return
        try {
            val auth = PlayGames.getGamesSignInClient(activity).isAuthenticated.await()
            if (!auth.isAuthenticated) {
                _state.value = ProfileState.SignedOut
                return
            }
            val player = PlayGames.getPlayersClient(activity).currentPlayer.await()
            _state.value = ProfileState.SignedIn(player.toProfile())
        } catch (t: Throwable) {
            Log.w(TAG, "refresh failed", t)
            _state.value = ProfileState.Error(t.message ?: t.javaClass.simpleName)
        }
    }

    /** Interactive sign-in (shows Google's account UI). */
    suspend fun signIn(activity: Activity) {
        if (!initialized) return
        runCatching { PlayGames.getGamesSignInClient(activity).signIn().await() }
            .onFailure { Log.w(TAG, "signIn failed", it) }
        refresh(activity)
    }

    suspend fun loadFriends(activity: Activity, forceReload: Boolean = false): FriendsResult {
        if (!initialized) return FriendsResult.Failed("Play Games is not configured")
        return try {
            val data = PlayGames.getPlayersClient(activity).loadFriends(200, forceReload).await()
            val buffer = data.get() ?: return FriendsResult.Loaded(emptyList())
            try {
                FriendsResult.Loaded(buffer.map { it.freeze().also { p -> players[p.playerId] = p }.toProfile() })
            } finally {
                buffer.release()
            }
        } catch (e: FriendsResolutionRequiredException) {
            FriendsResult.NeedsConsent(e)
        } catch (t: Throwable) {
            Log.w(TAG, "loadFriends failed", t)
            FriendsResult.Failed(t.message ?: t.javaClass.simpleName)
        }
    }

    /** Play Games' own profile page for a friend (compare profiles, send invites). */
    suspend fun profileIntent(activity: Activity, playerId: String): Intent? {
        val player = players[playerId] ?: return null
        return runCatching { PlayGames.getPlayersClient(activity).getCompareProfileIntent(player).await() }.getOrNull()
    }

    /** Loads a Play Games image URI (avatars are served through ImageManager, not plain URLs). */
    suspend fun loadImage(context: Context, uri: Uri, sizePx: Int): ImageBitmap? =
        suspendCancellableCoroutine { cont ->
            ImageManager.create(context).loadImage({ _, drawable: Drawable?, _ ->
                if (cont.isActive) {
                    cont.resume(drawable?.let { runCatching { it.toBitmap(sizePx, sizePx).asImageBitmap() }.getOrNull() })
                }
            }, uri)
        }

    private fun Player.toProfile() = GamerProfile(
        playerId = playerId,
        name = displayName,
        title = title?.takeIf { it.isNotBlank() },
        level = levelInfo?.currentLevel?.levelNumber,
        avatar = hiResImageUri ?: iconImageUri,
    )
}
