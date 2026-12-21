package com.revnix

import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.ByteString.Companion.encodeUtf8

/**
 * Behavior tests ported from revnix-react's `resilience.test.ts` — that file is
 * the policy spec; these must stay in agreement with it, and with the Swift
 * port in revnix-swift. Each test notes the spec case it mirrors.
 */
class RevnixClientTest {

    private lateinit var server: MockWebServer
    private val clients = mutableListOf<RevnixClient>()

    @BeforeTest
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @AfterTest
    fun tearDown() {
        clients.forEach { it.close() }
        clients.clear()
        server.shutdown()
    }

    // MARK: - Fixtures

    private val dayMs = 24L * 60 * 60 * 1000

    private val entitlementsBody = """
        {"customerId":"cust_1","cursor":7,"entitlements":[{"entitlementId":"pro","isActive":true,"expiresAt":4102444800000,"sources":[{"kind":"subscription","key":"s1","isActive":true,"expiresAt":4102444800000}]}]}
    """.trimIndent()

    private val purchaseBody = """
        {"eventId":"evt_1","seq":9,"duplicate":false,"customerId":"cust_1","transferred":false}
    """.trimIndent()

    private val placementBody = """
        {"status":"ok","placementKey":"main","revision":1,"offering":{"offeringId":"off_1","displayName":"Default","packages":[{"packageId":"pkg_1","productId":"pro.monthly"}]}}
    """.trimIndent()

    /** REV-219: a running experiment served this customer a sticky variant. */
    private val placementExperimentBody = """
        {"status":"ok","placementKey":"main","revision":3,"offering":{"offeringId":"off_2","displayName":"Variant B","packages":[{"packageId":"pkg_1","productId":"pro.monthly"}]},"experiment":{"key":"summer-price-test","variantId":"var_b"}}
    """.trimIndent()

    /** No experiment on the placement — the server sends an explicit null. */
    private val placementNullExperimentBody = """
        {"status":"ok","placementKey":"main","revision":1,"offering":{"offeringId":"off_1","displayName":"Default","packages":[{"packageId":"pkg_1","productId":"pro.monthly"}]},"experiment":null}
    """.trimIndent()

    /** Templated paywall using the full REV-028 surface, plus an unknown key. */
    private val paywallFullBody = """
        {"status":"ok","placementKey":"main","revision":2,"offering":{"offeringId":"off_1","displayName":"Default","packages":[{"packageId":"pkg_1","productId":"pro.monthly"}]},"paywall":{"paywallId":"pw_1","name":"Summer promo","config":{"template":"reveal","mode":"light","headline":"Go Pro","subheadline":"Everything unlocked","features":[{"icon":"star","title":"All features","description":"No limits"}],"ctaLabel":"Continue","highlightPackageId":"pkg_1","badgeText":"SAVE 17%","accent":"#6478ff","heroImageUrl":"https://cdn.example/hero.png","review":{"rating":4.8,"quote":"Worth it","author":"Ana","count":"Join 2M+ users"},"offer":{"strikethroughPrice":"PKR 9,999","urgencyText":"Ends tonight"},"footer":{"showRestore":true,"showTerms":false,"showPrivacy":true,"termsUrl":"https://revnix.io/terms"},"futureKnob":true}}}
    """.trimIndent()

    /** Pre-templates config: no mode/review/offer/footer, original layout. */
    private val paywallLegacyBody = """
        {"status":"ok","placementKey":"main","revision":1,"offering":{"offeringId":"off_1","displayName":"Default","packages":[{"packageId":"pkg_1","productId":"pro.monthly"}]},"paywall":{"paywallId":"pw_0","name":"Legacy","config":{"template":"focus","headline":"Unlock","features":[{"title":"Feature one"}],"ctaLabel":"Subscribe"}}}
    """.trimIndent()

    private fun entitlementsBody(expiresAt: Long?): String {
        val expiry = expiresAt?.toString() ?: "null"
        return """
            {"customerId":"cust_1","cursor":5,"entitlements":[{"entitlementId":"pro","isActive":true,"expiresAt":$expiry,"sources":[]}]}
        """.trimIndent()
    }

    private fun makeClient(
        apiKey: String = "rvx_pk_test_abc",
        now: () -> Long = { System.currentTimeMillis() },
        storage: RevnixStorage = MemoryStorage(),
        timeout: Duration = 10.seconds,
        entitlementsTtl: Duration = 30.seconds,
        readYourWritesDelays: List<Duration> =
            listOf(250.milliseconds, 500.milliseconds, 1.seconds, 2.seconds),
        onDiagnostic: ((RevnixDiagnostic) -> Unit)? = null,
        device: DeviceFacts? = fixedDevice,
        onImplicitPaywall: ((RevnixImplicitTrigger) -> Unit)? = null,
        implicitPlacements: Boolean? = null,
        onDeferredDeepLink: ((String, DeferredDeepLinkMatch) -> Unit)? = null,
        onAttribution: ((RevnixAttribution) -> Unit)? = null,
        lifecycle: RevnixLifecycle? = null,
        deviceIntegrity: (suspend (String) -> String?)? = null,
        advertisingId: (suspend () -> String?)? = null,
    ): RevnixClient = RevnixClient(
        RevnixConfig(
            apiKey = apiKey,
            baseUrl = server.url("/").toString().trimEnd('/'),
            storage = storage,
            timeout = timeout,
            entitlementsTtl = entitlementsTtl,
            readYourWritesDelays = readYourWritesDelays,
            onDiagnostic = onDiagnostic,
            now = now,
            httpClient = OkHttpClient.Builder()
                .callTimeout(timeout.inWholeMilliseconds, java.util.concurrent.TimeUnit.MILLISECONDS)
                .build(),
            lifecycle = lifecycle,
            device = device,
            onImplicitPaywall = onImplicitPaywall,
            implicitPlacements = implicitPlacements,
            onDeferredDeepLink = onDeferredDeepLink,
            onAttribution = onAttribution,
            deviceIntegrity = deviceIntegrity,
            advertisingId = advertisingId,
        ),
        listOf(testKeys.public),
    ).also { clients += it }

    /** REV-268: a fixed device so the header is deterministic under test. */
    private val fixedDevice = DeviceFacts(
        platform = "android", osVersion = "15", appVersion = "1.2.10", locale = "en-US",
        currency = "USD", storefront = "US", model = "Pixel 8", sandbox = true,
    )

    /** Decode the base64url JSON the client put in X-Revnix-Device. */
    private fun decodeDeviceHeader(header: String) =
        kotlinx.serialization.json.Json.parseToJsonElement(
            String(java.util.Base64.getUrlDecoder().decode(header), Charsets.UTF_8)
        ).jsonObject

    /** Route by path substring; each rule may serve a one-shot response first. */
    private fun route(vararg rules: Pair<String, (RecordedRequest) -> MockResponse>) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val rule = rules.firstOrNull { path.contains(it.first) }
                val response = rule?.second?.invoke(request)
                    ?: MockResponse().setResponseCode(404).setBody("""{"error":"no stub"}""")
                val signedAt = response.headers["Revnix-Signed-At"]?.toLongOrNull()
                if (path.contains("/entitlements") && signedAt != null && response.headers["Revnix-Signature"] == null) {
                    val body = response.getBody()!!.clone().readUtf8()
                    signatureHeaders(body, entitlementsCid(request), signedAt).forEach { (k, v) -> response.setHeader(k, v) }
                }
                return response
            }
        }
    }

    private fun json(status: Int, body: String, headers: Map<String, String> = emptyMap()) =
        MockResponse().setResponseCode(status)
            .setHeader("Content-Type", "application/json")
            .apply { if (status == 200) setHeader("Revnix-Signed-At", System.currentTimeMillis()) }
            .apply { headers.forEach { (k, v) -> setHeader(k, v) } }
            .setBody(body)

    private fun entitlementsCid(request: RecordedRequest) = request.requestUrl!!.pathSegments[2]

    private fun signatureHeaders(
        body: String,
        cid: String,
        signedAt: Long = System.currentTimeMillis(),
        key: PrivateKey = testKeys.private,
        apiKey: String = "rvx_pk_test_abc",
    ): Map<String, String> {
        val keyHash = apiKey.encodeUtf8().sha256().hex()
        val cidHash = cid.encodeUtf8().sha256().hex()
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(key)
            update("$signedAt.$keyHash.$cidHash.$body".toByteArray(Charsets.UTF_8))
            sign()
        }
        return mapOf(
            "Revnix-Signed-At" to signedAt.toString(),
            "Revnix-Signature" to Base64.getEncoder().encodeToString(signature),
        )
    }

    private fun editCacheEntry(storage: RevnixStorage, cid: String, edit: (JsonObject) -> Map<String, JsonPrimitive>) {
        val key = "revnix.ent.$cid"
        val entry = Json.parseToJsonElement(storage.get(key)!!).jsonObject
        storage.set(key, JsonObject(entry + edit(entry)).toString())
    }

    /** Serves [first] once, then [then] for every later call. */
    private fun onceThen(first: MockResponse, then: () -> MockResponse): (RecordedRequest) -> MockResponse {
        val calls = AtomicInteger(0)
        return { if (calls.getAndIncrement() == 0) first else then() }
    }

    /**
     * A dropped connection. `DISCONNECT_DURING_RESPONSE_BODY` is deterministic
     * where `DISCONNECT_AT_START` races OkHttp's connection retry.
     */
    private fun disconnect() = MockResponse()
        .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
        .setBody("{\"partial\":")

    // MARK: - Request timeout (spec: "C7 request timeout")

    @Test
    fun `hung request times out rather than hanging`() = runBlocking {
        route("/placements" to {
            MockResponse().apply { socketPolicy = SocketPolicy.NO_RESPONSE }
        })
        val client = makeClient(timeout = 500.milliseconds)
        val err = assertFailsWith<RevnixError.Timeout> { client.resolvePlacement("main") }
        assertTrue(err.isRetryable)
    }

    // MARK: - Typed errors (spec: "C7 typed errors")

    @Test
    fun `429 carries retryAfterMs`() = runBlocking {
        route("/placements" to {
            json(429, """{"error":"rate limit exceeded"}""", mapOf("Retry-After" to "2"))
        })
        val client = makeClient()
        val err = assertFailsWith<RevnixError.RateLimited> { client.resolvePlacement("main") }
        assertEquals(2000L, err.retryAfterMs)
        assertTrue(err.isRetryable)
    }

    @Test
    fun `Retry-After accepts an HTTP date and tolerates garbage`() {
        val now = java.time.Instant.ofEpochMilli(1_000_000)
        assertEquals(2000L, RevnixError.parseRetryAfter("2"))
        assertEquals(
            10_000L,
            RevnixError.parseRetryAfter(
                "Thu, 01 Jan 1970 00:16:50 GMT",
                java.time.Instant.ofEpochMilli(1_000_000),
            ),
        )
        assertNull(RevnixError.parseRetryAfter(null, now))
        assertNull(RevnixError.parseRetryAfter("not-a-date", now))
    }

    @Test
    fun `a network failure is typed as a network error`() = runBlocking {
        route("/placements" to { disconnect() })
        val client = makeClient()
        val err = assertFailsWith<RevnixError.Network> { client.resolvePlacement("main") }
        assertTrue(err.isRetryable)
    }

    @Test
    fun `flags returns the dashboard map and fetches config once`() = runBlocking {
        val calls = AtomicInteger(0)
        route("/v1/config" to {
            calls.incrementAndGet()
            json(200, """{"revision":1,"implicitPlacements":[],"flags":{"a":"x","b":3,"c":true}}""")
        })
        val client = makeClient()
        val flags = client.flags()
        assertEquals("x", flags["a"]?.content)
        assertEquals(3, flags["b"]?.int)
        assertEquals(true, flags["c"]?.jsonPrimitive?.content?.toBoolean())
        client.flags()
        assertEquals(1, calls.get())
    }

    @Test
    fun `flags is empty when the server sends none`() = runBlocking {
        route("/v1/config" to { json(200, """{"revision":1,"implicitPlacements":[]}""") })
        assertTrue(makeClient().flags().isEmpty())
    }

    @Test
    fun `flags is empty and does not throw on a 500`() = runBlocking {
        route("/v1/config" to { json(500, """{"error":"boom"}""") })
        assertTrue(makeClient().flags().isEmpty())
    }

    @Test
    fun `cancelReasons decodes and drops bad ids and empty labels`() = runBlocking {
        route("/v1/config" to {
            json(
                200,
                """{"revision":1,"implicitPlacements":[],"flags":{},"cancelReasons":[
                {"id":"too_expensive","label":"It costs too much","placementKey":"cancel_discount"},
                {"id":"other","label":"Something else","placementKey":" "},
                {"id":"Bad-Id","label":"Dropped"},
                {"id":7,"label":"Number id"},
                {"id":"num_label","label":5},
                {"id":"no_label","label":""},
                {"id":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","label":"Too long"},
                {"id":"ok\n","label":"Newline"},
                {"id":"empty_key","label":"Empty key","placementKey":""}]}""",
            )
        })
        assertEquals(
            listOf(
                CancelReason("too_expensive", "It costs too much", "cancel_discount"),
                CancelReason("other", "Something else", null),
                CancelReason("empty_key", "Empty key", null),
            ),
            makeClient().cancelReasons(),
        )
    }

    @Test
    fun `cancelReasons then flags makes one config request`() = runBlocking {
        val calls = AtomicInteger(0)
        route("/v1/config" to {
            calls.incrementAndGet()
            json(200, """{"revision":1,"implicitPlacements":[],"flags":{"a":true},"cancelReasons":[{"id":"other","label":"Something else"}]}""")
        })
        val client = makeClient()
        assertEquals(1, client.cancelReasons().size)
        assertEquals(true, client.flags()["a"]?.content?.toBoolean())
        assertEquals(1, calls.get())
    }

    @Test
    fun `cancelReasons is empty when the server sends none or fails`() = runBlocking {
        route("/v1/config" to onceThen(json(200, """{"revision":1,"implicitPlacements":[]}""")) { json(500, """{"error":"boom"}""") })
        assertTrue(makeClient().cancelReasons().isEmpty())
        assertTrue(makeClient().cancelReasons().isEmpty())
    }

    // MARK: - Entitlement cache (spec: "C7 entitlement cache")

    @Test
    fun `entitlements happy path`() = runBlocking {
        route("/entitlements" to { json(200, entitlementsBody) })
        val client = makeClient()
        val result = client.entitlements()
        assertEquals(7L, result.cursor)
        assertEquals(false, result.stale)
        assertEquals("pro", result.entitlements.first().entitlementId)
        assertTrue(client.isEntitled("pro"))
        assertFalse(client.isEntitled("gold"))
    }

    @Test
    fun `falls back to cached entitlements when the network read fails`() = runBlocking {
        route("/entitlements" to onceThen(json(200, entitlementsBody)) { disconnect() })
        val client = makeClient(entitlementsTtl = Duration.ZERO)

        val fresh = client.entitlements()
        assertEquals(false, fresh.stale)

        // Network is down now → the paying customer is still shown entitled.
        val cached = client.entitlements()
        assertEquals(true, cached.stale)
        assertEquals(true, cached.entitlements.first().isActive)
        assertTrue(client.isEntitled("pro"))
    }

    @Test
    fun `cachedEntitlements reads the cache with no network call`() = runBlocking {
        route("/entitlements" to { json(200, entitlementsBody) })
        val client = makeClient()

        assertNull(client.cachedEntitlements())
        client.entitlements()
        val cached = client.cachedEntitlements()
        assertEquals(true, cached?.stale)
        assertEquals("pro", cached?.entitlements?.first()?.entitlementId)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `a signed snapshot survives into a new client and serves offline`() = runBlocking {
        route("/entitlements" to onceThen(json(200, entitlementsBody)) { disconnect() })
        val storage = MemoryStorage()
        makeClient(storage = storage).entitlements()

        val offline = makeClient(storage = storage, entitlementsTtl = Duration.ZERO).entitlements()
        assertEquals(true, offline.stale)
        assertEquals(true, offline.entitlements.first().isActive)
    }

    @Test
    fun `a tampered body, a tampered signature or a legacy entry is not served`() = runBlocking {
        route("/entitlements" to onceThen(json(200, entitlementsBody(1L))) { disconnect() })
        val storage = MemoryStorage()
        val client = makeClient(storage = storage, entitlementsTtl = Duration.ZERO)
        client.entitlements()
        val cid = client.customerId()
        val original = storage.get("revnix.ent.$cid")!!
        assertNotNull(client.cachedEntitlements())

        editCacheEntry(storage, cid) { mapOf("body" to JsonPrimitive(entitlementsBody)) }
        assertNull(client.cachedEntitlements())
        assertFailsWith<RevnixError.Network> { client.entitlements() }

        storage.set("revnix.ent.$cid", original)
        editCacheEntry(storage, cid) {
            mapOf("signature" to JsonPrimitive(signatureHeaders(entitlementsBody, cid).getValue("Revnix-Signature")))
        }
        assertNull(client.cachedEntitlements())

        storage.set(
            "revnix.ent.$cid",
            """{"snapshot":$entitlementsBody,"fetchedAt":${System.currentTimeMillis()}}""",
        )
        assertNull(client.cachedEntitlements())
    }

    @Test
    fun `a future fetchedAt extends neither the TTL nor the offline window`() = runBlocking {
        val clock = TestClock(System.currentTimeMillis())
        val calls = AtomicInteger(0)
        route("/entitlements" to {
            if (calls.getAndIncrement() == 0) {
                json(200, entitlementsBody, mapOf("Revnix-Signed-At" to clock.now().toString()))
            } else {
                json(500, """{"error":"down"}""")
            }
        })
        val storage = MemoryStorage()
        val client = makeClient(now = clock::now, storage = storage)
        client.entitlements()
        editCacheEntry(storage, client.customerId()) { mapOf("fetchedAt" to JsonPrimitive(clock.now() + 20 * dayMs)) }

        clock.advance(60_000)
        assertEquals(true, client.entitlements().stale)
        assertEquals(2, calls.get())

        clock.advance(15 * dayMs)
        val served = client.entitlements()
        assertEquals(true, served.stale)
        assertEquals(false, served.entitlements.first().isActive)
    }

    private fun unsigned() =
        MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(entitlementsBody)

    private fun strangerKey() = KeyPairGenerator.getInstance("EC")
        .apply { initialize(ECGenParameterSpec("secp256r1")) }
        .generateKeyPair().private

    private fun assertLiveRejected(bad: (RecordedRequest) -> MockResponse) = runBlocking {
        route("/entitlements" to { bad(it) })
        val emptyStorage = MemoryStorage()
        val noCache = makeClient(storage = emptyStorage)
        assertFailsWith<RevnixError.BadResponse> { noCache.entitlements() }
        assertNull(emptyStorage.get("revnix.ent.${noCache.customerId()}"))
        assertNull(noCache.cachedEntitlements())

        val calls = AtomicInteger(0)
        route("/entitlements" to { if (calls.getAndIncrement() == 0) json(200, entitlementsBody) else bad(it) })
        val storage = MemoryStorage()
        val client = makeClient(storage = storage, entitlementsTtl = Duration.ZERO)
        client.entitlements()
        val key = "revnix.ent.${client.customerId()}"
        val before = storage.get(key)
        val served = client.entitlements()
        assertEquals(true, served.stale)
        assertEquals(true, served.entitlements.first().isActive)
        assertEquals(before, storage.get(key))
        assertNotNull(client.cachedEntitlements())
    }

    private val etag = "\"" + "a".repeat(32) + "\""
    private val rotatedEtag = "\"" + "b".repeat(32) + "\""

    private fun notModified(cid: (RecordedRequest) -> String = ::entitlementsCid, signedBody: String = entitlementsBody) =
        { request: RecordedRequest ->
            MockResponse().setResponseCode(304).setHeader("ETag", etag).apply {
                signatureHeaders(signedBody, cid(request)).forEach { (k, v) -> setHeader(k, v) }
            }
        }

    @Test
    fun `a stored etag is sent as If-None-Match on the next fetch`() = runBlocking {
        val seen = mutableListOf<String?>()
        route("/entitlements" to { seen += it.getHeader("If-None-Match"); json(200, entitlementsBody, mapOf("ETag" to etag)) })
        val client = makeClient(entitlementsTtl = Duration.ZERO)
        client.entitlements()
        client.entitlements()
        assertEquals(listOf(null, etag), seen)
    }

    @Test
    fun `a validly signed 304 serves the stored body as fresh and keeps the etag`() = runBlocking {
        val calls = AtomicInteger(0)
        route("/entitlements" to { if (calls.getAndIncrement() == 0) json(200, entitlementsBody, mapOf("ETag" to etag)) else notModified()(it) })
        val storage = MemoryStorage()
        val clock = TestClock(System.currentTimeMillis())
        val client = makeClient(now = clock::now, storage = storage, entitlementsTtl = Duration.ZERO)
        client.entitlements()
        val key = "revnix.ent.${client.customerId()}"
        val before = Json.parseToJsonElement(storage.get(key)!!).jsonObject
        Thread.sleep(5)
        clock.advance(1000)
        val served = client.entitlements()
        assertEquals(false, served.stale)
        assertEquals(true, served.entitlements.first().isActive)
        val after = Json.parseToJsonElement(storage.get(key)!!).jsonObject
        assertEquals(before.getValue("body"), after.getValue("body"))
        assertEquals(JsonPrimitive(etag), after.getValue("etag"))
        assertNotEquals(before.getValue("signedAt"), after.getValue("signedAt"))
        assertTrue(after.getValue("fetchedAt").jsonPrimitive.long > before.getValue("fetchedAt").jsonPrimitive.long)
    }

    @Test
    fun `a 200 with an empty body is not treated as a 304`() = runBlocking {
        val calls = AtomicInteger(0)
        route("/entitlements" to {
            if (calls.getAndIncrement() == 0) json(200, entitlementsBody, mapOf("ETag" to etag))
            else MockResponse().setResponseCode(200).apply {
                signatureHeaders(entitlementsBody, entitlementsCid(it)).forEach { (k, v) -> setHeader(k, v) }
            }
        })
        val client = makeClient(entitlementsTtl = Duration.ZERO)
        client.entitlements()
        assertEquals(true, client.entitlements().stale)
    }

    @Test
    fun `a failing 304 drops the etag so the next fetch is a full read`() = runBlocking {
        val seen = mutableListOf<String?>()
        val calls = AtomicInteger(0)
        route("/entitlements" to {
            seen += it.getHeader("If-None-Match")
            when (calls.getAndIncrement()) {
                0 -> json(200, entitlementsBody, mapOf("ETag" to etag))
                1 -> MockResponse().setResponseCode(304).setHeader("ETag", etag)
                else -> json(200, entitlementsBody, mapOf("ETag" to etag))
            }
        })
        val client = makeClient(entitlementsTtl = Duration.ZERO)
        client.entitlements()
        assertEquals(true, client.entitlements().stale)
        assertEquals(false, client.entitlements().stale)
        assertEquals(listOf<String?>(null, etag, null), seen)
    }

    @Test
    fun `a malformed etag is never stored or sent`() = runBlocking {
        val seen = mutableListOf<String?>()
        route("/entitlements" to { seen += it.getHeader("If-None-Match"); json(200, entitlementsBody, mapOf("ETag" to "\"abc\"")) })
        val client = makeClient(entitlementsTtl = Duration.ZERO)
        client.entitlements()
        client.entitlements()
        assertEquals(listOf<String?>(null, null), seen)
    }

    @Test
    fun `a weak etag from a 200 is stored and sent as received`() = runBlocking {
        val seen = mutableListOf<String?>()
        route("/entitlements" to { seen += it.getHeader("If-None-Match"); json(200, entitlementsBody, mapOf("ETag" to "W/$etag")) })
        val client = makeClient(entitlementsTtl = Duration.ZERO)
        client.entitlements()
        client.entitlements()
        assertEquals(listOf<String?>(null, "W/$etag"), seen)
    }

    @Test
    fun `a rotated etag from a 200 is sent on the following fetch`() = runBlocking {
        val seen = mutableListOf<String?>()
        val calls = AtomicInteger(0)
        route("/entitlements" to {
            seen += it.getHeader("If-None-Match")
            json(200, entitlementsBody, mapOf("ETag" to if (calls.getAndIncrement() == 0) etag else rotatedEtag))
        })
        val client = makeClient(entitlementsTtl = Duration.ZERO)
        client.entitlements()
        client.entitlements()
        client.entitlements()
        assertEquals(listOf<String?>(null, etag, rotatedEtag), seen)
    }

    @Test
    fun `a 304 on a request without If-None-Match is still an error`() = runBlocking {
        route("/offering" to { MockResponse().setResponseCode(304) })
        val client = makeClient()
        assertEquals(304, assertFailsWith<RevnixError.Invalid> { client.resolvePlacement("main") }.status)
    }

    @Test
    fun `a 304 with a bad or missing signature fails like a badly signed 200`() = runBlocking {
        listOf<(RecordedRequest) -> MockResponse>(
            { MockResponse().setResponseCode(304).setHeader("ETag", etag) },
            notModified(signedBody = "tampered"),
        ).forEach { bad ->
            val calls = AtomicInteger(0)
            route("/entitlements" to { if (calls.getAndIncrement() == 0) json(200, entitlementsBody, mapOf("ETag" to etag)) else bad(it) })
            val storage = MemoryStorage()
            val client = makeClient(storage = storage, entitlementsTtl = Duration.ZERO)
            client.entitlements()
            val key = "revnix.ent.${client.customerId()}"
            val before = storage.get(key)
            assertEquals(true, client.entitlements().stale)
            assertEquals(JsonObject(Json.parseToJsonElement(before!!).jsonObject - "etag"), Json.parseToJsonElement(storage.get(key)!!))
        }
    }

    @Test
    fun `a tampered stored body sends no If-None-Match and a 200 repairs the record`() = runBlocking {
        val seen = mutableListOf<String?>()
        route("/entitlements" to { seen += it.getHeader("If-None-Match"); json(200, entitlementsBody, mapOf("ETag" to etag)) })
        val storage = MemoryStorage()
        val client = makeClient(storage = storage, entitlementsTtl = Duration.ZERO)
        client.entitlements()
        editCacheEntry(storage, client.customerId()) { mapOf("body" to JsonPrimitive("tampered")) }
        client.entitlements()
        assertEquals(listOf<String?>(null, null), seen)
        client.entitlements()
        assertNotNull(client.cachedEntitlements())
        assertEquals(etag, seen.last())
    }

    @Test
    fun `a stored record without an etag sends no If-None-Match`() = runBlocking {
        val seen = mutableListOf<String?>()
        route("/entitlements" to { seen += it.getHeader("If-None-Match"); json(200, entitlementsBody) })
        val client = makeClient(entitlementsTtl = Duration.ZERO)
        client.entitlements()
        client.entitlements()
        assertEquals(listOf<String?>(null, null), seen)
    }

    @Test
    fun `a response without signature headers is rejected and never cached`() = runBlocking {
        route("/entitlements" to { unsigned() })
        val storage = MemoryStorage()
        val client = makeClient(storage = storage)

        assertFailsWith<RevnixError.BadResponse> { client.entitlements() }
        assertNull(storage.get("revnix.ent.${client.customerId()}"))
        assertNull(client.cachedEntitlements())
    }

    @Test
    fun `an unsigned read keeps the older signed entry and serves it stale`() = runBlocking {
        route("/entitlements" to onceThen(json(200, entitlementsBody)) { unsigned() })
        val storage = MemoryStorage()
        val client = makeClient(storage = storage, entitlementsTtl = Duration.ZERO)
        client.entitlements()
        val key = "revnix.ent.${client.customerId()}"
        val before = storage.get(key)
        assertNotNull(before)

        val served = client.entitlements()
        assertEquals(true, served.stale)
        assertEquals(before, storage.get(key))
    }

    @Test
    fun `a live response with a tampered body is rejected`() {
        assertLiveRejected { json(200, entitlementsBody(1L), signatureHeaders(entitlementsBody, entitlementsCid(it))) }
    }

    @Test
    fun `a live response signed by an unpinned key is rejected`() {
        val stranger = strangerKey()
        assertLiveRejected { json(200, entitlementsBody, signatureHeaders(entitlementsBody, entitlementsCid(it), key = stranger)) }
    }

    @Test
    fun `a live response signed for another customer is rejected`() {
        assertLiveRejected { json(200, entitlementsBody, signatureHeaders(entitlementsBody, "someone_else")) }
    }

    @Test
    fun `a live response signed for another api key is rejected`() {
        assertLiveRejected {
            json(200, entitlementsBody, signatureHeaders(entitlementsBody, entitlementsCid(it), apiKey = "rvx_pk_test_other"))
        }
    }

    @Test
    fun `the key hash is taken over the trimmed api key`() = runBlocking {
        route("/entitlements" to { json(200, entitlementsBody) })
        val client = makeClient(apiKey = "rvx_pk_test_abc ")
        client.entitlements()

        assertEquals(true, client.cachedEntitlements()?.entitlements?.first()?.isActive)
    }

    @Test
    fun `tampering storage after a verified read is still rejected`() = runBlocking {
        route("/entitlements" to { json(200, entitlementsBody(1L)) })
        val storage = MemoryStorage()
        val client = makeClient(storage = storage)
        client.entitlements()
        assertEquals(false, client.cachedEntitlements()!!.entitlements.first().isActive)
        assertEquals(false, client.cachedEntitlements()!!.entitlements.first().isActive)

        editCacheEntry(storage, client.customerId()) { mapOf("body" to JsonPrimitive(entitlementsBody)) }
        assertNull(client.cachedEntitlements())
    }

    // MARK: - Local expiry grace (spec: "REV-157 local expiry")

    private suspend fun cachedServe(expiresAt: Long?): Pair<RevnixClient, CustomerEntitlements> {
        route("/entitlements" to onceThen(json(200, entitlementsBody(expiresAt))) { disconnect() })
        val client = makeClient(entitlementsTtl = Duration.ZERO)
        val fresh = client.entitlements()
        // The fresh read is authoritative — served verbatim even when the
        // local clock disagrees.
        assertEquals(true, fresh.entitlements.first().isActive)
        return client to client.entitlements()
    }

    @Test
    fun `expired beyond the 3-day grace is served inactive from cache`() = runBlocking {
        val (client, cached) = cachedServe(System.currentTimeMillis() - 5 * dayMs)
        assertEquals(true, cached.stale)
        assertEquals(false, cached.entitlements.first().isActive)
        assertFalse(client.isEntitled("pro"))
    }

    @Test
    fun `expired within the grace is still active`() = runBlocking {
        // The renewal an offline device cannot see.
        val (client, cached) = cachedServe(System.currentTimeMillis() - 1 * dayMs)
        assertEquals(true, cached.stale)
        assertEquals(true, cached.entitlements.first().isActive)
        assertTrue(client.isEntitled("pro"))
    }

    @Test
    fun `no expiresAt is untouched`() = runBlocking {
        val (_, cached) = cachedServe(null)
        assertEquals(true, cached.entitlements.first().isActive)
    }

    @Test
    fun `cachedEntitlements applies the same expiry evaluation`() = runBlocking {
        val (client, _) = cachedServe(System.currentTimeMillis() - 5 * dayMs)
        assertEquals(false, client.cachedEntitlements()?.entitlements?.first()?.isActive)
    }

    // MARK: - Persisted purchase retry (spec: "C7 persisted purchase retry")

    private val purchase = RegisterPurchaseInput(
        source = RevnixStore.APPLE,
        token = "orig.1",
        productId = "pro.monthly",
        transactionId = "txn.1",
    )

    @Test
    fun `a failed registerPurchase is queued then drained on retry`() = runBlocking {
        route("/purchases" to { disconnect() })
        val storage = MemoryStorage()
        val client = makeClient(storage = storage)

        assertFailsWith<RevnixError.Network> { client.registerPurchase(purchase) }
        assertEquals(1, client.pendingPurchaseCount())
        // Persisted under the documented key, keyed source:token:transactionId.
        assertTrue(storage.get("revnix.pendingPurchases")!!.contains("apple:orig.1:txn.1"))
        assertNull(storage.get("revnix.placementsInvalidatedAt"))

        // A later launch with connectivity drains it (idempotent server-side
        // via the shared purchaseKey). A FRESH client proves the queue
        // survived process death, not just in-memory state.
        route("/purchases" to { json(201, purchaseBody) })
        val relaunched = makeClient(storage = storage)
        assertEquals(1, relaunched.retryPendingPurchases())
        assertEquals(0, relaunched.pendingPurchaseCount())
        assertTrue(storage.get("revnix.placementsInvalidatedAt") != null)
    }

    @Test
    fun `the same failing purchase is not queued twice`() = runBlocking {
        route("/purchases" to { disconnect() })
        val client = makeClient()
        runCatching { client.registerPurchase(purchase) }
        runCatching { client.registerPurchase(purchase) }
        assertEquals(1, client.pendingPurchaseCount())
    }

    private fun seededPurchase(id: String, queuedAt: Long?) =
        """{"key":"apple:seed:$id","source":"apple","token":"seed","productId":"pro.monthly","transactionId":"$id"""" +
            (queuedAt?.let { ""","queuedAt":$it}""" } ?: "}")

    @Test
    fun `the purchase queue is capped at 100, dropping the oldest`() = runBlocking {
        route("/purchases" to { disconnect() })
        val storage = MemoryStorage()
        storage.set(
            "revnix.pendingPurchases",
            (0 until 100).joinToString(",", "[", "]") { seededPurchase("q$it", 1_700_000_000_000) },
        )
        val diagnostics = mutableListOf<RevnixDiagnostic>()
        val client = makeClient(storage = storage, onDiagnostic = { diagnostics += it })

        runCatching { client.registerPurchase(purchase) }

        assertEquals(100, client.pendingPurchaseCount())
        val stored = storage.get("revnix.pendingPurchases")!!
        assertFalse(stored.contains("apple:seed:q0\""))
        assertTrue(stored.contains("apple:seed:q1\""))
        assertTrue(stored.contains("apple:orig.1:txn.1"))
        assertTrue(diagnostics.any { it.op == "purchaseQueue" })
    }

    @Test
    fun `queued purchases expire after 30 days and unstamped ones count from now`() = runBlocking {
        route("/purchases" to { disconnect() })
        val clock = TestClock(1_700_000_000_000L)
        val storage = MemoryStorage()
        storage.set(
            "revnix.pendingPurchases",
            "[${seededPurchase("old", clock.now() - 31 * dayMs)},${seededPurchase("legacy", null)}]",
        )
        val diagnostics = mutableListOf<RevnixDiagnostic>()
        val client = makeClient(now = clock::now, storage = storage, onDiagnostic = { diagnostics += it })

        assertEquals(0, client.retryPendingPurchases())
        assertEquals(1, client.pendingPurchaseCount())
        assertTrue(storage.get("revnix.pendingPurchases")!!.contains("\"queuedAt\":${clock.now()}"))
        assertTrue(diagnostics.any { it.message == "expired apple:seed:old" })

        clock.advance(31 * dayMs)
        assertEquals(0, client.retryPendingPurchases())
        assertEquals(0, client.pendingPurchaseCount())
        assertTrue(diagnostics.any { it.message == "expired apple:seed:legacy" })
    }

    @Test
    fun `a deliberate purchase rejection is not queued`() = runBlocking {
        route("/purchases" to { json(409, """{"error":"blocked"}""") })
        val client = makeClient()
        val err = assertFailsWith<RevnixError.PurchaseBlocked> {
            client.registerPurchase(purchase)
        }
        assertFalse(err.isRetryable)
        assertEquals(0, client.pendingPurchaseCount())
    }

    @Test
    fun `checkout posts the current customer id and returns the url`() = runBlocking {
        var seen: RecordedRequest? = null
        route("/v1/checkout" to { seen = it; json(200, """{"url":"https://checkout.stripe.com/c/pay_1"}""") })
        val client = makeClient()
        val url = client.checkout("pro.monthly", "https://app.example/ok", "https://app.example/no")
        assertEquals("https://checkout.stripe.com/c/pay_1", url)
        val req = seen!!
        assertEquals("POST", req.method)
        assertEquals("/v1/checkout", req.path)
        val body = Json.parseToJsonElement(req.body.readUtf8()).jsonObject
        assertEquals(client.customerId(), body["customerId"]!!.jsonPrimitive.content)
        assertEquals("pro.monthly", body["productId"]!!.jsonPrimitive.content)
        assertEquals("https://app.example/ok", body["successUrl"]!!.jsonPrimitive.content)
        assertEquals("https://app.example/no", body["cancelUrl"]!!.jsonPrimitive.content)
    }

    @Test
    fun `checkout refuses an empty argument before any request`() = runBlocking {
        val client = makeClient()
        assertFailsWith<IllegalArgumentException> { client.checkout("", "https://a.example/ok", "https://a.example/no") }
        assertFailsWith<IllegalArgumentException> { client.checkout("pro", "", "https://a.example/no") }
        assertFailsWith<IllegalArgumentException> { client.checkout("pro", "https://a.example/ok", "") }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `checkout surfaces a 409 with the server message`() = runBlocking {
        route("/v1/checkout" to { json(409, """{"error":"This customer already has this plan.","requestId":"r1"}""") })
        val err = assertFailsWith<RevnixError.PurchaseBlocked> {
            makeClient().checkout("pro", "https://a.example/ok", "https://a.example/no")
        }
        assertEquals("This customer already has this plan.", err.message)
    }

    private val webCode = "rvx_web_" + "a1".repeat(16)

    @Test
    fun `redeemWebPurchase posts the code from the opening link`() = runBlocking {
        var seen: RecordedRequest? = null
        route("/v1/web-purchases/redeem" to { seen = it; json(200, """{"customerId":"rvx_anon_x","redeemed":true}""") })
        val client = makeClient(readYourWritesDelays = emptyList())
        val cid = client.customerId()
        assertTrue(client.redeemWebPurchase("northwind://open?revnix_web=$webCode"))
        val req = seen!!
        assertEquals("POST", req.method)
        assertEquals("/v1/web-purchases/redeem", req.path)
        val body = Json.parseToJsonElement(req.body.readUtf8()).jsonObject
        assertEquals(cid, body["customerId"]!!.jsonPrimitive.content)
        assertEquals(webCode, body["code"]!!.jsonPrimitive.content)
    }

    @Test
    fun `redeemWebPurchase reads a bare or encoded code`() {
        assertEquals(webCode, RevnixClient.webPurchaseCode(" $webCode "))
        assertEquals(webCode, RevnixClient.webPurchaseCode("https://a.test/o#revnix_web=" + webCode.replace("_", "%5F")))
        assertEquals(webCode, RevnixClient.webPurchaseCode("myapp://open?x=1&revnix_web=$webCode&y=2"))
    }

    @Test
    fun `redeemWebPurchase without a code is false and sends nothing`() = runBlocking {
        val client = makeClient()
        for (input in listOf("northwind://open", "northwind://open?revnix_web=cust-1", "northwind://open?revnix_web=%E0%A4", "northwind://open?revnix_web=%zz", "", "rvx_anon_1")) {
            assertFalse(client.redeemWebPurchase(input), input)
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `redeemWebPurchase adopts the server's canonical id`() = runBlocking {
        route("/v1/web-purchases/redeem" to { json(200, """{"customerId":"user-42","redeemed":false}""") })
        val client = makeClient(readYourWritesDelays = emptyList())
        client.customerId()
        assertTrue(client.redeemWebPurchase(webCode))
        assertEquals("user-42", client.customerId())
    }

    @Test
    fun `redeemWebPurchase surfaces a 409 and keeps the customer`() = runBlocking {
        route("/v1/web-purchases/redeem" to { json(409, """{"error":"This web purchase is already linked to another account."}""") })
        val client = makeClient(readYourWritesDelays = listOf(1.milliseconds))
        val before = client.customerId()
        val err = assertFailsWith<RevnixError.PurchaseBlocked> { client.redeemWebPurchase(webCode) }
        assertEquals("This web purchase is already linked to another account.", err.message)
        assertEquals(1, server.requestCount)
        assertEquals(before, client.customerId())
    }

    @Test
    fun `redeemWebPurchase retries a 404 on the delays, then throws`() = runBlocking {
        val notYet = """{"error":"No web purchase was found for this code."}"""
        route("/v1/web-purchases/redeem" to onceThen(json(404, notYet)) { json(200, """{"customerId":"rvx_anon_x","redeemed":true}""") })
        assertTrue(makeClient(readYourWritesDelays = listOf(1.milliseconds, 1.milliseconds)).redeemWebPurchase(webCode))
        assertEquals(2, server.requestCount)

        route("/v1/web-purchases/redeem" to { json(404, notYet) })
        assertFailsWith<RevnixError.NotFound> {
            makeClient(readYourWritesDelays = listOf(1.milliseconds, 1.milliseconds)).redeemWebPurchase(webCode)
        }
        assertEquals(5, server.requestCount)
    }

    @Test
    fun `redeemWebPurchase waits for the entitlements to cover it`() = runBlocking {
        route(
            "/v1/web-purchases/redeem" to { json(200, """{"customerId":"cust_1","redeemed":true,"seq":9}""") },
            "/entitlements" to onceThen(json(200, entitlementsBody)) {
                json(200, entitlementsBody.replace("\"cursor\":7", "\"cursor\":9"))
            },
        )
        val client = makeClient(readYourWritesDelays = listOf(1.milliseconds, 1.milliseconds))
        assertTrue(client.redeemWebPurchase(webCode))
        assertEquals(9L, client.cachedEntitlements()?.cursor)
    }

    @Test
    fun `a 404 purchase is queued and kept by the drain while it still 404s`() = runBlocking {
        route("/purchases" to { json(404, """{"error":"unknown product"}""") })
        val client = makeClient()

        assertFailsWith<RevnixError.NotFound> { client.registerPurchase(purchase) }
        assertEquals(1, client.pendingPurchaseCount())
        assertEquals(0, client.retryPendingPurchases())
        assertEquals(1, client.pendingPurchaseCount())

        route("/purchases" to { json(201, purchaseBody) })
        assertEquals(1, client.retryPendingPurchases())
        assertEquals(0, client.pendingPurchaseCount())
    }

    @Test
    fun `a logout during a merging registerPurchase keeps the new anonymous id`() = runBlocking {
        val client = makeClient()
        var loggedOut: String? = null
        route("/purchases" to {
            loggedOut = client.logout()
            json(201, purchaseBody)
        })
        client.customerId()

        client.registerPurchase(purchase)

        assertEquals(loggedOut, client.customerId())
    }

    @Test
    fun `a queued purchase drains as its buyer after a logout`() = runBlocking {
        route("/purchases" to { disconnect() })
        val client = makeClient()
        val buyer = client.customerId()
        assertFailsWith<RevnixError.Network> { client.registerPurchase(purchase) }
        val afterLogout = client.logout()
        while (server.takeRequest(100, java.util.concurrent.TimeUnit.MILLISECONDS) != null) Unit

        route("/purchases" to { json(201, purchaseBody) })
        assertEquals(1, client.retryPendingPurchases())

        val sent = kotlinx.serialization.json.Json.parseToJsonElement(
            server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!.body.readUtf8(),
        ).jsonObject
        assertEquals(buyer, sent["customerId"]!!.jsonPrimitive.content)
        assertEquals(afterLogout, client.customerId())
    }

    @Test
    fun `concurrent first customerId calls mint one id`() {
        repeat(20) {
            val client = makeClient()
            val start = java.util.concurrent.CountDownLatch(1)
            val ids = Collections.synchronizedSet(mutableSetOf<String>())
            val threads = List(16) { Thread { start.await(); ids += client.customerId() }.apply { start() } }
            start.countDown()
            threads.forEach { it.join() }
            assertEquals(setOf(client.customerId()), ids)
        }
    }

    // MARK: - Cache fallback discipline (spec: "REV-198")

    @Test
    fun `a revoked key 401 is not papered over by the cache`() = runBlocking {
        route("/entitlements" to onceThen(json(200, entitlementsBody)) {
            json(401, """{"error":"revoked"}""")
        })
        val client = makeClient(entitlementsTtl = Duration.ZERO)
        client.entitlements() // cached
        val err = assertFailsWith<RevnixError.Auth> { client.entitlements() }
        assertEquals(401, err.status)
        assertFalse(err.isRetryable)
    }

    @Test
    fun `isEntitled answers false for a revoked key even with an active entitlement cached`() = runBlocking {
        route("/entitlements" to onceThen(json(200, entitlementsBody)) {
            json(401, """{"error":"revoked"}""")
        })
        val client = makeClient(entitlementsTtl = Duration.ZERO)
        client.entitlements()
        assertFalse(client.isEntitled("pro"))
    }

    @Test
    fun `with a cached snapshot the entitlements fetch is capped at 3 s and serves the cache`() = runBlocking {
        route("/entitlements" to onceThen(json(200, entitlementsBody)) {
            json(200, entitlementsBody).setHeadersDelay(6, java.util.concurrent.TimeUnit.SECONDS)
        })
        val client = makeClient(entitlementsTtl = Duration.ZERO)
        client.entitlements()

        val started = System.currentTimeMillis()
        val snapshot = client.entitlements()
        val elapsed = System.currentTimeMillis() - started

        assertEquals(true, snapshot.stale)
        assertTrue(elapsed in 2_500..5_000, "took ${elapsed}ms")
    }

    @Test
    fun `isEntitled still serves the cache on a transient failure`() = runBlocking {
        route("/entitlements" to onceThen(json(200, entitlementsBody)) {
            json(503, """{"error":"unavailable"}""")
        })
        val client = makeClient(entitlementsTtl = Duration.ZERO)
        client.entitlements()
        assertTrue(client.isEntitled("pro"))
    }

    @Test
    fun `an unknown placement 404 is not papered over by the cache`() = runBlocking {
        route("/placements" to onceThen(json(200, placementBody)) {
            json(404, """{"error":"unknown placement"}""")
        })
        val storage = MemoryStorage()
        val client = makeClient(storage = storage)
        client.resolvePlacement("main")
        assertEquals("off_1", client.resolvePlacement("main").offering.offeringId)
        awaitCondition { storage.get("revnix.placement.main") == null }
        assertFailsWith<RevnixError.NotFound> { client.resolvePlacement("main") }
        Unit
    }

    @Test
    fun `a cached placement under 24 h answers first and refreshes in the background, an older one goes to the network`() =
        runBlocking {
            route("/placements" to onceThen(json(200, placementBody)) { json(200, placementExperimentBody) })
            val storage = MemoryStorage()
            val clock = TestClock(1_700_000_000_000L)
            val client = makeClient(now = clock::now, storage = storage)

            assertEquals(1, client.resolvePlacement("main").revision)
            clock.advance(23 * 3600_000L)
            assertEquals(1, client.resolvePlacement("main").revision)
            awaitCondition { storage.get("revnix.placement.main").orEmpty().contains("var_b") }
            assertEquals(3, client.resolvePlacement("main").revision)

            val storage2 = MemoryStorage()
            val clock2 = TestClock(1_700_000_000_000L)
            val client2 = makeClient(now = clock2::now, storage = storage2)
            client2.resolvePlacement("main")
            clock2.advance(25 * 3600_000L)
            route("/placements" to { json(404, """{"error":"unknown placement"}""") })
            assertFailsWith<RevnixError.NotFound> { client2.resolvePlacement("main") }
            Unit
        }

    @Test
    fun `a cached placement is not served first for another customer, after setAttributes, or after a purchase`() = runBlocking {
        val resolves = AtomicInteger(0)
        route(
            "/placements" to { resolves.incrementAndGet(); json(200, placementBody) },
            "/attributes" to { json(200, "{}") },
        )
        val clock = TestClock(1_700_000_000_000L)
        val client = makeClient(now = clock::now)

        client.resolvePlacement("main")
        client.logout()
        client.resolvePlacement("main")
        assertEquals(2, resolves.get())

        clock.advance(1)
        client.setAttributes(mapOf("country" to "PK"))
        client.resolvePlacement("main")
        assertEquals(3, resolves.get())

        val cid = client.customerId()
        route(
            "/placements" to { resolves.incrementAndGet(); json(200, placementBody) },
            "/purchases" to { json(201, purchaseBody.replace("cust_1", cid)) },
        )
        clock.advance(1)
        client.registerPurchase(purchase)
        client.resolvePlacement("main")
        assertEquals(4, resolves.get())
    }

    @Test
    fun `a refresh in flight when placements are invalidated is not served cache-first afterwards`() = runBlocking {
        val resolves = AtomicInteger(0)
        val refreshStarted = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        route(
            "/placements" to {
                if (resolves.incrementAndGet() == 2) {
                    refreshStarted.countDown()
                    release.await(2, java.util.concurrent.TimeUnit.SECONDS)
                }
                json(200, placementBody)
            },
            "/attributes" to { json(200, "{}") },
        )
        val storage = MemoryStorage()
        val clock = TestClock(1_700_000_000_000L)
        val client = makeClient(now = clock::now, storage = storage)

        client.resolvePlacement("main")
        clock.advance(1)
        client.resolvePlacement("main")
        assertTrue(refreshStarted.await(2, java.util.concurrent.TimeUnit.SECONDS))
        clock.advance(1)
        client.setAttributes(mapOf("country" to "PK"))
        release.countDown()
        awaitCondition { storage.get("revnix.placementAt.main").orEmpty().contains("1700000000001") }

        client.resolvePlacement("main")
        assertEquals(3, resolves.get())
    }

    @Test
    fun `preload fetches every key into the cache and skips the ones that fail`() = runBlocking {
        route(
            "/placements/main" to { json(200, placementBody) },
            "/placements/gone" to { json(404, """{"error":"unknown placement"}""") },
        )
        val storage = MemoryStorage()
        val client = makeClient(storage = storage)

        val resolved = client.preload(listOf("main", "gone"))

        assertEquals(listOf("main"), resolved.map { it.placementKey })
        assertNotNull(storage.get("revnix.placement.main"))
        assertNull(storage.get("revnix.placement.gone"))
    }

    private fun awaitCondition(timeoutMs: Long = 2000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            assertTrue(System.currentTimeMillis() < deadline, "condition not met in ${timeoutMs}ms")
            Thread.sleep(10)
        }
    }

    // MARK: - Paywall config decoding (REV-028 templates)

    @Test
    fun `a full templated paywall config decodes typed`() = runBlocking {
        route("/placements" to { json(200, paywallFullBody) })
        val client = makeClient()
        val paywall = assertNotNull(client.resolvePlacement("main").paywall)
        assertEquals("pw_1", paywall.paywallId)
        assertEquals("Summer promo", paywall.name)
        val config = paywall.config
        assertEquals("reveal", config.template)
        assertEquals("light", config.mode)
        assertEquals("Go Pro", config.headline)
        assertEquals("star", config.features.single().icon)
        assertEquals("pkg_1", config.highlightPackageId)
        assertEquals(4.8, config.review?.rating)
        assertEquals("Join 2M+ users", config.review?.count)
        assertEquals("PKR 9,999", config.offer?.strikethroughPrice)
        assertEquals("Ends tonight", config.offer?.urgencyText)
        assertEquals(false, config.footer?.showTerms)
        assertEquals("https://revnix.io/terms", config.footer?.termsUrl)
        assertNull(config.footer?.privacyUrl)
    }

    @Test
    fun `a legacy minimal paywall config still decodes`() = runBlocking {
        route("/placements" to { json(200, paywallLegacyBody) })
        val client = makeClient()
        val paywall = assertNotNull(client.resolvePlacement("main").paywall)
        val config = paywall.config
        assertEquals("focus", config.template)
        assertEquals("Unlock", config.headline)
        assertEquals("Feature one", config.features.single().title)
        assertNull(config.mode)
        assertNull(config.review)
        assertNull(config.offer)
        assertNull(config.footer)
    }

    // MARK: - Raw wire passthrough (bridges that render the paywall themselves)

    private val placementDesignedBody = """
        {"status":"ok","placementKey":"main","revision":5,"offering":{"offeringId":"off_3","displayName":"Designed","packages":[{"packageId":"pkg_3","productId":"pro.yearly"}]},"paywall":{"paywallId":"pw_1","name":"Main","config":{"template":"focus","headline":"Unlock","ctaLabel":"Go","blocks":{"version":1,"layout":"flow","blocks":[{"type":"hologram","spin":3}]},"futureField":"kept"}},"experiment":{"key":"summer-pricing","variantId":"var_b"}}
    """.trimIndent()

    /**
     * `paywallJson` / `experimentJson` are the wire values untouched: a block
     * type and a config field this SDK does not know survive there, while the
     * typed `paywall` still decodes beside them — and the cache stores the raw
     * copy, so offline hands a bridge the same document.
     */
    @Test
    fun `raw paywall and experiment survive beside the typed views`() = runBlocking {
        route("/placements" to onceThen(json(200, placementDesignedBody)) { disconnect() })
        val client = makeClient()
        val live = client.resolvePlacement("main")
        assertEquals("pw_1", live.paywall?.paywallId)
        val config = live.paywallJson!!.jsonObject["config"]!!.jsonObject
        assertEquals("kept", config["futureField"]!!.jsonPrimitive.content)
        val firstBlock = config["blocks"]!!.jsonObject["blocks"]!!.jsonArray.first().jsonObject
        assertEquals("hologram", firstBlock["type"]!!.jsonPrimitive.content)
        assertEquals("var_b", live.experimentJson!!.jsonObject["variantId"]!!.jsonPrimitive.content)

        // Offline now → the cached resolution carries the same raw document.
        val cached = client.resolvePlacement("main")
        assertEquals(live.paywallJson, cached.paywallJson)
        assertEquals(live.experimentJson, cached.experimentJson)
        assertEquals(live.paywall, cached.paywall)
    }

    /**
     * A paywall the typed model cannot read (no `headline` / `ctaLabel`, an
     * experiment missing `variantId`) must not fail the resolution — the
     * offering and the raw copies still arrive, the typed views are null.
     */
    @Test
    fun `an untypeable paywall still delivers the offering and the raw copies`() = runBlocking {
        route("/placements" to { json(200, """{"status":"ok","placementKey":"main","revision":6,"offering":{"offeringId":"off_4","displayName":"Blocks only","packages":[{"packageId":"pkg_4","productId":"pro.weekly"}]},"paywall":{"paywallId":"pw_2","name":"Next","config":{"template":"canvas","blocks":{"version":2,"layout":"grid","blocks":[]}}},"experiment":{"key":"k"}}""") })
        val client = makeClient()
        val resolution = client.resolvePlacement("main")
        assertEquals("off_4", resolution.offering.offeringId)
        assertNull(resolution.paywall)
        assertNull(resolution.experiment)
        assertEquals("pw_2", resolution.paywallJson!!.jsonObject["paywallId"]!!.jsonPrimitive.content)
        assertEquals("k", resolution.experimentJson!!.jsonObject["key"]!!.jsonPrimitive.content)
    }

    @Test
    fun `raw copies are null when the wire has none`() = runBlocking {
        route("/placements" to onceThen(json(200, placementNullExperimentBody)) { json(200, placementBody) })
        val client = makeClient()
        val nullCase = client.resolvePlacement("main")
        assertNull(nullCase.paywallJson)
        assertNull(nullCase.experimentJson)
        val absentCase = client.resolvePlacement("main")
        assertNull(absentCase.paywallJson)
        assertNull(absentCase.experimentJson)
    }

    // MARK: - Device attribute contract (REV-268)

    @Test
    fun `every resolve carries the device facts with the SDK-owned fields added`() = runBlocking {
        route("/placements" to { json(200, placementBody) })
        val storage = MemoryStorage()
        val client = makeClient(now = { 1_700_000_000_000 }, storage = storage)
        client.resolvePlacement("main")
        val header = server.takeRequest().getHeader("X-Revnix-Device")
        assertNotNull(header)
        val facts = decodeDeviceHeader(header)
        assertEquals("android", facts["platform"]?.jsonPrimitive?.content)
        assertEquals("15", facts["osVersion"]?.jsonPrimitive?.content)
        assertEquals("1.2.10", facts["appVersion"]?.jsonPrimitive?.content)
        assertEquals("en-US", facts["locale"]?.jsonPrimitive?.content)
        assertEquals("USD", facts["currency"]?.jsonPrimitive?.content)
        assertEquals("US", facts["storefront"]?.jsonPrimitive?.content)
        assertEquals("Pixel 8", facts["model"]?.jsonPrimitive?.content)
        assertEquals("true", facts["sandbox"]?.jsonPrimitive?.content)
        assertEquals("1700000000000", facts["installedAt"]?.jsonPrimitive?.content)
        assertEquals("true", facts["firstOpen"]?.jsonPrimitive?.content)
        assertNotNull(facts["sdkVersion"])
        assertEquals("1700000000000", storage.get("revnix.installedAt"))

        // A later session on the same storage: same install date, not the
        // first open any more.
        val later = makeClient(now = { 1_700_086_400_000 }, storage = storage)
        later.resolvePlacement("main")
        val second = decodeDeviceHeader(server.takeRequest().getHeader("X-Revnix-Device")!!)
        assertEquals("1700000000000", second["installedAt"]?.jsonPrimitive?.content)
        assertEquals("false", second["firstOpen"]?.jsonPrimitive?.content)
    }

    @Test
    fun `device facts can be disabled and the header is then absent`() = runBlocking {
        route("/placements" to { json(200, placementBody) })
        val client = makeClient(device = null)
        client.resolvePlacement("main")
        assertNull(server.takeRequest().getHeader("X-Revnix-Device"))
    }

    @Test
    fun `registerInstall omits integrity when deviceIntegrity is not configured`() = runBlocking {
        route("v1/installs" to { json(200, "{}") })
        val client = makeClient()
        client.registerInstall()
        val body = requestBody(server.takeRequest())
        assertNull(body["integrity"])
    }

    @Test
    fun `registerInstall stores the advertising id once and deletes it after an opt-out`() = runBlocking {
        val sent = Collections.synchronizedList(mutableListOf<String>())
        route(
            "v1/installs" to { json(200, "{}") },
            "/attributes" to { sent += requestBody(it)["attributes"].toString(); json(200, "{}") },
            "v1/customers" to { json(200, "{}") },
        )
        val storage = MemoryStorage()
        var adId: String? = null

        suspend fun launch(source: suspend () -> String?) =
            makeClient(storage = storage, advertisingId = source).also {
                it.registerInstall()
                it.advertisingIdJob!!.join()
            }

        launch { adId }
        assertEquals(emptyList<String>(), sent)

        adId = "38400000-8cf0-11bd-b23e-10b96e40000d"
        launch { adId }
        launch { adId }
        assertEquals(listOf("""{"gps_adid":"38400000-8cf0-11bd-b23e-10b96e40000d"}"""), sent)

        launch { throw java.io.IOException("play services updating") }
        assertEquals(1, sent.size)

        adId = null
        launch { adId }
        assertEquals("""{"gps_adid":null}""", sent.last())
        assertEquals(2, sent.size)
    }

    @Test
    fun `a slow advertising id source never delays the install report`() = runBlocking {
        route("v1/installs" to { json(200, "{}") }, "v1/customers" to { json(200, "{}") })
        val client = makeClient(advertisingId = { kotlinx.coroutines.awaitCancellation() })

        client.registerInstall()

        assertTrue(server.takeRequest().path!!.contains("v1/installs"))
        assertTrue(client.advertisingIdJob!!.isActive)
    }

    @Test
    fun `registerInstall carries the integrity token and feeds the expected nonce`() = runBlocking {
        route("v1/installs" to { json(200, "{}") })
        var receivedNonce: String? = null
        val client = makeClient(deviceIntegrity = { nonce -> receivedNonce = nonce; "tok" })

        client.registerInstall()

        val body = requestBody(server.takeRequest())
        val integrity = body["integrity"]!!.jsonObject
        assertEquals("android", integrity["platform"]!!.jsonPrimitive.content)
        assertEquals("tok", integrity["token"]!!.jsonPrimitive.content)
        assertEquals(client.integrityNonce(client.customerId()), receivedNonce)
        assertEquals("ungWv48Bz-pBQUDeXa4iI7ADYaOWF3qctBD_YfIAFa0", client.integrityNonce("abc"))
    }

    @Test
    fun `registerInstall still posts when deviceIntegrity throws`() = runBlocking {
        route("v1/installs" to { json(200, "{}") })
        val diagnostics = mutableListOf<String>()
        val client = makeClient(
            deviceIntegrity = { throw RuntimeException("no play services") },
            onDiagnostic = { diagnostics += it.op },
        )

        client.registerInstall()

        val body = requestBody(server.takeRequest())
        assertNull(body["integrity"])
        assertTrue(diagnostics.contains("deviceIntegrity"))
    }

    @Test
    fun `a cancelled integrity provider never blocks later install-creating requests`() = runBlocking {
        route(
            "v1/installs" to { json(200, "{}") },
            "v1/attribution" to { json(200, "{}") },
        )
        val diagnostics = mutableListOf<String>()
        val client = makeClient(
            deviceIntegrity = { throw CancellationException("x") },
            onDiagnostic = { diagnostics += it.op },
        )

        client.registerInstall()
        client.setAttribution(provider = "adjust", network = "Facebook Installs")

        repeat(2) { assertNull(requestBody(server.takeRequest())["integrity"]) }
        assertTrue(diagnostics.contains("deviceIntegrity"))
    }

    @Test
    fun `the integrity provider runs once for concurrent install-creating requests, and every body carries the same token`() = runBlocking {
        route(
            "v1/installs" to { json(200, "{}") },
            "v1/attribution" to { json(200, "{}") },
        )
        val calls = AtomicInteger(0)
        val client = makeClient(
            deviceIntegrity = {
                calls.incrementAndGet()
                delay(50)
                "tok"
            },
        )

        client.customerId()
        val install = async { client.registerInstall() }
        client.handleInstallReferrer("utm_source=x")
        client.setAttribution(provider = "adjust", network = "Facebook Installs")
        install.await()

        val bodies = (1..3).map {
            requestBody(server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!)
        }
        bodies.forEach { body ->
            assertEquals("tok", body["integrity"]!!.jsonObject["token"]!!.jsonPrimitive.content)
        }
        assertEquals(1, calls.get())
    }

    // MARK: - Reinstall handling (MS2)

    @Test
    fun `registerInstall carries deviceKey in the body but never in the X-Revnix-Device header`() = runBlocking {
        route(
            "/placements" to { json(200, placementBody) },
            "v1/installs" to { json(200, "{}") },
        )
        val client = makeClient(device = fixedDevice.copy(deviceKey = "dk_test"))

        client.resolvePlacement("main")
        val header = decodeDeviceHeader(server.takeRequest().getHeader("X-Revnix-Device")!!)
        assertNull(header["deviceKey"])

        client.registerInstall()
        val installBody = requestBody(server.takeRequest())
        assertEquals("dk_test", installBody["deviceKey"]!!.jsonPrimitive.content)
    }

    @Test
    fun `registerInstall omits deviceKey when the device facts have none`() = runBlocking {
        route("v1/installs" to { json(200, "{}") })
        val client = makeClient(device = fixedDevice)
        client.registerInstall()
        val body = requestBody(server.takeRequest())
        assertNull(body["deviceKey"])
    }

    @Test
    fun `handleInstallReferrer also carries deviceKey`() = runBlocking {
        route("v1/installs" to { json(200, "{}") })
        val client = makeClient(device = fixedDevice.copy(deviceKey = "dk_test"))
        client.handleInstallReferrer("utm_source=x")
        val body = requestBody(server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!)
        assertEquals("dk_test", body["deviceKey"]!!.jsonPrimitive.content)
    }

    @Test
    fun `overriddenBy keeps deviceKey when the override has none, and overrides it when set`() {
        val base = fixedDevice.copy(deviceKey = "dk_base")
        val unchanged = base.overriddenBy(DeviceFacts(platform = "android"))
        assertEquals("dk_base", unchanged.deviceKey)

        val overridden = base.overriddenBy(DeviceFacts(deviceKey = "dk_override"))
        assertEquals("dk_override", overridden.deviceKey)
    }

    @Test
    fun `detect answers from the running JVM`() {
        val facts = DeviceFacts.detect()
        assertNotNull(facts.locale)
        // No Android on a plain JVM test run: platform and model stay unknown
        // rather than guessed.
        assertNull(facts.platform)
        assertNull(facts.model)
    }

    // MARK: - Experiments (REV-219)

    @Test
    fun `an experiment assignment decodes and round-trips through the cache`() = runBlocking {
        route("/placements" to onceThen(json(200, placementExperimentBody)) { disconnect() })
        val client = makeClient()
        val live = client.resolvePlacement("main")
        assertEquals("summer-price-test", live.experiment?.key)
        assertEquals("var_b", live.experiment?.variantId)
        assertEquals("off_2", live.offering.offeringId)

        // Offline now → the cached resolution keeps the assignment.
        val cached = client.resolvePlacement("main")
        assertEquals("summer-price-test", cached.experiment?.key)
        assertEquals("var_b", cached.experiment?.variantId)
    }

    @Test
    fun `a null or absent experiment field decodes as null`() = runBlocking {
        route("/placements" to onceThen(json(200, placementNullExperimentBody)) {
            json(200, placementBody)
        })
        val client = makeClient()
        assertNull(client.resolvePlacement("main").experiment) // explicit null
        assertNull(client.resolvePlacement("main").experiment) // absent (older server)
    }

    @Test
    fun `the resolve request carries the customer id for sticky assignment`() = runBlocking {
        route("/placements" to { json(200, placementBody) })
        val client = makeClient()
        client.resolvePlacement("main")
        val sent = server.takeRequest()
        assertEquals(client.customerId(), sent.requestUrl?.queryParameter("customer"))
    }

    @Test
    fun `a 500 still falls back to the cache`() = runBlocking {
        route("/entitlements" to onceThen(json(200, entitlementsBody)) {
            json(500, """{"error":"boom"}""")
        })
        val client = makeClient(entitlementsTtl = Duration.ZERO)
        client.entitlements()
        val cached = client.entitlements()
        assertEquals(true, cached.stale)
        assertEquals(true, cached.entitlements.first().isActive)
    }

    // MARK: - Offline cache age bound (spec: "REV-198")

    @Test
    fun `the cache age ceiling serves inactive`() = runBlocking {
        route("/entitlements" to onceThen(json(200, entitlementsBody)) {
            json(500, """{"error":"down"}""")
        })
        val clock = TestClock(System.currentTimeMillis())
        val client = makeClient(now = clock::now)
        client.entitlements()

        // 15 days later, offline: past the 14-day ceiling → all inactive.
        clock.advance(15 * dayMs)
        val served = client.entitlements()
        assertEquals(true, served.stale)
        assertEquals(false, served.entitlements.first().isActive)
    }

    @Test
    fun `within the offline window it still grants`() = runBlocking {
        route("/entitlements" to onceThen(json(200, entitlementsBody)) {
            json(500, """{"error":"down"}""")
        })
        val clock = TestClock(System.currentTimeMillis())
        val client = makeClient(now = clock::now)
        client.entitlements()

        clock.advance(13 * dayMs)
        val served = client.entitlements()
        assertEquals(true, served.stale)
        assertEquals(true, served.entitlements.first().isActive)
    }

    @Test
    fun `a rolled-back clock serves inactive`() = runBlocking {
        route("/entitlements" to onceThen(json(200, entitlementsBody)) {
            json(500, """{"error":"down"}""")
        })
        val clock = TestClock(System.currentTimeMillis())
        val client = makeClient(now = clock::now)
        client.entitlements()

        // Roll the clock back 30 minutes, go offline → all inactive.
        clock.advance(-30 * 60 * 1000)
        val served = client.entitlements()
        assertEquals(true, served.stale)
        assertEquals(false, served.entitlements.first().isActive)
    }

    // MARK: - Soft TTL + coalescing (spec: "REV-199")

    @Test
    fun `reads within the TTL cost one request and concurrent reads share one`() = runBlocking {
        route("/entitlements" to { json(200, entitlementsBody) })
        val client = makeClient()

        // Concurrent burst — a screen full of gates → one request.
        listOf(
            async { client.isEntitled("pro") },
            async { client.isEntitled("pro") },
            async { client.entitlements() },
        ).awaitAll()
        assertEquals(1, server.requestCount)

        // Within the TTL → still one.
        client.entitlements()
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `a zero TTL restores always-fetch`() = runBlocking {
        route("/entitlements" to { json(200, entitlementsBody) })
        val client = makeClient(entitlementsTtl = Duration.ZERO)
        client.entitlements()
        client.entitlements()
        assertEquals(2, server.requestCount)
    }

    /**
     * Regression: `waitForEntitlements` must bypass the soft TTL. Polling
     * through the TTL re-read the SAME cached snapshot, so the cursor never
     * advanced and every post-purchase unlock spun until it gave up whenever a
     * gate had been checked in the preceding 30 s.
     */
    @Test
    fun `waitForEntitlements bypasses the soft TTL`() = runBlocking {
        route("/entitlements" to onceThen(json(200, entitlementsBody)) {
            json(
                200,
                """{"customerId":"cust_1","cursor":9,"entitlements":[{"entitlementId":"pro","isActive":true,"expiresAt":4102444800000,"sources":[]}]}""",
            )
        })
        // Default 30 s TTL stays ON — that is the point of the regression.
        val client = makeClient()
        assertEquals(7L, client.entitlements().cursor)

        val settled = client.waitForEntitlements(9)
        assertEquals(9L, settled.cursor)
        assertEquals(false, settled.stale)
    }

    @Test
    fun `waitForEntitlements does not resolve on an unsigned response`() = runBlocking {
        route("/entitlements" to onceThen(json(200, entitlementsBody)) {
            unsigned().setBody(entitlementsBody.replace("\"cursor\":7", "\"cursor\":9"))
        })
        val client = makeClient(readYourWritesDelays = listOf(10.milliseconds, 10.milliseconds))
        assertEquals(7L, client.waitForEntitlements(9).cursor)
    }

    @Test
    fun `waitForEntitlements returns the last read when the cursor never catches up`() =
        runBlocking {
            route("/entitlements" to { json(200, entitlementsBody) })
            val client = makeClient(
                readYourWritesDelays = listOf(10.milliseconds, 10.milliseconds),
            )
            assertEquals(7L, client.waitForEntitlements(999).cursor)
        }

    // MARK: - Diagnostics (spec: "REV-200")

    @Test
    fun `a background failure reaches diagnostics and rides the next request header`() =
        runBlocking {
            val storage = MemoryStorage()
            // A queued purchase from a "previous launch" whose retry will fail.
            storage.set(
                "revnix.pendingPurchases",
                """[{"key":"apple:otx-9:tx-9","source":"apple","token":"otx-9","productId":"pro.monthly","transactionId":"tx-9"}]""",
            )
            route(
                "/purchases" to { disconnect() },
                "/entitlements" to { json(200, entitlementsBody) },
            )
            val events = mutableListOf<String>()
            val client = makeClient(
                storage = storage,
                entitlementsTtl = Duration.ZERO,
                onDiagnostic = { events += it.op },
            )

            assertEquals(0, client.retryPendingPurchases())
            assertTrue(events.isNotEmpty())
            // Retryable failure → the item stays queued for the next launch.
            assertEquals(1, client.pendingPurchaseCount())

            // The counter rides the next successful request…
            client.entitlements()
            val withHeader = server.takeRequest()
            val seen = generateSequence { server.takeRequest(1, java.util.concurrent.TimeUnit.MILLISECONDS) }
            // Find the entitlements request and assert the header rode along.
            var header: String? = withHeader.getHeader("X-Revnix-Bg-Failures")
            if (withHeader.path?.contains("/entitlements") != true) {
                header = seen.firstOrNull { it.path?.contains("/entitlements") == true }
                    ?.getHeader("X-Revnix-Bg-Failures")
            }
            assertNotNull(header)
            assertTrue(header.toInt() > 0)

            // …and is cleared once delivered.
            client.entitlements()
            val next = generateSequence { server.takeRequest(200, java.util.concurrent.TimeUnit.MILLISECONDS) }
                .firstOrNull { it.path?.contains("/entitlements") == true }
            assertNull(next?.getHeader("X-Revnix-Bg-Failures"))
        }

    @Test
    fun `a diagnostic handler never masks the underlying error`() = runBlocking {
        route("/entitlements" to { disconnect() })
        val events = mutableListOf<String>()
        val client = makeClient(onDiagnostic = { events += it.op })
        assertFailsWith<RevnixError.Network> { client.entitlements() }
        Unit
    }

    private val previewToken = "a".repeat(64)

    private val previewBodyWithoutStatusRevisionOffering = """
        {"placementKey":"revnix_preview","revision":null,"offering":null,"paywall":{"paywallId":"pw_preview","name":"Preview","config":{"template":"focus","headline":"Preview","features":[],"ctaLabel":"Continue"}},"experiment":null,"targeting":null,"preview":true,"expiresAt":1800000000000}
    """.trimIndent()

    @Test
    fun `a preview link fetches the preview and hands it to onImplicitPaywall, never triggered`() =
        runBlocking {
            route(
                "v1/config" to { json(200, """{"implicitPlacements":["deeplink_open"]}""") },
                "paywalls/preview/$previewToken" to { json(200, previewBodyWithoutStatusRevisionOffering) },
                "placements/triggered" to { json(200, paywallLegacyBody) },
            )
            val seen = mutableListOf<RevnixImplicitTrigger>()
            val client = makeClient(onImplicitPaywall = { seen += it })

            client.handleDeepLink("voigu://revnix-preview?revnix_preview=$previewToken")

            val requests = generateSequence { server.takeRequest(200, java.util.concurrent.TimeUnit.MILLISECONDS) }.toList()
            assertTrue(requests.any { it.path.orEmpty().contains("paywalls/preview/$previewToken") })
            assertTrue(requests.none { it.path.orEmpty().contains("placements/triggered") })
            assertEquals(1, seen.size)
            assertEquals(RevnixImplicitPlacement.DEEPLINK_OPEN, seen.single().placement)
            assertEquals(REVNIX_PREVIEW_PLACEMENT_KEY, seen.single().resolution.placementKey)
            assertEquals(true, seen.single().resolution.preview)
        }

    @Test
    fun `a preview body with null revision, no status and null offering parses`() = runBlocking {
        route("paywalls/preview/$previewToken" to { json(200, previewBodyWithoutStatusRevisionOffering) })
        val seen = mutableListOf<RevnixImplicitTrigger>()
        val client = makeClient(onImplicitPaywall = { seen += it }, implicitPlacements = false)

        client.handleDeepLink("voigu://revnix-preview?revnix_preview=$previewToken")

        val resolution = seen.single().resolution
        assertEquals("ok", resolution.status)
        assertEquals(0L, resolution.revision)
        assertEquals("", resolution.offering.offeringId)
        assertEquals("pw_preview", resolution.paywall?.paywallId)
    }

    @Test
    fun `a preview on the first frame waits for the launch batch, presenting after it`() =
        runBlocking {
            route(
                "v1/config" to { json(200, """{"implicitPlacements":["app_launch"]}""") },
                "placements/triggered" to { json(200, paywallLegacyBody) },
                "paywalls/preview/$previewToken" to { json(200, previewBodyWithoutStatusRevisionOffering) },
            )
            val seen = mutableListOf<RevnixImplicitTrigger>()
            val client = makeClient(onImplicitPaywall = { seen += it })
            assertTrue(
                server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)!!.path!!.contains("v1/config"),
            )

            client.handleDeepLink("voigu://revnix-preview?revnix_preview=$previewToken")

            assertEquals(
                listOf(RevnixImplicitPlacement.APP_LAUNCH, RevnixImplicitPlacement.DEEPLINK_OPEN),
                seen.map { it.placement },
            )
            assertEquals(REVNIX_PREVIEW_PLACEMENT_KEY, seen.last().resolution.placementKey)
        }

    @Test
    fun `no onImplicitPaywall handler configured, a preview does not throw`() = runBlocking {
        route("paywalls/preview/$previewToken" to { json(200, previewBodyWithoutStatusRevisionOffering) })
        val client = makeClient(implicitPlacements = false)

        client.handleDeepLink("voigu://revnix-preview?revnix_preview=$previewToken")
    }

    @Test
    fun `a malformed token falls through to the ordinary deep-link path`() = runBlocking {
        route(
            "v1/config" to { json(200, """{"implicitPlacements":["deeplink_open"]}""") },
            "placements/triggered" to { json(200, paywallLegacyBody) },
        )
        val seen = mutableListOf<RevnixImplicitTrigger>()
        val client = makeClient(onImplicitPaywall = { seen += it })

        client.handleDeepLink("voigu://revnix-preview?revnix_preview=not-hex")

        val requests = generateSequence { server.takeRequest(200, java.util.concurrent.TimeUnit.MILLISECONDS) }
        assertTrue(requests.any { it.path.orEmpty().contains("placements/triggered") })
        assertEquals(RevnixImplicitPlacement.DEEPLINK_OPEN, seen.single().placement)
    }

    @Test
    fun `an ordinary URL is unaffected`() = runBlocking {
        route(
            "v1/config" to { json(200, """{"implicitPlacements":["deeplink_open"]}""") },
            "placements/triggered" to { json(200, paywallLegacyBody) },
        )
        val seen = mutableListOf<RevnixImplicitTrigger>()
        val client = makeClient(onImplicitPaywall = { seen += it })

        client.handleDeepLink("https://example.com/promo")

        val requests = generateSequence { server.takeRequest(200, java.util.concurrent.TimeUnit.MILLISECONDS) }
        assertTrue(requests.any { it.path.orEmpty().contains("placements/triggered") })
        assertEquals(RevnixImplicitPlacement.DEEPLINK_OPEN, seen.single().placement)
    }

    @Test
    fun `no handler, a deep link reports link facts only with resolve false and no config read`() =
        runBlocking {
            route("placements/triggered" to { json(200, paywallLegacyBody) })
            val client = makeClient()

            client.handleDeepLink("https://example.com/promo?utm_source=ig")

            val requests = generateSequence { server.takeRequest(200, java.util.concurrent.TimeUnit.MILLISECONDS) }.toList()
            assertEquals(1, requests.size)
            assertTrue(requests.single().path.orEmpty().contains("placements/triggered"))
            val sent = kotlinx.serialization.json.Json.parseToJsonElement(
                requests.single().body.readUtf8(),
            ).jsonObject
            assertEquals("https://example.com/promo?utm_source=ig", sent["url"]!!.jsonPrimitive.content)
            assertEquals(false, sent["resolve"]!!.jsonPrimitive.content.toBoolean())
        }

    @Test
    fun `implicit placements off with a handler, resolve false and the handler never fires`() =
        runBlocking {
            route("placements/triggered" to { json(200, paywallLegacyBody) })
            val seen = mutableListOf<RevnixImplicitTrigger>()
            val client = makeClient(onImplicitPaywall = { seen += it }, implicitPlacements = false)

            client.handleDeepLink("https://example.com/promo")

            val requests = generateSequence { server.takeRequest(200, java.util.concurrent.TimeUnit.MILLISECONDS) }.toList()
            val sent = kotlinx.serialization.json.Json.parseToJsonElement(
                requests.single { it.path.orEmpty().contains("placements/triggered") }.body.readUtf8(),
            ).jsonObject
            assertEquals(false, sent["resolve"]!!.jsonPrimitive.content.toBoolean())
            assertTrue(seen.isEmpty())
        }

    @Test
    fun `implicit placements on with a handler, the trigger body carries no resolve key`() =
        runBlocking {
            route(
                "v1/config" to { json(200, """{"implicitPlacements":["deeplink_open"]}""") },
                "placements/triggered" to { json(200, paywallLegacyBody) },
            )
            val seen = mutableListOf<RevnixImplicitTrigger>()
            val client = makeClient(onImplicitPaywall = { seen += it })

            client.handleDeepLink("https://example.com/promo")

            val requests = generateSequence { server.takeRequest(200, java.util.concurrent.TimeUnit.MILLISECONDS) }.toList()
            val sent = kotlinx.serialization.json.Json.parseToJsonElement(
                requests.single { it.path.orEmpty().contains("placements/triggered") }.body.readUtf8(),
            ).jsonObject
            assertFalse(sent.containsKey("resolve"))
            assertEquals(RevnixImplicitPlacement.DEEPLINK_OPEN, seen.single().placement)
            assertNotNull(seen.single().resolution.paywall)
        }

    @Test
    fun `implicit on, config lists only paywall_decline, the deep-link trigger resolves false and never presents`() =
        runBlocking {
            route(
                "v1/config" to { json(200, """{"implicitPlacements":["paywall_decline"]}""") },
                "placements/triggered" to { json(200, paywallLegacyBody) },
            )
            val seen = mutableListOf<RevnixImplicitTrigger>()
            val client = makeClient(onImplicitPaywall = { seen += it })
            assertTrue(
                server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)!!.path!!.contains("v1/config"),
            )

            client.handleDeepLink("https://example.com/promo")

            val requests = generateSequence { server.takeRequest(200, java.util.concurrent.TimeUnit.MILLISECONDS) }.toList()
            val deepLinkBody = requests
                .filter { it.path.orEmpty().contains("placements/triggered") }
                .map { kotlinx.serialization.json.Json.parseToJsonElement(it.body.readUtf8()).jsonObject }
                .single { it["placement"]!!.jsonPrimitive.content == "deeplink_open" }
            assertEquals(false, deepLinkBody["resolve"]!!.jsonPrimitive.content.toBoolean())
            assertTrue(seen.isEmpty())
        }

    private fun fakeLifecycle(): Pair<RevnixLifecycle, () -> ((RevnixAppState) -> Unit)?> {
        var handler: ((RevnixAppState) -> Unit)? = null
        val lifecycle = RevnixLifecycle { h -> handler = h; { handler = null } }
        return lifecycle to { handler }
    }

    private fun sessionStartTriggeredBodies(timeoutMs: Long = 5000) =
        generateSequence { server.takeRequest(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS) }
            .filter { it.path.orEmpty().contains("placements/triggered") }
            .map { kotlinx.serialization.json.Json.parseToJsonElement(it.body.readUtf8()).jsonObject }
            .filter { it["placement"]!!.jsonPrimitive.content == "session_start" }
            .toList()

    @Test
    fun `a session that timed out reports the previous session's wall-clock length`() = runBlocking {
        route(
            "v1/config" to { json(200, """{"implicitPlacements":["session_start"]}""") },
            "placements/triggered" to { json(200, """{"status":"ok","paywall":null}""") },
        )
        val t0 = 1_700_000_000_000L
        var current = t0
        val (lifecycle, handler) = fakeLifecycle()
        makeClient(now = { current }, lifecycle = lifecycle, onImplicitPaywall = { })

        val coldStart = sessionStartTriggeredBodies(500).also {
            assertEquals(1, it.size)
        }
        assertFalse(coldStart.single().containsKey("previousSessionMs"))

        current = t0 + 10 * 60_000
        handler()!!.invoke(RevnixAppState.BACKGROUND)
        current = t0 + 41 * 60_000
        handler()!!.invoke(RevnixAppState.FOREGROUND)

        val second = sessionStartTriggeredBodies().single()
        second["previousSessionMs"]!!.jsonPrimitive.let {
            assertFalse(it.isString)
            assertEquals(600_000L, it.long)
        }
    }

    @Test
    fun `a previous session started before a cold start still reports its length`() = runBlocking {
        route(
            "v1/config" to { json(200, """{"implicitPlacements":["session_start"]}""") },
            "placements/triggered" to { json(200, """{"status":"ok","paywall":null}""") },
        )
        val storage = MemoryStorage()
        val t0 = 1_700_000_000_000L
        var current = t0
        val (lifecycleA, handlerA) = fakeLifecycle()
        makeClient(now = { current }, storage = storage, lifecycle = lifecycleA, onImplicitPaywall = { })
        assertEquals(1, sessionStartTriggeredBodies(500).size)

        current = t0 + 5 * 60_000
        handlerA()!!.invoke(RevnixAppState.BACKGROUND)

        current = t0 + 2 * 3600_000
        makeClient(now = { current }, storage = storage, onImplicitPaywall = { })

        val coldStartB = sessionStartTriggeredBodies().single()
        coldStartB["previousSessionMs"]!!.jsonPrimitive.let {
            assertFalse(it.isString)
            assertEquals(300_000L, it.long)
        }
    }

    @Test
    fun `a 404 preview never throws and never presents`() = runBlocking {
        route("paywalls/preview/$previewToken" to { json(404, """{"error":"not found"}""") })
        val seen = mutableListOf<RevnixImplicitTrigger>()
        val diagnostics = mutableListOf<String>()
        val client = makeClient(
            onImplicitPaywall = { seen += it },
            implicitPlacements = false,
            onDiagnostic = { diagnostics += it.op },
        )

        client.handleDeepLink("voigu://revnix-preview?revnix_preview=$previewToken")

        assertTrue(seen.isEmpty())
        assertTrue(diagnostics.contains("preview"))
    }

    @Test
    fun `resolveDeepLink returns the server's unwrapped url and requests v1 links resolve`() = runBlocking {
        val wrapped = "https://click.mailchimp.com/track/abc"
        route("v1/links/resolve" to {
            json(200, """{"url":"com.voigu.app://promo?utm_source=x","hops":2}""")
        })
        val client = makeClient()

        val resolved = client.resolveDeepLink(wrapped)

        assertEquals("com.voigu.app://promo?utm_source=x", resolved)
        val request = server.takeRequest(200, java.util.concurrent.TimeUnit.MILLISECONDS)
        assertNotNull(request)
        assertTrue(request.path.orEmpty().startsWith("/v1/links/resolve?url="))
        assertTrue(request.path.orEmpty().contains(java.net.URLEncoder.encode(wrapped, "UTF-8")))
    }

    @Test
    fun `resolveDeepLink never throws, returning the input when the transport fails`() = runBlocking {
        route("v1/links/resolve" to { disconnect() })
        val client = makeClient()

        val resolved = client.resolveDeepLink("https://click.mailchimp.com/track/abc")

        assertEquals("https://click.mailchimp.com/track/abc", resolved)
    }

    @Test
    fun `getLastDeepLink is null before any link`() = runBlocking {
        val client = makeClient()
        assertNull(client.getLastDeepLink())
    }

    @Test
    fun `handleDeepLink records the full url and receivedAt`() = runBlocking {
        route("placements/triggered" to { json(200, paywallLegacyBody) })
        val clock = TestClock(1_000L)
        val client = makeClient(now = clock::now)

        client.handleDeepLink("https://example.com/promo?utm_source=ig")

        assertEquals(
            LastDeepLink("https://example.com/promo?utm_source=ig", 1_000L),
            client.getLastDeepLink(),
        )
    }

    @Test
    fun `handleDeepLink reports only allowlisted params while storing the full url`() = runBlocking {
        route("placements/triggered" to { json(200, paywallLegacyBody) })
        val client = makeClient()
        val url = "https://user:pw@example.com:8443/promo?email=a%40b.c&UTM_Source=ig&token=s3cret&gclid=g1#frag"

        client.handleDeepLink(url)

        val sent = kotlinx.serialization.json.Json.parseToJsonElement(
            server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!.body.readUtf8(),
        ).jsonObject
        assertEquals("https://example.com:8443/promo?UTM_Source=ig&gclid=g1", sent["url"]!!.jsonPrimitive.content)
        assertEquals(url, client.getLastDeepLink()?.url)
    }

    @Test
    fun `redactDeepLink keeps scheme, host, path and allowlisted params only`() {
        assertEquals("myapp://promo/summer?campaign=s&c=x", redactDeepLink("myapp://promo/summer?campaign=s&uid=42&c=x"))
        assertEquals("myapp://promo", redactDeepLink("myapp://promo?uid=42#section"))
        assertEquals("myapp://promo?Web_Id=w&wbraid", redactDeepLink("myapp://promo?Web_Id=w&wbraid&pidx=1"))
        assertEquals("myapp://promo bad?utm_source=x", redactDeepLink("myapp://promo bad?utm_source=x#y"))
        assertEquals(
            "https://x.io/p?utm_campaign={{campaign.name}}",
            redactDeepLink("https://x.io/p?utm_campaign={{campaign.name}}&promo=50%_off&bad=%zz&pipe=a|b"),
        )
        assertEquals("https://x.io/p?utm%5Fsource=a", redactDeepLink("https://x.io/p?utm%5Fsource=a&uid=1"))
        assertEquals("myapp:promo?utm_source=a", redactDeepLink("myapp:promo?utm_source=a&t=1"))
        assertEquals("https://x.io\\p?gclid=g", redactDeepLink("https://u:p@x.io\\p?gclid=g"))
        assertEquals("not a url", redactDeepLink("not a url#frag"))
        assertEquals("mailto:a@b.c", redactDeepLink("mailto:a@b.c?subject=hi"))
        assertEquals("https://x.io/a@b", redactDeepLink("https://x.io/a@b?email=a@b.c"))
        assertEquals(
            "https://x.io/p?utm_id=u1&Campaign_ID=c9",
            redactDeepLink("https://x.io/p?utm_id=u1&uid=7&Campaign_ID=c9"),
        )
        assertEquals(
            "https://x.io/p?utm_campaign=a%2Bb&utm_term=c+d%20e",
            redactDeepLink("https://x.io/p?utm_campaign=a%2Bb&q=%26&utm_term=c+d%20e"),
        )
    }

    @Test
    fun `a later deep link overwrites the stored one`() = runBlocking {
        route("placements/triggered" to { json(200, paywallLegacyBody) })
        val clock = TestClock(1_000L)
        val client = makeClient(now = clock::now)

        client.handleDeepLink("https://example.com/first")
        clock.advance(500)
        client.handleDeepLink("https://example.com/second")

        assertEquals(
            LastDeepLink("https://example.com/second", 1_500L),
            client.getLastDeepLink(),
        )
    }

    @Test
    fun `a dashboard preview link is not recorded`() = runBlocking {
        route("paywalls/preview/$previewToken" to { json(200, previewBodyWithoutStatusRevisionOffering) })
        val client = makeClient(implicitPlacements = false)

        client.handleDeepLink("voigu://revnix-preview?revnix_preview=$previewToken")

        assertNull(client.getLastDeepLink())
    }

    @Test
    fun `a delivered deferred link is recorded`() = runBlocking {
        route("v1/installs" to { json(200, """{"deferredDeepLink":{"url":"https://revnix.io/promo","match":"exact"}}""") })
        val clock = TestClock(2_000L)
        val latch = java.util.concurrent.CountDownLatch(1)
        val client = makeClient(now = clock::now, onDeferredDeepLink = { _, _ -> latch.countDown() })

        client.handleInstallReferrer("utm_source=x")
        assertTrue(latch.await(2, java.util.concurrent.TimeUnit.SECONDS))

        assertEquals(LastDeepLink("https://revnix.io/promo", 2_000L), client.getLastDeepLink())
    }

    @Test
    fun `a malformed stored value returns null`() = runBlocking {
        val storage = MemoryStorage()
        storage.set("revnix.lastDeepLink", "not json")
        val client = makeClient(storage = storage)

        assertNull(client.getLastDeepLink())
    }

    @Test
    fun `an ordinary app-scheme link and an over-length https link skip the request`() = runBlocking {
        route("v1/links/resolve" to { json(200, """{"url":"never","hops":1}""") })
        val client = makeClient()
        val plain = "com.voigu.app://promo"
        val overLong = "https://click.mailchimp.com/" + "x".repeat(1024)

        assertEquals(plain, client.resolveDeepLink(plain))
        assertEquals(overLong, client.resolveDeepLink(overLong))

        assertNull(server.takeRequest(50, java.util.concurrent.TimeUnit.MILLISECONDS))
    }

    @Test
    fun `a coroutine cancellation while resolving propagates rather than returning the input`() = runBlocking {
        val cancelling = OkHttpClient.Builder()
            .addInterceptor { throw kotlinx.coroutines.CancellationException("boom") }
            .build()
        val client = RevnixClient(
            RevnixConfig(
                apiKey = "rvx_pk_test_abc",
                baseUrl = server.url("/").toString().trimEnd('/'),
                storage = MemoryStorage(),
                httpClient = cancelling,
            )
        ).also { clients += it }

        assertFailsWith<kotlinx.coroutines.CancellationException> {
            client.resolveDeepLink("https://click.mailchimp.com/track/abc")
        }
        Unit
    }

    @Test
    fun `logPaywallDisplay (logPaywallShown) with the preview key sends no request`() = runBlocking {
        val client = makeClient()
        val viewId = client.logPaywallDisplay(REVNIX_PREVIEW_PLACEMENT_KEY, "pw_preview")
        assertNotNull(viewId)
        client.logPaywallEvent(RevnixPaywallEvent.Restore, viewId, placementKey = REVNIX_PREVIEW_PLACEMENT_KEY)
        client.flushEvents()
        assertNull(server.takeRequest(50, java.util.concurrent.TimeUnit.MILLISECONDS))
    }

    @Test
    fun `identify adopts the id, ignores blank, and logout mints a fresh anonymous id`() {
        val client = makeClient()
        val anon = client.customerId()
        assertEquals("user_1", client.identify("  user_1 "))
        assertEquals("user_1", client.customerId())
        assertEquals("user_1", client.identify("   "))
        assertEquals("user_1", client.identify("x".repeat(201)))
        val after = client.logout()
        assertTrue(after != "user_1" && after != anon)
    }

    @Test
    fun `identify before the first customerId still reports app_install`() = runBlocking {
        route(
            "v1/config" to { json(200, """{"implicitPlacements":["app_install"]}""") },
            "placements/triggered" to { json(200, paywallLegacyBody) },
        )
        val client = makeClient(onImplicitPaywall = {})
        client.identify("u")

        val requests = generateSequence { server.takeRequest(1500, java.util.concurrent.TimeUnit.MILLISECONDS) }.toList()
        assertTrue(requests.any { it.path.orEmpty().contains("placements/triggered") && it.body.readUtf8().contains("app_install") })
    }

    @Test
    fun `PlacementResolution decodes decisionId when present and null when absent`() {
        val j = Json { ignoreUnknownKeys = true }
        val base = """"status":"ok","placementKey":"p","revision":1,"offering":{"offeringId":"o","displayName":"O"}"""
        val with = j.decodeFromString(PlacementResolution.serializer(), "{$base,\"decisionId\":\"d1\"}")
        val without = j.decodeFromString(PlacementResolution.serializer(), "{$base}")
        assertEquals("d1", with.decisionId)
        assertNull(without.decisionId)
    }

    @Test
    fun `paywall reports carry the decision fields only when given`() = runBlocking {
        route("/paywalls/viewed" to { json(200, "{}") }, "/paywalls/closed" to { json(200, "{}") })
        val client = makeClient()

        client.logPaywallDisplay("p", "pw", decisionId = "d1", priceShown = 4.99, screenIndex = 2, blockId = "b", durationMs = 7)
        val full = Json.parseToJsonElement(server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!.body.readUtf8()).jsonObject
        assertEquals("d1", full["decisionId"]!!.jsonPrimitive.content)
        assertEquals(4.99, full["priceShown"]!!.jsonPrimitive.double)
        assertEquals(2, full["screenIndex"]!!.jsonPrimitive.int)
        assertEquals("b", full["blockId"]!!.jsonPrimitive.content)
        assertEquals(7L, full["durationMs"]!!.jsonPrimitive.long)

        client.logPaywallClosed("v1", "p", "pw")
        val bare = Json.parseToJsonElement(server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!.body.readUtf8()).jsonObject
        listOf("decisionId", "priceShown", "screenIndex", "blockId", "durationMs").forEach { assertFalse(it in bare) }
    }

    @Test
    fun `paywall display carries productsShown only when given, capped at 20 entries and 64-char labels`() = runBlocking {
        route("/paywalls/viewed" to { json(200, "{}") })
        val client = makeClient()

        client.logPaywallDisplay("p", "pw", productsShown = listOf(
            PaywallProductShown("m", "$9.99", 999, "USD"),
            PaywallProductShown("y"),
        ))
        val two = Json.parseToJsonElement(server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!.body.readUtf8()).jsonObject
        val rows = two["productsShown"]!!.jsonArray
        assertEquals(2, rows.size)
        assertEquals("m", rows[0].jsonObject["productId"]!!.jsonPrimitive.content)
        assertEquals("$9.99", rows[0].jsonObject["priceLabel"]!!.jsonPrimitive.content)
        assertEquals(999L, rows[0].jsonObject["amountMinor"]!!.jsonPrimitive.long)
        assertEquals("USD", rows[0].jsonObject["currency"]!!.jsonPrimitive.content)
        assertEquals(setOf("productId"), rows[1].jsonObject.keys)

        client.logPaywallDisplay("p", "pw")
        val bare = Json.parseToJsonElement(server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!.body.readUtf8()).jsonObject
        assertFalse("productsShown" in bare)

        client.logPaywallDisplay("p", "pw", productsShown = List(25) { PaywallProductShown("p$it", "x".repeat(80)) })
        val capped = Json.parseToJsonElement(server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!.body.readUtf8()).jsonObject["productsShown"]!!.jsonArray
        assertEquals(20, capped.size)
        assertEquals(64, capped[0].jsonObject["priceLabel"]!!.jsonPrimitive.content.length)
    }

    @Test
    fun `logAdRevenue posts the beacon, and zero revenue sends nothing`() = runBlocking {
        route("v1/ad-revenue" to { json(200, "{}") })
        val client = makeClient()

        client.logAdRevenue(
            revenue = 0.0032,
            currency = "USD",
            network = "admob",
            mediation = "applovin_max",
            adUnit = "banner_home",
            placement = "home_footer",
            format = "banner",
            eventId = "evt_1",
        )

        val request = server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!
        assertEquals("POST", request.method)
        assertEquals("/v1/ad-revenue", request.path)
        val body = requestBody(request)
        assertEquals(client.customerId(), body["customerId"]!!.jsonPrimitive.content)
        assertEquals(0.0032, body["revenue"]!!.jsonPrimitive.content.toDouble())
        assertEquals("USD", body["currency"]!!.jsonPrimitive.content)
        assertEquals("admob", body["network"]!!.jsonPrimitive.content)
        assertEquals("applovin_max", body["mediation"]!!.jsonPrimitive.content)
        assertEquals("banner_home", body["adUnit"]!!.jsonPrimitive.content)
        assertEquals("home_footer", body["placement"]!!.jsonPrimitive.content)
        assertEquals("banner", body["format"]!!.jsonPrimitive.content)
        assertEquals("evt_1", body["eventId"]!!.jsonPrimitive.content)

        client.logAdRevenue(revenue = 0.0, currency = "USD")
        assertNull(server.takeRequest(50, java.util.concurrent.TimeUnit.MILLISECONDS))
    }

    private fun batchEvents(request: RecordedRequest) =
        requestBody(request)["events"]!!.jsonArray.map { it.jsonObject }

    private fun queuedEventCount(storage: RevnixStorage) =
        kotlinx.serialization.json.Json.parseToJsonElement(storage.get("revnix.eventQueue") ?: "[]").jsonArray.size

    @Test
    fun `track queues the event, flushEvents sends it as a batch, and an invalid event name queues nothing`() =
        runBlocking {
            route("v1/events" to { json(200, """{"results":[{"status":201}]}""") })
            val client = makeClient()

            client.track(
                event = "level_up",
                properties = mapOf("level" to 5, "vip" to true, "source" to "menu"),
                eventId = "evt_1",
            )
            client.flushEvents()

            val request = server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!
            assertEquals("POST", request.method)
            assertEquals("/v1/events", request.path)
            val body = batchEvents(request).single()
            assertEquals(client.customerId(), body["customerId"]!!.jsonPrimitive.content)
            assertEquals("level_up", body["event"]!!.jsonPrimitive.content)
            assertEquals("evt_1", body["eventId"]!!.jsonPrimitive.content)
            assertTrue(body["occurredAt"]!!.jsonPrimitive.content.toLong() > 0)
            val properties = body["properties"]!!.jsonObject
            assertEquals(5, properties["level"]!!.jsonPrimitive.content.toInt())
            assertEquals(true, properties["vip"]!!.jsonPrimitive.content.toBoolean())
            assertEquals("menu", properties["source"]!!.jsonPrimitive.content)

            client.track(event = "level_up", properties = mapOf("score" to Double.NaN, "level" to 6))
            client.flushEvents()
            val second = batchEvents(server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!).single()
            assertTrue(second["eventId"]!!.jsonPrimitive.content.isNotEmpty())
            assertNull(second["properties"]!!.jsonObject["score"])
            assertEquals(6, second["properties"]!!.jsonObject["level"]!!.jsonPrimitive.content.toInt())

            client.track(event = "Level Up")
            client.flushEvents()
            assertNull(server.takeRequest(50, java.util.concurrent.TimeUnit.MILLISECONDS))
        }

    @Test
    fun `three tracks flush as one POST carrying all three events`() = runBlocking {
        route("v1/events" to { json(200, """{"results":[{"status":201},{"status":201},{"status":200}]}""") })
        val storage = MemoryStorage()
        val client = makeClient(storage = storage)

        client.track("a", eventId = "e1")
        client.track("b", eventId = "e2")
        client.track("c", eventId = "e3")
        client.flushEvents()

        val request = server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!
        assertEquals(listOf("e1", "e2", "e3"), batchEvents(request).map { it["eventId"]!!.jsonPrimitive.content })
        assertEquals(1, server.requestCount)
        assertEquals(0, queuedEventCount(storage))
    }

    @Test
    fun `paywall events batch on their own route with eventId defaulting to the view id`() = runBlocking {
        route("v1/paywalls/events" to { json(200, """{"results":[{"status":201},{"status":201}]}""") })
        val client = makeClient()

        client.logPaywallEvent(RevnixPaywallEvent.Restore, viewId = "view_1", paywallId = "pw_1")
        client.logPaywallEvent(RevnixPaywallEvent.Selected, viewId = "view_1", eventId = "sel:pkg_1")
        client.flushEvents()

        val request = server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!
        assertEquals("/v1/paywalls/events", request.path)
        val events = batchEvents(request)
        assertEquals(listOf("view_1", "sel:pkg_1"), events.map { it["eventId"]!!.jsonPrimitive.content })
        assertTrue(events.all { it["occurredAt"]!!.jsonPrimitive.content.toLong() > 0 })
    }

    @Test
    fun `a retryable flush failure keeps the queue, holds 30 s, and a later flush delivers`() = runBlocking {
        route("v1/events" to onceThen(json(503, """{"error":"unavailable"}""")) {
            json(200, """{"results":[{"status":201}]}""")
        })
        val storage = MemoryStorage()
        val clock = TestClock(1_700_000_000_000L)
        val client = makeClient(now = clock::now, storage = storage)

        client.track("a", eventId = "e1")
        client.flushEvents()
        awaitCondition { queuedEventCount(storage) == 1 }

        client.flushEvents()
        assertEquals(1, server.requestCount)

        clock.advance(31_000)
        client.flushEvents()
        assertEquals(2, server.requestCount)
        assertEquals(0, queuedEventCount(storage))
    }

    @Test
    fun `a non-JSON 200 from the batch route keeps the queue`() = runBlocking {
        route("v1/events" to { MockResponse().setResponseCode(200).setBody("<html>portal</html>") })
        val storage = MemoryStorage()
        val client = makeClient(storage = storage)

        client.track("a", eventId = "e1")
        client.flushEvents()

        assertEquals(1, server.requestCount)
        awaitCondition { queuedEventCount(storage) == 1 }
    }

    @Test
    fun `a per-item rejection is dropped with a diagnostic and the accepted ones are removed`() = runBlocking {
        route("v1/events" to {
            json(200, """{"results":[{"status":201},{"status":400,"error":"bad"},{"status":200}]}""")
        })
        val storage = MemoryStorage()
        val diagnostics = mutableListOf<RevnixDiagnostic>()
        val client = makeClient(storage = storage, onDiagnostic = { diagnostics += it })

        client.track("a", eventId = "e1")
        client.track("b", eventId = "e2")
        client.track("c", eventId = "e3")
        client.flushEvents()

        assertEquals(0, queuedEventCount(storage))
        assertEquals(
            listOf("dropped e2: 400 bad"),
            diagnostics.filter { it.op == "eventQueue" }.map { it.message },
        )
    }

    @Test
    fun `an event queued while a flush is in flight survives it`() = runBlocking {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        route("v1/events" to {
            entered.countDown()
            release.await(2, java.util.concurrent.TimeUnit.SECONDS)
            json(200, """{"results":[{"status":201}]}""")
        })
        val storage = MemoryStorage()
        val client = makeClient(storage = storage)

        client.track("a", eventId = "e1")
        val flush = async(kotlinx.coroutines.Dispatchers.IO) { client.flushEvents() }
        assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
        client.track("b", eventId = "e2")
        release.countDown()
        flush.await()

        assertTrue(storage.get("revnix.eventQueue")!!.contains("\"e2\""))
        assertEquals(1, queuedEventCount(storage))
    }

    @Test
    fun `the event queue is capped at 1000, dropping the oldest`() = runBlocking {
        route("v1/events" to { json(503, """{"error":"unavailable"}""") })
        val storage = MemoryStorage()
        storage.set(
            "revnix.eventQueue",
            (0 until 1000).joinToString(",", "[", "]") {
                """{"path":"v1/events","body":{"event":"seed","eventId":"s$it"}}"""
            },
        )
        val diagnostics = mutableListOf<RevnixDiagnostic>()
        val client = makeClient(storage = storage, onDiagnostic = { diagnostics += it })

        client.track("a", eventId = "newest")

        awaitCondition { storage.get("revnix.eventQueue")!!.contains("newest") }
        val ids = kotlinx.serialization.json.Json.parseToJsonElement(storage.get("revnix.eventQueue")!!).jsonArray
            .map { it.jsonObject["body"]!!.jsonObject["eventId"]!!.jsonPrimitive.content }
        assertEquals(1000, ids.size)
        assertEquals("s1", ids.first())
        assertEquals("newest", ids.last())
        assertTrue(diagnostics.any { it.op == "eventQueue" && it.message == "dropped 1 oldest" })
    }

    @Test
    fun `a burst of events writes storage at most twice and survives into a new client`() = runBlocking {
        route("v1/events" to { json(200, """{"results":[]}""") })
        val storage = CountingStorage("revnix.eventQueue")
        val client = makeClient(storage = storage)

        repeat(15) { client.track("burst", eventId = "b$it") }
        awaitCondition { queuedEventCount(storage) == 15 }
        assertTrue(storage.writes.get() in 1..2)
        client.close()

        makeClient(storage = storage).flushEvents()
        val request = server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!
        assertEquals((0 until 15).map { "b$it" }, batchEvents(request).map { it["eventId"]!!.jsonPrimitive.content })
    }

    @Test
    fun `close writes events still waiting for the coalesced persist`() = runBlocking {
        val storage = CountingStorage("revnix.eventQueue")
        val client = makeClient(storage = storage)

        client.track("late", eventId = "l1")
        client.close()
        assertEquals(1, queuedEventCount(storage))
    }

    @Test
    fun `events left from the previous launch are flushed shortly after init`() = runBlocking {
        route("v1/events" to { json(200, """{"results":[{"status":201}]}""") })
        val storage = MemoryStorage()
        storage.set("revnix.eventQueue", """[{"path":"v1/events","body":{"event":"seed","eventId":"left"}}]""")
        makeClient(storage = storage)

        val request = server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)!!
        assertEquals("left", batchEvents(request).single()["eventId"]!!.jsonPrimitive.content)
    }

    @Test
    fun `an event tracked after close is written at once`() = runBlocking {
        val storage = MemoryStorage()
        val client = makeClient(storage = storage)
        client.close()

        client.track("late", eventId = "l1")
        assertEquals(1, queuedEventCount(storage))
    }

    @Test
    fun `going to the background writes events still waiting for the coalesced persist`() = runBlocking {
        route("v1/events" to { json(503, """{"error":"unavailable"}""") })
        val (lifecycle, handler) = fakeLifecycle()
        val storage = MemoryStorage()
        val client = makeClient(storage = storage, lifecycle = lifecycle)

        client.track("a", eventId = "e1")
        handler()!!.invoke(RevnixAppState.BACKGROUND)
        assertEquals(1, queuedEventCount(storage))
    }

    @Test
    fun `going to the background flushes the queue even with implicit placements off`() = runBlocking {
        route("v1/events" to { json(200, """{"results":[{"status":201}]}""") })
        val (lifecycle, handler) = fakeLifecycle()
        val client = makeClient(lifecycle = lifecycle)

        client.track("a", eventId = "e1")
        handler()!!.invoke(RevnixAppState.BACKGROUND)

        val request = server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!
        assertEquals("/v1/events", request.path)
    }

    @Test
    fun `setAttribution posts the beacon with only the set optional fields`() = runBlocking {
        route("v1/attribution" to { json(200, "{}") })
        val client = makeClient()

        client.setAttribution(
            provider = "adjust",
            network = "Facebook Installs",
            campaign = "summer_sale",
        )

        val request = server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!
        assertEquals("POST", request.method)
        assertEquals("/v1/attribution", request.path)
        val body = requestBody(request)
        assertEquals(client.customerId(), body["customerId"]!!.jsonPrimitive.content)
        assertEquals("adjust", body["provider"]!!.jsonPrimitive.content)
        assertEquals("Facebook Installs", body["network"]!!.jsonPrimitive.content)
        assertEquals("summer_sale", body["campaign"]!!.jsonPrimitive.content)
        assertNull(body["adGroup"])
        assertNull(body["creative"])
    }

    @Test
    fun `setAttribution an identical repeat sends nothing, a changed payload sends again`() = runBlocking {
        route("v1/attribution" to { json(200, "{}") })
        val client = makeClient()

        client.setAttribution(provider = "adjust", network = "Facebook Installs")
        assertEquals("POST", server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!.method)

        client.setAttribution(provider = "adjust", network = "Facebook Installs")
        assertNull(server.takeRequest(50, java.util.concurrent.TimeUnit.MILLISECONDS))

        client.setAttribution(provider = "adjust", network = "Google Installs")
        assertEquals("POST", server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!.method)
    }

    @Test
    fun `setPushToken posts the beacon then an identical repeat sends nothing`() = runBlocking {
        route("v1/push-token" to { json(200, "{}") })
        val client = makeClient()

        client.setPushToken("abc123")
        val request = server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!
        assertEquals("POST", request.method)
        assertEquals("/v1/push-token", request.path)
        val body = requestBody(request)
        assertEquals(client.customerId(), body["customerId"]!!.jsonPrimitive.content)
        assertEquals("android", body["platform"]!!.jsonPrimitive.content)
        assertEquals("abc123", body["token"]!!.jsonPrimitive.content)

        client.setPushToken("abc123")
        assertNull(server.takeRequest(50, java.util.concurrent.TimeUnit.MILLISECONDS))

        client.setPushToken("def456")
        assertEquals("POST", server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!.method)

        client.logout()
        client.setPushToken("def456")
        assertEquals("POST", server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!.method)
    }

    private fun requestBody(request: RecordedRequest) =
        kotlinx.serialization.json.Json.parseToJsonElement(request.body.readUtf8()).jsonObject

    @Test
    fun `handleInstallReferrer posts the referrer verbatim, truncated at 1024`() = runBlocking {
        route("v1/installs" to { json(200, "{}") })
        val client = makeClient()
        val referrer = "utm_source=instagram&utm_medium=cpc" + "x".repeat(2000)

        client.handleInstallReferrer(referrer)

        val body = requestBody(server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!)
        assertEquals(client.customerId(), body["customerId"]!!.jsonPrimitive.content)
        assertEquals(referrer.take(1024), body["installReferrer"]!!.jsonPrimitive.content)
    }

    @Test
    fun `handleInstallReferrer refuses a blank referrer`() = runBlocking {
        val client = makeClient()
        client.handleInstallReferrer("   ")
        assertNull(server.takeRequest(50, java.util.concurrent.TimeUnit.MILLISECONDS))
    }

    @Test
    fun `a deferredDeepLink on the handleInstallReferrer response fires the callback once, exact`() =
        runBlocking {
            route("v1/installs" to { json(200, """{"deferredDeepLink":{"url":"https://revnix.io/promo","match":"exact"}}""") })
            val latch = java.util.concurrent.CountDownLatch(1)
            val seen = mutableListOf<Pair<String, DeferredDeepLinkMatch>>()
            val client = makeClient(onDeferredDeepLink = { url, match -> seen += url to match; latch.countDown() })

            client.handleInstallReferrer("utm_source=x")
            assertTrue(latch.await(2, java.util.concurrent.TimeUnit.SECONDS))

            assertEquals(listOf("https://revnix.io/promo" to DeferredDeepLinkMatch.EXACT), seen)
        }

    @Test
    fun `a second deferredDeepLink response does not fire the callback again`() = runBlocking {
        route("v1/installs" to { json(200, """{"deferredDeepLink":{"url":"https://revnix.io/promo","match":"exact"}}""") })
        val storage = MemoryStorage()
        val seen = mutableListOf<String>()
        val latch1 = java.util.concurrent.CountDownLatch(1)
        val client = makeClient(
            storage = storage,
            onDeferredDeepLink = { url, _ -> seen += url; latch1.countDown() },
        )

        client.handleInstallReferrer("utm_source=x")
        assertTrue(latch1.await(2, java.util.concurrent.TimeUnit.SECONDS))
        server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)

        client.logout()
        client.registerInstall()

        assertEquals(1, seen.size)
    }

    @Test
    fun `two concurrent handleInstallReferrer calls with a slow storage claim fire the callback once`() =
        runBlocking {
            route("v1/installs" to { json(200, """{"deferredDeepLink":{"url":"https://revnix.io/promo","match":"exact"}}""") })
            val fired = java.util.concurrent.atomic.AtomicInteger(0)
            val client = makeClient(
                storage = SlowGetStorage("revnix.deferredDeepLinkDelivered"),
                onDeferredDeepLink = { _, _ -> fired.incrementAndGet() },
            )

            client.handleInstallReferrer("utm_source=x")
            client.handleInstallReferrer("utm_source=y")

            server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)
            server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)
            kotlinx.coroutines.delay(700)

            assertEquals(1, fired.get())
        }

    @Test
    fun `a registerInstall response with a probabilistic match fires the callback`() = runBlocking {
        route("v1/installs" to { json(200, """{"deferredDeepLink":{"url":"https://revnix.io/promo","match":"probabilistic"}}""") })
        val latch = java.util.concurrent.CountDownLatch(1)
        val seen = mutableListOf<Pair<String, DeferredDeepLinkMatch>>()
        val client = makeClient(onDeferredDeepLink = { url, match -> seen += url to match; latch.countDown() })

        client.registerInstall()
        assertTrue(latch.await(2, java.util.concurrent.TimeUnit.SECONDS))

        assertEquals(listOf("https://revnix.io/promo" to DeferredDeepLinkMatch.PROBABILISTIC), seen)
    }

    @Test
    fun `no deferredDeepLink on the response fires nothing`() = runBlocking {
        route("v1/installs" to { json(200, "{}") })
        val seen = mutableListOf<String>()
        val client = makeClient(onDeferredDeepLink = { url, _ -> seen += url })

        client.registerInstall()

        assertTrue(seen.isEmpty())
    }

    @Test
    fun `a malformed deferredDeepLink body still counts registerInstall as delivered`() = runBlocking {
        route("v1/installs" to { json(200, """{"deferredDeepLink":{"match":"exact"}}""") })
        val diagnostics = mutableListOf<String>()
        val seen = mutableListOf<String>()
        val client = makeClient(
            onDiagnostic = { diagnostics += it.op },
            onDeferredDeepLink = { url, _ -> seen += url },
        )

        client.registerInstall()

        assertTrue(seen.isEmpty())
        assertTrue(diagnostics.isEmpty())
    }

    @Test
    fun `a throwing onDeferredDeepLink handler is swallowed and reported`() = runBlocking {
        route("v1/installs" to { json(200, """{"deferredDeepLink":{"url":"https://revnix.io/promo","match":"exact"}}""") })
        val diagnostics = mutableListOf<String>()
        val latch = java.util.concurrent.CountDownLatch(1)
        val client = makeClient(
            onDiagnostic = { diagnostics += it.op; latch.countDown() },
            onDeferredDeepLink = { _, _ -> throw IllegalStateException("boom") },
        )

        client.handleInstallReferrer("utm_source=x")
        assertTrue(latch.await(2, java.util.concurrent.TimeUnit.SECONDS))

        assertTrue(diagnostics.contains("onDeferredDeepLink"))
    }

    private val attributionBody = """
        {"installMatch":"referrer","attributedAt":1737000000000,"linkToken":"lnk_1","referrerSource":"play","matchSignals":["referrer","device"],"source":"google","medium":"cpc","campaign":"summer","term":"pro","content":"a1"}
    """.trimIndent()

    private val reattributedBody = """
        {"installMatch":"click","attributedAt":1737000000000,"reattributedAt":1737900000000,"source":"meta"}
    """.trimIndent()

    @Test
    fun `getAttribution returns the parsed verdict`() = runBlocking {
        route("attribution" to { json(200, attributionBody) })
        val client = makeClient()

        assertEquals(
            RevnixAttribution(
                installMatch = "referrer",
                attributedAt = 1_737_000_000_000L,
                linkToken = "lnk_1",
                referrerSource = "play",
                matchSignals = listOf("referrer", "device"),
                source = "google",
                medium = "cpc",
                campaign = "summer",
                term = "pro",
                content = "a1",
            ),
            client.getAttribution(),
        )
    }

    @Test
    fun `an unknown verdict is null and reports nothing`() = runBlocking {
        route("attribution" to { json(200, """{"installMatch":"unknown"}""") })
        val diagnostics = mutableListOf<String>()
        val client = makeClient(onDiagnostic = { diagnostics += it.op })

        assertNull(client.getAttribution())
        assertTrue(diagnostics.isEmpty())
    }

    @Test
    fun `a failed attribution read is null and reported`() = runBlocking {
        route("attribution" to { disconnect() })
        val diagnostics = mutableListOf<String>()
        val client = makeClient(onDiagnostic = { diagnostics += it.op })

        assertNull(client.getAttribution())
        assertTrue(diagnostics.contains("getAttribution"))
    }

    @Test
    fun `onAttribution fires once for the first verdict and not for an identical one`() = runBlocking {
        route("attribution" to { json(200, attributionBody) })
        val seen = mutableListOf<RevnixAttribution>()
        val client = makeClient(onAttribution = { seen += it })

        client.getAttribution()
        client.getAttribution()

        assertEquals(1, seen.size)
        assertEquals("referrer", seen.single().installMatch)
    }

    @Test
    fun `onAttribution fires again when the verdict changes`() = runBlocking {
        route("attribution" to onceThen(json(200, attributionBody)) { json(200, reattributedBody) })
        val seen = mutableListOf<RevnixAttribution>()
        val client = makeClient(onAttribution = { seen += it })

        client.getAttribution()
        client.getAttribution()

        assertEquals(listOf("referrer", "click"), seen.map { it.installMatch })
        assertEquals(1_737_900_000_000L, seen.last().reattributedAt)
    }

    @Test
    fun `a throwing onAttribution handler is swallowed and reported`() = runBlocking {
        route("attribution" to { json(200, attributionBody) })
        val diagnostics = mutableListOf<String>()
        val client = makeClient(
            onDiagnostic = { diagnostics += it.op },
            onAttribution = { throw IllegalStateException("boom") },
        )

        assertEquals("referrer", client.getAttribution()?.installMatch)
        assertTrue(diagnostics.contains("onAttribution"))
    }

    @Test
    fun `an install report fetches no attribution without a handler`() = runBlocking {
        val fetches = AtomicInteger(0)
        route(
            "v1/installs" to { json(200, "{}") },
            "attribution" to { fetches.incrementAndGet(); json(200, attributionBody) },
        )
        val client = makeClient()

        client.registerInstall()
        client.handleInstallReferrer("utm_source=x")
        server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)

        assertEquals(0, fetches.get())
    }

    @Test
    fun `an install report fetches the attribution exactly once with a handler`() = runBlocking {
        val fetches = AtomicInteger(0)
        route(
            "v1/installs" to { json(200, "{}") },
            "attribution" to { fetches.incrementAndGet(); json(200, attributionBody) },
        )
        val latch = java.util.concurrent.CountDownLatch(1)
        val client = makeClient(onAttribution = { latch.countDown() })

        client.registerInstall()
        assertTrue(latch.await(2, java.util.concurrent.TimeUnit.SECONDS))

        assertEquals(1, fetches.get())
    }
}

/** Mutable test clock. */
private class TestClock(private var current: Long) {
    fun now(): Long = current
    fun advance(ms: Long) {
        current += ms
    }
}

private class SlowGetStorage(
    private val slowKey: String,
    private val delayMs: Long = 200,
    private val delegate: RevnixStorage = MemoryStorage(),
) : RevnixStorage {
    override fun get(key: String): String? {
        val value = delegate.get(key)
        if (key == slowKey) Thread.sleep(delayMs)
        return value
    }

    override fun set(key: String, value: String) = delegate.set(key, value)
    override fun remove(key: String) = delegate.remove(key)
}

private val testKeys = KeyPairGenerator.getInstance("EC")
    .apply { initialize(ECGenParameterSpec("secp256r1")) }
    .generateKeyPair()

private class CountingStorage(
    private val countedKey: String,
    private val delegate: RevnixStorage = MemoryStorage(),
) : RevnixStorage {
    val writes = AtomicInteger(0)

    override fun get(key: String): String? = delegate.get(key)

    override fun set(key: String, value: String) {
        if (key == countedKey) writes.incrementAndGet()
        delegate.set(key, value)
    }

    override fun remove(key: String) = delegate.remove(key)
}
