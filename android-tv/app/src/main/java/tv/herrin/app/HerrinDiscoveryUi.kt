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

/** Resolve the real provider line title (e.g. 优汐智1, 夸父原2) with numbered fallback. */
internal fun discoveryRouteLabel(hit: HerrinSourceDiscovery.Hit, lineId: String, index: Int): String =
    hit.episodes.asSequence()
        .flatMap { it.lines.asSequence() }
        .firstOrNull { it.first == lineId }
        ?.second
        ?.trim()
        ?.takeIf { it.isNotEmpty() && it != "线路" }
        ?: "线路 ${index + 1}"

/** True when herrinDiscoveryItems is already rendering non-empty line pills for the active node. */
internal fun hasDiscoveryVisibleRoutes(
    snapshot: HerrinSourceDiscovery.Snapshot?,
    selectedHit: String?,
    selectedNode: String?
): Boolean {
    if (snapshot == null) return false
    val groups = snapshot.readyHits.sortedByDescending { it.node.bundledPersonalLayout }.groupBy { it.node.id }
    val current = snapshot.readyHit(selectedHit)?.node?.id
        ?: if (selectedHit == null) groups.keys.firstOrNull() else selectedNode?.takeIf(groups::containsKey)
    val personal = groups[current]?.firstOrNull()?.node?.bundledPersonalLayout == true
    if (personal) return false
    val available = snapshot.readyRoutes.toHashSet()
    return snapshot.routes.any { it.nodeId == current && it in available }
}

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
    isMovie: Boolean = false,
    targetPremiereYear: Int? = null
) {
    item(key = "source-region") {
        val groups = remember(snapshot.hits, snapshot.selectableNodeIds) {
            snapshot.readyHits.sortedByDescending { it.node.bundledPersonalLayout }.groupBy { it.node.id }
        }
        var expanded by remember(snapshot.revision) { mutableStateOf(false) }
        val current = snapshot.readyHit(selectedHit)?.node?.id
            ?: if (selectedHit == null) groups.keys.firstOrNull() else selectedNode?.takeIf(groups::containsKey)
        val currentHits = groups[current].orEmpty()
        val personal = currentHits.firstOrNull()?.node?.bundledPersonalLayout == true
        val nodeSeasonPlan = remember(currentHits, selectedHit, isMovie, targetPremiereYear) {
            NodeSeasonProjection.build(currentHits, selectedHit, isMovie, targetPremiereYear)
        }
        val routes = remember(snapshot.routes, snapshot.readyRoutes, current, personal, nodeSeasonPlan, selectedHit) {
            val available = if (personal) emptySet() else snapshot.readyRoutes.toHashSet()
            val scoped = snapshot.routes.filter { route ->
                route.nodeId == current && route in available && (
                    !nodeSeasonPlan.hasMultiHitSeasons || selectedHit == null ||
                        nodeSeasonPlan.hitSeasons[route.hitKey] == nodeSeasonPlan.activeHitSeason
                    )
            }
            scoped.withIndex().toList()
        }
        val baseLabelCounts = remember(routes, snapshot.hits) {
            routes.groupingBy { indexed ->
                val hit = snapshot.hits.firstOrNull { it.key == indexed.value.hitKey }
                if (hit == null) "" else discoveryRouteLabel(hit, indexed.value.lineId, indexed.index)
            }.eachCount()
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
                                } else if (key.key == Key.DirectionDown && personal) {
                                    onDown()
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
                                    expanded = false
                                    val hit = NodeSeasonProjection.preferredInitialHit(hits, isMovie, targetPremiereYear)
                                        ?: hits.firstOrNull() ?: return@DropdownMenuItem
                                    select(hit, null)
                                    onNode(id)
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
                    if (hit != null) {
                        val base = discoveryRouteLabel(hit, route.lineId, indexed.index)
                        val label = NodeSeasonProjection.routeLabel(
                            hit, route.lineId, indexed.index,
                            baseLabelCounts[base] ?: 1,
                            nodeSeasonPlan.hitSeasons[hit.key],
                            isMovie = isMovie
                        )
                        TvButton(
                            label,
                            modifier = Modifier
                                .testTag("source-line-${route.hitKey}-${route.lineId}")
                                .focusRequester(lineFocus(indexed.index))
                                .onPreviewKeyEvent { event ->
                                    if (event.type != KeyEventType.KeyDown) false
                                    else when (event.key) {
                                        Key.DirectionUp -> onLineUp()
                                        Key.DirectionDown -> {
                                            onDown()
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
}
