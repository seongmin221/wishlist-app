package app.wishlist.android.di

import android.content.Intent
import app.wishlist.shared.di.SharedRuntime
import kotlinx.coroutines.CoroutineScope

/** Debug variant: start the demo session once the runtime is assembled. */
internal object VariantStartup {
    fun onRuntimeAssembled(runtime: SharedRuntime) {
        DebugSessionBootstrap.start(runtime)
        appContext?.let { DebugBroadcasts.register(it, runtime) }
    }

    private var appContext: android.content.Context? = null

    /** C5: the fixture's placeholder photo host answers locally ([DebugSeedImages]); C8 also the Fake media host. */
    fun onApplicationCreated(context: android.content.Context) {
        appContext = context.applicationContext
        DebugSeedImages.install(context)
    }

    /** Debug demo hooks from MainActivity's launch intent (see [DebugLaunchHooks]). */
    fun onMainLaunch(runtime: SharedRuntime, intent: Intent, scope: CoroutineScope) =
        DebugLaunchHooks.apply(runtime, intent, scope)

    /** C8 device checks: the debug broadcast `openItem` pushes an item detail on the app's navigator. */
    fun onNavigator(navigator: app.wishlist.android.navigation.WLNavigator) {
        DebugBroadcasts.navigator = navigator
    }
}
