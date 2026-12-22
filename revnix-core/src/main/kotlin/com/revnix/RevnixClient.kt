package com.revnix

import java.io.IOException
import java.io.InterruptedIOException
import java.net.URLDecoder
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.encodeUtf8

/**
 * Core client — a faithful port of revnix-react's resilience policy
 * (revnix-sdk `resilience.test.ts` is the behavioral spec):
 * - entitlements are network-first; TRANSIENT failures serve the cache flagged
 *   `stale`, DELIBERATE rejections (401/403/404/409) always throw;
 * - cached entitlements past expiry by >3 days serve inactive; snapshots older
 *   than [RevnixConfig.offlineMaxCacheAge] (14 d) or behind a >5 min clock
 *   rollback serve all-inactive;
 * - a soft TTL plus in-flight coalescing keeps a screen of gates to one fetch;
 * - failed purchase registrations persist to a retry queue keyed
 *   `source:token:transactionId` and drain idempotently (the server dedupes on
 *   the shared purchaseKey).
 */
public class RevnixClient internal constructor(
    private val config: RevnixConfig,
    private val entitlementKeys: List<PublicKey>,
) {

    public constructor(config: RevnixConfig) : this(config, PINNED_ENTITLEMENT_KEYS.map(::ecPublicKey))

    /** [RevnixConfig.consumableProductIds], for the Play connector. */
    public val consumableProductIds: Set<String> get() = config.consumableProductIds

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
        explicitNulls = false
    }

    private val http: OkHttpClient = config.httpClient ?: OkHttpClient.Builder()
        .callTimeout(config.timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        .connectTimeout(5, TimeUnit.SECONDS)
        .build()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()
    private var inflight: Deferred<CustomerEntitlements>? = null
    private var bgFailures = 0

    private val deferredDeepLinkLock = Any()
    private val identityLock = Any()
    private val queueLock = Any()

    private val eventQueueLock = Any()
    private val eventFlushMutex = Mutex()
    private var eventFlushTimer: Job? = null
    private var eventQueue: MutableList<QueuedEvent>? = null
    private var eventPersistJob: Job? = null
    private val verifiedCacheEntries = Collections.synchronizedMap(mutableMapOf<String, Pair<String, CacheEntry?>>())
    private val apiKeyHash = sha256Hex(config.apiKey.trim())
    @Volatile private var eventRetryAt: Long = Long.MIN_VALUE

    private val integrityMutex = Mutex()
    private var integrityDeferred: Deferred<String?>? = null
    private var integrityDeferredCid: String? = null
    internal var advertisingIdJob: Job? = null

    /**
     * REV-268: the encoded X-Revnix-Device value, built on the first resolve and
     * kept for the client's lifetime (so `firstOpen` holds for the whole first
     * session). Wrapped so "built, and there is nothing to send" is
     * distinguishable from "not built yet".
     */
    private val deviceHeader: String? by lazy { buildDeviceHeader() }

    // REV-272: implicit placements. Off unless the host said what to do with a
    // paywall — without a handler there is nothing to do with the answer, and
    // firing anyway would spend requests and ledger rows on nobody's behalf.
    private val implicitEnabled: Boolean get() = config.implicitPlacementsEnabled

    /**
     * Which of the six this app has configured. One in-flight job, coalesced;
     * a SUCCESS is memoised for the client's lifetime, a FAILURE clears the
     * field so the next moment asks again — an offline cold start must not
     * disable every implicit moment until the next launch.
     * [implicitConfigRetryAt] keeps that retry from happening on every paywall
     * close of an offline session: one probe per minute.
     */
    private var implicitConfigJob: Deferred<Triple<Set<String>, Map<String, JsonPrimitive>, List<CancelReason>>>? = null
    @Volatile private var implicitConfigRetryAt: Long = Long.MIN_VALUE
    private val implicitMutex = Mutex()
    private var lifecycleCancel: (() -> Unit)? = null

    /**
     * When the app last went to the BACKGROUND, or null while it has not. A
     * return after [RevnixConfig.sessionTimeoutMs] away is a new session; sooner
     * is an app switch. Measured from the background transition, not from the
     * last return — the latter would mint a session after 35 minutes of
     * continuous use plus a three-second switch.
     */
    @Volatile private var lastBackgroundAt: Long? = null

    /**
     * LOOP GUARD: view ids of displays that came FROM an implicit trigger. A
     * paywall shown because a paywall was dismissed must not itself fire
     * `paywall_decline`, or the customer is handed the same screen forever.
     * Never released — a double-tapped close reports two closes on one id, and
     * releasing on the first would let the second re-enter the loop. Bounded by
     * implicit displays per process: a handful of ids.
     */
    private val implicitViewIds = Collections.synchronizedSet(mutableSetOf<String>())

    /**
     * The cold-start batch while it runs, completing with whether it presented.
     * A deep link delivered on the first frame (`onCreate`'s intent) waits for
     * it, or the customer gets the launch paywall AND the link paywall.
     */
    @Volatile private var launchBatch: Deferred<Boolean>? = null

    /**
     * True when [customerId] minted the id on THIS launch — the install signal,
     * the same one `/v1/installs` uses. In memory on purpose: a stored "seen
     * this id" marker would fire `app_install` for the entire existing base on
     * the first launch after an SDK upgrade, and again after every [logout].
     */
    @Volatile private var mintedThisLaunch = false

    init {
        if (implicitEnabled) {
            // Launched rather than awaited — a launch must never wait on
            // /v1/config, and every implicit path is fire-and-forget from here
            // down. `close()` cancels the scope, which ends anything in flight.
            scope.launch { startImplicitPlacements() }
        } else {
            subscribeLifecycle()
        }
        scope.launch {
            if (config.storage.get(KEY_EVENT_QUEUE) == null) return@launch
            delay(EVENT_LAUNCH_FLUSH_DELAY_MS)
            flushEvents()
        }
    }

    public companion object {
        private val WEB_CODE = Regex("[?&#]revnix_web=([^&#]+)")

        internal fun webPurchaseCode(linkOrCode: String): String? {
            val text = linkOrCode.trim()
            val raw = WEB_CODE.find(text)?.groupValues?.get(1)
            val code = if (raw == null) text else try {
                URLDecoder.decode(raw, "UTF-8")
            } catch (_: IllegalArgumentException) {
                return null
            }
            return if (code.startsWith("rvx_web_")) code else null
        }

        private const val EXPIRY_GRACE_MS = 3L * 24 * 3600 * 1000
        private const val ROLLBACK_TOLERANCE_MS = 5L * 60 * 1000
        private const val CACHE_CUSTOMERS = 4
        private const val SDK_VERSION = "2.3.11"

        private const val KEY_CUSTOMER_ID = "revnix.customerId"
        private const val KEY_INSTALLED_AT = "revnix.installedAt"
        private const val KEY_WALL_CLOCK = "revnix.lastWallClock"
        private const val KEY_QUEUE = "revnix.pendingPurchases"
        private const val KEY_CACHE_INDEX = "revnix.entIndex"
        private const val KEY_DEFERRED_DEEP_LINK_DELIVERED = "revnix.deferredDeepLinkDelivered"
        private const val KEY_LAST_DEEP_LINK = "revnix.lastDeepLink"
        private const val KEY_ATTRIBUTION = "revnix.attribution"
        private const val KEY_LAST_ATTRIBUTION = "revnix.lastAttribution"
        private const val KEY_LAST_PUSH_TOKEN = "revnix.lastPushToken"
        private const val KEY_LAST_AD_ID = "revnix.lastAdId"
        private const val KEY_SESSION_STARTED_AT = "revnix.sessionStartedAt"
        private const val KEY_LAST_BACKGROUND_AT = "revnix.lastBackgroundAt"

        private const val KEY_EVENT_QUEUE = "revnix.eventQueue"
        private const val KEY_PLACEMENTS_INVALIDATED_AT = "revnix.placementsInvalidatedAt"
        private const val TRACK_EVENTS_PATH = "v1/events"
        private const val PAYWALL_EVENTS_PATH = "v1/paywalls/events"

        private const val IMPLICIT_CONFIG_RETRY_HOLD_MS = 60_000L

        private const val EVENT_QUEUE_CAP = 1000
        private const val EVENT_FLUSH_AT = 20
        private const val EVENT_BATCH_MAX = 100
        private const val EVENT_FLUSH_DELAY_MS = 10_000L
        private const val EVENT_LAUNCH_FLUSH_DELAY_MS = 2_000L
        private const val EVENT_RETRY_HOLD_MS = 30_000L
        private const val EVENT_PERSIST_DELAY_MS = 1_000L
        private const val PURCHASE_QUEUE_CAP = 100
        private const val PURCHASE_MAX_AGE_MS = 30L * 24 * 3600 * 1000
        private const val PLACEMENT_CACHE_FRESH_MS = 24L * 3600 * 1000
        private const val CACHED_ENTITLEMENTS_TIMEOUT_MS = 3_000L

        private val PREVIEW_TOKEN_REGEX = Regex("[?&]revnix_preview=([0-9a-f]{64})(?:[&#]|$)")
        private val TRACK_EVENT_NAME_REGEX = Regex("^[a-z0-9_]{1,64}$")
        private val CANCEL_REASON_ID_REGEX = Regex("^[a-z0-9_]{1,32}$")

        private val PINNED_ENTITLEMENT_KEYS = listOf(
            "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEsVQ+iVnl3H7IWe6uma8VASdqlJ09SrtOIKpxB5vF1xF7f3nD+SBzXlse1+skTi/jv/CLa4fUz9qGfZ4T8M+Nhw==",
            "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEzGACMgBMy29LVcpzlmUFBRi4aiCB0FSitlLcO0k8fJ9q3foy22k2twy2U/qL0yVJHKQWWIEmt96dchyGlgDZHQ==",
        )

        /**
         * Forces every paywall rendered after this call to [tag]'s language
         * instead of the device's. Null or empty clears the override.
         */
        @JvmStatic
        public fun setLocale(tag: String?) {
            revnixSetLocaleOverride(tag?.takeIf { it.isNotEmpty() })
        }
    }

    // MARK: - Identity

    /** Anonymous id, minted and persisted on first call. */
    public fun customerId(): String = synchronized(identityLock) {
        config.storage.get(KEY_CUSTOMER_ID)?.let { return it }
        val minted = generateAnonymousId()
        config.storage.set(KEY_CUSTOMER_ID, minted)
        // REV-272: the install signal. [logout] below deliberately does not set
        // it — a new anonymous session is not a new install.
        mintedThisLaunch = true
        minted
    }

    /** Fresh anonymous identity. Per-customer caches age out via LRU. */
    public fun logout(): String = synchronized(identityLock) {
        val minted = generateAnonymousId()
        config.storage.set(KEY_CUSTOMER_ID, minted)
        minted
    }

    /**
     * Make this device act as [userId]. Your backend must call
     * `POST /v1/identify` with a secret key to merge the anonymous customer's
     * history; this only adopts the id locally. Blank or over-long ids are
     * ignored and the current id is returned.
     */
    public fun identify(userId: String): String = synchronized(identityLock) {
        val current = customerId()
        val id = userId.trim()
        if (id.isEmpty() || id.length > 200) return current
        config.storage.set(KEY_CUSTOMER_ID, id)
        id
    }

    /** Release the internal coroutine scope. */
    public fun close() {
        // REV-272: a replaced client would otherwise keep a foreground observer
        // alive and mint a session on every return alongside its successor.
        lifecycleCancel?.invoke()
        lifecycleCancel = null
        scope.cancel()
        persistPendingEvents()
    }

    // MARK: - Entitlements

    public suspend fun entitlements(): CustomerEntitlements {
        val cid = customerId()
        val nowMs = config.now()
        val rolledBack = updateWallClock(nowMs)

        // Soft TTL: a live snapshot this fresh is authoritative. A TTL of zero
        // disables the shortcut entirely (always-fetch).
        val ttlMs = config.entitlementsTtl.inWholeMilliseconds
        if (ttlMs > 0 && !rolledBack) {
            val entry = cacheEntry(cid)
            if (entry != null && nowMs - entry.fetchedAt <= ttlMs) {
                return entry.snapshot.copy(stale = false, fetchedAt = entry.fetchedAt)
            }
        }

        // In-flight coalescing: a screen full of gates shares one request.
        val deferred = mutex.withLock {
            inflight ?: scope.async { fetchEntitlements(cid, nowMs, rolledBack) }
                .also { inflight = it }
        }
        try {
            return deferred.await()
        } finally {
            mutex.withLock { if (inflight === deferred) inflight = null }
        }
    }

    /**
     * Network-only read — no TTL shortcut, no cache fallback. Throws on any
     * failure. The read-your-writes poll needs a genuinely fresh cursor.
     */
    private suspend fun fetchFreshEntitlements(
        cid: String,
        nowMs: Long,
        timeoutMs: Long? = null,
    ): CustomerEntitlements {
        var response: Response? = null
        val stored = config.storage.get(cacheKey(cid))?.let {
            runCatching { json.decodeFromString(SignedCacheEntry.serializer(), it) }.getOrNull()
        }
        val sentEtag = stored?.etag?.takeIf { cacheEntry(cid) != null }
        var raw = request(
            "GET", listOf("v1", "customers", cid, "entitlements"),
            timeoutMs = timeoutMs, ifNoneMatch = sentEtag,
        ) { response = it }
        val headers = response?.headers
        val notModified = sentEtag != null && response?.code == 304
        if (notModified) raw = stored?.body ?: raw
        val signedAt = headers?.get("Revnix-Signed-At")
        val signature = headers?.get("Revnix-Signature")
        if (signedAt == null || signature == null || !isValidSignature(raw, signedAt, signature, cid)) {
            if (notModified && stored != null) storeCacheEntry(stored.copy(etag = null), cid)
            throw RevnixError.BadResponse("unsigned or invalid entitlements signature")
        }
        val snapshot = decode(CustomerEntitlements.serializer(), raw)
            .copy(stale = false, fetchedAt = nowMs)
        val etag = (headers?.get("ETag") ?: stored?.etag.takeIf { notModified })?.takeIf { ETAG_FORMAT.matches(it) }
        storeCacheEntry(SignedCacheEntry(raw, signedAt, signature, nowMs, etag), cid)
        return snapshot
    }

    private suspend fun fetchEntitlements(
        cid: String,
        nowMs: Long,
        rolledBack: Boolean,
    ): CustomerEntitlements {
        val cached = cacheEntry(cid)
        try {
            return fetchFreshEntitlements(cid, nowMs, cached?.let { CACHED_ENTITLEMENTS_TIMEOUT_MS })
        } catch (err: RevnixError) {
            // Deliberate rejections rethrow: a kill-switch must not be
            // defeated by the cache.
            if (!err.isRetryable) throw err
            val entry = cached ?: throw err
            return applyOfflinePolicy(entry, nowMs, rolledBack)
        }
    }

    /**
     * Last cached snapshot with the offline policy applied; null when the
     * customer has never had a live read.
     */
    public fun cachedEntitlements(): CustomerEntitlements? {
        val cid = customerId()
        val nowMs = config.now()
        val entry = cacheEntry(cid) ?: return null
        return applyOfflinePolicy(entry, nowMs, updateWallClock(nowMs))
    }

    /** Gate helper: never throws. A transient failure answers from the offline cache; a deliberate rejection (401/403/404/409), an unknown id, or no cache answers false. */
    public suspend fun isEntitled(entitlementId: String): Boolean {
        val snapshot = try {
            entitlements()
        } catch (_: RevnixError) {
            null
        }
        return snapshot?.entitlements?.any { it.entitlementId == entitlementId && it.isActive }
            ?: false
    }

    /**
     * Read-your-writes: poll entitlements until the response's ledger cursor is
     * at least [seq], then return it. Resolves with the LAST read if the
     * schedule runs out or reads only come from the stale cache — it never
     * spins forever and never throws a timeout, so a slow ledger degrades to
     * "not unlocked yet" rather than an error the app has to handle.
     */
    public suspend fun waitForEntitlements(seq: Long): CustomerEntitlements {
        val cid = customerId()
        var last = entitlements()
        for (delayFor in config.readYourWritesDelays) {
            if (last.stale != true && last.cursor >= seq) return last
            // ±20% jitter: promo pushes synchronize a fleet's purchases, and
            // identical schedules keep every device's poll in lockstep against
            // our own rate limiter.
            delay(jittered(delayFor.inWholeMilliseconds))
            try {
                // TTL-bypassing: the point of this poll is a FRESH cursor, so
                // the soft TTL must not answer it from the last snapshot.
                last = fetchFreshEntitlements(cid, config.now())
            } catch (err: RevnixError) {
                // The server said exactly how long to back off — honor it
                // instead of fighting our own rate limiter.
                val retryAfter = (err as? RevnixError.RateLimited)?.retryAfterMs
                if (retryAfter != null && retryAfter > 0) delay(retryAfter)
                // Transient failure: keep the last read, let the schedule run.
            }
        }
        return last
    }

    private fun applyOfflinePolicy(
        entry: CacheEntry,
        nowMs: Long,
        rolledBack: Boolean,
    ): CustomerEntitlements {
        val snapshot = entry.snapshot
        val tooOld = nowMs - entry.fetchedAt > config.offlineMaxCacheAge.inWholeMilliseconds
        val entitlements = if (tooOld || rolledBack) {
            snapshot.entitlements.map { it.inactive() }
        } else {
            snapshot.entitlements.map { ent ->
                val expiresAt = ent.expiresAt
                if (ent.isActive && expiresAt != null && nowMs > expiresAt + EXPIRY_GRACE_MS) {
                    ent.inactive()
                } else {
                    ent
                }
            }
        }
        return snapshot.copy(
            entitlements = entitlements,
            stale = true,
            fetchedAt = entry.fetchedAt,
        )
    }

    // MARK: - Purchases

    public suspend fun registerPurchase(input: RegisterPurchaseInput): RegisterPurchaseResult {
        val cid = customerId()
        try {
            val result = postPurchase(input, cid)
            adoptMergedId(cid, result.customerId)
            removeQueued(queueKey(input))
            invalidatePlacements()
            return result
        } catch (err: RevnixError) {
            if (err.queuesPurchase) enqueue(input, cid)
            throw err
        }
    }

    private fun adoptMergedId(postedAs: String, canonical: String) {
        if (canonical == postedAs) return
        synchronized(identityLock) {
            if (config.storage.get(KEY_CUSTOMER_ID) == postedAs) config.storage.set(KEY_CUSTOMER_ID, canonical)
        }
    }

    /**
     * Drain the persisted queue. Safe to call on every launch/foreground — the
     * server dedupes on the shared purchaseKey. Returns the number delivered.
     */
    public suspend fun retryPendingPurchases(): Int {
        val cid = customerId()
        val now = config.now()
        var delivered = 0
        for (item in stampedQueuedItems(now)) {
            if (now - (item.queuedAt ?: now) > PURCHASE_MAX_AGE_MS) {
                removeQueued(item.key)
                diagnostic("retryPendingPurchases", "expired ${item.key}")
                continue
            }
            try {
                val buyer = item.customerId ?: cid
                adoptMergedId(buyer, postPurchase(item.toInput(), buyer).customerId)
                removeQueued(item.key)
                invalidatePlacements()
                delivered += 1
            } catch (err: RevnixError) {
                if (!err.queuesPurchase) {
                    removeQueued(item.key)
                    diagnostic("retryPendingPurchases", "dropped ${item.key}: ${err.message}")
                } else {
                    bgFailures += 1
                    diagnostic("retryPendingPurchases", "kept ${item.key}: ${err.message}")
                }
            }
        }
        return delivered
    }

    public fun pendingPurchaseCount(): Int = queuedItems().size

    private suspend fun postPurchase(
        input: RegisterPurchaseInput,
        cid: String,
    ): RegisterPurchaseResult {
        val body = buildJsonObject {
            put("customerId", JsonPrimitive(cid))
            put("source", JsonPrimitive(input.source.wire))
            put("token", JsonPrimitive(input.token))
            put("productId", JsonPrimitive(input.productId))
            put("transactionId", JsonPrimitive(input.transactionId))
            input.occurredAt?.let { put("occurredAt", JsonPrimitive(it)) }
            input.expiresAt?.let { put("expiresAt", JsonPrimitive(it)) }
            input.signedTransactionInfo?.let { put("signedTransactionInfo", JsonPrimitive(it)) }
            input.rawPayload?.let { put("rawPayload", it) }
            input.decisionId?.let { put("decisionId", JsonPrimitive(it)) }
        }
        val raw = request("POST", listOf("v1", "purchases"), body)
        return decode(RegisterPurchaseResult.serializer(), raw)
    }

    // MARK: - Placements & telemetry

    /**
     * A cached resolution for this customer, fetched after the last
     * [setAttributes] or a delivered purchase and up to 24 h old, answers
     * immediately and is refreshed in the background; otherwise the network
     * goes first.
     */
    public suspend fun resolvePlacement(key: String): PlacementResolution {
        freshCachedPlacement(key)?.let { cached ->
            scope.launch {
                try {
                    fetchPlacement(key)
                } catch (err: Throwable) {
                    if (err is CancellationException) throw err
                    if (err is RevnixError && !err.isRetryable) {
                        config.storage.remove(placementKey(key))
                        config.storage.remove(placementFetchedAtKey(key))
                    }
                    bgFailures += 1
                    diagnostic("resolvePlacement", err.message.orEmpty())
                }
            }
            return cached
        }
        try {
            return fetchPlacement(key)
        } catch (err: RevnixError) {
            if (!err.isRetryable) throw err
            val cached = config.storage.get(placementKey(key)) ?: throw err
            return runCatching { decode(PlacementResolution.serializer(), cached) }
                .getOrElse { throw err }
        }
    }

    /** Fetch [placementKeys] concurrently into the cache; returns the ones that resolved. */
    public suspend fun preload(placementKeys: List<String>): List<PlacementResolution> = coroutineScope {
        placementKeys.map { key ->
            async {
                try {
                    fetchPlacement(key)
                } catch (err: Throwable) {
                    if (err is CancellationException) throw err
                    diagnostic("preload", err.message.orEmpty())
                    null
                }
            }
        }.awaitAll().filterNotNull()
    }

    private suspend fun fetchPlacement(key: String): PlacementResolution {
        val cid = customerId()
        val query = mapOf("customer" to cid)
        val headers = deviceHeader?.let { mapOf("X-Revnix-Device" to it) }.orEmpty()
        val startedAt = config.now()
        val raw = request(
            "GET",
            listOf("v1", "placements", key, "offering"),
            query = query,
            headers = headers,
        )
        val resolution = decode(PlacementResolution.serializer(), raw)
        config.storage.set(placementKey(key), raw)
        config.storage.set(
            placementFetchedAtKey(key),
            json.encodeToString(PlacementFetch.serializer(), PlacementFetch(cid, startedAt)),
        )
        return resolution
    }

    private fun invalidatePlacements() {
        config.storage.set(KEY_PLACEMENTS_INVALIDATED_AT, config.now().toString())
    }

    @Serializable
    private data class PlacementFetch(val customerId: String, val fetchedAt: Long)

    private fun freshCachedPlacement(key: String): PlacementResolution? {
        val stamp = config.storage.get(placementFetchedAtKey(key))
            ?.let { runCatching { json.decodeFromString(PlacementFetch.serializer(), it) }.getOrNull() }
            ?: return null
        val invalidatedAt = config.storage.get(KEY_PLACEMENTS_INVALIDATED_AT)?.toLongOrNull() ?: Long.MIN_VALUE
        if (stamp.customerId != customerId() || stamp.fetchedAt <= invalidatedAt) return null
        if (config.now() - stamp.fetchedAt !in 0..PLACEMENT_CACHE_FRESH_MS) return null
        val raw = config.storage.get(placementKey(key)) ?: return null
        return runCatching { decode(PlacementResolution.serializer(), raw) }.getOrNull()
    }

    /**
     * REV-268: assemble the device facts once. `installedAt` is the first launch
     * this storage ever saw — written then, read back on every later one — and
     * `firstOpen` is true for the whole of that first session.
     */
    private fun buildDeviceHeader(): String? {
        val facts = config.device ?: return null
        val stored = config.storage.get(KEY_INSTALLED_AT)?.toLongOrNull()
        val installedAt: Long
        val firstOpen: Boolean
        if (stored != null && stored > 0) {
            installedAt = stored
            firstOpen = false
        } else {
            installedAt = config.now()
            firstOpen = true
            config.storage.set(KEY_INSTALLED_AT, installedAt.toString())
        }
        return facts.encodedHeader(SDK_VERSION, installedAt, firstOpen)
    }

    /** Fire-and-forget install beacon; once per customer id. */
    public suspend fun registerInstall(platform: String? = null, appVersion: String? = null) {
        postInstall(platform, appVersion)
        val source = config.advertisingId ?: return
        advertisingIdJob = scope.launch { reportAdvertisingId(source) }
    }

    private suspend fun reportAdvertisingId(source: suspend () -> String?) {
        val id = try {
            withTimeout(10_000) { source() }
        } catch (err: TimeoutCancellationException) {
            return
        } catch (err: CancellationException) {
            throw err
        } catch (err: Throwable) {
            diagnostic("advertisingId", err.message.orEmpty())
            return
        }
        val stored = config.storage.get(KEY_LAST_AD_ID)
        val payload = listOf(customerId(), id.orEmpty()).joinToString("\u0001")
        if (payload == stored || (id == null && stored == null)) return
        try {
            setAttributes(mapOf("gps_adid" to id))
            config.storage.set(KEY_LAST_AD_ID, payload)
        } catch (err: RevnixError) {
            bgFailures += 1
            diagnostic("advertisingId", err.message.orEmpty())
        }
    }

    private suspend fun postInstall(platform: String?, appVersion: String?) {
        val cid = customerId()
        if (config.storage.get(installReportedKey(cid)) != null) return
        val body = buildJsonObject {
            put("customerId", JsonPrimitive(cid))
            put("sdkVersion", JsonPrimitive(SDK_VERSION))
            platform?.let { put("platform", JsonPrimitive(it)) }
            appVersion?.let { put("appVersion", JsonPrimitive(it)) }
            config.device?.deviceKey?.let { put("deviceKey", JsonPrimitive(it)) }
            putIntegrity(cid)
        }
        try {
            val raw = request("POST", listOf("v1", "installs"), body)
            config.storage.set(installReportedKey(cid), "1")
            refreshAttribution()
            deliverDeferredDeepLink(decodeInstallResponse(raw)?.deferredDeepLink)
        } catch (err: RevnixError) {
            bgFailures += 1
            diagnostic("registerInstall", err.message.orEmpty())
        }
    }

    internal fun integrityNonce(customerId: String): String =
        Base64.getUrlEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(customerId.toByteArray(Charsets.UTF_8)))

    private suspend fun JsonObjectBuilder.putIntegrity(cid: String) {
        val source = config.deviceIntegrity ?: return
        val token = integrityToken(cid, source)
        if (token != null) {
            put(
                "integrity",
                buildJsonObject {
                    put("platform", JsonPrimitive("android"))
                    put("token", JsonPrimitive(token))
                },
            )
        } else {
            diagnostic("deviceIntegrity", "token unavailable")
        }
    }

    private suspend fun integrityToken(cid: String, source: suspend (String) -> String?): String? {
        val deferred = integrityMutex.withLock {
            val existing = integrityDeferred
            if (existing != null && integrityDeferredCid == cid) {
                existing
            } else {
                scope.async {
                    runCatching { withTimeoutOrNull(10_000) { source(integrityNonce(cid)) } }
                        .getOrNull()
                }.also {
                    integrityDeferred = it
                    integrityDeferredCid = cid
                }
            }
        }
        return deferred.await()
    }

    /**
     * Fire-and-forget install referrer report; safe to call late or twice.
     *
     * [source] names the store or network the referrer was read from. The
     * server accepts exactly `play`, `huawei`, `samsung`, `xiaomi`, `vivo`,
     * `meta` and `preinstall`, and refuses the report with a 400 on any other
     * value. Left null, the server records no source at all — it is never
     * assumed to be `play`.
     */
    public fun handleInstallReferrer(
        referrer: String,
        platform: String? = null,
        appVersion: String? = null,
        source: String? = null,
    ) {
        if (referrer.isBlank()) return
        scope.launch {
            try {
                val cid = customerId()
                val body = buildJsonObject {
                    put("customerId", JsonPrimitive(cid))
                    put("occurredAt", JsonPrimitive(config.now()))
                    put("sdkVersion", JsonPrimitive(SDK_VERSION))
                    put("installReferrer", JsonPrimitive(referrer.take(1024)))
                    platform?.let { put("platform", JsonPrimitive(it)) }
                    appVersion?.let { put("appVersion", JsonPrimitive(it)) }
                    source?.let { put("referrerSource", JsonPrimitive(it)) }
                    config.device?.deviceKey?.let { put("deviceKey", JsonPrimitive(it)) }
                    putIntegrity(cid)
                }
                val raw = request("POST", listOf("v1", "installs"), body)
                refreshAttribution()
                deliverDeferredDeepLink(decodeInstallResponse(raw)?.deferredDeepLink)
            } catch (err: Throwable) {
                bgFailures += 1
                diagnostic("handleInstallReferrer", err.message.orEmpty())
            }
        }
    }

    @Serializable
    private data class InstallResponse(val deferredDeepLink: DeferredDeepLinkPayload? = null)

    @Serializable
    private data class DeferredDeepLinkPayload(val url: String, val match: String)

    private fun decodeInstallResponse(raw: String): InstallResponse? =
        runCatching { json.decodeFromString(InstallResponse.serializer(), raw) }.getOrNull()

    private fun deliverDeferredDeepLink(link: DeferredDeepLinkPayload?) {
        if (link == null) return
        val handler = config.onDeferredDeepLink ?: return
        val match = when (link.match) {
            "exact" -> DeferredDeepLinkMatch.EXACT
            "probabilistic" -> DeferredDeepLinkMatch.PROBABILISTIC
            else -> return
        }
        val claimed = synchronized(deferredDeepLinkLock) {
            if (config.storage.get(KEY_DEFERRED_DEEP_LINK_DELIVERED) != null) {
                false
            } else {
                config.storage.set(KEY_DEFERRED_DEEP_LINK_DELIVERED, "1")
                true
            }
        }
        if (!claimed) return
        recordLastDeepLink(link.url)
        runCatching { handler(link.url, match) }
            .onFailure { diagnostic("onDeferredDeepLink", it.message.orEmpty()) }
    }

    /** Fire-and-forget impression beacon (feeds funnels + view conversions). */
    public suspend fun logPaywallShown(placementKey: String?, paywallId: String?) {
        logPaywallDisplay(placementKey, paywallId)
    }

    /**
     * The same beacon, returning the view id it generated (REV-252).
     *
     * Hand that id to [logPaywallClosed] when the customer dismisses THIS
     * display: the two events sharing one view id is what lets the ledger pair
     * a close with the display it ended, and the gap between their timestamps
     * is the customer's dwell on the screen. The id comes back even when
     * delivery fails — the caller's pairing must not depend on the network,
     * and the close beacon carries its own idempotency key.
     */
    public suspend fun logPaywallDisplay(
        placementKey: String?,
        paywallId: String?,
        decisionId: String? = null,
        priceShown: Double? = null,
        screenIndex: Int? = null,
        blockId: String? = null,
        durationMs: Long? = null,
        productsShown: List<PaywallProductShown>? = null,
    ): String {
        val viewId = UUID.randomUUID().toString().lowercase()
        if (placementKey == REVNIX_PREVIEW_PLACEMENT_KEY) return viewId
        // REV-272 LOOP GUARD: a display whose placement is one of the six came
        // FROM an implicit trigger, so its dismissal must not fire another one
        // — otherwise "show a win-back when a paywall is declined" hands the
        // customer the same screen until they force-quit. Recognised from the
        // placementKey the caller reports; a caller that reports none cannot be
        // protected here, which is why the server keeps its own same-paywall
        // backstop.
        if (implicitEnabled && placementKey != null &&
            RevnixImplicitPlacement.fromKey(placementKey) != null
        ) {
            implicitViewIds.add(viewId)
        }
        val body = buildJsonObject {
            put("customerId", JsonPrimitive(customerId()))
            put("viewId", JsonPrimitive(viewId))
            put("sdkVersion", JsonPrimitive(SDK_VERSION))
            placementKey?.let { put("placementKey", JsonPrimitive(it)) }
            paywallId?.let { put("paywallId", JsonPrimitive(it)) }
            decisionId?.let { put("decisionId", JsonPrimitive(it)) }
            priceShown?.takeIf { it.isFinite() && it >= 0 }?.let { put("priceShown", JsonPrimitive(it)) }
            screenIndex?.let { put("screenIndex", JsonPrimitive(it)) }
            blockId?.let { put("blockId", JsonPrimitive(it)) }
            durationMs?.let { put("durationMs", JsonPrimitive(it)) }
            productsShown?.takeIf { it.isNotEmpty() }?.let { list ->
                put("productsShown", buildJsonArray {
                    list.take(20).forEach { p ->
                        add(buildJsonObject {
                            put("productId", JsonPrimitive(p.productId))
                            p.priceLabel?.let { put("priceLabel", JsonPrimitive(it.take(64))) }
                            p.amountMinor?.let { put("amountMinor", JsonPrimitive(it)) }
                            p.currency?.let { put("currency", JsonPrimitive(it)) }
                        })
                    }
                })
            }
        }
        try {
            request("POST", listOf("v1", "paywalls", "viewed"), body)
        } catch (err: RevnixError) {
            bgFailures += 1
            diagnostic("logPaywallShown", err.message.orEmpty())
        }
        return viewId
    }

    /**
     * Fire-and-forget dismissal beacon (REV-252) — the other half of a
     * display's life. Idempotent per view id, exactly like the view report.
     *
     * Pass the id [logPaywallDisplay] returned for this display.
     *
     * A close is a DECLINE. Do not report one for a display that ended in a
     * purchase — with implicit placements on, a close is also the
     * `paywall_decline` moment, and a win-back offer seconds after a successful
     * purchase is the one thing an operator never means. `RevnixPaywallView`
     * only reports its close affordances, never a purchase-driven dismissal.
     */
    public suspend fun logPaywallClosed(
        viewId: String,
        placementKey: String?,
        paywallId: String?,
        decisionId: String? = null,
        priceShown: Double? = null,
        screenIndex: Int? = null,
        blockId: String? = null,
        durationMs: Long? = null,
    ) {
        if (placementKey == REVNIX_PREVIEW_PLACEMENT_KEY) return
        val body = buildJsonObject {
            put("customerId", JsonPrimitive(customerId()))
            put("viewId", JsonPrimitive(viewId))
            put("sdkVersion", JsonPrimitive(SDK_VERSION))
            placementKey?.let { put("placementKey", JsonPrimitive(it)) }
            paywallId?.let { put("paywallId", JsonPrimitive(it)) }
            decisionId?.let { put("decisionId", JsonPrimitive(it)) }
            priceShown?.takeIf { it.isFinite() && it >= 0 }?.let { put("priceShown", JsonPrimitive(it)) }
            screenIndex?.let { put("screenIndex", JsonPrimitive(it)) }
            blockId?.let { put("blockId", JsonPrimitive(it)) }
            durationMs?.let { put("durationMs", JsonPrimitive(it)) }
        }
        try {
            request("POST", listOf("v1", "paywalls", "closed"), body)
        } catch (err: RevnixError) {
            bgFailures += 1
            diagnostic("logPaywallClosed", err.message.orEmpty())
        }
        // REV-272: the dismissal IS the `paywall_decline` moment. No second
        // ledger event — the server reuses the paywall.closed just reported —
        // so this is only the resolve that decides what is attached to it.
        fireImplicitFromPaywall(RevnixImplicitPlacement.PAYWALL_DECLINE, viewId, paywallId)
    }


    /**
     * Report one of the six paywall interactions (REV-263) — what the customer
     * DID on a display, between the [logPaywallDisplay] that opened it and the
     * [logPaywallClosed] (or purchase) that ended it.
     *
     * Fire-and-forget like the other beacons: never throws. Queued on device
     * and sent in batches; see [flushEvents].
     *
     * [viewId] is the id [logPaywallDisplay] returned for THIS display.
     * Passing it is what threads the whole life of one impression together and
     * puts the event on the paywall's own analytics row.
     *
     * `RevnixPaywallView` reports [RevnixPaywallEvent.Selected],
     * [RevnixPaywallEvent.PurchaseStarted], [RevnixPaywallEvent.Restore] and a
     * no-products [RevnixPaywallEvent.Error] for you. The purchase OUTCOME is
     * yours: only your app performs the Play Billing call, so report
     * [RevnixPaywallEvent.PurchaseAbandoned] / [RevnixPaywallEvent.PurchaseFailed]
     * from your own `BillingResult` handling (`USER_CANCELED` is an
     * abandonment, anything else is a failure).
     *
     * [eventId] is the idempotency key and defaults to [viewId], which caps
     * the report at one per display per event. Pass one per occurrence — and
     * reuse it across your own retries — to record each occurrence.
     */
    public suspend fun logPaywallEvent(
        event: RevnixPaywallEvent,
        viewId: String,
        placementKey: String? = null,
        paywallId: String? = null,
        productId: String? = null,
        code: String? = null,
        message: String? = null,
        eventId: String? = null,
        decisionId: String? = null,
        priceShown: Double? = null,
        screenIndex: Int? = null,
        blockId: String? = null,
        durationMs: Long? = null,
    ) {
        if (placementKey == REVNIX_PREVIEW_PLACEMENT_KEY) return
        val body = buildJsonObject {
            put("customerId", JsonPrimitive(customerId()))
            put("viewId", JsonPrimitive(viewId))
            put("event", JsonPrimitive(event.wireName))
            put("sdkVersion", JsonPrimitive(SDK_VERSION))
            put("eventId", JsonPrimitive(eventId ?: viewId))
            put("occurredAt", JsonPrimitive(config.now()))
            placementKey?.let { put("placementKey", JsonPrimitive(it)) }
            paywallId?.let { put("paywallId", JsonPrimitive(it)) }
            productId?.let { put("productId", JsonPrimitive(it)) }
            code?.let { put("code", JsonPrimitive(it)) }
            // The server bounds `message` at 1024; trimming here keeps a long
            // localized store error from turning the whole report into a 400.
            message?.let { put("message", JsonPrimitive(it.take(1024))) }
            decisionId?.let { put("decisionId", JsonPrimitive(it)) }
            priceShown?.takeIf { it.isFinite() && it >= 0 }?.let { put("priceShown", JsonPrimitive(it)) }
            screenIndex?.let { put("screenIndex", JsonPrimitive(it)) }
            blockId?.let { put("blockId", JsonPrimitive(it)) }
            durationMs?.let { put("durationMs", JsonPrimitive(it)) }
        }
        enqueueEvent(PAYWALL_EVENTS_PATH, body)
        // REV-272: backing out of the store sheet is the `transaction_abandon`
        // moment. Reuses the paywall.purchase_abandoned just reported.
        if (event == RevnixPaywallEvent.PurchaseAbandoned) {
            fireImplicitFromPaywall(
                RevnixImplicitPlacement.TRANSACTION_ABANDON,
                viewId,
                paywallId,
            )
        }
    }

    /**
     * Report impression-level ad revenue from your mediation SDK's paid-event
     * callback (AdMob `OnPaidEventListener`, AppLovin MAX `onAdRevenuePaid`).
     * Fire-and-forget like the other beacons: never throws.
     */
    public suspend fun logAdRevenue(
        revenue: Double,
        currency: String,
        network: String? = null,
        mediation: String? = null,
        adUnit: String? = null,
        placement: String? = null,
        format: String? = null,
        eventId: String? = null,
    ) {
        if (!revenue.isFinite() || revenue <= 0) {
            diagnostic("logAdRevenue", "revenue must be a finite value > 0")
            return
        }
        val body = buildJsonObject {
            put("customerId", JsonPrimitive(customerId()))
            put("revenue", JsonPrimitive(revenue))
            put("currency", JsonPrimitive(currency.take(100)))
            put("sdkVersion", JsonPrimitive(SDK_VERSION))
            network?.let { put("network", JsonPrimitive(it.take(100))) }
            mediation?.let { put("mediation", JsonPrimitive(it.take(100))) }
            adUnit?.let { put("adUnit", JsonPrimitive(it.take(100))) }
            placement?.let { put("placement", JsonPrimitive(it.take(100))) }
            format?.let { put("format", JsonPrimitive(it.take(100))) }
            eventId?.let { put("eventId", JsonPrimitive(it.take(100))) }
        }
        try {
            request("POST", listOf("v1", "ad-revenue"), body)
        } catch (err: RevnixError) {
            bgFailures += 1
            diagnostic("logAdRevenue", err.message.orEmpty())
        }
    }

    /**
     * Report a custom in-app event by name, with optional flat properties.
     * Not for purchases — those stay on [registerPurchase].
     * Fire-and-forget like the other beacons: never throws. Queued on device
     * and sent in batches; see [flushEvents].
     */
    public suspend fun track(
        event: String,
        properties: Map<String, Any?>? = null,
        eventId: String? = null,
    ) {
        if (!TRACK_EVENT_NAME_REGEX.matches(event)) {
            diagnostic("track", "event must match ^[a-z0-9_]{1,64}$")
            return
        }
        val body = buildJsonObject {
            put("customerId", JsonPrimitive(customerId()))
            put("event", JsonPrimitive(event))
            put("eventId", JsonPrimitive(eventId ?: UUID.randomUUID().toString().lowercase()))
            put("occurredAt", JsonPrimitive(config.now()))
            properties?.takeIf { it.isNotEmpty() }?.let { props ->
                put(
                    "properties",
                    buildJsonObject {
                        for ((key, value) in props) {
                            when (value) {
                                is String -> put(key, JsonPrimitive(value))
                                is Boolean -> put(key, JsonPrimitive(value))
                                is Number -> if (value.toDouble().isFinite()) put(key, JsonPrimitive(value))
                                else -> Unit
                            }
                        }
                    },
                )
            }
        }
        enqueueEvent(TRACK_EVENTS_PATH, body)
    }

    /**
     * Send every queued [track] and [logPaywallEvent] event now. Also runs on
     * its own: when 20 are queued, 10 s after an event is queued, when the app
     * goes to the background, and shortly after launch. Never throws; after a
     * transient failure the queue is kept and no flush runs for 30 s.
     */
    public suspend fun flushEvents() {
        eventFlushMutex.withLock {
            val now = config.now()
            if (now < eventRetryAt) {
                armFlushTimer(eventRetryAt - now)
                return
            }
            val snapshot = synchronized(eventQueueLock) { queuedEvents().toList() }
            for ((path, items) in snapshot.groupBy { it.path }) {
                for (chunk in items.chunked(EVENT_BATCH_MAX)) {
                    val body = buildJsonObject { put("events", JsonArray(chunk.map { it.body })) }
                    try {
                        val raw = request("POST", path.split('/'), body)
                        reportRejectedEvents(decode(EventBatchResponse.serializer(), raw).results, chunk)
                    } catch (err: RevnixError) {
                        bgFailures += 1
                        if (err.isRetryable) {
                            eventRetryAt = config.now() + EVENT_RETRY_HOLD_MS
                            diagnostic("eventQueue", "kept ${snapshot.size}: ${err.message}")
                            return
                        }
                        diagnostic("eventQueue", "dropped ${chunk.size}: ${err.message}")
                    }
                    removeEvents(chunk)
                }
            }
        }
    }

    /**
     * PT11: forward an MMP's attribution callback (Adjust, AppsFlyer, …) so
     * Revnix credits revenue to the right network/campaign.
     * Fire-and-forget like the other beacons: never throws.
     */
    public suspend fun setAttribution(
        provider: String,
        network: String,
        campaign: String? = null,
        adGroup: String? = null,
        creative: String? = null,
    ) {
        val payload = listOf(provider, network, campaign.orEmpty(), adGroup.orEmpty(), creative.orEmpty())
            .joinToString("\u0001")
        if (config.storage.get(KEY_LAST_ATTRIBUTION) == payload) return
        val cid = customerId()
        val body = buildJsonObject {
            put("customerId", JsonPrimitive(cid))
            put("provider", JsonPrimitive(provider.take(100)))
            put("network", JsonPrimitive(network.take(100)))
            put("sdkVersion", JsonPrimitive(SDK_VERSION))
            campaign?.let { put("campaign", JsonPrimitive(it.take(100))) }
            adGroup?.let { put("adGroup", JsonPrimitive(it.take(100))) }
            creative?.let { put("creative", JsonPrimitive(it.take(100))) }
            putIntegrity(cid)
        }
        try {
            request("POST", listOf("v1", "attribution"), body)
            config.storage.set(KEY_LAST_ATTRIBUTION, payload)
        } catch (err: RevnixError) {
            bgFailures += 1
            diagnostic("setAttribution", err.message.orEmpty())
        }
    }

    /**
     * Register this device's push token for uninstall measurement: Revnix
     * sends a daily silent probe and records `app.uninstalled` when
     * APNs/FCM report the token dead. iOS/Android only, fire-and-forget.
     */
    public suspend fun setPushToken(token: String) {
        val trimmed = token.trim()
        if (trimmed.isEmpty()) return
        val payload = listOf(customerId(), trimmed).joinToString("\u0001")
        if (config.storage.get(KEY_LAST_PUSH_TOKEN) == payload) return
        val body = buildJsonObject {
            put("customerId", JsonPrimitive(customerId()))
            put("platform", JsonPrimitive("android"))
            put("token", JsonPrimitive(trimmed))
            put("sdkVersion", JsonPrimitive(SDK_VERSION))
        }
        try {
            request("POST", listOf("v1", "push-token"), body)
            config.storage.set(KEY_LAST_PUSH_TOKEN, payload)
        } catch (err: RevnixError) {
            bgFailures += 1
            diagnostic("setPushToken", err.message.orEmpty())
        }
    }

    /**
     * Set attributes on the current customer (REV-033 v2). Attributes are what
     * A/B-test audiences target — set `country`, `app_version`, `locale`, or
     * any custom key you want to segment on. A null value deletes the key.
     *
     * Throws, unlike the fire-and-forget beacons: the next placement resolve
     * may depend on these, so a silent failure would look like broken
     * targeting. `email` and `username` are reserved (secret key only), and an
     * attribute your backend already set cannot be changed from a device.
     */
    // MARK: - Implicit placements (REV-272)

    /**
     * Begin watching for the six implicit moments. Called automatically from
     * `init` when implicit placements are on.
     *
     * A cold start is always both a launch AND a session — an operator who
     * configured only `session_start` still wants the first one — and it is an
     * install too when this launch minted the customer id. The three run in
     * order, most specific first, and only the first that resolves to a paywall
     * is handed to the host. All are still REPORTED — a launch is a launch
     * whether or not a paywall showed — but an app that configured all three
     * must not have three paywalls pushed onto its first frame.
     */
    private suspend fun startImplicitPlacements() {
        val sessionExtra = consumePreviousSessionMs()
        // Subscribed BEFORE the batch, which can take a full network timeout
        // when offline: a customer who backgrounds the app during that window
        // and comes back an hour later is a session, and missing the
        // background transition would lose it.
        subscribeLifecycle()

        // `customerId()` is what sets mintedThisLaunch, so it runs first.
        customerId()
        val moments = buildList {
            if (mintedThisLaunch) add(RevnixImplicitPlacement.APP_INSTALL)
            add(RevnixImplicitPlacement.APP_LAUNCH)
            add(RevnixImplicitPlacement.SESSION_START)
        }
        val batch = scope.async {
            var presented = false
            for (placement in moments) {
                val extra = if (placement == RevnixImplicitPlacement.SESSION_START) sessionExtra else null
                val shown = fireImplicit(placement, extra, present = !presented)
                presented = presented || shown
            }
            presented
        }
        launchBatch = batch
        batch.await()
        launchBatch = null
    }

    private fun subscribeLifecycle() {
        val lifecycle = config.lifecycle ?: return
        lifecycleCancel = runCatching {
            lifecycle.onStateChange { state ->
                if (state == RevnixAppState.BACKGROUND) {
                    persistPendingEvents()
                    scope.launch { flushEvents() }
                }
                if (implicitEnabled) onAppState(state)
            }
        }.getOrElse {
            diagnostic("lifecycleSubscribe", it.message.orEmpty())
            null
        }
    }

    private fun onAppState(state: RevnixAppState) {
        when (state) {
            RevnixAppState.BACKGROUND -> {
                // First report wins: a platform that repeats "background" (a
                // paused Activity re-reporting) must not keep resetting the
                // clock forward.
                if (lastBackgroundAt == null) {
                    val now = config.now()
                    lastBackgroundAt = now
                    config.storage.set(KEY_LAST_BACKGROUND_AT, now.toString())
                }
            }
            RevnixAppState.FOREGROUND -> {
                // A foreground with no background before it is the launch
                // itself, which the batch already counted.
                val since = lastBackgroundAt ?: return
                lastBackgroundAt = null
                // An app switch is not a session.
                if (config.now() - since >= config.sessionTimeoutMs) {
                    val extra = consumePreviousSessionMs()
                    scope.launch {
                        // A new session is also when the memoised config is
                        // re-asked: the server promises an operator's change
                        // shows up within ~30 s, and a process backgrounded for
                        // days would otherwise keep firing a moment the operator
                        // turned off — or never fire one they turned on — until
                        // the next cold start.
                        implicitMutex.withLock { implicitConfigJob = null }
                        fireImplicit(RevnixImplicitPlacement.SESSION_START, extra)
                    }
                }
            }
        }
    }

    /**
     * Hand the SDK the URL that opened your app, from wherever you already
     * receive it (`Intent.getData()` in `onCreate` / `onNewIntent`).
     *
     * This is the one implicit moment the SDK cannot see for itself — the URL
     * goes to your Activity, and an SDK intercepting it would be fighting your
     * navigation. An ordinary link is always reported to the server so its
     * `link.*` attribution facts land on the customer; a paywall presents
     * only if implicit placements are on AND `deeplink_open` is configured on
     * the dashboard. Delivered on the first frame, while the cold-start batch
     * is still deciding what to show, it waits for the batch and presents
     * only if the batch showed nothing — the moment is reported either way.
     *
     * A dashboard QR/link preview (`<scheme>://revnix-preview?revnix_preview=<token>`,
     * scanned or tapped) is recognised here too and is always presented —
     * `deeplink_open` never fires for it, and it never reports the ledger
     * event `deeplink_open` does. `onImplicitPaywall`'s trigger carries
     * `RevnixImplicitPlacement.DEEPLINK_OPEN` (a deep link is what opened the
     * app); `resolution.placementKey` is [REVNIX_PREVIEW_PLACEMENT_KEY] and
     * `resolution.preview` is true, which is how a host tells a preview apart
     * from a real deep-link paywall.
     */
    public suspend fun handleDeepLink(url: String) {
        val previewToken = PREVIEW_TOKEN_REGEX.find(url)?.groupValues?.get(1)
        if (previewToken != null) {
            presentPreview(previewToken)
            return
        }
        recordLastDeepLink(url)
        val present = launchBatch?.let { !it.await() } ?: true
        fireImplicit(
            RevnixImplicitPlacement.DEEPLINK_OPEN,
            buildJsonObject { put("url", JsonPrimitive(redactDeepLink(url).take(1024))) },
            present = present,
        )
    }

    /** Last deep link [handleDeepLink] or a delivered deferred link recorded; null when none, or the stored value is malformed. Never throws. */
    public fun getLastDeepLink(): LastDeepLink? {
        return runCatching {
            config.storage.get(KEY_LAST_DEEP_LINK)?.let { json.decodeFromString(LastDeepLink.serializer(), it) }
        }.getOrNull()
    }

    /**
     * AT11: the install-attribution verdict for this customer — null when none
     * has been recorded yet (a normal cold-start race, the server's
     * `installMatch: "unknown"`) or when the read fails.
     *
     * Fetches fresh on every call rather than caching in memory: the point is
     * to answer with whatever the server currently believes. A CHANGED answer
     * also reaches [RevnixConfig.onAttribution], so a host that only wants
     * updates need not call this at all. Never throws.
     */
    public suspend fun getAttribution(): RevnixAttribution? {
        return try {
            val raw = request("GET", listOf("v1", "customers", customerId(), "attribution"))
            val match = runCatching {
                json.parseToJsonElement(raw).jsonObject["installMatch"]?.jsonPrimitive?.contentOrNull
            }.getOrNull()
            if (match == "unknown") return null
            val attribution = decode(RevnixAttribution.serializer(), raw)
            deliverAttribution(attribution)
            attribution
        } catch (err: Throwable) {
            if (err is CancellationException) throw err
            bgFailures += 1
            diagnostic("getAttribution", err.message.orEmpty())
            null
        }
    }

    private fun refreshAttribution() {
        if (config.onAttribution == null) return
        scope.launch { getAttribution() }
    }

    private fun deliverAttribution(attribution: RevnixAttribution) {
        val serialized = json.encodeToString(RevnixAttribution.serializer(), attribution)
        val cached = runCatching { config.storage.get(KEY_ATTRIBUTION) }
            .onFailure { diagnostic("onAttribution", it.message.orEmpty()) }
            .getOrNull()
        if (cached == serialized) return
        runCatching { config.storage.set(KEY_ATTRIBUTION, serialized) }
            .onFailure { diagnostic("onAttribution", it.message.orEmpty()) }
        val handler = config.onAttribution ?: return
        runCatching { handler(attribution) }
            .onFailure { diagnostic("onAttribution", it.message.orEmpty()) }
    }

    private fun recordLastDeepLink(url: String) {
        runCatching {
            config.storage.set(
                KEY_LAST_DEEP_LINK,
                json.encodeToString(LastDeepLink.serializer(), LastDeepLink(url, config.now())),
            )
        }
    }

    /**
     * Unwrap a link an email service provider (Mailchimp, SendGrid, …)
     * rewrote through its own click-tracking domain, e.g.
     * `https://click.mailchimp.com/track/abc` back into
     * `com.voigu.app://promo?utm_source=email&utm_campaign=summer50`. Route on
     * the result and hand it to [handleDeepLink]; the result may still be an
     * http(s) URL when the chain could not be unwrapped, so check its scheme
     * before routing. On any failure, or an input the server would reject
     * (blank, over 1024 characters, or not http/https), the input is returned
     * unchanged with no request sent.
     */
    public suspend fun resolveDeepLink(url: String): String {
        val isHttp = url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)
        if (url.length > 1024 || !isHttp) return url
        return try {
            val raw = request("GET", listOf("v1", "links", "resolve"), query = mapOf("url" to url))
            val resolved = json.parseToJsonElement(raw).jsonObject["url"]?.jsonPrimitive?.contentOrNull
            if (resolved.isNullOrBlank()) url else resolved
        } catch (err: Throwable) {
            if (err is CancellationException) throw err
            bgFailures += 1
            diagnostic("resolveDeepLink", err.message.orEmpty())
            url
        }
    }

    private suspend fun presentPreview(token: String) {
        launchBatch?.await()
        try {
            val raw = request("GET", listOf("v1", "paywalls", "preview", token))
            val resolution = decodePreviewResolution(raw)
            config.onImplicitPaywall?.invoke(
                RevnixImplicitTrigger(
                    placement = RevnixImplicitPlacement.DEEPLINK_OPEN,
                    resolution = resolution,
                ),
            )
        } catch (err: Throwable) {
            bgFailures += 1
            diagnostic("preview", err.message.orEmpty())
        }
    }

    private fun decodePreviewResolution(raw: String): PlacementResolution {
        val obj = json.parseToJsonElement(raw).jsonObject
        val patched = JsonObject(
            obj + mapOf(
                "status" to JsonPrimitive("ok"),
                "revision" to (obj["revision"]?.takeUnless { it is JsonNull } ?: JsonPrimitive(0)),
                "offering" to (
                    obj["offering"]?.takeUnless { it is JsonNull } ?: buildJsonObject {
                        put("offeringId", JsonPrimitive(""))
                        put("displayName", JsonPrimitive(""))
                    }
                ),
            )
        )
        return json.decodeFromJsonElement(PlacementResolution.serializer(), patched).copy(preview = true)
    }

    /** Which of the six this app has configured. See [implicitConfigJob]. */
    private suspend fun implicitConfig(): Set<String> = remoteConfig().first

    /**
     * Feature flags from Settings → Flags in the dashboard, read once per
     * launch from the same `/v1/config` fetch as implicit placements. Empty
     * when the server has none or the fetch failed. Never throws.
     */
    public suspend fun flags(): Map<String, JsonPrimitive> = remoteConfig().second

    public suspend fun cancelReasons(): List<CancelReason> = remoteConfig().third

    private suspend fun remoteConfig(): Triple<Set<String>, Map<String, JsonPrimitive>, List<CancelReason>> {
        val job = implicitMutex.withLock {
            implicitConfigJob ?: run {
                // Inside the hold after a failure: answer "none" without a
                // request.
                if (config.now() < implicitConfigRetryAt) return Triple(emptySet(), emptyMap(), emptyList())
                scope.async {
                    // The id does not change the answer — this route is
                    // customer-independent — it only picks the server's
                    // rate-limit bucket, so one busy app cannot 429 its own
                    // fleet off the feature.
                    val raw = request(
                        "GET",
                        listOf("v1", "config"),
                        query = mapOf("customer" to customerId()),
                    )
                    val obj = json.parseToJsonElement(raw).jsonObject
                    val placements = obj["implicitPlacements"]?.let { element ->
                        decode(stringListSerializer, element.toString()).toSet()
                    } ?: emptySet()
                    val flags = (obj["flags"] as? JsonObject)
                        ?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.takeIf { it !is JsonNull }?.let { k to it } }
                        ?.toMap() ?: emptyMap()
                    val cancelReasons = (obj["cancelReasons"] as? JsonArray).orEmpty().mapNotNull { element ->
                        val reason = element as? JsonObject ?: return@mapNotNull null
                        val id = (reason["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                        val label = (reason["label"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                        if (id == null || !CANCEL_REASON_ID_REGEX.matches(id) || label.isNullOrBlank()) return@mapNotNull null
                        val placementKey = (reason["placementKey"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                        CancelReason(id, label, placementKey?.takeIf { it.isNotBlank() })
                    }
                    Triple(placements, flags, cancelReasons)
                }.also { implicitConfigJob = it }
            }
        }
        return try {
            job.await()
        } catch (err: Throwable) {
            implicitMutex.withLock { if (implicitConfigJob === job) implicitConfigJob = null }
            implicitConfigRetryAt = config.now() + IMPLICIT_CONFIG_RETRY_HOLD_MS
            bgFailures += 1
            diagnostic("implicitConfig", err.message.orEmpty())
            Triple(emptySet(), emptyMap(), emptyList())
        }
    }

    private fun consumePreviousSessionMs(): JsonObject? {
        val started = config.storage.get(KEY_SESSION_STARTED_AT)?.toLongOrNull()
        val lastBg = config.storage.get(KEY_LAST_BACKGROUND_AT)?.toLongOrNull()
        val extra = if (started != null && lastBg != null && lastBg >= started) {
            buildJsonObject { put("previousSessionMs", JsonPrimitive(lastBg - started)) }
        } else {
            null
        }
        config.storage.set(KEY_SESSION_STARTED_AT, config.now().toString())
        config.storage.remove(KEY_LAST_BACKGROUND_AT)
        return extra
    }

    /**
     * Report one implicit moment and present whatever it resolves to. Returns
     * true when a paywall was handed to the host. `present` false still reports
     * the moment (its ledger event is a fact either way) but hands nothing over
     * — how the launch batch keeps a cold start to ONE paywall. Never throws:
     * this runs on a launch and on every return to the foreground.
     */
    private suspend fun fireImplicit(
        placement: RevnixImplicitPlacement,
        extra: JsonObject? = null,
        present: Boolean = true,
    ): Boolean {
        val resolve = implicitEnabled && placement.key in implicitConfig()
        if (!resolve && placement != RevnixImplicitPlacement.DEEPLINK_OPEN) return false

        val body = buildJsonObject {
            put("customerId", JsonPrimitive(customerId()))
            put("placement", JsonPrimitive(placement.key))
            // One id per occurrence: retries of the same launch are absorbed, a
            // genuine second launch counts separately. Required server-side for
            // the three moments that append an event.
            put("occurrenceId", JsonPrimitive(UUID.randomUUID().toString().lowercase()))
            put("occurredAt", JsonPrimitive(config.now()))
            put("sdkVersion", JsonPrimitive(SDK_VERSION))
            if (!resolve) put("resolve", JsonPrimitive(false))
            extra?.forEach { (k, v) -> put(k, v) }
        }
        val headers = deviceHeader?.let { mapOf("X-Revnix-Device" to it) }.orEmpty()
        return try {
            val raw = request(
                "POST",
                listOf("v1", "placements", "triggered"),
                body,
                headers = headers,
            )
            // The route's own body shape, read before the strict decode: an
            // unconfigured moment answers 200 with `paywall: null` and no
            // `status`/`revision` at all — a normal state, not a decode
            // failure to count against the server.
            val obj = json.parseToJsonElement(raw).jsonObject
            val resolved = obj["status"]?.jsonPrimitive?.contentOrNull == "ok" &&
                obj["paywall"] != null && obj["paywall"] !is JsonNull
            if (!resolved || !present || !resolve) return false
            val resolution = decode(PlacementResolution.serializer(), raw)
            config.onImplicitPaywall?.invoke(
                RevnixImplicitTrigger(placement = placement, resolution = resolution),
            )
            true
        } catch (err: Throwable) {
            bgFailures += 1
            diagnostic("implicit:${placement.key}", err.message.orEmpty())
            false
        }
    }

    /**
     * The two moments that happen ON a paywall, with the loop guard applied.
     * `fromPaywallId` travels so the server can refuse to hand back the very
     * paywall being dismissed.
     */
    private suspend fun fireImplicitFromPaywall(
        placement: RevnixImplicitPlacement,
        viewId: String,
        paywallId: String?,
    ) {
        if (!implicitEnabled) return
        // One hop, never a chain: this display was itself implicit.
        if (viewId in implicitViewIds) return
        fireImplicit(
            placement,
            buildJsonObject {
                put("fromViewId", JsonPrimitive(viewId))
                paywallId?.let { put("fromPaywallId", JsonPrimitive(it)) }
            },
        )
    }


    public suspend fun setAttributes(attributes: Map<String, Any?>) {
        val body = buildJsonObject {
            put(
                "attributes",
                buildJsonObject {
                    attributes.forEach { (key, value) ->
                        put(
                            key,
                            when (value) {
                                null -> JsonNull
                                is Number -> JsonPrimitive(value)
                                is String -> JsonPrimitive(value)
                                else -> throw IllegalArgumentException(
                                    "Attribute \"$key\" must be a String, Number, or null")
                            },
                        )
                    }
                },
            )
        }
        request("POST", listOf("v1", "customers", customerId(), "attributes"), body)
        invalidatePlacements()
    }

    /**
     * Starts a Stripe Checkout session for [productId] and returns its URL. The
     * SDK does not open it: show it in a Custom Tab. Selling digital goods
     * through a web checkout inside an Android app is subject to Google Play
     * rules.
     */
    public suspend fun checkout(productId: String, successUrl: String, cancelUrl: String): String {
        require(productId.isNotEmpty()) { "productId must not be empty" }
        require(successUrl.isNotEmpty()) { "successUrl must not be empty" }
        require(cancelUrl.isNotEmpty()) { "cancelUrl must not be empty" }
        val body = buildJsonObject {
            put("customerId", JsonPrimitive(customerId()))
            put("productId", JsonPrimitive(productId))
            put("successUrl", JsonPrimitive(successUrl))
            put("cancelUrl", JsonPrimitive(cancelUrl))
        }
        val reply = decode(JsonObject.serializer(), request("POST", listOf("v1", "checkout"), body))
        return reply["url"]?.jsonPrimitive?.content ?: throw RevnixError.BadResponse()
    }

    /**
     * Gives a purchase made on a Revnix paywall link to the current customer.
     * Pass the link your app was opened with (the link's Open button adds
     * `revnix_web=<code>` to your app link) or the bare code. Returns false
     * when it carries no Revnix code. A 404 (the payment has not reached
     * Revnix yet) is retried on [RevnixConfig.readYourWritesDelays] before it
     * is thrown; a 409 means another customer already redeemed the code.
     */
    public suspend fun redeemWebPurchase(linkOrCode: String): Boolean {
        val code = webPurchaseCode(linkOrCode) ?: return false
        val cid = customerId()
        val body = buildJsonObject {
            put("customerId", JsonPrimitive(cid))
            put("code", JsonPrimitive(code))
        }
        var reply: JsonObject? = null
        for (delayFor in config.readYourWritesDelays + null) {
            try {
                reply = decode(JsonObject.serializer(), request("POST", listOf("v1", "web-purchases", "redeem"), body))
                break
            } catch (err: RevnixError.NotFound) {
                if (delayFor == null) throw err
                delay(jittered(delayFor.inWholeMilliseconds))
            }
        }
        val result = reply ?: return false
        val canonical = result["customerId"]?.jsonPrimitive?.content ?: throw RevnixError.BadResponse()
        adoptMergedId(cid, canonical)
        invalidatePlacements()
        val seq = result["seq"]?.jsonPrimitive?.longOrNull
        if (seq != null && config.readYourWritesDelays.isNotEmpty()) {
            try {
                waitForEntitlements(seq)
            } catch (err: RevnixError) {
                diagnostic("redeemWebPurchase", err.toString())
            }
        }
        return true
    }

    // MARK: - Transport

    private suspend fun request(
        method: String,
        segments: List<String>,
        body: JsonObject? = null,
        query: Map<String, String> = emptyMap(),
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long? = null,
        ifNoneMatch: String? = null,
        onResponse: ((Response) -> Unit)? = null,
    ): String = withContext(Dispatchers.IO) {
        val url = config.baseUrl.toHttpUrl().newBuilder().apply {
            segments.forEach { addPathSegment(it) }
            query.forEach { (name, value) -> addQueryParameter(name, value) }
        }.build()

        val builder = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${config.apiKey}")
            .header("X-Revnix-SDK", "revnix-kotlin/$SDK_VERSION")
        headers.forEach { (name, value) -> builder.header(name, value) }
        ifNoneMatch?.let { builder.header("If-None-Match", it) }

        if (bgFailures > 0) {
            // Server-visible client pain with zero app wiring.
            builder.header("X-Revnix-Bg-Failures", bgFailures.toString())
            bgFailures = 0
        }

        if (body != null) {
            builder.method(
                method,
                json.encodeToString(JsonObject.serializer(), body)
                    .toRequestBody("application/json".toMediaType()),
            )
        } else {
            builder.method(method, null)
        }

        val client = if (timeoutMs != null && (http.callTimeoutMillis == 0 || http.callTimeoutMillis > timeoutMs)) {
            http.newBuilder().callTimeout(timeoutMs, TimeUnit.MILLISECONDS).build()
        } else {
            http
        }
        // Reading the body can fail too (connection dropped mid-response), so
        // the whole exchange is mapped — otherwise a raw IOException would
        // escape untyped and the offline cache would never engage.
        try {
            client.newCall(builder.build()).execute().use {
                val text = it.body?.string().orEmpty()
                if (!it.isSuccessful && !(ifNoneMatch != null && it.code == 304)) {
                    val message = runCatching {
                        json.parseToJsonElement(text).jsonObject["error"]?.jsonPrimitive?.content
                    }.getOrNull().orEmpty()
                    throw RevnixError.fromHttp(it.code, message, it.header("Retry-After"))
                }
                onResponse?.invoke(it)
                text
            }
        } catch (err: InterruptedIOException) {
            throw RevnixError.Timeout(err)
        } catch (err: IOException) {
            throw RevnixError.Network(err.message ?: "unreachable", err)
        }
    }

    private fun <T> decode(deserializer: DeserializationStrategy<T>, raw: String): T = try {
        json.decodeFromString(deserializer, raw)
    } catch (_: Exception) {
        // A 200 that is not our JSON = captive portal / interception —
        // retryable, so callers fall back to cache instead of unlocking
        // nothing forever.
        throw RevnixError.BadResponse()
    }

    /** ±20% jitter around a delay. */
    private fun jittered(ms: Long): Long = (ms * (0.8 + Random.nextDouble() * 0.4)).toLong()

    // MARK: - Cache plumbing

    private data class CacheEntry(val snapshot: CustomerEntitlements, val fetchedAt: Long)

    @Serializable
    private data class SignedCacheEntry(
        val body: String,
        val signedAt: String,
        val signature: String,
        val fetchedAt: Long,
        val etag: String? = null,
    )

    @Serializable
    private data class QueuedPurchase(
        val key: String,
        val source: String,
        val token: String,
        val productId: String,
        val transactionId: String,
        val occurredAt: Long? = null,
        val expiresAt: Long? = null,
        val signedTransactionInfo: String? = null,
        val rawPayload: JsonElement? = null,
        val decisionId: String? = null,
        val queuedAt: Long? = null,
        val customerId: String? = null,
    ) {
        fun toInput(): RegisterPurchaseInput = RegisterPurchaseInput(
            source = RevnixStore.fromWire(source),
            token = token,
            productId = productId,
            transactionId = transactionId,
            occurredAt = occurredAt,
            expiresAt = expiresAt,
            signedTransactionInfo = signedTransactionInfo,
            rawPayload = rawPayload,
            decisionId = decisionId,
        )
    }

    @Serializable
    private data class QueuedEvent(val path: String, val body: JsonObject)

    @Serializable
    private data class EventBatchResult(val status: Int, val error: String? = null)

    @Serializable
    private data class EventBatchResponse(val results: List<EventBatchResult> = emptyList())

    private val stringListSerializer = ListSerializer(String.serializer())
    private val queueSerializer = ListSerializer(QueuedPurchase.serializer())
    private val eventQueueSerializer = ListSerializer(QueuedEvent.serializer())

    private val ETAG_FORMAT = Regex("(W/)?\"[0-9a-f]{32}\"")
    private fun cacheKey(cid: String) = "revnix.ent.$cid"
    private fun placementKey(key: String) = "revnix.placement.$key"
    private fun placementFetchedAtKey(key: String) = "revnix.placementAt.$key"
    private fun installReportedKey(cid: String) = "revnix.installReported.$cid"

    /**
     * Persist the high-water wall clock; report whether the clock has been
     * rolled back past tolerance (defeats "set the clock back to stay
     * subscribed offline").
     */
    private fun updateWallClock(nowMs: Long): Boolean {
        val stored = config.storage.get(KEY_WALL_CLOCK)?.toLongOrNull() ?: 0L
        if (nowMs > stored) config.storage.set(KEY_WALL_CLOCK, nowMs.toString())
        return nowMs + ROLLBACK_TOLERANCE_MS < stored
    }

    private fun cacheEntry(cid: String): CacheEntry? {
        val raw = config.storage.get(cacheKey(cid))
        if (raw == null) {
            verifiedCacheEntries.remove(cid)
            return null
        }
        verifiedCacheEntries[cid]?.let { (verifiedRaw, entry) -> if (verifiedRaw == raw) return entry }
        return verifyCacheEntry(cid, raw).also { verifiedCacheEntries[cid] = raw to it }
    }

    private fun verifyCacheEntry(cid: String, raw: String): CacheEntry? {
        val entry = runCatching { json.decodeFromString(SignedCacheEntry.serializer(), raw) }.getOrNull() ?: return null
        val signedAt = entry.signedAt.toLongOrNull() ?: return null
        if (!isValidSignature(entry.body, entry.signedAt, entry.signature, cid)) return null
        val snapshot = runCatching { json.decodeFromString(CustomerEntitlements.serializer(), entry.body) }
            .getOrNull() ?: return null
        return CacheEntry(snapshot, minOf(entry.fetchedAt, signedAt))
    }

    private fun isValidSignature(body: String, signedAt: String, signature: String, cid: String): Boolean {
        if (signedAt.toLongOrNull() == null) return false
        val der = signature.decodeBase64()?.toByteArray() ?: return false
        val message = "$signedAt.$apiKeyHash.${sha256Hex(cid)}.$body".toByteArray(Charsets.UTF_8)
        return entitlementKeys.any { key ->
            runCatching {
                Signature.getInstance("SHA256withECDSA").run {
                    initVerify(key)
                    update(message)
                    verify(der)
                }
            }.getOrDefault(false)
        }
    }

    private fun storeCacheEntry(entry: SignedCacheEntry, cid: String) {
        config.storage.set(cacheKey(cid), json.encodeToString(SignedCacheEntry.serializer(), entry))
        // LRU over recent customers so a shared device can't grow unbounded.
        val index = readIndex().toMutableList()
        index.remove(cid)
        index.add(0, cid)
        while (index.size > CACHE_CUSTOMERS) {
            config.storage.remove(cacheKey(index.removeAt(index.size - 1)))
        }
        config.storage.set(
            KEY_CACHE_INDEX,
            json.encodeToString(stringListSerializer, index),
        )
    }

    private fun readIndex(): List<String> {
        val raw = config.storage.get(KEY_CACHE_INDEX) ?: return emptyList()
        return runCatching {
            json.decodeFromString(stringListSerializer, raw)
        }.getOrElse { emptyList() }
    }

    private fun queueKey(input: RegisterPurchaseInput) =
        "${input.source.wire}:${input.token}:${input.transactionId}"

    private fun queuedItems(): List<QueuedPurchase> {
        val raw = config.storage.get(KEY_QUEUE) ?: return emptyList()
        return runCatching {
            json.decodeFromString(queueSerializer, raw)
        }.getOrElse { emptyList() }
    }

    private fun stampedQueuedItems(now: Long): List<QueuedPurchase> = synchronized(queueLock) {
        val items = queuedItems()
        if (items.none { it.queuedAt == null }) return items
        items.map { it.copy(queuedAt = it.queuedAt ?: now) }.also { persistQueue(it) }
    }

    private fun persistQueue(items: List<QueuedPurchase>) {
        config.storage.set(KEY_QUEUE, json.encodeToString(queueSerializer, items))
    }

    private fun enqueue(input: RegisterPurchaseInput, customerId: String) {
        val key = queueKey(input)
        val queued = QueuedPurchase(
            key = key,
            source = input.source.wire,
            token = input.token,
            productId = input.productId,
            transactionId = input.transactionId,
            occurredAt = input.occurredAt,
            expiresAt = input.expiresAt,
            signedTransactionInfo = input.signedTransactionInfo,
            rawPayload = input.rawPayload,
            decisionId = input.decisionId,
            queuedAt = config.now(),
            customerId = customerId,
        )
        val overflow = synchronized(queueLock) {
            val items = queuedItems()
            if (items.any { it.key == key }) return
            val overflow = items.size - PURCHASE_QUEUE_CAP + 1
            persistQueue(items.drop(overflow.coerceAtLeast(0)) + queued)
            overflow
        }
        if (overflow > 0) diagnostic("purchaseQueue", "dropped $overflow oldest")
    }

    private fun removeQueued(key: String) {
        synchronized(queueLock) { persistQueue(queuedItems().filterNot { it.key == key }) }
    }

    private fun queuedEvents(): MutableList<QueuedEvent> = eventQueue ?: run {
        val raw = config.storage.get(KEY_EVENT_QUEUE)
        val stored = raw?.let { runCatching { json.decodeFromString(eventQueueSerializer, it) }.getOrNull() }
        stored.orEmpty().toMutableList().also { eventQueue = it }
    }

    private fun persistEvents() {
        config.storage.set(KEY_EVENT_QUEUE, json.encodeToString(eventQueueSerializer, queuedEvents()))
    }

    private fun persistPendingEvents() {
        synchronized(eventQueueLock) {
            val pending = eventPersistJob ?: return
            pending.cancel()
            eventPersistJob = null
            persistEvents()
        }
    }

    // ponytail: events persist at most once a second, and at once on background or close; a crash, or a second client on the same storage, inside that window loses them.
    private fun schedulePersistEvents() {
        if (eventPersistJob != null) return
        if (!scope.isActive) {
            persistEvents()
            return
        }
        eventPersistJob = scope.launch {
            delay(EVENT_PERSIST_DELAY_MS)
            synchronized(eventQueueLock) {
                eventPersistJob = null
                persistEvents()
            }
        }
    }

    private fun enqueueEvent(path: String, body: JsonObject) {
        var dropped = 0
        val size = synchronized(eventQueueLock) {
            val items = queuedEvents()
            dropped = (items.size - EVENT_QUEUE_CAP + 1).coerceAtLeast(0)
            repeat(dropped) { items.removeAt(0) }
            items.add(QueuedEvent(path, body))
            schedulePersistEvents()
            items.size
        }
        if (dropped > 0) diagnostic("eventQueue", "dropped $dropped oldest")
        if (size >= EVENT_FLUSH_AT) {
            scope.launch { flushEvents() }
            return
        }
        armFlushTimer(EVENT_FLUSH_DELAY_MS)
    }

    private fun armFlushTimer(delayMs: Long) {
        synchronized(eventQueueLock) {
            if (eventFlushTimer?.isActive != true) {
                eventFlushTimer = scope.launch {
                    delay(delayMs)
                    synchronized(eventQueueLock) { eventFlushTimer = null }
                    flushEvents()
                }
            }
        }
    }

    private fun removeEvents(sent: List<QueuedEvent>) {
        synchronized(eventQueueLock) {
            val remaining = queuedEvents()
            sent.forEach { remaining.remove(it) }
            persistEvents()
        }
    }

    private fun reportRejectedEvents(results: List<EventBatchResult>, chunk: List<QueuedEvent>) {
        results.forEachIndexed { index, result ->
            if (result.status >= 400) {
                val eventId = chunk.getOrNull(index)?.body?.get("eventId")?.jsonPrimitive?.contentOrNull
                diagnostic("eventQueue", "dropped $eventId: ${result.status} ${result.error.orEmpty()}")
            }
        }
    }

    /**
     * A block paywall reporting a paint string it could not read. Routed to the
     * same sink as every other swallowed failure, so a host that already wired
     * `onDiagnostic` needs no new wiring to see render fallbacks.
     */
    public fun reportRenderDiagnostic(message: String) {
        diagnostic("paywall.render", message)
    }

    private fun diagnostic(op: String, message: String) {
        config.onDiagnostic?.invoke(RevnixDiagnostic(op, message))
    }
}

private val DEEP_LINK_REPORTED_PARAMS = setOf(
    "utm_source", "utm_medium", "utm_campaign", "utm_term", "utm_content",
    "pid", "source", "af_channel", "medium", "c", "campaign", "term", "af_ad", "content",
    "utm_id", "campaign_id",
    "gclid", "gbraid", "wbraid", "ttclid", "sccid", "twclid", "revnix_link", "web_id",
)

private val DEEP_LINK_USERINFO = Regex("^([A-Za-z][A-Za-z0-9+.-]*://)[^/\\\\]*@")

private fun sha256Hex(value: String): String = value.encodeUtf8().sha256().hex()

private fun ecPublicKey(spki: String): PublicKey =
    KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spki.decodeBase64()!!.toByteArray()))

internal fun redactDeepLink(url: String): String {
    val beforeFragment = url.substringBefore('#')
    val base = beforeFragment.substringBefore('?').replaceFirst(DEEP_LINK_USERINFO, "$1")
    val kept = beforeFragment.substringAfter('?', "").split('&').filter {
        val name = it.substringBefore('=')
        val decoded = runCatching { URLDecoder.decode(name, "UTF-8") }.getOrDefault(name)
        decoded.lowercase(Locale.ROOT) in DEEP_LINK_REPORTED_PARAMS
    }
    return if (kept.isEmpty()) base else "$base?${kept.joinToString("&")}"
}
