package com.lilayam.dellservertools.testing

import java.util.concurrent.CopyOnWriteArrayList
import org.json.JSONArray
import org.json.JSONObject

/** What [FakeClaudeHost] answers for the Home assistant (API.md "Home assistant"). */
class FakeAgentAssistant {
    /** True plays an agent with `assistant` and `quick_question` in its features. */
    @Volatile
    var enabled = false

    /** Why Home can't be opened (`assistant_unavailable`), or null. */
    @Volatile
    var error: String? = null

    @Volatile
    var connectionsError: String? = null

    /** name, state, error */
    val connections = CopyOnWriteArrayList<Triple<String, String, String?>>()

    @Volatile
    var reads = 0

    val folders = setOf(".assistant", ".quick")

    fun status(): JSONObject {
        reads++
        return JSONObject().put("folder", ".assistant").put("quickFolder", ".quick").put("error", error ?: JSONObject.NULL)
            .put("connectionsError", connectionsError ?: JSONObject.NULL).put("checked", JSONObject.NULL)
            .put("connections", JSONArray(connections.map { (name, state, error) ->
                JSONObject().put("name", name).put("state", state).put("error", error ?: JSONObject.NULL)
            }))
    }
}
