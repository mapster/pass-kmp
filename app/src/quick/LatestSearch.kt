package no.rosbach.pass.app.quick

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.search.EntrySearch
import no.rosbach.pass.core.search.SearchHit
import no.rosbach.pass.core.search.profile

/** What to search for. It is about which one, not what is in it: the same again can give another order. */
internal class SearchRequest(val query: String, val names: List<EntryName>, val profile: String?)

/** [profile] is the one that [hits] are limited to, or null for all, which is also when it is gone. */
internal class SearchAnswer(val request: SearchRequest, val profile: String?, val hits: List<SearchHit>)

/**
 * Searches for the newest of [requests] in the background, and gives each answer to [onAnswer]. A search that a newer
 * request makes outdated is dropped, but [onAnswer] can still be called just after that request was made.
 */
internal suspend fun answerLatest(
    requests: Flow<SearchRequest>,
    score: (EntryName) -> Double,
    onAnswer: (SearchAnswer) -> Unit,
) = requests.distinctUntilChanged { old, new -> old === new }.collectLatest { request ->
    onAnswer(withContext(Dispatchers.Default) { answer(request, score) })
}

private fun answer(request: SearchRequest, score: (EntryName) -> Double): SearchAnswer {
    val inProfile = request.names.filter { it.profile == request.profile }
    val isAll = request.profile == null || inProfile.isEmpty()
    val hits = EntrySearch.search(request.query, if (isAll) request.names else inProfile, score)
    return SearchAnswer(request, request.profile.takeUnless { isAll }, hits)
}
