package com.lilayam.dellservertools.testing

import java.io.Closeable
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject

/** Grafana Loki's push API over real HTTP: records each push and its Authorization, answers [status]. */
class FakeLoki : Closeable {
    val server = MockWebServer()

    data class Push(val path: String, val authorization: String?, val body: JSONObject)

    val pushes = CopyOnWriteArrayList<Push>()

    @Volatile
    var status = 204

    val url: String get() = "http://127.0.0.1:${server.port}"

    /** Every line pushed so far, in order. */
    fun lines(): List<String> = pushes.flatMap { p ->
        val streams = p.body.getJSONArray("streams")
        (0 until streams.length()).flatMap { i ->
            val values = streams.getJSONObject(i).getJSONArray("values")
            (0 until values.length()).map { values.getJSONArray(it).getString(1) }
        }
    }

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                pushes.add(Push(request.path.orEmpty(), request.getHeader("Authorization"), JSONObject(request.body.readUtf8())))
                return MockResponse().setResponseCode(status)
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
    }

    override fun close() = server.shutdown()
}
