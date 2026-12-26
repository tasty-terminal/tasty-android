package dev.tasty.android.hub

import android.content.Context
import android.util.Base64
import dev.tasty.android.net.KeyVaultException
import org.json.JSONArray
import org.json.JSONObject
import uniffi.tasty_account.HubClient
import uniffi.tasty_account.HubSession
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal const val ACCOUNT = "11111111-2222-4333-8444-555555555555"

/** In the order in which the client writes the fields, so its text can be compared. */
internal const val PLAIN_KEY_STATE = """{"key_epoch":1,"mode":"plain","note":"a/b","v":1}"""

private const val WAIT_S = 20L
private const val GRACE_S = 60L

/** The requests the Hub takes, by what they do. */
internal enum class Route { Token, Revoke, Overview, ReadSlot, SaveSlot, ClearSlot, ReplaceKeyState }

/** One request as it arrived. Its text has no token and no content, so a failed test may show it. */
internal class HubRequest(
    val method: String,
    val path: String,
    val ifMatch: String?,
    val authorization: String?,
    val body: ByteArray,
) {
    val route: Route? =
        when {
            method == "POST" && path == "/api/v1/app-auth/token" -> Route.Token
            method == "POST" && path == "/api/v1/app-auth/revoke" -> Route.Revoke
            method == "GET" && path == SETTINGS -> Route.Overview
            method == "PUT" && path == "$SETTINGS/key-state" -> Route.ReplaceKeyState
            slotText == null -> null
            method == "GET" -> Route.ReadSlot
            method == "PUT" -> Route.SaveSlot
            method == "DELETE" -> Route.ClearSlot
            else -> null
        }

    private val slotText: String?
        get() = path.removePrefix("$SETTINGS/slots/").takeIf { it != path }

    /** The number in the path; null when there is no such slot. */
    val slot: Int?
        get() = slotText?.toIntOrNull()?.takeIf { it in 1..SLOT_COUNT }

    /** The generation in `If-Match`; null when it is not one quoted number. */
    val expected: Long?
        get() = ifMatch?.let { Regex("\"([0-9]+)\"").matchEntire(it) }?.let { it.groupValues[1].toLong() }

    fun form(): Map<String, String> =
        String(body, Charsets.US_ASCII).split('&').associate { pair ->
            val (name, value) = pair.split('=', limit = 2).map { URLDecoder.decode(it, "UTF-8") }
            name to value
        }

    fun sameAs(other: HubRequest): Boolean =
        method == other.method && path == other.path && ifMatch == other.ifMatch && body.contentEquals(other.body)

    override fun toString(): String = "$method $path (${body.size} bytes)"

    private companion object {
        const val SETTINGS = "/api/v1/me/settings"
    }
}

/** An answer of the Hub. */
internal class HubReply(
    val status: Int,
    val body: String,
    val headers: Map<String, String> = emptyMap(),
) {
    companion object {
        fun problem(
            status: Int,
            code: String,
            retryAfter: Int? = null,
        ): HubReply {
            val body = JSONObject().put("type", "about:blank").put("title", "Test").put("status", status)
            return HubReply(status, body.put("code", code).toString(), wait(retryAfter))
        }

        fun oauth(error: String) = HubReply(400, JSONObject().put("error", error).toString())

        fun busy() = problem(429, "rate_limited", retryAfter = 30)

        fun broken() = HubReply(503, "")

        /** A success that is not what the API defines. */
        fun nonsense() = HubReply(200, "[]")

        private fun wait(seconds: Int?) = if (seconds == null) emptyMap() else mapOf("Retry-After" to "$seconds")
    }
}

/** Holds an answer back until the test lets it go. */
internal class Held {
    private val reached = CountDownLatch(1)
    private val released = CountDownLatch(1)

    /** Waits until the Hub handled the request. */
    fun await() = check(reached.await(WAIT_S, TimeUnit.SECONDS)) { "no request came" }

    fun release() = released.countDown()

    fun hold() {
        reached.countDown()
        check(released.await(WAIT_S, TimeUnit.SECONDS)) { "the answer was not let go" }
    }
}

/** What happens to one request. The blocks change the state right before and after it is handled. */
internal class Fault(
    val before: FakeHubState.() -> Unit = {},
    /** Given without handling the request. */
    val instead: HubReply? = null,
    val after: FakeHubState.() -> Unit = {},
    val handled: Boolean = instead == null,
    /** Ends the connection without an answer. */
    val cut: Boolean = false,
    val held: Held? = null,
) {
    companion object {
        /** The request does not arrive. [FakeHub.applyLater] can still carry it out. */
        fun cutBefore() = Fault(handled = false, cut = true)

        /** The request is carried out, and only its answer is lost. */
        fun cutAfter() = Fault(cut = true)

        fun answer(reply: HubReply) = Fault(instead = reply)
    }
}

internal class FakeSlot(
    var generation: Long,
    var payload: ByteArray?,
)

/** All that the Hub keeps. Every change goes through [FakeHub.change]. */
internal class FakeHubState {
    var accountId = ACCOUNT
    var revision = 10L

    /** Exactly as it was sent; null when the account has none. */
    var keyState: String? = PLAIN_KEY_STATE

    /** Slot 1 first. */
    var slots = listOf(FakeSlot(4, byteArrayOf(1)), FakeSlot(5, byteArrayOf(2, 2)), FakeSlot(2, null))

    val keyEpoch: Long
        get() = keyState?.let { JSONObject(it).getLong("key_epoch") } ?: 0

    var access = "access-0"
    var accessWorks = false
    var refresh = "refresh-0"
    var previousRefresh: String? = null
    var rotatedAt = 0L
    var revoked = false
    val oldRefresh = HashSet<String>()

    /** The code of an approved login that was not exchanged yet. */
    var code: String? = null

    private var pairs = 0
    private val answered = HashMap<String, Pair<HubRequest, HubReply>>()

    /** Makes an account that never saved anything. */
    fun startEmpty() {
        revision = 0
        keyState = null
        slots = List(SLOT_COUNT) { FakeSlot(0, null) }
    }

    /** Another device saves [payload] in the slot [number], or empties it. */
    fun write(
        number: Int,
        payload: ByteArray?,
    ): Long {
        val slot = slots[number - 1]
        slot.payload = payload
        slot.generation += 1
        revision += 1
        return slot.generation
    }

    /** Another device changes the key state. */
    fun changeKeyState() {
        keyState = """{"key_epoch":${keyEpoch + 1},"mode":"plain","other":true,"v":1}"""
        for (slot in slots) slot.generation += 1
        revision += 1
    }

    fun expireAccess() {
        accessWorks = false
    }

    fun revokeAll() {
        accessWorks = false
        revoked = true
    }

    fun forgetRequestIds() = answered.clear()

    fun handle(request: HubRequest): HubReply =
        when (val route = request.route) {
            null -> {
                HubReply.problem(404, "not_found")
            }

            Route.Token -> {
                token(request.form())
            }

            Route.Revoke -> {
                val form = request.form()
                if (form["token"] in listOf(access, refresh)) revokeAll()
                HubReply(200, "")
            }

            else -> {
                if (!accessWorks || request.authorization != "Bearer $access") {
                    HubReply.problem(401, "unauthorized")
                } else {
                    settings(route, request)
                }
            }
        }

    private fun token(form: Map<String, String>): HubReply =
        when {
            form["client_id"] != "tasty-android" -> {
                HubReply.oauth("invalid_client")
            }

            form["grant_type"] == "authorization_code" -> {
                exchange(form)
            }

            form["grant_type"] == "refresh_token" -> {
                refresh(form["refresh_token"])
            }

            else -> {
                HubReply.oauth("unsupported_grant_type")
            }
        }

    private fun exchange(form: Map<String, String>): HubReply {
        if (form["code_verifier"].isNullOrEmpty()) return HubReply.oauth("invalid_request")
        if (code == null || form["code"] != code || form["redirect_uri"] != REDIRECT) {
            return HubReply.oauth("invalid_grant")
        }
        code = null
        revoked = false
        previousRefresh = null
        newPair()
        return pair()
    }

    private fun refresh(sent: String?): HubReply {
        val inTime = System.nanoTime() - rotatedAt < TimeUnit.SECONDS.toNanos(GRACE_S)
        when {
            revoked -> {
                return HubReply.oauth("invalid_grant")
            }

            sent == refresh -> {
                previousRefresh?.let { oldRefresh += it }
                previousRefresh = refresh
                rotatedAt = System.nanoTime()
                newPair()
            }

            sent == previousRefresh && inTime -> {}

            else -> {
                // A token that was used up long ago has leaked.
                if (sent == previousRefresh || sent in oldRefresh) revokeAll()
                return HubReply.oauth("invalid_grant")
            }
        }
        return pair()
    }

    private fun newPair() {
        pairs += 1
        access = "access-$pairs"
        refresh = "refresh-$pairs"
        accessWorks = true
    }

    private fun pair(): HubReply {
        val body =
            JSONObject()
                .put("access_token", access)
                .put("token_type", "Bearer")
                .put("expires_in", 3600)
                .put("refresh_token", refresh)
                .put("scope", "settings-slots")
                .put("account_id", accountId)
        return HubReply(200, body.toString(), mapOf("Cache-Control" to "no-store", "Pragma" to "no-cache"))
    }

    private fun settings(
        route: Route,
        request: HubRequest,
    ): HubReply {
        if (route == Route.Overview) return overview()
        if (route == Route.ReplaceKeyState) return once(request, ::replaceKeyState)
        val number = request.slot ?: return HubReply.problem(404, "not_found")
        if (route == Route.ReadSlot) return slot(number)
        if (request.ifMatch == null) return HubReply.problem(428, "if_match_required")
        val expected = request.expected ?: return HubReply.problem(400, "invalid_if_match")
        if (route == Route.ClearSlot) return if (keyState == null) otherEpoch() else store(number, expected, null)
        return once(request) { body ->
            if (keyState == null || body.getLong("key_epoch") != keyEpoch) {
                otherEpoch()
            } else {
                store(number, expected, bytes(body, "payload"))
            }
        }
    }

    /** Gives a request that already succeeded its answer again, and carries out any other. */
    private fun once(
        request: HubRequest,
        handle: (JSONObject) -> HubReply,
    ): HubReply {
        val text = String(request.body, Charsets.UTF_8)
        val body = JSONObject(text)
        val id = body.getString("request_id")
        answered[id]?.let { (first, reply) ->
            return if (first.sameAs(request)) reply else HubReply.problem(409, "request_id_reused")
        }
        // The key state is kept as it was sent: writing it again would change its text.
        if (body.has("key_state")) {
            body.put(TEXT, text.substringAfter("\"key_state\":").substringBefore(",\"slots\":["))
        }
        return handle(body).also { if (it.status == 200) answered[id] = request to it }
    }

    private fun store(
        number: Int,
        expected: Long,
        payload: ByteArray?,
    ): HubReply {
        if (slots[number - 1].generation != expected) return HubReply.problem(412, "slot_generation_mismatch")
        return HubReply(200, JSONObject().put("generation", write(number, payload)).toString())
    }

    private fun replaceKeyState(body: JSONObject): HubReply {
        val sent = body.getJSONArray("slots")
        if (body.getJSONObject("key_state").getLong("key_epoch") != keyEpoch + 1) return otherEpoch()
        if (body.getLong("expected_account_revision") != revision) {
            return HubReply.problem(409, "account_revision_mismatch")
        }
        if (slots.withIndex().any { (i, slot) ->
                sent.getJSONObject(i).getLong("expected_generation") != slot.generation
            }
        ) {
            return HubReply.problem(409, "slot_generation_mismatch")
        }
        val numbers = JSONArray()
        for ((i, slot) in slots.withIndex()) {
            slot.payload = bytes(sent.getJSONObject(i), "payload")
            slot.generation += 1
            numbers.put(JSONObject().put("slot", i + 1).put("generation", slot.generation))
        }
        keyState = body.getString(TEXT)
        revision += 1
        val answer = JSONObject().put("account_revision", revision).put("key_epoch", keyEpoch).put("slots", numbers)
        return HubReply(200, answer.toString())
    }

    private fun overview(): HubReply {
        val list = JSONArray()
        for ((i, slot) in slots.withIndex()) {
            list.put(
                JSONObject()
                    .put("slot", i + 1)
                    .put("generation", slot.generation)
                    .put("empty", slot.payload == null)
                    .put("saved_at", savedAt(slot))
                    .put("size", slot.payload?.size ?: 0),
            )
        }
        val account = """{"display_name":"name","login_provider":"github"}"""
        val head = """{"account_id":"$accountId","account":$account,"account_revision":$revision"""
        return HubReply(200, """$head,"key_state":$keyState,"slots":$list}""")
    }

    private fun slot(number: Int): HubReply {
        val slot = slots[number - 1]
        val payload = slot.payload?.let { Base64.encodeToString(it, Base64.NO_WRAP) }
        val body =
            JSONObject()
                .put("slot", number)
                .put("generation", slot.generation)
                .put("key_epoch", keyEpoch)
                .put("saved_at", savedAt(slot))
                .put("payload", payload ?: JSONObject.NULL)
        return HubReply(200, body.toString(), mapOf("ETag" to "\"${slot.generation}\""))
    }

    private fun savedAt(slot: FakeSlot): Any = if (slot.payload == null) JSONObject.NULL else "2026-12-23T09:30:00Z"

    private fun otherEpoch() = HubReply.problem(409, "key_epoch_mismatch")

    private fun bytes(
        from: JSONObject,
        name: String,
    ): ByteArray? = if (from.isNull(name)) null else Base64.decode(from.getString(name), Base64.DEFAULT)

    private companion object {
        const val REDIRECT = "io.github.tasty-terminal.tasty:/hub-auth"

        /** Where [once] puts the text of the key state. */
        const val TEXT = "key_state as text"
    }
}

/**
 * A Tasty Hub inside the test process, on a port of the loopback address. It has one account and
 * keeps to the rules of the Hub API. Each request gets a connection of its own, so the HTTP client
 * never sends one again by itself. PKCE is not checked beyond the presence of the verifier.
 */
internal class FakeHub : AutoCloseable {
    private val lock = Any()
    private val state = FakeHubState()
    private val seen = ArrayList<HubRequest>()
    private val faults = HashMap<Route, ArrayDeque<Fault>>()
    private val listener = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))

    @Volatile
    private var broken: Exception? = null

    val address = "http://127.0.0.1:${listener.localPort}"

    init {
        thread(name = "fake-hub", isDaemon = true) {
            while (true) {
                val socket =
                    try {
                        listener.accept()
                    } catch (_: IOException) {
                        break
                    }
                thread(name = "fake-hub-request", isDaemon = true) { serve(socket) }
            }
        }
    }

    /** Stops listening, and fails when the Hub itself did. */
    override fun close() {
        listener.close()
        broken?.let { throw AssertionError("the fake Hub failed", it) }
    }

    /** Reads or changes the state, with no request in between. */
    fun <T> change(block: FakeHubState.() -> T): T = synchronized(lock) { state.block() }

    /** Puts [fault] in line for the requests of [route]; each one takes one. */
    fun next(
        route: Route,
        vararg fault: Fault,
    ) {
        synchronized(lock) { faults.getOrPut(route) { ArrayDeque() } += fault }
    }

    /** Everything that arrived, also what was not answered. */
    fun requests(): List<HubRequest> = synchronized(lock) { seen.toList() }

    fun requests(route: Route): List<HubRequest> = requests().filter { it.route == route }

    fun routes(): List<Route?> = requests().map { it.route }

    fun forgetRequests() = synchronized(lock) { seen.clear() }

    /** Carries out a request whose connection was cut before. */
    fun applyLater(request: HubRequest): HubReply = change { handle(request) }

    /** The user approves a login; returns its code. */
    fun approve(): String = "code-${System.nanoTime()}".also { change { code = it } }

    private fun serve(socket: Socket) {
        try {
            socket.use {
                it.soTimeout = TimeUnit.SECONDS.toMillis(WAIT_S).toInt()
                val request = read(DataInputStream(BufferedInputStream(it.getInputStream()))) ?: return
                val reply = answer(request) ?: return
                it.getOutputStream().write(bytes(reply))
            }
        } catch (_: IOException) {
            // The client went away.
        } catch (e: Exception) {
            broken = e
        }
    }

    private fun answer(request: HubRequest): HubReply? {
        var fault: Fault
        val reply =
            synchronized(lock) {
                seen += request
                fault = faults[request.route]?.removeFirstOrNull() ?: Fault()
                fault.before(state)
                val reply = if (fault.handled) state.handle(request) else fault.instead
                fault.after(state)
                reply
            }
        fault.held?.hold()
        return reply.takeUnless { fault.cut }
    }

    private fun bytes(reply: HubReply): ByteArray {
        val body = reply.body.toByteArray()
        val type = if (reply.status == 200) "application/json" else "application/problem+json"
        val headers = mapOf("Content-Type" to type, "Content-Length" to "${body.size}", "Connection" to "close")
        val lines = (headers + reply.headers).map { (name, value) -> "$name: $value\r\n" }
        return "HTTP/1.1 ${reply.status} Test\r\n${lines.joinToString("")}\r\n".toByteArray() + body
    }

    private fun read(input: DataInputStream): HubRequest? {
        val (method, path) = (line(input) ?: return null).split(' ')
        val headers = HashMap<String, String>()
        while (true) {
            val line = line(input) ?: return null
            if (line.isEmpty()) break
            headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
        }
        val body = ByteArray(headers["content-length"]?.toInt() ?: 0).also(input::readFully)
        return HubRequest(method, path, headers["if-match"], headers["authorization"], body)
    }

    /** The next line without its end; null when the connection ended before it. */
    private fun line(input: InputStream): String? {
        val line = StringBuilder()
        while (true) {
            when (val byte = input.read()) {
                -1 -> return null
                '\n'.code -> return line.removeSuffix("\r").toString()
                else -> line.append(byte.toChar())
            }
        }
    }
}

/** The wrapped files in memory, with the failures a test asks for. */
internal class FakeSecrets : HubSecrets {
    val files = LinkedHashMap<String, ByteArray>()
    var writesFail = false
    var deletesFail = false

    override fun load(name: String): ByteArray? = files[name]?.copyOf()

    override fun replace(
        name: String,
        secret: ByteArray,
    ) {
        if (writesFail) throw KeyVaultException(KeyVaultException.Kind.Keystore, "test")
        files[name] = secret.copyOf()
    }

    override fun delete(name: String) {
        if (deletesFail) throw KeyVaultException(KeyVaultException.Kind.Storage, "test")
        files.remove(name)
    }

    override fun deleteKeystoreKey() = Unit

    /** The stored refresh token; null when there is no sign-in. */
    fun refreshToken(): String? =
        files[HubVault.LOGIN]?.let { content ->
            checkNotNull(HubSecretLayout.login(content)).use { String(it.refreshToken) }
        }
}

/** A device that is signed in to [hub] and was started again: its first request refreshes the token. */
internal class FakeDevice(
    val hub: FakeHub,
    app: Context,
) : AutoCloseable {
    val secrets = FakeSecrets()
    val vault = HubVault(secrets)
    val seat = vault.newSeat()
    val store = HubTokenStore(vault, seat)
    private val client: HubClient
    private val session: HubSession
    val port: HubPort

    init {
        check(HubTls.init(app)) { "the Hub client is not ready" }
        val token = hub.change { refresh }.toByteArray()
        check(vault.saveLogin(seat, ACCOUNT, token) == LoginStore.Stored)
        client = HubClient(hub.address)
        session = HubSession.restore(client, ACCOUNT, token, store)
        port = HubFfi(session)
    }

    /** Gets an access token, and leaves no trace of it in the requests. */
    fun ready(): FakeDevice {
        check(port.overview() is Asked.Got) { "the account could not be read" }
        hub.forgetRequests()
        return this
    }

    override fun close() {
        session.close()
        client.close()
    }
}
