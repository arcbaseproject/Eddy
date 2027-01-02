package app.eddy.browser.tabs

import app.eddy.browser.R
import app.eddy.browser.util.plural
import app.eddy.browser.util.str
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.material3.FilterChip
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.SwitchAccount
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Text
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.zIndex
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.eddy.browser.browser.BrowserTab
import app.eddy.browser.browser.BrowserViewModel
import app.eddy.browser.data.models.Settings
import app.eddy.browser.data.models.TabLayout
import app.eddy.browser.ui.animation.rememberHaptics
import app.eddy.browser.ui.animation.spatialSpring
import app.eddy.browser.ui.components.ChoiceDialog
import app.eddy.browser.ui.components.ConfirmDialog
import app.eddy.browser.ui.components.TextInputDialog
import app.eddy.browser.ui.components.EmptyState
import app.eddy.browser.ui.components.SiteIcon
import app.eddy.browser.ui.components.EddyIconButton
import app.eddy.browser.ui.theme.Dimens

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun TabSwitcher(vm: BrowserViewModel, settings: Settings, modifier: Modifier = Modifier) {
    val haptics = rememberHaptics()
    val incognito = vm.switcherIncognito
    val all = vm.tabs.tabs
    val mode = all.filter { it.incognito == incognito }
    val groups = mode.mapNotNull { it.group }.distinct().sorted()
    // A folder that lost its last tab simply disappears, so fall back to showing everything.
    val group = vm.switcherGroup?.takeIf { it in groups }
    val shown = if (group == null) mode else mode.filter { it.group == group }
    var folderFor by remember { mutableStateOf<BrowserTab?>(null) }
    var newFolderFor by remember { mutableStateOf<List<BrowserTab>?>(null) }
    val normalCount = all.count { !it.incognito }
    val incognitoCount = all.count { it.incognito }
    var menu by remember { mutableStateOf(false) }
    var confirmCloseAll by remember { mutableStateOf(false) }
    val columns = if (settings.tabLayout == TabLayout.GRID) 2 else 1
    // Long-press drag to reorder, tracked in root coordinates like the start page's shortcut grid.
    val slots = remember { mutableStateMapOf<String, Rect>() }
    var draggingId by remember { mutableStateOf<String?>(null) }
    var finger by remember { mutableStateOf(Offset.Zero) }
    var grab by remember { mutableStateOf(Offset.Zero) }
    var lastSwap by remember { mutableLongStateOf(0L) }
    // Tab under the finger's centre zone: dropping there puts both tabs in one folder.
    var dropOn by remember { mutableStateOf<BrowserTab?>(null) }

    Box(modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = Dimens.gutter, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                for (privateMode in listOf(false, true)) {
                    androidx.compose.material3.Tab(
                        selected = incognito == privateMode,
                        onClick = { vm.switcherIncognito = privateMode; haptics.tick() },
                        modifier = Modifier.weight(1f),
                        selectedContentColor = MaterialTheme.colorScheme.primary,
                        unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        text = { Text(if (privateMode) str(R.string.incognito, incognitoCount) else str(R.string.tabs, normalCount),
                            fontWeight = if (incognito == privateMode) androidx.compose.ui.text.font.FontWeight.Bold else androidx.compose.ui.text.font.FontWeight.Normal) },
                    )
                }
            }

            if (groups.isNotEmpty()) {
                LazyRow(
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = Dimens.gutter),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    item { FilterChip(group == null, { vm.switcherGroup = null; haptics.tick() }, { Text(str(R.string.all_tabs)) }) }
                    items(groups.size) { i ->
                        val g = groups[i]
                        FilterChip(
                            group == g, { vm.switcherGroup = g; haptics.tick() }, { Text(g) },
                            leadingIcon = { Icon(Icons.Rounded.Folder, null, Modifier.size(18.dp)) },
                        )
                    }
                }
            }

            if (shown.isEmpty()) {
                EmptyState(
                    if (incognito) Icons.Rounded.VisibilityOff else Icons.Rounded.Home,
                    if (incognito) str(R.string.no_incognito_tabs) else str(R.string.no_tabs),
                    if (incognito) {
                        if (vm.incognitoIsolated) str(R.string.incognito_tabs_save_no_history_their_coo)
                        else str(R.string.incognito_tabs_save_no_history_this_devi)
                    } else str(R.string.open_a_new_tab_to_start_browsing),
                    Modifier.weight(1f),
                )
            } else {
                // Opens scrolled to the current tab rather than the top of a long list.
                val grid = remember(incognito, group) { LazyGridState(shown.indexOfFirst { it.id == vm.tabs.selectedId }.coerceAtLeast(0)) }
                LazyVerticalGrid(
                    columns = GridCells.Fixed(columns),
                    modifier = Modifier.weight(1f),
                    state = grid,
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(start = Dimens.gutter, end = Dimens.gutter, top = 8.dp, bottom = 120.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(shown, key = { it.id }) { tab ->
                        val dragging = draggingId == tab.id
                        TabCard(
                            vm = vm,
                            tab = tab,
                            selected = tab.id == vm.tabs.selectedId,
                            compact = settings.tabLayout == TabLayout.COMPACT,
                            thumbHeight = if (columns == 1) 120.dp else Dimens.tabCardThumbHeight,
                            dragging = dragging,
                            dropTarget = dropOn?.id == tab.id,
                            onFolder = { folderFor = tab },
                            // The dragged card follows the finger, so only the others animate into their new places.
                            modifier = Modifier
                                .animateItem(placementSpec = if (dragging) null else spring(Spring.DampingRatioNoBouncy, Spring.StiffnessMediumLow, IntOffset.VisibilityThreshold))
                                .zIndex(if (dragging) 1f else 0f)
                                .onGloballyPositioned { c -> slots[tab.id] = Rect(c.positionInRoot(), c.size.toSize()) }
                                .pointerInput(tab.id) {
                                    detectDragGesturesAfterLongPress(
                                        onDragStart = { local ->
                                            haptics.longPress()
                                            draggingId = tab.id
                                            grab = local
                                            finger = (slots[tab.id]?.topLeft ?: Offset.Zero) + local
                                        },
                                        onDrag = { change, _ ->
                                            change.consume()
                                            finger = (slots[tab.id]?.topLeft ?: Offset.Zero) + change.position
                                            val visible = grid.layoutInfo.visibleItemsInfo.map { it.key }
                                            val target = shown.firstOrNull { it.id != tab.id && it.id in visible && slots[it.id]?.contains(finger) == true }
                                            val zone = target?.let { dropZone(finger, slots.getValue(it.id), slots[tab.id] ?: Rect.Zero) }
                                            // Tabs already in the same folder have nothing to merge, so they only reorder.
                                            val merge = target?.takeIf { zone == DropZone.MERGE && (it.group == null || it.group != tab.group) }
                                            if (merge != null && merge != dropOn) haptics.tick()
                                            dropOn = merge
                                            val now = System.currentTimeMillis()
                                            // Let layout catch up with one swap before considering the next.
                                            if (target != null && zone == DropZone.SWAP && now - lastSwap >= 150) { haptics.tick(); vm.tabs.move(tab, target); lastSwap = now }
                                        },
                                        onDragEnd = {
                                            draggingId = null
                                            dropOn?.let { target ->
                                                haptics.confirm()
                                                if (target.group != null) { tab.group = target.group; vm.tabs.requestPersist() }
                                                else newFolderFor = listOf(tab, target)
                                            }
                                            dropOn = null
                                        },
                                        onDragCancel = { draggingId = null; dropOn = null },
                                    )
                                }
                                .graphicsLayer {
                                    if (dragging) (finger - grab - (slots[tab.id]?.topLeft ?: finger - grab)).let { translationX = it.x; translationY = it.y }
                                    // The lifted card covers its drop target, so let the target's highlight show through.
                                    alpha = if (dragging && dropOn != null) 0.7f else 1f
                                },
                        )
                    }
                }
            }
        }

        Row(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(16.dp).fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { vm.screen = app.eddy.browser.browser.Screen.BROWSER }, Modifier.height(Dimens.touchTarget)) { Text(str(R.string.done)) }
            ExtendedFloatingActionButton(
                onClick = { haptics.confirm(); vm.newTab(incognito, group) },
                icon = { Icon(Icons.Rounded.Add, null) },
                text = { Text(if (incognito) str(R.string.new_incognito_tab) else str(R.string.new_tab)) },
                containerColor = if (incognito) MaterialTheme.colorScheme.tertiaryContainer else MaterialTheme.colorScheme.primaryContainer,
            )

            Box {
                EddyIconButton(Icons.Rounded.MoreVert, str(R.string.more_tab_actions), { menu = true })
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(
                        text = { Text(str(R.string.close_all_tabs)) }, enabled = shown.isNotEmpty(),
                        leadingIcon = { Icon(Icons.Rounded.Close, null) }, onClick = { menu = false; confirmCloseAll = true },
                    )
                    DropdownMenuItem(
                        text = { Text(str(R.string.reopen_closed_tab)) }, enabled = vm.tabs.closedCount > 0,
                        leadingIcon = { Icon(Icons.Rounded.Restore, null) }, onClick = { menu = false; vm.restoreClosedTab() },
                    )
                }
            }
        }
    }

    if (confirmCloseAll) {
        ConfirmDialog(
            title = when {
                group != null -> str(R.string.close_folder_tabs, group)
                incognito -> str(R.string.close_all_incognito_tabs)
                else -> str(R.string.close_all_tabs_2)
            },
            message = plural(R.plurals.tabs_will_be_closed, shown.size),
            confirmLabel = str(R.string.close_all),
            onDismiss = { confirmCloseAll = false },
            onConfirm = { confirmCloseAll = false; haptics.confirm(); vm.closeAllTabs(incognito, group) },
        )
    }

    folderFor?.let { tab ->
        // 0 = no folder, 1..n = existing folders, n + 1 = new folder.
        ChoiceDialog(
            title = str(R.string.move_to_folder),
            options = (0..groups.size + 1).toList(),
            selected = groups.indexOf(tab.group) + 1,
            label = { i -> if (i == 0) str(R.string.no_folder) else groups.getOrNull(i - 1) ?: str(R.string.new_folder) },
            onDismiss = { folderFor = null },
            onSelect = { i ->
                if (i > groups.size) newFolderFor = listOf(tab)
                else { tab.group = groups.getOrNull(i - 1); vm.tabs.requestPersist() }
            },
        )
    }
    newFolderFor?.let { tabs ->
        TextInputDialog(
            title = str(R.string.new_folder), initial = "", label = str(R.string.folder_name),
            onDismiss = { newFolderFor = null },
            onConfirm = { name -> tabs.forEach { it.group = name }; vm.tabs.requestPersist(); newFolderFor = null },
        )
    }
}

@Composable
private fun TabCard(vm: BrowserViewModel, tab: BrowserTab, selected: Boolean, compact: Boolean, thumbHeight: androidx.compose.ui.unit.Dp, dragging: Boolean, dropTarget: Boolean, onFolder: () -> Unit, modifier: Modifier = Modifier) {
    val haptics = rememberHaptics()
    val thumb by produceState(vm.thumbnails.peek(tab.id), tab.id, tab.thumbVersion) { value = vm.thumbnails.load(tab.id) }
    val scheme = MaterialTheme.colorScheme
    val border by animateFloatAsState(if (selected || dropTarget) 3f else 0f, spatialSpring(), label = "selected")
    val lift by animateFloatAsState(if (dragging) 1.05f else if (dropTarget) 0.92f else 1f, spatialSpring(), label = "lift")
    val title = tab.displayTitle(if (tab.isHome) str(R.string.new_tab) else str(R.string.tab))

    val preview: @Composable (Modifier) -> Unit = { size ->
        Box(
            size.clip(RoundedCornerShape(22.dp)).background(scheme.surfaceContainerLowest),
            contentAlignment = Alignment.Center,
        ) {
            val bmp = thumb
            when {
                bmp != null -> Image(bmp.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, alignment = Alignment.TopCenter)
                tab.isHome -> Icon(Icons.Rounded.Home, null, Modifier.size(40.dp), tint = scheme.outline)
                else -> SiteIcon(tab.host, size = 56.dp, live = tab.favicon)
            }
        }
    }

    SwipeToDismissBox(
        rememberSwipeToDismissBoxState(), backgroundContent = {}, modifier.graphicsLayer { scaleX = lift; scaleY = lift },
        gesturesEnabled = !dragging,
        onDismiss = { haptics.confirm(); vm.closeTab(tab) },
    ) {
        Surface(
            modifier = Modifier.semantics { contentDescription = str(R.string.tab_card_description, title, tab.host) },
            shape = RoundedCornerShape(28.dp),
            color = if (tab.incognito) scheme.tertiaryContainer.copy(alpha = 0.5f) else scheme.surfaceContainerHigh,
            border = if (border > 0.05f) androidx.compose.foundation.BorderStroke(border.dp, scheme.primary) else null,
            onClick = { vm.selectTab(tab) },
        ) {
            if (compact) Row(Modifier.fillMaxWidth().padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
                preview(Modifier.size(width = 76.dp, height = 64.dp))
                Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                    Text(title, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(if (tab.isHome) str(R.string.start_page) else tab.url, style = MaterialTheme.typography.bodySmall,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                if (tab.second) Icon(Icons.Rounded.SwitchAccount, str(R.string.second_account_tab), Modifier.size(18.dp), tint = scheme.tertiary)
                EddyIconButton(if (tab.group == null) Icons.Rounded.FolderOpen else Icons.Rounded.Folder,
                    str(R.string.move_tab_to_folder, title), onFolder)
                EddyIconButton(Icons.Rounded.Close, str(R.string.close, title), { haptics.confirm(); vm.closeTab(tab) })
            } else Column(Modifier.padding(6.dp)) {
                Row(Modifier.padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (tab.isHome) Icon(Icons.Rounded.Home, null, Modifier.size(20.dp), tint = scheme.primary)
                    else SiteIcon(tab.host, size = 20.dp, live = tab.favicon)
                    Text(title, Modifier.weight(1f).padding(horizontal = 8.dp), style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (tab.second) Icon(Icons.Rounded.SwitchAccount, str(R.string.second_account_tab), Modifier.size(18.dp), tint = scheme.tertiary)
                    EddyIconButton(Icons.Rounded.Close, str(R.string.close, title), { haptics.confirm(); vm.closeTab(tab) }, Modifier.size(40.dp))
                }
                preview(Modifier.fillMaxWidth().height(thumbHeight))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (tab.isHome) str(R.string.start_page) else tab.host,
                        Modifier.weight(1f).padding(horizontal = 10.dp),
                        style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    EddyIconButton(
                        if (tab.group != null) Icons.Rounded.Folder else Icons.Rounded.FolderOpen,
                        str(R.string.move_tab_to_folder, title), onFolder, Modifier.size(40.dp),
                        tint = if (tab.group != null) scheme.primary else scheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

internal enum class DropZone { NONE, MERGE, SWAP }

/**
 * Where a dragged card's finger sits on [target]: the middle half merges into a folder, the band on the far side
 * from the dragged card's own slot [from] swaps, and the near band does nothing, so the finger can reach the middle.
 */
internal fun dropZone(finger: Offset, target: Rect, from: Rect): DropZone {
    val inner = Rect(target.left + target.width / 4, target.top + target.height / 4, target.right - target.width / 4, target.bottom - target.height / 4)
    if (inner.contains(finger)) return DropZone.MERGE
    val toTarget = target.center - from.center
    val past = finger - target.center
    return if (past.x * toTarget.x + past.y * toTarget.y > 0) DropZone.SWAP else DropZone.NONE
}
