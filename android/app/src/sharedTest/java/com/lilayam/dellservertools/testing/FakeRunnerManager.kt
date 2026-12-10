package com.lilayam.dellservertools.testing

import java.io.Closeable
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject

/**
 * A fake GitHub runner manager (`gh-runner-manager` on a Linux PC) over plain HTTP, as tailscale serve shares it:
 * `POST /api/v1/pair` with the one-time code [code], then pve-runners' API ([runners]) for requests signed with the
 * paired secret, checked here on its own (not with the app's signer) like internal/pairing does.
 */
class FakeRunnerManager(val code: String = "123456", val hostId: String = "mypc") : Closeable {
    val server = MockWebServer()
    val port: Int get() = server.port

    /** What pairing answers as `apiVersion`. */
    @Volatile
    var apiVersion = 1

    /** Paired device name to its secret. */
    val devices = ConcurrentHashMap<String, String>()
    private val nonces = ConcurrentHashMap.newKeySet<String>()

    /** The service behind the signature check; Proxmox credentials don't apply here. */
    val runners = FakeRunners { true }

    /** Signed requests that were refused, by code (`unknown_device`, `bad_signature`, `replay`, ...). */
    val refused = java.util.concurrent.CopyOnWriteArrayList<String>()

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val body = request.body.clone().readByteArray()
                if (request.method == "POST" && path == "/api/v1/pair") return pair(JSONObject(String(body)))
                verify(request, path, body)?.let { (code, msg) ->
                    refused += code
                    return error(401, code, msg)
                }
                return runners.handle(request)
            }
        }
        server.start()
    }

    private fun error(status: Int, code: String, msg: String) = MockResponse().setResponseCode(status)
        .setHeader("Content-Type", "application/json")
        .setBody(JSONObject().put("error", msg).put("code", code).toString())

    private fun pair(req: JSONObject): MockResponse {
        val name = req.optString("deviceName")
        val secret = req.optString("secret")
        if (!Regex("[A-Za-z0-9][A-Za-z0-9 ._-]{0,63}").matches(name)) return error(400, "bad_name", "bad deviceName")
        if (!Regex("[0-9a-f]{64}").matches(secret)) return error(400, "bad_secret", "bad secret")
        if (req.optString("code") != code) {
            return error(403, "bad_code", "wrong, used or expired code; run gh-runner-manager pair again")
        }
        devices[name] = secret
        return MockResponse().setHeader("Content-Type", "application/json").setBody(
            JSONObject().put("apiVersion", apiVersion).put("kind", "gh-runner-manager").put("hostId", hostId)
                .put("device", name).toString(),
        )
    }

    private fun verify(r: RecordedRequest, path: String, body: ByteArray): Pair<String, String>? {
        val device = r.getHeader("X-CC-Device")
        val ts = r.getHeader("X-CC-Timestamp")
        val nonce = r.getHeader("X-CC-Nonce")
        val sig = r.getHeader("X-CC-Signature")
        if (device == null || ts == null || nonce == null || sig == null) return "unsigned" to "request is not signed"
        val secret = devices[device] ?: return "unknown_device" to "this device is not paired; pair again"
        val t = ts.toLongOrNull() ?: return "bad_signature" to "malformed signing headers"
        if (kotlin.math.abs(System.currentTimeMillis() / 1000 - t) > 60) return "skew" to "clock skew"
        val bodyHash = MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) }
        val message = "${r.method}\n$path\n$ts\n$nonce\n$bodyHash"
        val mac = Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(secret.chunked(2).map { it.toInt(16).toByte() }.toByteArray(), "HmacSHA256"))
        }
        val want = mac.doFinal(message.toByteArray()).joinToString("") { "%02x".format(it) }
        if (!MessageDigest.isEqual(want.toByteArray(), sig.toByteArray())) return "bad_signature" to "wrong signature"
        if (!nonces.add("$device/$nonce")) return "replay" to "nonce already used"
        return null
    }

    override fun close() = server.shutdown()
}
