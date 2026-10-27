package app.wishlist.android.di

import app.wishlist.android.BuildConfig
import app.wishlist.shared.core.ApiId
import app.wishlist.shared.di.Backend
import app.wishlist.shared.di.ClientBuildMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the debug app passes to the shared runtime. */
class AppRuntimeConfigDebugTest {
    @Test fun debug_variant_passes_debug_mode_with_c2_fake_apis_and_the_rest_unavailable() {
        assertTrue(BuildConfig.DEBUG)
        val bindings = AppRuntimeConfig.bindings(BuildConfig.DEBUG)
        assertEquals(ClientBuildMode.DEBUG, bindings.buildMode)
        assertEquals(ApiId.entries.toSet(), bindings.backends.keys)
        ApiId.entries.forEach { api ->
            val faked = setOf(ApiId.ITEM_01, ApiId.ITEM_03, ApiId.ITEM_02, ApiId.CAT_01, ApiId.CAT_02, ApiId.CAT_03, ApiId.CAT_04, ApiId.PUR_01, ApiId.PUR_02, ApiId.PUR_03, ApiId.PUR_04, ApiId.HOME_01, ApiId.HOME_02,
                ApiId.ITEM_04, ApiId.ITEM_05, ApiId.ITEM_06, ApiId.ITEM_07, ApiId.ITEM_08, ApiId.MEDIA_01, ApiId.MEDIA_02)
            val expected = if (api in faked) Backend.FAKE else Backend.UNAVAILABLE
            assertEquals(api.wireId, expected, bindings.backendOf(api))
        }
        assertNull(AppRuntimeConfig.remote)
    }
}
