package app.sigmatube.ui.home

import app.sigmatube.ui.components.TabReselectEffect
import androidx.compose.runtime.remember
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.LocalIndication
import androidx.compose.animation.animateColorAsState
import app.sigmatube.ui.components.pressScale
import app.sigmatube.ui.components.feedSkeleton
import app.sigmatube.ui.components.Motion
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.ui.res.painterResource
import app.sigmatube.R
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.sigmatube.data.FeedCategory
import app.sigmatube.data.LocalHiddenChannels
import app.sigmatube.data.VideoItem
import app.sigmatube.data.withoutHidden
import app.sigmatube.data.YouTubeRepository
import app.sigmatube.data.auth.AccountManager
import app.sigmatube.data.auth.InnerTubeClient
import app.sigmatube.ui.components.ErrorState
import app.sigmatube.ui.components.ListFooterLoader
import app.sigmatube.ui.components.LoadMoreEffect
import app.sigmatube.ui.components.LoadingState
import app.sigmatube.ui.components.VideoCard
import app.sigmatube.ui.theme.Accent
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import app.sigmatube.data.AppSettings
import app.sigmatube.data.LocalHistory
import app.sigmatube.data.WatchProgress
import app.sigmatube.data.videoIdOf
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.schabi.newpipe.extractor.Page

/** null = "Tout". */
data class HomeUiState(
    val categories: List<FeedCategory> = emptyList(),
    val selected: String? = null,
    val videos: List<VideoItem> = emptyList(),
    val nextPage: Page? = null,
    val isLoading: Boolean = true,
    val isRefreshing: Boolean = false,
    val isLoadingMore: Boolean = false,
    val error: Throwable? = null,
)

class HomeViewModel(
    private val repository: YouTubeRepository,
    private val innerTube: InnerTubeClient,
    private val account: AccountManager,
    settings: AppSettings,
    private val history: LocalHistory,
    private val progress: WatchProgress,
) : ViewModel() {

    val hideLives = settings.state.map { it.hideLives }.stateIn(viewModelScope, SharingStarted.Eagerly, settings.state.value.hideLives)

    /**
     * Ids of videos watched to the end in SigmaTube, kept out of the feed. Videos left halfway
     * stay: the feed can offer to finish them.
     */
    private val watchedIds: StateFlow<Set<String>> = progress.fractions
        .map { p -> p.filterValues { it >= FINISHED }.keys }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    private val _state = MutableStateFlow(HomeUiState())
    val state: StateFlow<HomeUiState> = _state
    private var job: Job? = null

    /** Videos already shown since the app started: a refresh puts new ones first. */
    private val shown = HashSet<String>()

    init {
        viewModelScope.launch {
            runCatching { repository.categories() }.onSuccess { c -> _state.update { it.copy(categories = c) } }
        }
        load()
        // Sign in / out: refresh the "Tout" feed.
        viewModelScope.launch {
            account.cookies.drop(1).distinctUntilChanged().collect { if (_state.value.selected == null) load() }
        }
    }

    fun select(category: String?) {
        if (category == _state.value.selected && _state.value.error == null) return
        _state.update { it.copy(selected = category) }
        load()
    }

    fun refresh() = load(refreshing = true)

    fun load(refreshing: Boolean = false) {
        val selected = _state.value.selected
        job?.cancel()
        _state.update {
            it.copy(isLoading = !refreshing, isRefreshing = refreshing, error = null, nextPage = null,
                videos = if (refreshing) it.videos else emptyList())
        }
        job = viewModelScope.launch {
            runCatching {
                if (selected != null) return@runCatching arrange(repository.category(selected), emptyList(), refreshing) to null
                coroutineScope {
                    val fromHistory = async { fromHistory() }
                    val (base, next) = if (account.isLoggedIn) {
                        // Two pages, so a refresh has more than the same first screen to pick from.
                        val first = innerTube.homeFeed()
                        val second = first.nextPage?.let { runCatching { innerTube.homeFeed(it) }.getOrNull() }
                        (first.items + second?.items.orEmpty()) to (second?.nextPage ?: first.nextPage.takeIf { second == null })
                    } else {
                        repository.discover() to null
                    }
                    arrange(base, fromHistory.await(), refreshing) to next
                }
            }.onSuccess { (videos, next) ->
                if (videos.isEmpty()) error("Aucune vidéo disponible pour le moment")
                shown += videos.mapNotNull { videoIdOf(it.url) }
                _state.update { it.copy(videos = videos, nextPage = next, isLoading = false, isRefreshing = false) }
            }.onFailure { e ->
                _state.update { it.copy(isLoading = false, isRefreshing = false, error = e) }
            }
        }
    }

    /** Suggestions after a few videos watched recently, picked at random each time. */
    private suspend fun fromHistory(): List<VideoItem> = coroutineScope {
        history.watched.value.take(RECENT_POOL).shuffled().take(SEEDS)
            .mapNotNull { videoIdOf(it.url) }
            .map { id -> async { runCatching { innerTube.related(id).shuffled().take(PER_SEED) }.getOrDefault(emptyList()) } }
            .awaitAll().flatten()
    }

    /**
     * Drops watched videos, then puts the ones not shown yet first. A refresh shuffles them so
     * the feed changes even when YouTube answers the same list.
     */
    private fun arrange(base: List<VideoItem>, extra: List<VideoItem>, refreshing: Boolean): List<VideoItem> {
        val watched = watchedIds.value
        fun List<VideoItem>.clean() = filter { v -> !v.isFinished(watched) }
        val b = base.clean().let { if (refreshing) it.shuffled() else it }
        val e = extra.clean()
        // One suggestion from history every third video.
        val mixed = mutableListOf<VideoItem>()
        val bi = b.iterator(); val ei = e.iterator()
        while (bi.hasNext() || ei.hasNext()) {
            repeat(2) { if (bi.hasNext()) mixed += bi.next() }
            if (ei.hasNext()) mixed += ei.next()
        }
        val all = mixed.distinctBy { it.url }
        val (old, fresh) = all.partition { videoIdOf(it.url) in shown }
        return fresh + old.shuffled()
    }

    fun loadMore() {
        val s = _state.value
        val page = s.nextPage ?: return
        if (s.isLoading || s.isLoadingMore || s.selected != null) return
        _state.update { it.copy(isLoadingMore = true) }
        job = viewModelScope.launch {
            val result = runCatching { innerTube.homeFeed(page) }.getOrNull()
            val watched = watchedIds.value
            val items = result?.items.orEmpty().filter { v -> !v.isFinished(watched) }
            shown += items.mapNotNull { videoIdOf(it.url) }
            _state.update {
                it.copy(
                    videos = (it.videos + items).distinctBy { v -> v.url },
                    nextPage = result?.nextPage,
                    isLoadingMore = false,
                )
            }
        }
    }

    /** Finished here, or on the account according to YouTube's own progress bar. */
    private fun VideoItem.isFinished(watched: Set<String>) =
        (watchedFraction ?: 0f) >= FINISHED || videoIdOf(url) in watched

    private companion object {
        const val FINISHED = 0.9f
        const val RECENT_POOL = 15
        const val SEEDS = 3
        const val PER_SEED = 6
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    viewModel: HomeViewModel,
    onVideoClick: (VideoItem) -> Unit,
    onChannelClick: (String) -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val hiddenIds = LocalHiddenChannels.current
    val hideLives = viewModel.hideLives.collectAsStateWithLifecycle().value

    PullToRefreshBox(
        isRefreshing = state.isRefreshing,
        onRefresh = viewModel::refresh,
        modifier = Modifier.fillMaxSize(),
    ) {
        val listState = rememberLazyListState()
        LoadMoreEffect(listState, onLoadMore = viewModel::loadMore)
        TabReselectEffect(listState, onRefresh = viewModel::refresh)
        LazyColumn(Modifier.fillMaxSize(), state = listState) {
            item(key = "chips") {
                CategoryChips(state.categories, state.selected, viewModel::select)
            }
            when {
                state.isLoading -> feedSkeleton()
                state.error != null && state.videos.isEmpty() -> item(key = "error") {
                    ErrorState(state.error!!, onRetry = { viewModel.load() }, modifier = Modifier.height(400.dp))
                }
                else -> {
                    val visible = state.videos.withoutHidden(hiddenIds).let { v -> if (hideLives) v.filterNot { it.isLive } else v }
                    items(visible, key = { it.url }) { video ->
                        VideoCard(
                            video = video,
                            onClick = { onVideoClick(video) },
                            onChannelClick = video.channelUrl?.let { url -> { onChannelClick(url) } },
                            modifier = Modifier.animateItem(fadeInSpec = tween(Motion.FADE_MS), placementSpec = spring(stiffness = Spring.StiffnessMediumLow), fadeOutSpec = tween(120)),
                        )
                    }
                    if (state.isLoadingMore) item(key = "more") { ListFooterLoader() }
                }
            }
        }
    }
}

@Composable
private fun CategoryChips(categories: List<FeedCategory>, selected: String?, onSelect: (String?) -> Unit) {
    LazyRow(
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item { Chip("Tout", selected == null) { onSelect(null) } }
        items(categories, key = { it.id }) { c -> Chip(c.label, selected == c.id) { onSelect(c.id) } }
    }
}

@Composable
private fun Chip(label: String, selected: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    // Colours cross-fade and the chip sinks under the finger.
    val bg by animateColorAsState(if (selected) colors.primary else colors.surfaceContainerHigh, tween(220), label = "chipBg")
    val fg by animateColorAsState(if (selected) colors.onPrimary else colors.onSurface, tween(220), label = "chipFg")
    val source = remember { MutableInteractionSource() }
    Text(
        label,
        style = MaterialTheme.typography.labelLarge,
        color = fg,
        modifier = Modifier
            .pressScale(source, 0.92f)
            .clip(CircleShape)
            .background(bg)
            .clickable(interactionSource = source, indication = LocalIndication.current, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
    )
}

