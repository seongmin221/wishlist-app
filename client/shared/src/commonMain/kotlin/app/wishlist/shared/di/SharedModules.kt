package app.wishlist.shared.di

import app.cash.sqldelight.db.SqlDriver
import app.wishlist.shared.core.ApiId
import app.wishlist.shared.core.AuthSession
import app.wishlist.shared.core.Clock
import app.wishlist.shared.core.IdGenerator
import app.wishlist.shared.core.ItemChanges
import app.wishlist.shared.core.MutableAuthSession
import app.wishlist.shared.core.RuntimeDispatchers
import app.wishlist.shared.data.fake.DebugAnalysisDriver
import app.wishlist.shared.data.fake.FakeCatalogRepository
import app.wishlist.shared.data.fake.FakePurposeRepository
import app.wishlist.shared.data.fake.FakeCategoryRepository
import app.wishlist.shared.data.fake.FakeHomeRepository
import app.wishlist.shared.data.fake.FakeItemListRepository
import app.wishlist.shared.data.fake.FakeItemMutationRepository
import app.wishlist.shared.data.fake.FakeItemRepository
import app.wishlist.shared.data.fake.FakeMediaObjectStore
import app.wishlist.shared.data.fake.FakeMediaRepository
import app.wishlist.shared.data.fake.FakeStore
import app.wishlist.shared.data.local.CachedGetItemRepository
import app.wishlist.shared.data.local.CachedHomeRepository
import app.wishlist.shared.data.local.CachedItemListRepository
import app.wishlist.shared.data.local.CachedItemMutationRepository
import app.wishlist.shared.data.local.LazyDriver
import app.wishlist.shared.data.local.SqlLocalStore
import app.wishlist.shared.data.local.StoreLease
import app.wishlist.shared.data.remote.AuthTokenProvider
import app.wishlist.shared.data.remote.AuthenticatedTransport
import app.wishlist.shared.data.remote.CallbackAuthTokenProvider
import app.wishlist.shared.data.remote.RemotePurposeRepository
import app.wishlist.shared.data.remote.RemoteCategoryRepository
import app.wishlist.shared.data.remote.RemoteHomeRepository
import app.wishlist.shared.data.remote.RemoteItemListRepository
import app.wishlist.shared.data.remote.RemoteItemMutationRepository
import app.wishlist.shared.data.remote.RemoteItemRepository
import app.wishlist.shared.data.remote.RemoteMediaObjectStore
import app.wishlist.shared.data.remote.RemoteMediaRepository
import app.wishlist.shared.data.remote.createUploadHttpClient
import app.wishlist.shared.data.remote.createWishlistHttpClient
import app.wishlist.shared.repository.CatalogRepository
import app.wishlist.shared.repository.PurposeRepository
import app.wishlist.shared.repository.CategoryRepository
import app.wishlist.shared.repository.ItemListRepository
import app.wishlist.shared.repository.CreateItemRepository
import app.wishlist.shared.repository.GetItemRepository
import app.wishlist.shared.repository.HomeRepository
import app.wishlist.shared.repository.LocalStore
import app.wishlist.shared.repository.SnapshotCreateItemRepository
import app.wishlist.shared.repository.SnapshotItemMutationRepository
import app.wishlist.shared.repository.MediaObjectStore
import app.wishlist.shared.repository.SnapshotMediaRepository
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import org.koin.core.module.Module
import org.koin.core.qualifier.named
import org.koin.core.scope.Scope
import org.koin.dsl.bind
import org.koin.dsl.module
import kotlin.time.Instant

/**
 * Platform seams: the SQL driver and HTTP engine are opened lazily, on first use, by the graph. The
 * driver is opened by [LazyDriver] on the io dispatcher at the store's first real use.
 */
internal class PlatformResources(
    val openDriver: () -> SqlDriver,
    val createEngine: () -> HttpClientEngine,
    /** UTC offset in seconds of the device time zone at [Instant] (row dates follow the user's calendar). */
    val utcOffsetSeconds: (Instant) -> Int,
)

internal class RuntimeEnvironment(
    val bindings: RepositoryBindings,
    val remote: RemoteConfig?,
    val platform: PlatformResources,
    val clock: Clock,
    val ids: IdGenerator,
    val dispatchers: RuntimeDispatchers,
)

/**
 * Closes every resource the graph created exactly once, newest first (HttpClient before its
 * engine). A resource created after [closeAll] (a request racing close) is closed immediately.
 * One failing close does not keep the others open.
 */
internal class ResourceRegistry {
    private val closers = MutableStateFlow<List<() -> Unit>?>(emptyList())

    fun <T> register(resource: T, close: (T) -> Unit): T {
        val closer = { close(resource) }
        while (true) {
            val current = closers.value ?: return resource.also { runClose(closer) }
            if (closers.compareAndSet(current, current + closer)) return resource
        }
    }

    /** True once [closeAll] has started; resources registered after that are already closed. */
    val isClosed: Boolean get() = closers.value == null

    fun closeAll() {
        closers.getAndUpdate { null }?.asReversed()?.forEach(::runClose)
    }

    private fun runClose(closer: () -> Unit) {
        try {
            closer()
        } catch (_: Exception) {
            // Best effort: the remaining resources must still be released.
        }
    }
}

/**
 * Lock-free close guard. Graph lookups, ready publication and every DB operation of the store
 * (as its [StoreLease]) are its users; [close] refuses new users at once, but the actual teardown
 * ([onClosed]) runs exactly once, when the last active user leaves (or immediately if there is
 * none), on that user's thread. So no lookup ever meets a closed graph, no query ever meets a
 * closed driver, and the teardown's `ready = false` is the last ready write. It never blocks.
 */
internal class CloseGuard(private val onClosed: () -> Unit) : StoreLease {
    private data class State(val users: Int, val closing: Boolean)

    private val state = MutableStateFlow(State(users = 0, closing = false))

    /** Runs [block] and returns its value, or null without running it once closing has begun. */
    inline fun <T : Any> use(block: () -> T): T? {
        if (!enter()) return null
        try {
            return block()
        } finally {
            exit()
        }
    }

    override fun enter(): Boolean {
        while (true) {
            val current = state.value
            if (current.closing) return false
            if (state.compareAndSet(current, current.copy(users = current.users + 1))) return true
        }
    }

    override fun exit() {
        while (true) {
            val current = state.value
            val next = current.copy(users = current.users - 1)
            if (state.compareAndSet(current, next)) {
                if (next.closing && next.users == 0) onClosed()
                return
            }
        }
    }

    /** Starts closing; false if it had already started. */
    fun close(): Boolean {
        while (true) {
            val current = state.value
            if (current.closing) return false
            val next = current.copy(closing = true)
            if (state.compareAndSet(current, next)) {
                if (next.users == 0) onClosed()
                return true
            }
        }
    }
}

/** Delegate qualifiers: the selected backend for one API, before any facade decoration. */
internal val ITEM_01_DELEGATE = named("ITEM_01")
internal val ITEM_03_DELEGATE = named("ITEM_03")
internal val ITEM_02_DELEGATE = named("ITEM_02")
internal val HOME_DELEGATE = named("HOME")
internal val ITEM_MUTATION_DELEGATE = named("ITEM_MUTATIONS")
internal val MEDIA_DELEGATE = named("MEDIA")

/** The plain HTTP client of signed storage PUTs (no auth, no JSON). */
private val UPLOAD_CLIENT = named("UPLOAD_CLIENT")

/**
 * The runtime graph. Every component gets the one [MutableAuthSession] of this graph. Fake parts
 * exist only in DEBUG (the seed catalog needs them even if no API is FAKE); Remote parts only when
 * some API is REMOTE. ITEM-01/03 are wired from their explicit binding, never from the build mode.
 */
internal fun sharedModules(env: RuntimeEnvironment, storeLease: StoreLease): List<Module> = buildList {
    add(coreModule(env, storeLease))
    if (env.bindings.buildMode == ClientBuildMode.DEBUG) add(fakeModule())
    env.remote?.let { add(remoteModule(env, it)) }
}

private fun coreModule(env: RuntimeEnvironment, storeLease: StoreLease) = module {
    single { MutableAuthSession() } bind AuthSession::class
    single { env.clock }
    single { env.ids }
    single { ResourceRegistry() }
    single {
        val registry = get<ResourceRegistry>()
        LazyDriver(
            open = {
                // Registered only once actually opened. The open runs inside a store lease, so close()
                // defers teardown past it; the closed-registry check is only a backstop.
                val driver = registry.register(env.platform.openDriver()) { it.close() }
                check(!registry.isClosed) { "Runtime closed while opening the driver" }
                driver
            },
            io = env.dispatchers.io,
        )
    }
    // The one SQL store of the graph (also the one CachedGetItemRepository holds): every operation
    // leases the runtime's close guard, so close() never closes the driver under a running query.
    single<LocalStore> { SqlLocalStore(get(), get(), lease = storeLease) }
    single<SnapshotCreateItemRepository>(ITEM_01_DELEGATE) { itemBackend(env.bindings.backendOf(ApiId.ITEM_01)) }
    single<GetItemRepository>(ITEM_03_DELEGATE) { itemBackend(env.bindings.backendOf(ApiId.ITEM_03)) }
    // The Get facade owns cache sync: the selected delegate is wrapped exactly once.
    single<GetItemRepository> { CachedGetItemRepository(get(ITEM_03_DELEGATE), get(), get()) }
    single<CatalogRepository> {
        if (env.bindings.buildMode == ClientBuildMode.DEBUG) get<FakeCatalogRepository>() else UnavailableCatalogRepository
    }
    // CAT-01~04 are bound one by one: each method goes to its own API's backend.
    single<CategoryRepository> {
        val b = env.bindings
        RoutedCategoryRepository(
            catalog = categoryBackend(b.backendOf(ApiId.CAT_01)),
            custom = categoryBackend(b.backendOf(ApiId.CAT_02)),
            create = categoryBackend(b.backendOf(ApiId.CAT_03)),
            update = categoryBackend(b.backendOf(ApiId.CAT_04)),
        )
    }
    single<PurposeRepository> {
        val b = env.bindings
        RoutedPurposeRepository(purposeBackend(b.backendOf(ApiId.PUR_01)), purposeBackend(b.backendOf(ApiId.PUR_03)),
            purposeBackend(b.backendOf(ApiId.PUR_02)), purposeBackend(b.backendOf(ApiId.PUR_04)))
    }
    single<ItemListRepository>(ITEM_02_DELEGATE) {
        when (env.bindings.backendOf(ApiId.ITEM_02)) {
            Backend.FAKE -> get<FakeItemListRepository>()
            Backend.REMOTE -> get<RemoteItemListRepository>()
            Backend.UNAVAILABLE -> UnavailableItemListRepository
        }
    }
    // Like the Get facade: the selected ITEM-02 delegate is wrapped once by the card cache decorator.
    single<ItemListRepository> { CachedItemListRepository(get(ITEM_02_DELEGATE), get(), get()) }
    // HOME-01/02 each follow their own binding; the routed pair is wrapped once by the card cache.
    single<HomeRepository>(HOME_DELEGATE) {
        RoutedHomeRepository(homeBackend(env.bindings.backendOf(ApiId.HOME_01)), homeBackend(env.bindings.backendOf(ApiId.HOME_02)))
    }
    single<HomeRepository> { CachedHomeRepository(get(HOME_DELEGATE), get(), get()) }
    // The runtime's one change bus: the mutation decorator publishes, C8 presenters consume.
    single { ItemChanges() }
    // ITEM-04~08 each follow their own binding; the routed set is wrapped once by the cache/change decorator.
    single<SnapshotItemMutationRepository>(ITEM_MUTATION_DELEGATE) {
        val b = env.bindings
        RoutedItemMutationRepository(
            edit = mutationBackend(b.backendOf(ApiId.ITEM_04)),
            delete = mutationBackend(b.backendOf(ApiId.ITEM_05)),
            reanalyze = mutationBackend(b.backendOf(ApiId.ITEM_06)),
            complete = mutationBackend(b.backendOf(ApiId.ITEM_07)),
            review = mutationBackend(b.backendOf(ApiId.ITEM_08)),
        )
    }
    single<SnapshotItemMutationRepository> { CachedItemMutationRepository(get(ITEM_MUTATION_DELEGATE), get(), get(), get()) }
    // MEDIA-01/02 each follow their own binding. The signed PUT goes to the store that issues the
    // targets, so it follows MEDIA-01 (Fake targets are Fake URLs; Remote ones are storage URLs).
    single<SnapshotMediaRepository>(MEDIA_DELEGATE) {
        RoutedMediaRepository(mediaBackend(env.bindings.backendOf(ApiId.MEDIA_01)), mediaBackend(env.bindings.backendOf(ApiId.MEDIA_02)))
    }
    single<MediaObjectStore> {
        when (env.bindings.backendOf(ApiId.MEDIA_01)) {
            Backend.FAKE -> get<FakeMediaObjectStore>()
            Backend.REMOTE -> get<RemoteMediaObjectStore>()
            Backend.UNAVAILABLE -> UnavailableMediaObjectStore
        }
    }
}

private fun Scope.mediaBackend(backend: Backend): SnapshotMediaRepository = when (backend) {
    Backend.FAKE -> get<FakeMediaRepository>()
    Backend.REMOTE -> get<RemoteMediaRepository>()
    Backend.UNAVAILABLE -> UnavailableMediaRepository
}

private fun Scope.mutationBackend(backend: Backend): SnapshotItemMutationRepository = when (backend) {
    Backend.FAKE -> get<FakeItemMutationRepository>()
    Backend.REMOTE -> get<RemoteItemMutationRepository>()
    Backend.UNAVAILABLE -> UnavailableItemMutationRepository
}

private fun Scope.homeBackend(backend: Backend): HomeRepository = when (backend) {
    Backend.FAKE -> get<FakeHomeRepository>()
    Backend.REMOTE -> get<RemoteHomeRepository>()
    Backend.UNAVAILABLE -> UnavailableHomeRepository
}

private fun Scope.purposeBackend(backend: Backend): PurposeRepository = when (backend) {
    Backend.FAKE -> get<FakePurposeRepository>()
    Backend.REMOTE -> get<RemotePurposeRepository>()
    Backend.UNAVAILABLE -> UnavailablePurposeRepository
}

private fun Scope.categoryBackend(backend: Backend): CategoryRepository = when (backend) {
    Backend.FAKE -> get<FakeCategoryRepository>()
    Backend.REMOTE -> get<RemoteCategoryRepository>()
    Backend.UNAVAILABLE -> UnavailableCategoryRepository
}

private fun fakeModule() = module {
    single { FakeStore(get(), get(), get()) }
    single { DebugAnalysisDriver(get(), get()) }
    single { FakeItemRepository(get()) }
    single { FakeCatalogRepository(get()) }
    single { FakeCategoryRepository(get()) }
    single { FakePurposeRepository(get()) }
    single { FakeItemListRepository(get()) }
    single { FakeHomeRepository(get()) }
    single { FakeItemMutationRepository(get()) }
    single { FakeMediaRepository(get()) }
    single { FakeMediaObjectStore(get()) }
}

private fun remoteModule(env: RuntimeEnvironment, remote: RemoteConfig) = module {
    single<HttpClientEngine> { get<ResourceRegistry>().register(env.platform.createEngine()) { it.close() } }
    // HttpClient never closes an engine it was handed, so both are registered.
    single<HttpClient> { get<ResourceRegistry>().register(createWishlistHttpClient(get())) { it.close() } }
    single<AuthTokenProvider> { CallbackAuthTokenProvider(get(), remote.tokenSource) }
    single { AuthenticatedTransport(get(), get(), get(), remote.baseUrl) }
    single { RemoteItemRepository(get(), get()) }
    single { RemoteCategoryRepository(get(), get()) }
    single { RemotePurposeRepository(get(), get()) }
    single { RemoteItemListRepository(get(), get()) }
    single { RemoteHomeRepository(get(), get()) }
    single { RemoteItemMutationRepository(get(), get()) }
    single { RemoteMediaRepository(get(), get()) }
    // A separate client on the same engine: the signed PUT never carries the account's token.
    single<HttpClient>(UPLOAD_CLIENT) { get<ResourceRegistry>().register(createUploadHttpClient(get())) { it.close() } }
    single { RemoteMediaObjectStore(get(UPLOAD_CLIENT)) }
}

/** Item API implementation for one explicit binding (FakeItemRepository/RemoteItemRepository implement both). */
private inline fun <reified T : Any> Scope.itemBackend(backend: Backend): T = when (backend) {
    Backend.FAKE -> get<FakeItemRepository>()
    Backend.REMOTE -> get<RemoteItemRepository>()
    Backend.UNAVAILABLE -> UnavailableItemRepository
} as T

/** The backend a resolved item delegate actually is (the verification target, not the bindings). */
internal fun backendOf(delegate: Any): Backend = when (delegate) {
    is FakePurposeRepository, is FakeItemRepository, is FakeCategoryRepository, is FakeItemListRepository, is FakeHomeRepository,
    is FakeItemMutationRepository, is FakeMediaRepository -> Backend.FAKE
    is RemotePurposeRepository, is RemoteItemRepository, is RemoteCategoryRepository, is RemoteItemListRepository, is RemoteHomeRepository,
    is RemoteItemMutationRepository, is RemoteMediaRepository -> Backend.REMOTE
    else -> Backend.UNAVAILABLE
}
