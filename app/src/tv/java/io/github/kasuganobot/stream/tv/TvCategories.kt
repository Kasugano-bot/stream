package io.github.kasuganobot.stream.tv

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.kasuganobot.stream.core.model.LiveCategoryGroup
import io.github.kasuganobot.stream.ui.StreamUiBridge

@Composable
internal fun TvCategories(bridge: StreamUiBridge, browser: TvBrowser) {
    val source = browser.source
    var groups by remember { mutableStateOf<List<LiveCategoryGroup>?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    var groupIndex by remember { mutableIntStateOf(0) }
    var groupSelection by remember { mutableIntStateOf(0) }
    LaunchedEffect(source.platform, retry) {
        val data = bridge.loadCategories(source.platform, forceRefresh = retry > 0).getOrNull().orEmpty()
            .filter { it.children.isNotEmpty() }
        groupIndex = data.indexOfFirst { group -> group.children.any { it.uniqueKey == source.category?.uniqueKey } }.coerceAtLeast(0)
        groups = data
        if (browser.focus.pending == "categories" || browser.focus.activeId == "categories") {
            browser.focus.pending = if (data.isEmpty()) "status" else "group:$groupIndex"
        }
    }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(18.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            TvLabel("${source.platform.displayName}  ·  分区", 23, bold = true)
            Spacer(Modifier.weight(1f))
            TvButton("all", "全部直播") { browser.setSource(TvSource(source.platform), "room") }
            TvButton("categories", "返回") { browser.back {} }
        }
        val loaded = groups
        when {
            loaded == null -> TvStatus("正在加载分区…")
            loaded.isEmpty() -> TvStatus("暂未获取到分区", "可返回观看热门直播。", "重试") {
                browser.focus.pending = "categories"
                groups = null
                retry++
            }
            else -> Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                LazyColumn(
                    Modifier.widthIn(max = 192.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    state = rememberLazyListState(groupIndex)
                ) {
                    items(loaded.size) { i ->
                        val group = loaded[i]
                        TvButton(
                            "group:$i", group.name, Modifier.fillMaxWidth(), chosen = i == groupIndex
                        ) {
                            groupIndex = i
                            groupSelection++
                            browser.focus.pending = "category:0"
                        }
                    }
                }
                val children = loaded[groupIndex].children
                key(groupSelection) {
                    LazyVerticalGrid(
                        GridCells.Adaptive(126.dp),
                        Modifier.weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(9.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        items(children.size) { i ->
                            val category = children[i]
                            TvButton("category:$i", category.name, chosen = category.uniqueKey == source.category?.uniqueKey) {
                                browser.setSource(TvSource(source.platform, category = category), "room")
                            }
                        }
                    }
                }
            }
        }
    }
}
