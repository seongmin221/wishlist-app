@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package app.wishlist.shared.di

import app.wishlist.shared.core.ApiId
import app.wishlist.shared.core.AuthProvider
import app.wishlist.shared.core.AuthSession
import app.wishlist.shared.core.ClientError
import app.wishlist.shared.core.ClientResult
import app.wishlist.shared.core.Clock
import app.wishlist.shared.core.ErrorKind
import app.wishlist.shared.core.IdGenerator
import app.wishlist.shared.core.RuntimeDispatchers
import app.wishlist.shared.core.MutableAuthSession
import app.wishlist.shared.data.fake.FakeItemRepository
import app.wishlist.shared.data.fake.FakeStore
import app.wishlist.shared.data.fake.error
import app.wishlist.shared.data.fake.successValue
import app.wishlist.shared.data.local.CachedGetItemRepository
import app.wishlist.shared.data.local.item
import app.wishlist.shared.data.local.itemId
import app.wishlist.shared.data.remote.BASE_ITEM_JSON
import app.wishlist.shared.data.remote.FakeTokenSource
import app.wishlist.shared.data.remote.RemoteItemRepository
import app.wishlist.shared.data.remote.TEST_BASE_URL
import app.wishlist.shared.presentation.ItemDetailState
import app.wishlist.shared.presentation.LocalDetailOutcome
import app.wishlist.shared.presentation.RowStatus
import app.wishlist.shared.data.fake.DebugAnalysisDriver
import app.wishlist.shared.model.AnalysisStatus
import app.wishlist.shared.model.HomeActionGroup
import app.wishlist.shared.submission.ShareCardKind
import kotlin.time.Duration.Companion.seconds
import app.wishlist.shared.di.ClientBuildMode.DEBUG
import app.wishlist.shared.di.ClientBuildMode.RELEASE
import app.wishlist.shared.repository.CreateItemCommand
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class SharedModulesTest {
    private val savedAccount = mapOf("auth.account" to "GOOGLE|fake-google-0001|user@example.com")
    private val remoteItemId = "00000000-0000-4000-8000-000000000101"
    private val boardOrder = listOf(
        "소니 WH-1000XM6", "보스 QuietComfort Ultra", "젠하이저 MOMENTUM 4", "애플 AirPods Max",
        "마샬 MAJOR V", "뱅앤올룹슨 Beoplay H95", "소니 ULT WEAR", "오디오테크니카 ATH-M50x",
    )

    @Test fun purposeApisHaveExplicitImplementedBackends() {
        val purposes = setOf(ApiId.PUR_01, ApiId.PUR_02, ApiId.PUR_03, ApiId.PUR_04)
        assertTrue(FAKE_IMPLEMENTED_APIS.containsAll(purposes))
        assertTrue(REMOTE_IMPLEMENTED_APIS.containsAll(purposes))
    }

    @Test fun homeApisHaveExplicitImplementedBackends() {
        val home = setOf(ApiId.HOME_01, ApiId.HOME_02)
        assertTrue(FAKE_IMPLEMENTED_APIS.containsAll(home))
        assertTrue(REMOTE_IMPLEMENTED_APIS.containsAll(home))
        // RELEASE never binds the Fake home; DEBUG may.
        home.forEach { api ->
            assertFailsWith<IllegalArgumentException> { createRuntime(RepositoryBindings(RELEASE, allBackends(Backend.UNAVAILABLE) + (api to Backend.FAKE))) }
        }
        val debug = createRuntime(debugBindings(ApiId.HOME_01 to Backend.FAKE, ApiId.HOME_02 to Backend.FAKE))
        assertEquals(listOf(Backend.FAKE, Backend.FAKE), home.map { debug.resolvedBackend(it) })
        debug.close()
        val mixed = createRuntime(debugBindings(ApiId.HOME_01 to Backend.REMOTE), RemoteConfig(TEST_BASE_URL, FakeTokenSource()))
        assertEquals(listOf(Backend.REMOTE, Backend.UNAVAILABLE), home.map { mixed.resolvedBackend(it) })
        mixed.close()
    }

    private val mutationApis = listOf(ApiId.ITEM_04, ApiId.ITEM_05, ApiId.ITEM_06, ApiId.ITEM_07, ApiId.ITEM_08)

    @Test fun itemMutationApisHaveExplicitImplementedBackendsRoutedOneByOne() {
        assertTrue(FAKE_IMPLEMENTED_APIS.containsAll(mutationApis))
        assertTrue(REMOTE_IMPLEMENTED_APIS.containsAll(mutationApis))
        mutationApis.forEach { api ->
            assertFailsWith<IllegalArgumentException> { createRuntime(RepositoryBindings(RELEASE, allBackends(Backend.UNAVAILABLE) + (api to Backend.FAKE))) }
        }
        val debug = createRuntime(debugBindings(*mutationApis.map { it to Backend.FAKE }.toTypedArray()))
        assertEquals(mutationApis.map { Backend.FAKE }, mutationApis.map { debug.resolvedBackend(it) })
        val facade = assertIs<GatedItemMutationRepository>(debug.itemMutationRepository())
        val cached = assertIs<app.wishlist.shared.data.local.CachedItemMutationRepository>(facade.delegate)
        assertIs<RoutedItemMutationRepository>(cached.delegate)
        debug.close()
        val mixed = createRuntime(debugBindings(ApiId.ITEM_04 to Backend.REMOTE, ApiId.ITEM_06 to Backend.FAKE), RemoteConfig(TEST_BASE_URL, FakeTokenSource()))
        assertEquals(listOf(Backend.REMOTE, Backend.UNAVAILABLE, Backend.FAKE, Backend.UNAVAILABLE, Backend.UNAVAILABLE),
            mutationApis.map { mixed.resolvedBackend(it) })
        mixed.close()
    }

    private val mediaApis = listOf(ApiId.MEDIA_01, ApiId.MEDIA_02)

    @Test fun mediaApisAreRoutedOneByOneAndTheUploaderFollowsTheBindings() = runTest {
        assertTrue(FAKE_IMPLEMENTED_APIS.containsAll(mediaApis))
        assertTrue(REMOTE_IMPLEMENTED_APIS.containsAll(mediaApis))
        mediaApis.forEach { api ->
            assertFailsWith<IllegalArgumentException> { createRuntime(RepositoryBindings(RELEASE, allBackends(Backend.UNAVAILABLE) + (api to Backend.FAKE))) }
        }
        val debug = createRuntime(debugBindings(*mediaApis.map { it to Backend.FAKE }.toTypedArray()), dispatcher = StandardTestDispatcher(testScheduler))
        assertEquals(listOf(Backend.FAKE, Backend.FAKE), mediaApis.map { debug.resolvedBackend(it) })
        assertIs<GatedMediaRepository>(debug.gatedMedia())
        val photo = app.wishlist.shared.domain.JpegPhoto.prepare(app.wishlist.shared.domain.JpegFixtures.jpeg()).successValue()
        // Gated before ready.
        assertEquals(RUNTIME_NOT_READY, debug.photoUploader().upload(photo, debug.session.state.value).error().code)
        debug.startDebugSession(); advanceUntilIdle()
        debug.auth().signIn(AuthProvider.GOOGLE).successValue(); advanceUntilIdle()
        assertEquals(app.wishlist.shared.model.MediaStatus.READY,
            debug.photoUploader().upload(photo, debug.session.state.value).successValue().status)
        debug.close()
        assertEquals(RUNTIME_NOT_READY, debug.photoUploader().upload(photo, debug.session.state.value).error().code)

        val mixed = createRuntime(debugBindings(ApiId.MEDIA_01 to Backend.REMOTE), RemoteConfig(TEST_BASE_URL, FakeTokenSource()))
        assertEquals(listOf(Backend.REMOTE, Backend.UNAVAILABLE), mediaApis.map { mixed.resolvedBackend(it) })
        mixed.close()
        val release = createRuntime(releaseBindings())
        assertEquals(API_UNAVAILABLE, release.photoUploader().upload(photo, release.session.state.value).error().code)
        release.close()
    }

    @Test fun runtime_item_mutations_update_cache_publish_changes_and_gate() = runTest {
        val runtime = createRuntime(debugBindings(*mutationApis.map { it to Backend.FAKE }.toTypedArray()),
            dispatcher = StandardTestDispatcher(testScheduler))
        val mutations = runtime.itemMutationRepository()
        val anyId = remoteItemId
        suspend fun expectClosed() {
            assertEquals(RUNTIME_NOT_READY, mutations.edit(anyId, 1, app.wishlist.shared.model.ItemEdit(brand = app.wishlist.shared.model.Change.Clear)).error().code)
            assertEquals(RUNTIME_NOT_READY, mutations.delete(anyId).error().code)
            assertEquals(RUNTIME_NOT_READY, mutations.reanalyze(anyId, anyId).error().code)
            assertEquals(RUNTIME_NOT_READY, mutations.completeManually(anyId, 1, app.wishlist.shared.model.ManualCompletion("a", "C026")).error().code)
            assertEquals(RUNTIME_NOT_READY, mutations.decideReview(anyId, 1,
                app.wishlist.shared.model.ReviewCommand(app.wishlist.shared.model.ReviewDecision.CONFIRM)).error().code)
        }
        expectClosed()
        runtime.startDebugSession(); advanceUntilIdle()
        runtime.auth().signIn(AuthProvider.GOOGLE).successValue(); advanceUntilIdle()
        val events = mutableListOf<app.wishlist.shared.core.ItemChange>()
        backgroundScope.launch(kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)) { runtime.itemChanges().events.collect { events += it } }
        val snapshot = runtime.session.state.value
        val seeded = runtime.catalogRepository().items(null, null).successValue().first()
        val edited = mutations.edit(seeded.id, seeded.version, app.wishlist.shared.model.ItemEdit(name = app.wishlist.shared.model.Change.Set("새 이름")))
            .successValue()
        assertEquals(seeded.version + 1, edited.version)
        assertEquals("새 이름", runtime.localStore().cachedItem(snapshot, seeded.id).successValue()?.product?.name)
        mutations.delete(seeded.id).successValue()
        assertNull(runtime.localStore().cachedItem(snapshot, seeded.id).successValue())
        assertEquals(listOf(app.wishlist.shared.core.ItemChange.Updated(snapshot, edited), app.wishlist.shared.core.ItemChange.Deleted(snapshot, seeded.id)), events)
        runtime.close(); expectClosed()
    }

    @Test fun release_item_mutations_are_unavailable() = runTest {
        val runtime = createRuntime(RepositoryBindings(RELEASE, allBackends(Backend.UNAVAILABLE)))
        (runtime.session as MutableAuthSession).changeAccount("release-user")
        assertEquals(API_UNAVAILABLE, runtime.itemMutationRepository().delete(remoteItemId).error().code)
        assertEquals(API_UNAVAILABLE, runtime.purposeRepository().options().error().code)
        runtime.close()
    }

    @Test fun runtime_home_repository_reads_the_seeded_fake_and_gates_before_start_and_after_close() = runTest {
        val runtime = createRuntime(debugBindings(ApiId.HOME_01 to Backend.FAKE, ApiId.HOME_02 to Backend.FAKE, ApiId.PUR_01 to Backend.FAKE),
            dispatcher = StandardTestDispatcher(testScheduler))
        val home = runtime.homeRepository()
        assertEquals(RUNTIME_NOT_READY, home.summary().error().code)
        runtime.startDebugSession(); advanceUntilIdle()
        runtime.auth().signIn(AuthProvider.GOOGLE).successValue(); advanceUntilIdle()
        val summary = home.summary().successValue()
        // The FHome board: analysis 1, information 3, review 3, and the three most recent purposes.
        assertEquals(listOf(1, 3, 3), summary.groups.map { it.count })
        assertEquals(listOf("마샬 MAJOR V", "호카 스피드고트 6", "발뮤다 더 토스터"), summary.groups.last().previews.map { it.item.product.name })
        assertEquals(listOf(null, "오크 원목 사이드 테이블", "FiiO BTR7"), summary.groups[1].previews.map { it.item.product.name })
        assertEquals(listOf("출퇴근 헤드폰", "가을 트레일 러닝", "홈오피스 의자"), summary.recentPurposes.map { it.name })
        val review = home.group(HomeActionGroup.CLASSIFICATION_REVIEW).successValue()
        assertEquals(summary.groups.last().previews.map { it.item.id }, review.items.map { it.id })
        runtime.close()
        assertEquals(RUNTIME_NOT_READY, home.group(HomeActionGroup.CLASSIFICATION_REVIEW).error().code)
    }

    /** Ruling ⚠️1: a throw just before the flow screen closes still saves, and home hears about it. */
    @Test fun runtime_home_flow_decision_outlives_the_closed_screen() = runTest {
        val runtime = createRuntime(debugBindings(ApiId.HOME_01 to Backend.FAKE, ApiId.HOME_02 to Backend.FAKE, ApiId.PUR_01 to Backend.FAKE,
            ApiId.ITEM_03 to Backend.FAKE, ApiId.ITEM_08 to Backend.FAKE), dispatcher = StandardTestDispatcher(testScheduler))
        runtime.startDebugSession(); advanceUntilIdle()
        runtime.auth().signIn(AuthProvider.GOOGLE).successValue(); advanceUntilIdle()
        val events = mutableListOf<app.wishlist.shared.core.ItemChange>()
        backgroundScope.launch(kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)) { runtime.itemChanges().events.collect { events += it } }
        val flow = runtime.homeFlowPresenter()
        flow.start(HomeActionGroup.CLASSIFICATION_REVIEW, null); advanceUntilIdle()
        val thrown = assertNotNull(flow.state.value.current).item
        assertNotNull(runtime.debugControls()).delayNextReviewDecision(1_000)
        flow.confirm(); runCurrent() // ITEM-08 is on its way (held by the Fake)
        flow.close()
        advanceUntilIdle()
        val updated = events.filterIsInstance<app.wishlist.shared.core.ItemChange.Updated>().single()
        assertEquals(thrown.id, updated.item.id)
        assertEquals(app.wishlist.shared.model.ReviewStatus.CONFIRMED, updated.item.reviewStatus)
        assertEquals(false, thrown.id in runtime.homeRepository().group(HomeActionGroup.CLASSIFICATION_REVIEW).successValue().items.map { it.id })
        runtime.close()
    }

    @Test fun runtime_home_flow_presenter_reads_the_seeded_review_group() = runTest {
        val runtime = createRuntime(debugBindings(ApiId.HOME_01 to Backend.FAKE, ApiId.HOME_02 to Backend.FAKE, ApiId.PUR_01 to Backend.FAKE),
            dispatcher = StandardTestDispatcher(testScheduler))
        runtime.startDebugSession(); advanceUntilIdle()
        runtime.auth().signIn(AuthProvider.GOOGLE).successValue(); advanceUntilIdle()
        val flow = runtime.homeFlowPresenter()
        flow.start(HomeActionGroup.CLASSIFICATION_REVIEW, null); advanceUntilIdle()
        val state = flow.state.value
        assertEquals("마샬 MAJOR V", state.current?.item?.product?.name)
        assertEquals(listOf("호카 스피드고트 6", "발뮤다 더 토스터"), state.upcoming.map { it.item.product.name })
        assertEquals(1 to 3, state.position to state.total)
        flow.close()
        runtime.close()
    }

    // --- Explicit bindings -------------------------------------------------------------------

    @Test fun bindings_must_list_all_37_apis() {
        assertEquals(37, ApiId.entries.size)
        assertFailsWith<IllegalArgumentException> {
            createRuntime(RepositoryBindings(RELEASE, allBackends(Backend.UNAVAILABLE) - ApiId.ITEM_02))
        }
        assertFailsWith<IllegalArgumentException> {
            createRuntime(RepositoryBindings(DEBUG, debugBindings().backends - ApiId.MEDIA_02))
        }
    }

    @Test fun release_rejects_any_fake_binding() {
        val bindings = ApiId.entries.associateWith { Backend.UNAVAILABLE } +
            (ApiId.ITEM_03 to Backend.FAKE)
        assertFailsWith<IllegalArgumentException> {
            createRuntime(RepositoryBindings(RELEASE, bindings))
        }
    }

    @Test fun release_all_unavailable_is_valid() {
        val bindings = ApiId.entries.associateWith { Backend.UNAVAILABLE }
        val runtime = createRuntime(RepositoryBindings(RELEASE, bindings))
        assertEquals(Backend.UNAVAILABLE, runtime.resolvedBackend(ApiId.ITEM_03))
        runtime.close()
    }

    @Test fun unimplemented_api_cannot_be_bound_to_remote_or_fake() {
        val remote = RemoteConfig(TEST_BASE_URL, FakeTokenSource())
        assertFailsWith<IllegalArgumentException> { createRuntime(debugBindings(ApiId.DUP_01 to Backend.REMOTE), remote) }
        assertFailsWith<IllegalArgumentException> { createRuntime(debugBindings(ApiId.CAT_05 to Backend.FAKE)) }
        // The seed catalog does not make PUR-01 a Fake wire API (C6).
        assertFailsWith<IllegalArgumentException> { createRuntime(debugBindings(ApiId.PUR_05 to Backend.FAKE)) }
    }

    @Test fun remote_config_is_required_if_and_only_if_some_api_is_remote() {
        assertFailsWith<IllegalArgumentException> { createRuntime(debugBindings(ApiId.ITEM_03 to Backend.REMOTE)) }
        assertFailsWith<IllegalArgumentException> {
            createRuntime(debugBindings(), RemoteConfig(TEST_BASE_URL, FakeTokenSource()))
        }
        val release = RepositoryBindings(RELEASE, allBackends(Backend.UNAVAILABLE) + (ApiId.ITEM_01 to Backend.REMOTE))
        val runtime = createRuntime(release, RemoteConfig(TEST_BASE_URL, FakeTokenSource()))
        assertEquals(Backend.REMOTE, runtime.resolvedBackend(ApiId.ITEM_01))
        assertEquals(Backend.UNAVAILABLE, runtime.resolvedBackend(ApiId.ITEM_03))
        runtime.close()
    }

    @Test fun each_api_resolves_its_own_backend() {
        val mixed = createRuntime(
            debugBindings(ApiId.ITEM_01 to Backend.UNAVAILABLE, ApiId.ITEM_03 to Backend.REMOTE),
            RemoteConfig(TEST_BASE_URL, FakeTokenSource()),
        )
        assertEquals(Backend.UNAVAILABLE, mixed.resolvedBackend(ApiId.ITEM_01))
        assertEquals(Backend.REMOTE, mixed.resolvedBackend(ApiId.ITEM_03))
        assertEquals(Backend.UNAVAILABLE, mixed.resolvedBackend(ApiId.ITEM_02))
        mixed.close()

        val debug = createRuntime(debugBindings())
        assertEquals(Backend.FAKE, debug.resolvedBackend(ApiId.ITEM_01))
        assertEquals(Backend.FAKE, debug.resolvedBackend(ApiId.ITEM_03))
        ApiId.entries.filter { it != ApiId.ITEM_01 && it != ApiId.ITEM_03 }
            .forEach { assertEquals(Backend.UNAVAILABLE, debug.resolvedBackend(it), it.wireId) }
        debug.close()

        // C5: CAT-01~04 and ITEM-02 each follow their own binding.
        val categories = createRuntime(
            debugBindings(ApiId.CAT_01 to Backend.FAKE, ApiId.CAT_02 to Backend.REMOTE, ApiId.CAT_03 to Backend.FAKE, ApiId.ITEM_02 to Backend.REMOTE),
            RemoteConfig(TEST_BASE_URL, FakeTokenSource()),
        )
        assertEquals(listOf(Backend.FAKE, Backend.REMOTE, Backend.FAKE, Backend.UNAVAILABLE, Backend.REMOTE),
            listOf(ApiId.CAT_01, ApiId.CAT_02, ApiId.CAT_03, ApiId.CAT_04, ApiId.ITEM_02).map { categories.resolvedBackend(it) })
        categories.close()
    }

    // --- RELEASE graph --------------------------------------------------------------------------

    @Test fun release_graph_has_no_fake_and_is_ready_but_every_request_is_unavailable() = runTest {
        val runtime = createRuntime(RepositoryBindings(RELEASE, allBackends(Backend.UNAVAILABLE)))
        assertNull(runtime.koin.getOrNull<FakeStore>())
        assertTrue(runtime.ready.value)
        assertFailsWith<IllegalStateException> { runtime.startDebugSession() }

        (runtime.session as MutableAuthSession).changeAccount("release-user")
        val get = runtime.getItemRepository().get(remoteItemId).error()
        assertEquals(ErrorKind.UNAVAILABLE, get.kind)
        assertEquals(API_UNAVAILABLE, get.code)
        val create = runtime.createItemRepository().create(CreateItemCommand(itemId, "https://shop.example/p", null))
        assertEquals(API_UNAVAILABLE, create.error().code)
        assertEquals(API_UNAVAILABLE, runtime.catalogRepository().items(null, null).error().code)
        assertEquals(emptyList(), runtime.localStore().pending().successValue())
        runtime.close()
    }

    // --- DEBUG bootstrap ------------------------------------------------------------------------

    @Test fun debug_requests_before_ready_are_unavailable() = runTest {
        val runtime = createRuntime(debugBindings(), dispatcher = StandardTestDispatcher(testScheduler))
        assertFalse(runtime.ready.value)
        assertEquals(RUNTIME_NOT_READY, runtime.getItemRepository().get(remoteItemId).error().code)
        assertEquals(RUNTIME_NOT_READY, runtime.catalogRepository().items(null, null).error().code)
        assertEquals(RUNTIME_NOT_READY, runtime.localStore().pending().error().code)

        runtime.startDebugSession()
        // The bootstrap is queued on the runtime dispatcher; until it runs the runtime is not ready.
        assertFalse(runtime.ready.value)
        assertEquals(ErrorKind.UNAVAILABLE, runtime.createItemRepository()
            .create(CreateItemCommand(itemId, "https://shop.example/p", null)).error().kind)
        advanceUntilIdle()
        assertTrue(runtime.ready.value)
        runtime.close()
    }

    @Test fun debug_bootstrap_starts_signed_out_and_reports_ready() = runTest {
        val runtime = createRuntime(debugBindings(), dispatcher = StandardTestDispatcher(testScheduler))
        val accountWhenReady = mutableListOf<String?>()
        // A foreground collector: advanceUntilIdle does not drive background-only work.
        launch {
            runtime.ready.first { it }
            accountWhenReady += runtime.session.state.value.accountId
        }
        runtime.startDebugSession()
        runtime.startDebugSession() // idempotent
        advanceUntilIdle()

        assertEquals(listOf<String?>(null), accountWhenReady)
        assertNull(runtime.bootstrapFailure.value)
        assertEquals(0L, runtime.session.state.value.generation)
        assertTrue(runtime.auth().restored.value)
        assertNull(runtime.auth().account.value)
        assertEquals(ErrorKind.UNAUTHENTICATED, runtime.catalogRepository().items(null, null).error().kind)

        // Signing in seeds that account's namespace.
        runtime.auth().signIn(AuthProvider.GOOGLE).successValue()
        val items = runtime.catalogRepository().items(null, null).successValue()
        assertEquals(boardOrder, items.take(8).map { it.product.name })
        assertEquals(69, items.size)
        assertEquals(7, runtime.catalogRepository().purposes().successValue().size)
        runtime.close()
    }

    @Test fun debug_bootstrap_restores_the_saved_account_and_seeds_that_namespace_before_ready() = runTest {
        val probe = RuntimeResourcesProbe().apply { appState = mapOf("auth.account" to "APPLE|fake-apple-0001|apple@example.com") }
        val runtime = createRuntime(debugBindings(), probe = probe, dispatcher = StandardTestDispatcher(testScheduler))
        val seenWhenReady = mutableListOf<Pair<String?, Int>>()
        launch {
            runtime.ready.first { it }
            seenWhenReady += runtime.session.state.value.accountId to runtime.catalogRepository().items(null, null).successValue().size
        }
        runtime.startDebugSession()
        advanceUntilIdle()

        assertEquals(listOf<Pair<String?, Int>>("fake-apple-0001" to 69), seenWhenReady)
        assertEquals(AuthProvider.APPLE, runtime.auth().account.value?.provider)
        assertNull(runtime.bootstrapFailure.value)
        runtime.close()
    }

    @Test fun restored_is_published_only_together_with_ready() = runTest {
        val probe = RuntimeResourcesProbe().apply { appState = mapOf("onboarding.login.seen" to "1") }
        val runtime = createRuntime(debugBindings(), probe = probe, dispatcher = StandardTestDispatcher(testScheduler))
        var restoredBeforeReady: Boolean? = null
        runtime.beforeReadyPublished = { restoredBeforeReady = runtime.auth().restored.value }
        runtime.startDebugSession()
        advanceUntilIdle()

        assertEquals(false, restoredBeforeReady)
        // Once restored is observed, the facade serves first-run state and sign-in.
        assertTrue(runtime.auth().restored.value)
        assertTrue(runtime.auth().hasSeenFirstRunLogin())
        runtime.auth().signIn(AuthProvider.GOOGLE).successValue()
        runtime.close()
    }

    @Test fun restored_login_stores_the_first_run_flag_after_ready() = runTest {
        val probe = RuntimeResourcesProbe().apply { appState = savedAccount }
        // Inline dispatch: the presenter observes the restored account the moment the restore publishes
        // it, before ready (as a parallel io thread can).
        val runtime = createRuntime(debugBindings(), probe = probe, dispatcher = RecordingDispatcher())
        // Created before the bootstrap, like the apps' root owner.
        val account = runtime.accountPresenter()
        runtime.startDebugSession()
        runtime.ready.first { it }
        assertEquals("fake-google-0001", account.state.value.account?.accountId)
        assertEquals("1", runtime.localStore().readAppState("onboarding.login.seen").successValue())

        runtime.auth().signOut().successValue()
        account.close()
        val next = runtime.accountPresenter()
        assertTrue(next.state.value.restored)
        assertNull(next.state.value.account)
        assertFalse(next.state.value.showFirstRunLogin)
        next.close()
        runtime.close()
    }

    @Test fun release_auth_is_the_unavailable_facade() {
        val runtime = createRuntime(releaseBindings())
        assertIs<UnavailableAuthFacade>(runtime.auth())
        runtime.close()
    }

    // --- Cached Get facade ----------------------------------------------------------------------

    @Test fun get_facade_wraps_the_selected_delegate_in_one_cache_layer_and_syncs_the_cache() = runTest {
        val runtime = createRuntime(debugBindings())
        runtime.startDebugSession()
        runtime.ready.first { it }
        runtime.auth().signIn(AuthProvider.GOOGLE).successValue()

        val facade = assertIs<GatedGetItemRepository>(runtime.getItemRepository())
        val cached = assertIs<CachedGetItemRepository>(facade.delegate)
        assertIs<FakeItemRepository>(cached.delegate)

        val seeded = runtime.catalogRepository().items(null, null).successValue().first()
        val snapshot = runtime.session.state.value
        assertNull(runtime.localStore().cachedItem(snapshot, seeded.id).successValue())
        // ITEM-03 is a single-item response: the list card plus its deletion impact.
        val single = runtime.getItemRepository().get(seeded.id).successValue()
        assertEquals(seeded, single.copy(deletionImpact = null))
        assertNotNull(single.deletionImpact)
        assertEquals(seeded.version, runtime.localStore().cachedItem(snapshot, seeded.id).successValue()?.version)
        runtime.close()
    }

    @Test fun unavailable_get_returns_unavailable_and_keeps_the_cache() = runTest {
        val runtime = createRuntime(debugBindings(ApiId.ITEM_03 to Backend.UNAVAILABLE))
        runtime.startDebugSession()
        runtime.ready.first { it }
        runtime.auth().signIn(AuthProvider.GOOGLE).successValue()
        val cached = assertIs<CachedGetItemRepository>(assertIs<GatedGetItemRepository>(runtime.getItemRepository()).delegate)
        assertSame(UnavailableItemRepository, cached.delegate)

        val snapshot = runtime.session.state.value
        runtime.localStore().upsertItem(snapshot, item(version = 3)).successValue()
        val error = runtime.getItemRepository().get(itemId).error()
        assertEquals(ErrorKind.UNAVAILABLE, error.kind)
        assertEquals(API_UNAVAILABLE, error.code)
        assertEquals(3, runtime.localStore().cachedItem(snapshot, itemId).successValue()?.version)
        runtime.close()
    }

    @Test fun remote_get_uses_the_runtime_session_token_source_and_cache() = runTest {
        val requests = mutableListOf<HttpRequestData>()
        val probe = RuntimeResourcesProbe {
            MockEngine { request ->
                requests += request
                respond(BASE_ITEM_JSON, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            }
        }
        val tokens = FakeTokenSource().apply { respondToken("debug-token") }
        val runtime = createRuntime(
            debugBindings(ApiId.ITEM_01 to Backend.REMOTE, ApiId.ITEM_03 to Backend.REMOTE),
            RemoteConfig(TEST_BASE_URL, tokens), probe,
        )
        val cached = assertIs<CachedGetItemRepository>(assertIs<GatedGetItemRepository>(runtime.getItemRepository()).delegate)
        assertIs<RemoteItemRepository>(cached.delegate)
        runtime.startDebugSession()
        runtime.ready.first { it }
        runtime.auth().signIn(AuthProvider.GOOGLE).successValue()

        val item = runtime.getItemRepository().get(remoteItemId).successValue()
        assertEquals(2, item.version)
        assertEquals("Bearer debug-token", requests.single().headers[HttpHeaders.Authorization])
        assertEquals("$TEST_BASE_URL/v1/wishlist-items/$remoteItemId", requests.single().url.toString())
        assertEquals(2, runtime.localStore().cachedItem(runtime.session.state.value, remoteItemId).successValue()?.version)
        runtime.close()
    }

    // --- Item detail Presenter from the runtime ---------------------------------------------------

    @Test fun runtime_presenter_reads_the_gated_get_facade_and_follows_the_runtime_session() = runTest {
        val runtime = createRuntime(debugBindings(), dispatcher = StandardTestDispatcher(testScheduler))
        val presenter = runtime.itemDetailPresenter()

        // Before ready, the gated facade answers; the Presenter reports it as an error state.
        presenter.load(remoteItemId)
        advanceUntilIdle()
        assertEquals(RUNTIME_NOT_READY, presenter.state.value.error?.code)

        // Signing in changes the runtime session's account: the Presenter starts over.
        runtime.startDebugSession()
        advanceUntilIdle()
        runtime.auth().signIn(AuthProvider.GOOGLE).successValue()
        advanceUntilIdle()
        assertEquals(ItemDetailState.Initial, presenter.state.value)

        val seeded = runtime.catalogRepository().items(null, null).successValue().first()
        presenter.load(seeded.id)
        advanceUntilIdle()
        assertEquals(ItemDetailState(item = seeded, loading = false, error = null),
            presenter.state.value.let { it.copy(item = it.item?.copy(deletionImpact = null)) })
        // Cache sync stays with the Get facade's decorator.
        val snapshot = runtime.session.state.value
        assertEquals(seeded.version, runtime.localStore().cachedItem(snapshot, seeded.id).successValue()?.version)

        (runtime.session as MutableAuthSession).changeAccount("account-b")
        advanceUntilIdle()
        assertEquals(ItemDetailState.Initial, presenter.state.value)
        // D3: the previous account's item is never requested again; retry and refresh do nothing.
        presenter.retry()
        presenter.refresh()
        advanceUntilIdle()
        assertEquals(ItemDetailState.Initial, presenter.state.value)

        presenter.close()
        runtime.close()
        // A Presenter created after close reads the closed facade.
        val late = runtime.itemDetailPresenter()
        late.load(seeded.id)
        advanceUntilIdle()
        assertEquals(RUNTIME_NOT_READY, late.state.value.error?.code)
        late.close()
    }

    @Test fun runtime_purpose_backends_route_independently_and_gate_before_start_and_after_close() = runTest {
        val runtime = createRuntime(debugBindings(ApiId.PUR_01 to Backend.FAKE, ApiId.PUR_02 to Backend.REMOTE,
            ApiId.PUR_03 to Backend.FAKE), remote = RemoteConfig(TEST_BASE_URL, FakeTokenSource()), dispatcher = StandardTestDispatcher(testScheduler))
        assertEquals(listOf(Backend.FAKE, Backend.REMOTE, Backend.FAKE, Backend.UNAVAILABLE),
            listOf(ApiId.PUR_01, ApiId.PUR_02, ApiId.PUR_03, ApiId.PUR_04).map { runtime.resolvedBackend(it) })
        val purpose = runtime.purposeRepository()
        val command = app.wishlist.shared.model.PurposeCommand("목적", null, "coral", "heart")
        suspend fun expectClosed() {
            assertEquals(RUNTIME_NOT_READY, purpose.summary().error().code)
            assertEquals(RUNTIME_NOT_READY, purpose.detail(remoteItemId).error().code)
            assertEquals(RUNTIME_NOT_READY, purpose.create(command, remoteItemId).error().code)
            assertEquals(RUNTIME_NOT_READY, purpose.update(remoteItemId, 1, app.wishlist.shared.model.PurposePatch(name = "새 이름")).error().code)
            assertEquals(RUNTIME_NOT_READY, runtime.itemListRepository().byPurpose(remoteItemId).error().code)
        }
        expectClosed()
        runtime.startDebugSession(); advanceUntilIdle()
        runtime.auth().signIn(AuthProvider.GOOGLE).successValue(); advanceUntilIdle()
        assertTrue(purpose.summary().successValue().purposes.isNotEmpty())
        assertEquals(API_UNAVAILABLE, purpose.update(remoteItemId, 1, app.wishlist.shared.model.PurposePatch(name = "새 이름")).error().code)
        runtime.close(); expectClosed()
    }

    @Test fun runtime_purpose_presenters_use_seed_and_new_create_detail() = runTest {
        val apis = listOf(ApiId.PUR_01, ApiId.PUR_02, ApiId.PUR_03, ApiId.PUR_04, ApiId.ITEM_02)
        val runtime = createRuntime(debugBindings(*apis.map { it to Backend.FAKE }.toTypedArray()), dispatcher = StandardTestDispatcher(testScheduler))
        runtime.startDebugSession(); advanceUntilIdle()
        runtime.auth().signIn(AuthProvider.GOOGLE).successValue(); advanceUntilIdle()
        val home = runtime.purposeHomePresenter(); home.load(); advanceUntilIdle()
        assertTrue(home.state.value.purposes.isNotEmpty())
        val form = runtime.purposeFormPresenter(); form.startCreate(); advanceUntilIdle(); form.changeName("새 목적"); form.submit(); advanceUntilIdle()
        val created = assertNotNull(form.state.value.result)
        assertEquals(0, created.candidateCount)
        val detail = runtime.purposeDetailPresenter(); detail.load(created.id); advanceUntilIdle()
        assertEquals(created, detail.state.value.detail)
        assertTrue(detail.state.value.items.isEmpty())
        home.refresh(); advanceUntilIdle()
        assertTrue(home.state.value.purposes.any { it.id == created.id && it.candidateCount == 0 })
        form.close(); detail.close(); home.close(); runtime.close()
    }

    @Test fun runtime_category_presenters_run_on_the_seeded_fake() = runTest {
        val bindings = debugBindings(*listOf(ApiId.ITEM_02, ApiId.CAT_01, ApiId.CAT_02, ApiId.CAT_03, ApiId.CAT_04).map { it to Backend.FAKE }.toTypedArray())
        val runtime = createRuntime(bindings, dispatcher = StandardTestDispatcher(testScheduler))
        runtime.startDebugSession()
        advanceUntilIdle()
        runtime.auth().signIn(AuthProvider.GOOGLE).successValue()
        advanceUntilIdle()

        val home = runtime.categoryHomePresenter()
        home.load(); advanceUntilIdle()
        assertEquals(69, home.state.value.totalCount)
        assertEquals(8, home.state.value.groups.size)

        val list = runtime.categoryListPresenter()
        list.load(app.wishlist.shared.presentation.CategoryListHint("C026", "헤드폰", "G003", "디지털·IT", app.wishlist.shared.model.CategoryKind.PUBLIC))
        advanceUntilIdle()
        assertEquals(8, list.state.value.items.size)
        assertEquals(8, list.state.value.header?.count)
        // The list cards went through the card cache decorator.
        val first = list.state.value.items.first()
        assertEquals(first.version, runtime.localStore().cachedItem(runtime.session.state.value, first.id).successValue()?.version)

        val form = runtime.categoryFormPresenter()
        form.startCreate("G003", app.wishlist.shared.presentation.FormSource.TAB, null); advanceUntilIdle()
        assertEquals(11, form.state.value.parents.size)
        assertEquals(3, form.state.value.usedCount)
        form.setName("책상 장비"); advanceUntilIdle()
        form.submit(); advanceUntilIdle()
        assertIs<app.wishlist.shared.presentation.FormResult.Created>(form.state.value.result)

        val picker = runtime.categoryPickerPresenter()
        picker.open("C026"); advanceUntilIdle()
        assertEquals("G003", picker.state.value.currentGroupId)
        assertEquals(87 + 4, picker.state.value.catalog?.groups?.sumOf { it.categories.size })

        listOf(home, list, form, picker).forEach { it.close() }
        runtime.close()
    }

    @Test fun runtime_detail_load_republishes_the_submission_view() = runTest {
        var now = runtimeTime
        val runtime = createRuntime(debugBindings(), dispatcher = StandardTestDispatcher(testScheduler), clock = Clock { now })
        runtime.startDebugSession()
        advanceUntilIdle()
        runtime.auth().signIn(AuthProvider.GOOGLE).successValue()
        val submissions = runtime.submissions()
        assertEquals(ShareCardKind.SAVED, submissions.receiveShared("https://shop.example/p/1", online = true))
        advanceUntilIdle()
        val processing = submissions.view.value!!.processing.single()

        // The fake backend finishes the analysis; only the cache (and so the view) does not know yet.
        now += 5.seconds
        assertEquals(1, runtime.koin.get<DebugAnalysisDriver>().advance().successValue())
        advanceUntilIdle()
        assertEquals(listOf(processing), submissions.view.value!!.processing)

        // A successful detail load refreshes the cache and asks the coordinator to republish.
        val presenter = runtime.itemDetailPresenter()
        presenter.load(processing.id)
        advanceUntilIdle()
        assertEquals(AnalysisStatus.READY, presenter.state.value.item?.analysis?.status)
        assertTrue(submissions.view.value!!.processing.isEmpty())
        presenter.close()
        runtime.close()
    }

    @Test fun debug_detail_refresh_advances_the_fake_analysis_before_its_get() = runTest {
        var now = runtimeTime
        val runtime = createRuntime(debugBindings(), dispatcher = StandardTestDispatcher(testScheduler), clock = Clock { now })
        runtime.startDebugSession()
        advanceUntilIdle()
        runtime.auth().signIn(AuthProvider.GOOGLE).successValue()
        val submissions = runtime.submissions()
        assertEquals(ShareCardKind.SAVED, submissions.receiveShared("https://shop.example/p/2", online = true))
        advanceUntilIdle()
        val processing = submissions.view.value!!.processing.single()

        val presenter = runtime.itemDetailPresenter()
        presenter.load(processing.id)
        advanceUntilIdle()
        assertEquals(AnalysisStatus.PROCESSING, presenter.state.value.item?.analysis?.status) // younger than 5s

        // D7 in DEBUG: the detail's own pull to refresh finishes a due fake analysis, no coordinator refresh needed.
        now += 5.seconds
        presenter.refresh()
        advanceUntilIdle()
        assertEquals(AnalysisStatus.READY, presenter.state.value.item?.analysis?.status)
        presenter.close()
        runtime.close()
    }

    // --- Local link detail Presenter from the runtime ---------------------------------------------

    @Test fun runtime_local_detail_presenter_uses_the_runtime_view_session_and_store() = runTest {
        val runtime = createRuntime(debugBindings(), dispatcher = StandardTestDispatcher(testScheduler))
        runtime.startDebugSession()
        advanceUntilIdle()
        assertEquals(1, assertNotNull(runtime.debugControls()).createUnboundPending(1).successValue())
        advanceUntilIdle()
        val pending = runtime.localStore().pending().successValue().single()

        val presenter = runtime.localSubmissionDetailPresenter()
        presenter.load(pending.clientSubmissionId.uppercase())
        advanceUntilIdle()
        val row = assertNotNull(presenter.state.value.row)
        assertEquals(pending.clientSubmissionId, row.submissionId)
        assertEquals("example.com", row.host)
        assertEquals(RowStatus.LOCAL_ONLY, row.status)
        assertTrue(presenter.state.value.canDelete)

        // Deleting goes through the runtime's coordinator and store.
        presenter.delete()
        advanceUntilIdle()
        assertEquals(LocalDetailOutcome.Deleted, presenter.state.value.outcome)
        assertTrue(runtime.localStore().pending().successValue().isEmpty())
        assertTrue(runtime.submissions().view.value!!.local.isEmpty())
        presenter.close()
        runtime.close()
    }

    // --- Isolation and one session per runtime --------------------------------------------------

    @Test fun runtimes_are_isolated_and_every_component_shares_the_runtime_session() = runTest {
        val a = createRuntime(debugBindings())
        val b = createRuntime(debugBindings())
        assertNotSame(a.koin, b.koin)
        assertNotSame(a.session, b.session)
        assertSame(a.session, a.koin.get<AuthSession>())
        assertSame(a.session, a.koin.get<MutableAuthSession>())
        assertNotSame(a.koin.get<FakeStore>(), b.koin.get<FakeStore>())

        a.startDebugSession()
        a.ready.first { it }
        a.auth().signIn(AuthProvider.GOOGLE).successValue()
        assertFalse(b.ready.value)
        assertNull(b.session.state.value.accountId)

        val seeded = a.catalogRepository().items(null, null).successValue().first()
        val before = a.session.state.value
        a.getItemRepository().get(seeded.id).successValue()
        // Switching A's one session moves Fake and the local cache together; B never sees A's data.
        (a.session as MutableAuthSession).changeAccount("someone-else")
        assertEquals(ErrorKind.SESSION_CHANGED, a.localStore().cachedItem(before, seeded.id).error().kind)
        assertEquals(ErrorKind.NOT_FOUND, a.getItemRepository().get(seeded.id).error().kind)
        assertNull(a.localStore().cachedItem(a.session.state.value, seeded.id).successValue())
        assertEquals(RUNTIME_NOT_READY, b.getItemRepository().get(seeded.id).error().code)
        a.close()
        b.close()
    }

    // --- Resource lifetime ----------------------------------------------------------------------

    @Test fun close_releases_http_client_engine_and_driver_exactly_once() = runTest {
        val probe = RuntimeResourcesProbe {
            MockEngine { respond(BASE_ITEM_JSON, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json")) }
        }
        val runtime = createRuntime(
            debugBindings(ApiId.ITEM_03 to Backend.REMOTE),
            RemoteConfig(TEST_BASE_URL, FakeTokenSource().apply { respondToken("t") }), probe,
        )
        runtime.startDebugSession()
        runtime.ready.first { it }
        runtime.auth().signIn(AuthProvider.GOOGLE).successValue()
        runtime.getItemRepository().get(remoteItemId).successValue()
        assertEquals(1, probe.drivers.size)
        assertEquals(1, probe.engines.size)

        runtime.close()
        runtime.close()
        assertEquals(1, probe.drivers.single().closes)
        assertEquals(1, probe.engines.single().closes)
        assertFalse(runtime.ready.value)
        assertEquals(RUNTIME_NOT_READY, runtime.getItemRepository().get(remoteItemId).error().code)
        assertEquals(1, probe.drivers.single().closes)
    }

    @Test fun runtime_without_remote_never_creates_an_engine_and_closes_its_driver_once() = runTest {
        val probe = RuntimeResourcesProbe()
        val runtime = createRuntime(debugBindings(), probe = probe)
        runtime.startDebugSession()
        runtime.ready.first { it }
        runtime.localStore().pending().successValue()
        runtime.close()
        runtime.close()
        assertTrue(probe.engines.isEmpty())
        assertEquals(1, probe.drivers.size)
        assertEquals(1, probe.drivers.single().closes)
    }

    @Test fun close_between_seed_and_ready_publication_leaves_the_runtime_not_ready() = runTest {
        val runtime = createRuntime(debugBindings(), dispatcher = StandardTestDispatcher(testScheduler))
        // close() lands after the bootstrap decided to publish but before it writes ready.
        runtime.beforeReadyPublished = { runtime.close() }
        runtime.startDebugSession()
        advanceUntilIdle()

        assertFalse(runtime.ready.value)
        assertEquals(RUNTIME_NOT_READY, runtime.getItemRepository().get(remoteItemId).error().code)
        assertEquals(RUNTIME_NOT_READY, runtime.catalogRepository().items(null, null).error().code)
    }

    @Test fun close_during_first_driver_open_does_not_throw_and_still_closes_the_driver_once() = runTest {
        val probe = RuntimeResourcesProbe()
        val runtime = createRuntime(debugBindings(), probe = probe)
        var closes = 0
        // close() arrives while the bootstrap's first real store use (the login restore) opens the driver.
        probe.onDriverOpen = { if (closes++ == 0) runtime.close() }

        val facade = runtime.getItemRepository()
        assertTrue(probe.drivers.isEmpty())                    // lookups open nothing
        runtime.startDebugSession()
        assertFalse(runtime.ready.value)
        assertEquals(1, probe.drivers.size)
        assertEquals(1, probe.drivers.single().closes)
        assertEquals(RUNTIME_NOT_READY, facade.get(remoteItemId).error().code)
        // Everything after close stays a typed failure, never an exception.
        assertEquals(RUNTIME_NOT_READY, runtime.localStore().pending().error().code)
        runtime.startDebugSession()
        runtime.close()
        assertFalse(runtime.ready.value)
        assertEquals(1, probe.drivers.single().closes)
    }

    @Test fun facadeLookupDoesNotOpenDriverOnCallerThread() = runTest {
        val probe = RuntimeResourcesProbe()
        val runtime = createRuntime(releaseBindings(), probe = probe)
        runtime.getItemRepository(); runtime.localStore()
        assertEquals(0, probe.drivers.size)                    // a facade lookup alone opens nothing
        runtime.localStore().pending()
        assertEquals(1, probe.drivers.size)                    // the first real use opens it on the io dispatcher
        runtime.close()
    }

    @Test fun cancelledFirstOpenStillOpensTheDriverOnlyOnce() = runTest {
        val probe = RuntimeResourcesProbe()
        val runtime = createRuntime(releaseBindings(), probe = probe)
        lateinit var caller: Job
        // The caller is cancelled while the first open is running (the driver is already being created).
        probe.onDriverOpen = { caller.cancel() }
        caller = launch { runtime.localStore().pending() }
        caller.join()
        assertTrue(caller.isCancelled)
        probe.onDriverOpen = {}
        runtime.localStore().pending().successValue()
        assertEquals(1, probe.drivers.size)                    // the next use reuses the driver opened above
        runtime.close()
        assertEquals(1, probe.drivers.single().closes)
    }

    @Test fun driverIsOpenedOnTheIoDispatcher() = runTest {
        val io = RecordingDispatcher()
        val probe = RuntimeResourcesProbe()
        val runtime = assembleSharedRuntime(
            bindings = releaseBindings(), remote = null, platform = probe.platform,
            clock = Clock { runtimeTime }, ids = IdGenerator { "id" },
            dispatchers = RuntimeDispatchers(default = Dispatchers.Unconfined, io = io),
        )
        var openedOnIo = false
        probe.onDriverOpen = { openedOnIo = io.inside }
        runtime.localStore().pending().successValue()
        assertTrue(openedOnIo)
        assertEquals(1, io.dispatches)
        runtime.localStore().pending().successValue()
        assertEquals(1, io.dispatches)                         // opened once, never re-dispatched
        runtime.close()
    }

    @Test fun debugSeedFailureStillPublishesReadyAndReportsError() = runTest {
        val probe = RuntimeResourcesProbe().apply { appState = savedAccount }
        val runtime = createRuntime(debugBindings(), probe = probe, seedOverride = { ClientResult.Failure(ClientError(ErrorKind.VALIDATION)) })
        runtime.startDebugSession()
        assertTrue(runtime.ready.value)
        assertEquals(ErrorKind.VALIDATION, runtime.bootstrapFailure.value?.kind)
        runtime.close()
    }

    @Test fun unexpectedBootstrapExceptionIsReportedNotThrown() = runTest {
        val probe = RuntimeResourcesProbe().apply { appState = savedAccount }
        val runtime = createRuntime(debugBindings(), probe = probe, seedOverride = { throw IllegalStateException("seed exploded") })
        runtime.startDebugSession()
        assertTrue(runtime.ready.value)
        val failure = runtime.bootstrapFailure.value
        assertEquals(ErrorKind.UNAVAILABLE, failure?.kind)
        assertEquals(BOOTSTRAP_FAILURE, failure?.code)
        // The half-applied restore is not left behind: session and account agree.
        assertEquals("fake-google-0001", runtime.session.state.value.accountId)
        assertEquals("fake-google-0001", runtime.auth().account.value?.accountId)
        // The runtime still serves requests after a failed bootstrap.
        assertEquals(emptyList(), runtime.localStore().pending().successValue())
        runtime.close()
    }

    @Test fun closing_an_unused_runtime_opens_nothing() {
        val probe = RuntimeResourcesProbe()
        createRuntime(RepositoryBindings(RELEASE, allBackends(Backend.UNAVAILABLE)), probe = probe).close()
        assertTrue(probe.drivers.isEmpty())
        assertTrue(probe.engines.isEmpty())
    }
}
