package com.lilayam.dellservertools.desktop.claude

import com.lilayam.dellservertools.core.claude.ClaudeApiException
import com.lilayam.dellservertools.core.claude.ClaudeHostClient
import com.lilayam.dellservertools.core.claude.SearchResults
import com.lilayam.dellservertools.core.claude.SearchRules
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.net.ConnectException
import java.net.UnknownHostException

data class SearchUiState(
    val query: String = "",
    val searching: Boolean = false,
    val results: SearchResults? = null,
    val searchedFor: String = "",
    val error: String? = null,
)

/** Search over conversations and memory notes on a Linux PC (agent feature `search`); the Android `SearchViewModel`. */
class SearchController(private val scope: CoroutineScope) {
    private val _state = MutableStateFlow(SearchUiState())
    val state: StateFlow<SearchUiState> = _state.asStateFlow()

    @Volatile
    private var client: ClaudeHostClient? = null
    private var job: Job? = null

    fun open(client: ClaudeHostClient) {
        this.client = client
    }

    fun setQuery(q: String) = _state.update { it.copy(query = q) }

    fun search() {
        val c = client ?: return
        val q = SearchRules.clean(_state.value.query) ?: run {
            _state.update { it.copy(error = "Type at least ${SearchRules.QUERY_MIN} characters.") }
            return
        }
        job?.cancel()
        _state.update { it.copy(searching = true, error = null) }
        job = scope.launch(Dispatchers.IO) {
            runCatching { c.search(q) }
                .onSuccess { res -> _state.update { it.copy(searching = false, results = res, searchedFor = q) } }
                .onFailure { e -> if (e !is kotlinx.coroutines.CancellationException) _state.update { it.copy(searching = false, error = describe(e)) } }
        }
    }

    private fun describe(e: Throwable): String = describeText(e).also { com.lilayam.dellservertools.core.logs.AppLog.shown("claude-search", it, e) }

    private fun describeText(e: Throwable): String {
        val causes = generateSequence(e) { it.cause }.toList()
        return when {
            e is ClaudeApiException -> e.message ?: "The agent refused the search."
            causes.any { it is UnknownHostException || it is ConnectException } ->
                "Can't reach the PC. Is Tailscale on (here and on the PC), and is the agent running?"
            else -> e.message ?: e.javaClass.simpleName
        }
    }
}
