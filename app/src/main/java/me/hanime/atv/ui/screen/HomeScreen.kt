package me.hanime.atv.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import kotlinx.coroutines.flow.first
import me.hanime.atv.data.HanimeCard
import me.hanime.atv.data.HomePage
import me.hanime.atv.ui.AppViewModel
import me.hanime.atv.ui.Loadable
import me.hanime.atv.ui.components.ErrorView
import me.hanime.atv.ui.components.LoadingView
import me.hanime.atv.ui.components.SectionTitle
import me.hanime.atv.ui.components.TvButton
import me.hanime.atv.ui.components.VideoCard
import me.hanime.atv.ui.theme.Palette

@Composable
fun HomeScreen(vm: AppViewModel, modifier: Modifier = Modifier) {
    when (val state = vm.homeState) {
        is Loadable.Loading, Loadable.Idle -> LoadingView(modifier, "正在加载首页…")
        is Loadable.Failure -> ErrorView(state.message, { vm.loadHome(force = true) }, modifier)
        is Loadable.Success -> HomeContent(vm, state.data, modifier)
    }
}

@Composable
private fun HomeContent(vm: AppViewModel, page: HomePage, modifier: Modifier = Modifier) {
    val hero = page.banner ?: page.rows.firstOrNull()?.items?.firstOrNull()
    val history = vm.history
    val shelves = remember(page, history) { homeShelves(page.rows, history) }
    val column = rememberLazyListState()
    val rows = shelves.map { shelf -> key(shelf.key) { rememberLazyListState() } }
    var savedShelf by rememberSaveable { mutableStateOf<String?>(null) }
    var savedCode by rememberSaveable { mutableStateOf<String?>(null) }
    val focus = remember { FocusRequester() }
    // 只在进入首页时恢复一次。横向浏览时不再滚动外层列表。
    val target = remember { shelves.findCard(savedShelf, savedCode) }
    val focusDetail = remember { savedShelf == "hero-detail" }
    LaunchedEffect(Unit) {
        if (target == null) {
            column.reveal(0)
        } else {
            column.reveal(target.shelfIndex + 1)
            rows[target.shelfIndex].reveal(target.cardIndex)
        }
        focus.requestFocus()
    }

    BoxWithConstraints(modifier.fillMaxSize()) {
        val heroHeight = homeHeroHeightDp(maxHeight.value).dp
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = column,
            contentPadding = PaddingValues(bottom = 32.dp),
        ) {
            item(key = "hero") {
                HeroSection(
                    modifier = Modifier.fillMaxWidth().height(heroHeight),
                    card = hero,
                    onPlay = {
                        savedShelf = null
                        savedCode = null
                        hero?.let { vm.playCode(it.code) }
                    },
                    onDetail = {
                        savedShelf = "hero-detail"
                        savedCode = null
                        hero?.let { vm.openDetail(it.code) }
                    },
                    playFocus = focus.takeIf { target == null && !focusDetail },
                    detailFocus = focus.takeIf { focusDetail },
                )
            }

            itemsIndexed(shelves, key = { _, shelf -> shelf.key }) { index, shelf ->
                Column(Modifier.padding(top = 6.dp, bottom = 10.dp)) {
                    SectionTitle(
                        shelf.row.title,
                        Modifier.padding(start = 32.dp, end = 32.dp, top = 6.dp, bottom = 8.dp),
                    )
                    LazyRow(
                        state = rows[index],
                        contentPadding = homeRowPadding,
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        itemsIndexed(shelf.row.items, key = { _, card -> card.code }) { item, card ->
                            val selected = target?.shelfIndex == index && target.cardIndex == item
                            val progress = shelf.progress[card.code]
                            VideoCard(
                                card = card,
                                modifier = if (selected) Modifier.focusRequester(focus) else Modifier,
                                onClick = {
                                    savedShelf = shelf.key
                                    savedCode = card.code
                                    vm.openDetail(card.code)
                                },
                                progress = progress,
                                progressText = progress?.let { "已看 ${(it * 100).toInt()}%" },
                                reserveTextSpace = true,
                            )
                        }
                    }
                }
            }
        }
    }
}

// 等待懒列表完成测量。保留原有滚动偏移，仅在历史记录插入或重排后按需定位。
private suspend fun LazyListState.reveal(index: Int) {
    val layout = snapshotFlow { layoutInfo }.first { it.totalItemsCount > 0 }
    val item = layout.visibleItemsInfo.firstOrNull { it.index == index }
    if (item == null || item.offset + item.size <= 0 || item.offset >= layout.viewportEndOffset) {
        scrollToItem(index)
        snapshotFlow { layoutInfo }.first { info -> info.visibleItemsInfo.any { it.index == index } }
    }
}

@Composable
private fun HeroSection(
    modifier: Modifier,
    card: HanimeCard?,
    onPlay: () -> Unit,
    onDetail: () -> Unit,
    playFocus: FocusRequester?,
    detailFocus: FocusRequester?,
) {
    Box(modifier) {
        if (card != null) {
            AsyncImage(
                model = ImageRequest.Builder(LocalContext.current)
                    .data(card.cover)
                    .crossfade(true)
                    .build(),
                contentDescription = card.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Box(Modifier.fillMaxSize().background(Palette.Surface))
        }
        Box(
            Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0f to Color(0x22000000),
                        0.45f to Color(0x99000000),
                        1f to Palette.Background,
                    ),
                ),
        )
        Box(
            Modifier
                .fillMaxSize()
                .background(
                    Brush.horizontalGradient(
                        listOf(Color(0xE6090910), Color(0x33090910), Color.Transparent),
                    ),
                ),
        )

        Column(
            Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth(0.62f)
                .padding(start = 32.dp, bottom = 20.dp, end = 12.dp),
        ) {
            Text(
                card?.title ?: "Hanime ATV",
                color = Color.White,
                fontSize = 26.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                lineHeight = 32.sp,
            )
            Spacer(Modifier.height(8.dp))
            val meta = listOfNotNull(
                card?.uploader,
                card?.views,
                card?.timeAgo,
            ).joinToString("  ·  ")
            Text(
                meta.ifBlank { "今日精选 · 高清无修动画" },
                color = Palette.TextSecondary,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TvButton(
                    text = "立即播放",
                    onClick = onPlay,
                    icon = Icons.Filled.PlayArrow,
                    primary = true,
                    focusRequester = playFocus,
                )
                TvButton(text = "详情", onClick = onDetail, focusRequester = detailFocus)
            }
        }

        Row(
            Modifier
                .align(Alignment.TopEnd)
                .padding(top = 20.dp, end = 32.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(Color(0x66000000))
                    .padding(horizontal = 14.dp, vertical = 6.dp),
            ) {
                Text("H · 高清在线", color = Palette.TextSecondary, fontSize = 10.sp)
            }
        }
    }
}

// 给获得焦点时的 1.07 倍缩放留出上下空间。
private val homeRowPadding = PaddingValues(horizontal = 32.dp, vertical = 8.dp)


