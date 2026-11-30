package tv.herrin.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/** Show a node as soon as it has a confirmed route with an episode layout. */
internal fun LazyListScope.herrinDiscoveryItems(
    snapshot: HerrinSourceDiscovery.Snapshot,
    running: Boolean, reduced: Boolean,
    select: (HerrinSourceDiscovery.Hit, String?) -> Unit,
    resume: (String?) -> Unit, selectedNode: String?, onNode: (String) -> Unit,
    lineFocus: (Int) -> FocusRequester,
    onLineFocus: (Int) -> Unit, onDown: () -> Unit,
    selectedLine: String? = null, selectedHit: String? = null,
    nodeFocus: FocusRequester? = null,
    onNodeFocus: () -> Unit = {},
    onNodeUp: () -> Boolean = { false },
    onLineUp: () -> Boolean = { false },
    onRouteDown: ((HerrinSourceDiscovery.Hit, String) -> Unit)? = null
) {
    item(key = "source-region") {
        val groups = remember(snapshot.hits, snapshot.selectableNodeIds) {
            snapshot.hits.filter {
                it.relevance == SourceRelevance.CONFIRMED && it.node.id in snapshot.selectableNodeIds
            }.groupBy { it.node.id }
        }
        var expanded by remember(snapshot.revision) { mutableStateOf(false) }
        val current = selectedNode?.takeIf(groups::containsKey)
            ?: snapshot.readyRoutes.firstOrNull { it.nodeId in groups }?.nodeId
        val routes = remember(snapshot.routes, snapshot.readyRoutes, current) {
            val available = snapshot.readyRoutes.toHashSet()
            snapshot.routes.filter { it.nodeId == current }.withIndex().filter { it.value in available }
        }
        val lines = rememberLazyListState()
        val scope = rememberCoroutineScope()
        Column(
            Modifier.testTag("source-region").drawWithContent {
                drawContent()
                SourceSearchDiagnostics.feedbackDraw(SourceSearchDiagnostics.currentStart())
            },
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Box {
                    TvButton(
                        (current?.let(groups::get)?.firstOrNull()?.node?.name ?: "节点") + " ▾",
                        modifier = Modifier.testTag(if (groups.isEmpty()) "source-node-wait" else "source-node-menu")
                            .then(if (nodeFocus != null) Modifier.focusRequester(nodeFocus) else Modifier)
                            .onPreviewKeyEvent { key ->
                                if (key.type != KeyEventType.KeyDown) false
                                else if (key.key == Key.DirectionUp) onNodeUp()
                                else if (key.key == Key.DirectionDown && routes.isNotEmpty()) {
                                    val index = routes.indexOfFirst {
                                        it.value.hitKey == selectedHit && it.value.lineId == selectedLine
                                    }.coerceAtLeast(0)
                                    scope.launch {
                                        if (lines.layoutInfo.visibleItemsInfo.none { it.index == index }) lines.scrollToItem(index)
                                        withFrameNanos { }
                                        runCatching { lineFocus(routes[index].index).requestFocus() }
                                    }
                                    true
                                } else false
                            },
                        reduced = reduced, onFocus = onNodeFocus
                    ) {
                        if (groups.isNotEmpty()) expanded = true
                        else if (!running) resume(null)
                    }
                    DropdownMenu(expanded = expanded && groups.isNotEmpty(), onDismissRequest = { expanded = false }) {
                        groups.forEach { (id, hits) ->
                            DropdownMenuItem(
                                modifier = Modifier.testTag("source-node-$id"),
                                text = { Text(hits.first().node.name) },
                                onClick = {
                                    onNode(id)
                                    expanded = false
                                    val route = snapshot.readyRoutes.firstOrNull { it.nodeId == id }
                                    val hit = route?.let { r -> hits.firstOrNull { it.key == r.hitKey } }
                                    if (hit != null && route != null) select(hit, route.lineId)
                                }
                            )
                        }
                        if (!running) DropdownMenuItem(
                            modifier = Modifier.testTag("source-node-search-again"),
                            text = { Text("重新搜索") },
                            onClick = { expanded = false; resume(null) }
                        )
                    }
                }
                if (running) CircularProgressIndicator(
                    Modifier.size(18.dp).testTag("source-spinner"), strokeWidth = 2.dp
                )
            }
            LazyRow(
                modifier = Modifier.testTag("source-lines")
                    .drawWithContent {
                        drawContent()
                        if (routes.isNotEmpty()) DetailPlaybackMetrics.timeline.linesDrawn()
                    },
                horizontalArrangement = Arrangement.spacedBy(10.dp), state = lines
            ) {
                items(routes, key = {
                    "${it.value.hitKey.length}:${it.value.hitKey}|${it.value.lineId.length}:${it.value.lineId}"
                }) { indexed ->
                    val route = indexed.value
                    val hit = snapshot.hits.firstOrNull { it.key == route.hitKey }
                    if (hit != null) TvButton(
                        "线路 ${indexed.index + 1}",
                        modifier = Modifier
                            .testTag("source-line-${route.hitKey}-${route.lineId}")
                            .focusRequester(lineFocus(indexed.index))
                            .onPreviewKeyEvent { event ->
                                if (event.type != KeyEventType.KeyDown) false
                                else when (event.key) {
                                    Key.DirectionUp -> onLineUp()
                                    Key.DirectionDown -> {
                                        if (onRouteDown == null) onDown() else onRouteDown(hit, route.lineId)
                                        true
                                    }
                                    else -> false
                                }
                            },
                        reduced = reduced,
                        selected = route.lineId == selectedLine && route.hitKey == selectedHit,
                        onFocus = { onLineFocus(indexed.index) }
                    ) { select(hit, route.lineId) }
                }
            }
        }
    }
}
