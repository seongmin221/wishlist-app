package app.wishlist.android.di

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import androidx.core.content.ContextCompat
import app.wishlist.android.feature.edit.EditPhotoDebug
import app.wishlist.shared.core.ApiId
import app.wishlist.shared.core.ClientResult
import app.wishlist.shared.core.ErrorKind
import app.wishlist.shared.di.SharedRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * DEBUG only (C8 device checks): Fake hooks that must fire while a screen is open, which the cold-start
 * launch extras ([DebugLaunchHooks]) cannot do. Release has no such receiver.
 *
 * ```
 * adb shell am broadcast -a app.wishlist.android.DEBUG --es op editItem --es category C026 --es match WH-1000XM6 --es name '다른 기기 이름'
 * adb shell am broadcast -a app.wishlist.android.DEBUG --es op failItem --es api ITEM_04 --es kind SERVER [--es code X]
 * adb shell am broadcast -a app.wishlist.android.DEBUG --es op failItem --es api MEDIA_01 --es kind SERVER
 * adb shell am broadcast -a app.wishlist.android.DEBUG --es op reanalyzable --es group INFORMATION_COMPLETION --ei index 0
 * adb shell am broadcast -a app.wishlist.android.DEBUG --es op holdPhoto --el ms 8000
 * adb shell am broadcast -a app.wishlist.android.DEBUG --es op delayReview --el ms 15000
 * adb shell am broadcast -a app.wishlist.android.DEBUG --es op openItem --es group INFORMATION_COMPLETION --ei index 0
 * ```
 * - `editItem`: the first item of category `category` whose name contains `match` is renamed as another
 *   device would (version + 1), so the open edit's save meets WISHLIST_ITEM_VERSION_CONFLICT.
 * - `failItem`: the next Fake ITEM-04~08 or MEDIA-01/02 call fails with that kind/code (`DebugControls.failNextItemMutation`).
 * - `holdPhoto`: the next picked photo waits `ms` before it is handed over (the uploading state).
 * - `delayReview`: the next Fake ITEM-08 decision waits `ms` (`DebugControls.delayNextReviewDecision`): the flow's
 *   "saving the last decisions" state after the last throw.
 * - `reanalyzable`: the `index`-th item of HOME-02 `group` becomes FAILED_RETRYABLE (`DebugControls.makeReanalyzable`),
 *   so the fill view offers `다시 분석`.
 * - `openItem`: pushes the detail of the `index`-th item of HOME-02 `group` (the 정보 보완 items have no other
 *   detail entry before the C8 flow screens).
 */
internal object DebugBroadcasts {
    const val ACTION = "app.wishlist.android.DEBUG"
    private const val TAG = "WishlistDebug"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** The app's navigator ([VariantStartup.onNavigator]); main thread only. */
    var navigator: app.wishlist.android.navigation.WLNavigator? = null

    fun register(context: Context, runtime: SharedRuntime) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = handle(runtime, intent)
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(ACTION), ContextCompat.RECEIVER_EXPORTED)
    }

    private fun handle(runtime: SharedRuntime, intent: Intent) {
        val controls = runtime.debugControls() ?: return
        when (intent.getStringExtra("op")) {
            "editItem" -> {
                val category = intent.getStringExtra("category") ?: return
                val match = intent.getStringExtra("match") ?: return
                val name = intent.getStringExtra("name") ?: "다른 기기 이름"
                scope.launch {
                    val page = runtime.itemListRepository().byCategory(category, limit = 100)
                    val item = (page as? ClientResult.Success)?.value?.items?.firstOrNull { it.product.name?.contains(match) == true }
                    if (item == null) {
                        Log.w(TAG, "editItem: no item matching $match in $category ($page)")
                        return@launch
                    }
                    Log.i(TAG, "editItem ${item.id}: ${controls.editItemElsewhere(item.id, name)}")
                }
            }
            "openItem" -> {
                val group = app.wishlist.shared.model.HomeActionGroup.valueOf(intent.getStringExtra("group") ?: "INFORMATION_COMPLETION")
                val index = intent.getIntExtra("index", 0)
                scope.launch {
                    val page = runtime.homeRepository().group(group)
                    val item = (page as? ClientResult.Success)?.value?.items?.getOrNull(index)
                    if (item == null) {
                        Log.w(TAG, "openItem: no item $index in $group ($page)")
                        return@launch
                    }
                    Log.i(TAG, "openItem ${item.id}: ${navigator?.push(app.wishlist.android.ui.ItemDetailRoute(item.id), "debug/item/${item.id}")}")
                }
            }
            "failItem" -> {
                val api = ApiId.valueOf(intent.getStringExtra("api") ?: "ITEM_04")
                val kind = ErrorKind.valueOf(intent.getStringExtra("kind") ?: "SERVER")
                controls.failNextItemMutation(api, kind, intent.getStringExtra("code"))
                Log.i(TAG, "next $api fails with $kind")
            }
            "reanalyzable" -> {
                val group = app.wishlist.shared.model.HomeActionGroup.valueOf(intent.getStringExtra("group") ?: "INFORMATION_COMPLETION")
                val index = intent.getIntExtra("index", 0)
                scope.launch {
                    val item = (runtime.homeRepository().group(group) as? ClientResult.Success)?.value?.items?.getOrNull(index)
                    if (item == null) {
                        Log.w(TAG, "reanalyzable: no item $index in $group")
                        return@launch
                    }
                    Log.i(TAG, "reanalyzable ${item.id}: ${controls.makeReanalyzable(item.id)}")
                }
            }
            "delayReview" -> {
                val ms = intent.getLongExtra("ms", 15_000)
                controls.delayNextReviewDecision(ms)
                Log.i(TAG, "next ITEM-08 waits ${ms}ms")
            }
            "holdPhoto" -> {
                EditPhotoDebug.holdNextMs = intent.getLongExtra("ms", 8_000)
                Log.i(TAG, "next picked photo waits ${EditPhotoDebug.holdNextMs}ms")
            }
        }
    }
}
