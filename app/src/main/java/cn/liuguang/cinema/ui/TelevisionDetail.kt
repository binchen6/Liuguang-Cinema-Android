package cn.liuguang.cinema.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.delay

import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.filled.Bookmark
import android.view.KeyEvent as NativeKey

private enum class TvSheet { Synopsis, Sources, Download, Line, Episodes, Related }

/** Episode index kept in sync with real playback state; preferred override only for explicit user focus. */
internal fun syncedTvEpisodeIndex(size: Int, stateIndex: Int, preferredIndex: Int? = null): Int =
    if (size <= 0) 0 else (preferredIndex ?: stateIndex).coerceIn(0, size - 1)

@Composable internal fun TelevisionDetail(model: CinemaModel,state: DetailState) {
    val layout = LocalLayout.current
    val film = state.film
    val site = model.catalog.find(film.site)
    val line = film.lines.getOrNull(state.line)
    val ep = line?.episodes?.getOrNull(state.index)
    val revision by model.store.revision.collectAsState()
    val saved = remember(revision,ep?.name,state.handoff) { model.resumeFor(state,ep?.name.orEmpty()) }
    val fav = remember(revision,film.identity) { model.store.savedFilms("favorites").contains(film.identity) }
    val related = remember(model.page.current,film.identity) {
        model.page.current.films.filter { it.site==film.site && it.id!=film.id }.take(16)
    }
    val play = remember { FocusRequester() }
    val retryFocus = remember { FocusRequester() }
    val favFocus = remember { FocusRequester() }
    val episodes = remember { FocusRequester() }
    val aggregated = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    val aggregateInline = !state.loading && state.error.isEmpty() && shouldAggregateInline(film, site)
    val size = line?.episodes?.size ?: 0
    var episodeFocus by rememberSaveable(film.identity,state.line) { mutableStateOf(false) }
    var choice by rememberSaveable(film.identity,state.line) { mutableIntStateOf(syncedTvEpisodeIndex(size, state.index)) }
    val focusMemory = LocalTvFocusMemory.current
    val focusBucket = "detail:${film.identity}"
    val returnFocus = remember { TvSheet.entries.associateWith { FocusRequester() } }
    var from by rememberSaveable(film.identity) { mutableStateOf<TvSheet?>(null) }
    val previousScreen = remember { arrayOfNulls<Screen>(1) }
    var returningFromPlayer by remember { mutableStateOf(false) }
    fun focusFor(target: TvSheet) = Modifier.focusRequester(returnFocus.getValue(target))
        .onFocusChanged { if(it.isFocused) {
            from=target; episodeFocus=false
            focusMemory.remember(focusBucket, "tool:${target.name}", 0, target.name)
        } }
    val context = LocalContext.current
    var sheet by rememberSaveable { mutableStateOf<TvSheet?>(null) }
    fun start(i:Int?=null) { if(model.screen==Screen.Detail) model.play(model.currentPlayback(i)) }
    val restoring = model.screen==Screen.Detail && !state.loading && sheet==null
    LaunchedEffect(model.screen) {
        val prior = previousScreen[0]
        previousScreen[0] = model.screen
        returningFromPlayer = model.screen == Screen.Detail && prior == Screen.Player
    }
    LaunchedEffect(restoring,returningFromPlayer,ep!=null,state.alternatives.isNotEmpty()) {
        if(!restoring) return@LaunchedEffect
        withFrameNanos { }
        runCatching {
            val recalled = focusMemory.recall(focusBucket)
            // Returning from player: land on the episode just played so focus and progress never diverge;
            // a fresh initial entry still lands on the primary play button below.
            if (returningFromPlayer && ep!=null && state.error.isEmpty() && size>1) {
                choice = syncedTvEpisodeIndex(size, state.index)
                withFrameNanos { }
                withFrameNanos { }
                if (runCatching { episodes.requestFocus() }.getOrDefault(false)) {
                    returningFromPlayer = false
                    return@runCatching
                }
            }
            val previous = from
            if (previous!=null && !episodeFocus && runCatching { returnFocus.getValue(previous).requestFocus() }.getOrDefault(false)) {
                returningFromPlayer = false
                return@runCatching
            }
            if (recalled != null && recalled.sectionKey.startsWith("tool:")) {
                val tool = runCatching { TvSheet.valueOf(recalled.sectionKey.removePrefix("tool:")) }.getOrNull()
                if (tool != null && runCatching { returnFocus.getValue(tool).requestFocus() }.getOrDefault(false)) {
                    returningFromPlayer = false
                    return@runCatching
                }
            }
            if(ep!=null && state.error.isEmpty()) {
                if(episodeFocus && size>1) {
                    choice = syncedTvEpisodeIndex(size, state.index)
                    withFrameNanos { }
                    episodes.requestFocus()
                } else play.requestFocus()
            } else if (state.error.isNotEmpty()) {
                if (!runCatching { retryFocus.requestFocus() }.getOrDefault(false)) favFocus.requestFocus()
            } else if (aggregateInline && state.alternatives.isNotEmpty()) {
                if (!runCatching { play.requestFocus() }.getOrDefault(false)) aggregated.requestFocus()
            } else favFocus.requestFocus()
            returningFromPlayer = false
        }
    }
    val remote = Modifier.tvRelease(film.identity,enabled=restoring && ep!=null) {
        sheet=if(size>1) TvSheet.Episodes else TvSheet.Synopsis
    }.onPreviewKeyEvent { event ->
        if(sheet!=null || ep==null || !restoring) false
        else when(event.nativeKeyEvent.keyCode) {
            NativeKey.KEYCODE_MEDIA_PLAY,NativeKey.KEYCODE_MEDIA_PLAY_PAUSE -> {
                if(event.type==KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount==0) start()
                true
            }
            else -> false
        }
    }
    Box(Modifier.fillMaxSize().testTag("tv-detail").then(remote)) {
        TvBackdrop(film,LocalDaylight.current.landing,Modifier.matchParentSize())
        val edge = layout.safeTv
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(horizontal=edge,vertical=edge*.47f)) {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,
                horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                TvIcon(Icons.AutoMirrored.Outlined.ArrowBack,"返回") { model.back() }
                Text(site?.name ?: "影片详情",Modifier.weight(1f),color=pearl.copy(.95f),style=typography.titleLarge,
                    maxLines=1,overflow=TextOverflow.Ellipsis)
                TvIcon(Icons.Outlined.Search,"搜索同名作品") { model.searchFor(film.name,"") }
                TvClock()
            }
            BoxWithConstraints(Modifier.weight(1f)) {
                val short = maxHeight < 280.dp * (LocalDensity.current.fontScale / TV_DEFAULT_FONT_BOOST).coerceAtLeast(.85f)
                Column(Modifier.align(Alignment.CenterStart).fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(vertical=10.dp),verticalArrangement=Arrangement.spacedBy(if(short) 9.dp else 14.dp)) {
                    Text(film.name,Modifier.fillMaxWidth(.77f),style=if(short) typography.displaySmall else typography.displayLarge,
                        color=pearl,fontWeight=FontWeight.Bold,fontFamily=LocalFonts.current.family("poster"),
                        maxLines=if(short) 1 else 2,overflow=TextOverflow.Ellipsis)
                    Row(Modifier.fillMaxWidth(.71f),verticalAlignment=Alignment.CenterVertically,
                        horizontalArrangement=Arrangement.spacedBy(14.dp)) {
                        ScoreLabel(film.score,true)
                        Text(film.subtitle,style=typography.bodyLarge,color=pearl.copy(.91f),maxLines=1,overflow=TextOverflow.Ellipsis)
                    }
                    if(!short && film.actor.isNotBlank()) Text("主演    ${film.actor}",Modifier.fillMaxWidth(.58f),
                        color=pearl.copy(.86f),style=typography.bodyLarge,maxLines=1,overflow=TextOverflow.Ellipsis)
                    if(film.description.isNotBlank()) Text(film.description,
                        Modifier.fillMaxWidth(.62f).focusRing(controlRadius,Optic.Cinema).clip(controlRadius)
                            .clickable(role=Role.Button,onClickLabel="查看完整简介") { sheet = TvSheet.Synopsis }
                            .padding(horizontal=6.dp,vertical=4.dp),
                        style=typography.bodyLarge,color=pearl.copy(.87f),maxLines=if(short) 2 else 3,overflow=TextOverflow.Ellipsis)
                    FlowRow(Modifier.fillMaxWidth().padding(vertical = 8.dp),
                        verticalArrangement=Arrangement.spacedBy(12.dp),horizontalArrangement=Arrangement.spacedBy(14.dp)) {
                        when {
                            state.loading -> CircularProgressIndicator(Modifier.size(46.dp),color=pearl)
                            state.error.isNotEmpty() -> TvCommand(if(state.error == cn.liuguang.cinema.data.BiliDirectory.verification) "前往验证" else "重试",Icons.Outlined.Refresh,Modifier.focusRequester(retryFocus),primary=true) { model.retryDetail(film) }
                            ep!=null -> {
                                val label = when {
                                    model.store.flag("resume",true) && saved.position>0 && !saved.finished -> "续看  "+formatTime(saved.position)
                                    saved.finished -> "重新播放"
                                    else -> "立即播放" + (if(size>1 && ep.name.length<=8) "   "+ep.name else "")
                                }
                                TvCommand(label,Icons.Outlined.PlayArrow,Modifier.testTag("detail-play").focusRequester(play)
                                    .focusProperties { if(size>1) down=episodes }.onFocusChanged { if(it.isFocused) {
                                        episodeFocus=false; from=null
                                        focusMemory.remember(focusBucket, "tool:play", 0, "play")
                                    } },
                                    true) { start() }
                            }
                            film.webPage.web() -> TvCommand("打开原站",Icons.Outlined.OpenInBrowser,primary=true) {
                                launchBrowser(context,model,film.webPage)
                            }
                            state.alternatives.isNotEmpty() -> {
                                val first = state.alternatives.first()
                                val firstSite = model.catalog.find(first.site)?.name.orEmpty()
                                TvCommand(if (firstSite.isNotBlank()) "打开片源 · ${firstSite.take(10)}" else "打开聚合片源",
                                    Icons.Outlined.PlayArrow,Modifier.focusRequester(play),primary=true) {
                                    model.open(first,swap=true)
                                }
                            }
                            state.finding -> TvCommand("正在聚合片源…",Icons.Outlined.Search,primary=true) {
                                model.searchFor(film.name,"")
                            }
                        }
                        TvCommand(if(fav) "已收藏" else "收藏",if(fav) Icons.Filled.Bookmark else Icons.Outlined.BookmarkBorder,Modifier.focusRequester(favFocus)) {
                            model.store.toggleFavorite(film)
                        }
                        BiliDetailAccess(model,state,tv=true)
                        TvCommand("分享",Icons.Outlined.Share) { model.shareFilm(state) }
                        TvCommand(if(site==null) "找片源" else "换源",Icons.Outlined.SwapHoriz,focusFor(TvSheet.Sources)) {
                            if(site==null) model.searchFor(film.name,"") else {
                                sheet=TvSheet.Sources
                                if(state.alternatives.isEmpty()) model.findSources()
                            }
                        }
                        TvCommand("简介",Icons.Outlined.Info,focusFor(TvSheet.Synopsis)) { sheet=TvSheet.Synopsis }
                        if (site != null && SiteAccounts.eligible(site) && !model.store.flag("private"))
                            TvCommand("仓库授权",Icons.Outlined.VerifiedUser) { model.openUnifiedAuth(site) }
                        if(model.canDownload(state)) TvCommand("下载",Icons.Outlined.Download,focusFor(TvSheet.Download)) { sheet=TvSheet.Download }
                    }
                    if(state.error.isNotEmpty()) Text(state.error,style=typography.bodyMedium,color=pearl)
                    if(aggregateInline) AggregatedSourcesSection(model,state,tv=true,firstFocus=aggregated)
                    state.tmdb?.cast?.takeIf { it.isNotEmpty() }?.let { CastRail(it, Modifier.padding(top = 8.dp)) }
                }
            }
            if(size>1 || film.lines.size>1 || related.isNotEmpty()) {
                Row(Modifier.fillMaxWidth()
                    .focusProperties { if(size>1) down=episodes }
                    .horizontalScroll(rememberScrollState()).focusGroup(),verticalAlignment=Alignment.CenterVertically,
                    horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                    if (size>1) Text("选集   共 $size 集",style=typography.titleLarge,color=pearl)
                    if (film.lines.size>1 && line!=null) TvCommand(line.name.take(18),Icons.Outlined.ExpandMore,focusFor(TvSheet.Line)) { sheet=TvSheet.Line }
                    if (size>1) TvCommand("全部选集",Icons.Outlined.GridView,focusFor(TvSheet.Episodes)) { sheet=TvSheet.Episodes }
                    if (related.isNotEmpty()) TvCommand("同站推荐",Icons.Outlined.LocalMovies,focusFor(TvSheet.Related)) { sheet=TvSheet.Related }
                }
            }
            if (line!=null && size>1) key(state.line) {
                val order = rememberEpisodeOrder(model,film,state.line)
                val focus = syncedTvEpisodeIndex(size, choice)
                val row=rememberLazyListState(order.position(syncedTvEpisodeIndex(size, state.index)))
                val epRequesters = remember(size) { (0 until size).associateWith { FocusRequester() } }
                LaunchedEffect(order) { row.scrollToItem(order.position(focus)) }
                LaunchedEffect(state.index,order) {
                    // Playback switched episode (e.g. inside player) -> keep focus anchor and scroll in sync.
                    val synced = syncedTvEpisodeIndex(size, state.index)
                    choice = synced
                    val position = order.position(synced)
                    if (row.layoutInfo.visibleItemsInfo.none { it.index == position }) row.scrollToItem(position)
                }
                val density=LocalDensity.current
                val available=layout.width-edge*2-14.dp
                val target=98.dp * (density.fontScale / TV_DEFAULT_FONT_BOOST).coerceIn(.95f,1.6f)
                val count=((available+13.dp)/(target+13.dp)).toInt().coerceIn(2,12)
                val cell=with(density) { ((available.roundToPx()-(count-1)*13.dp.roundToPx())/count).toDp() }
                TvCellRow(12.dp) {
                    LazyRow(Modifier.fillMaxWidth().testTag("tv-episodes"),state=row,
                        horizontalArrangement=Arrangement.spacedBy(13.dp),contentPadding=PaddingValues(horizontal = 12.dp, vertical = 10.dp)) {
                        itemsIndexed(order.indices,key={ _,i -> i }) { pos,i ->
                            val episode = line.episodes[i]
                            val progress = remember(revision,episode.name) { model.store.resume(film,episode.name) }
                            var hot by remember { mutableStateOf(false) }
                            val marked = state.index==i
                            val day = LocalDaylight.current
                            val bg = animateColorAsState(when {
                                hot -> pearl
                                marked -> day.choice
                                else -> Color.White.copy(.15f)
                            },tween(if(layout.reduce) 0 else 130),label="剧集焦点")
                            val epNum = remember(episode.name) {
                                Regex("""^第?\s*0*(\d+)\s*集?$""").matchEntire(episode.name.trim())?.groupValues?.get(1)?.toIntOrNull()
                            }
                            val tmdbEpName = epNum?.let { state.tmdb?.episodes?.get(it)?.name?.takeIf(String::isNotBlank) }
                            val name = if (epNum != null) {
                                if (tmdbEpName != null) "$epNum · $tmdbEpName" else epNum.toString()
                            } else remember(episode.name) { episodeDisplayName(episode.name,wide=true) }
                            val sizing=if(name.toIntOrNull()!=null) Modifier.width(cell) else Modifier.widthIn(min=cell,max=maxOf(cell,minOf(available*.55f,380.dp*density.fontScale.coerceIn(1f,1.6f))))
                            Box(sizing.heightIn(min=68.dp)
                                .focusRequester(epRequesters.getValue(pos))
                                .then(if(focus==i) Modifier.focusRequester(episodes) else Modifier)
                                .tvWrapKeys(pos, order.indices.size, horizontal = true) { targetPos ->
                                    scope.tvFocusLazyIndex(row, targetPos, epRequesters)
                                }
                                .onFocusChanged { hot=it.isFocused; if(hot) {
                                    episodeFocus=true; choice=i
                                    focusMemory.remember(focusBucket, "ep:${episode.name}", i, "episodes")
                                } }
                                .focusRing(controlRadius,Optic.Cinema).clip(controlRadius).drawBehind { drawRect(bg.value) }
                                .semantics { selected=marked; contentDescription=episode.name }
                                .clickable(role=Role.Button) { start(i) },contentAlignment=Alignment.Center) {
                                Text(name,Modifier.padding(horizontal=19.dp,vertical=9.dp),style=typography.titleLarge,textAlign=androidx.compose.ui.text.style.TextAlign.Center,
                                    color=if(hot) ink else if(marked) day.onChoice else pearl,maxLines=2,overflow=TextOverflow.Ellipsis)
                                if(progress.progress>0f && !progress.finished)
                                    Box(Modifier.matchParentSize(),contentAlignment=Alignment.BottomCenter) {
                                        LinearProgressIndicator({progress.progress},Modifier.fillMaxWidth().height(4.dp))
                                    }
                            }
                        }
                    }
                }
            }
        }
    }
    val dismiss = { sheet=null }
    when(sheet) {
        TvSheet.Sources -> ChooseFilmSource(model,state,dismiss)
        TvSheet.Download -> SaveEpisodes(model,state,dismiss)
        TvSheet.Line -> CinemaSheet("切换线路",dismiss) {
            LazyColumn(Modifier.weight(1f,false)) {
                itemsIndexed(film.lines) { i,route ->
                    Entry(route.name,"共 ${route.episodes.size} 集",if(i==state.line) Icons.Outlined.Check else Icons.Outlined.SwapHoriz) {
                        model.chooseLine(i)
                        dismiss()
                    }
                }
            }
        }
        TvSheet.Episodes -> CinemaSheet("全部选集",dismiss) {
            Column(Modifier.weight(1f,false).verticalScroll(rememberScrollState())) {
                EpisodeShelf(model,film,state.line,state.index,tmdbEpisodes=state.tmdb?.episodes.orEmpty()) { i -> dismiss(); start(i) }
            }
        }
        TvSheet.Related -> CinemaSheet("同站推荐",dismiss) {
            LazyColumn(Modifier.weight(1f,false)) {
                items(related,key={ it.identity }) { other ->
                    Entry(other.name,other.subtitle,Icons.Outlined.Movie) { dismiss(); model.open(other) }
                }
            }
        }
        TvSheet.Synopsis -> CinemaSheet("影片信息",dismiss) {
            val tmdbSum = state.tmdb?.summary
            val overviewText = tmdbSum?.overview?.takeIf { it.isNotBlank() } ?: film.description.ifBlank { "暂无简介" }
            Column(Modifier.weight(1f,false), verticalArrangement=Arrangement.spacedBy(10.dp)) {
                Text(film.name,style=typography.headlineMedium)
                val metaParts = buildList {
                    tmdbSum?.rating?.takeIf { it > 0.0 }?.let { add("TMDB %.1f".format(it)) }
                    tmdbSum?.genres?.takeIf { it.isNotEmpty() }?.let { add(it.joinToString(" / ")) }
                    state.tmdb?.runtime?.takeIf { it > 0 }?.let { add("${it} 分钟") }
                }
                if (metaParts.isNotEmpty()) Text(metaParts.joinToString("  ·  "), style=typography.bodyMedium, color=palette.onSurfaceVariant)
                state.tmdb?.tagline?.takeIf { it.isNotBlank() }?.let { Text(it, style=typography.bodyMedium, color=palette.primary) }
                if(film.director.isNotBlank()) Text("导演   "+film.director,style=typography.bodyLarge)
                if(film.actor.isNotBlank()) Text("主演   "+film.actor,style=typography.bodyLarge)
                TvScrollableTextBox(overviewText, Modifier.fillMaxWidth().heightIn(max=240.dp))
                DoubanLink(model,film)
            }
        }
        null -> Unit
    }
}
