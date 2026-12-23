package btm.m.auraplayer.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import btm.m.auraplayer.tags.*
import btm.m.auraplayer.ui.player.sheetForeground
import coil3.compose.AsyncImage
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.glass.GlassBottomSheetDefaults
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.ChevronBackward
import top.yukonga.miuix.kmp.icon.symbol.ChevronForward
import top.yukonga.miuix.kmp.icon.symbol.Close1
import top.yukonga.miuix.kmp.icon.symbol.Music1
import top.yukonga.miuix.kmp.icon.symbol.Search
import top.yukonga.miuix.kmp.overlay.OverlayBottomSheet
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.util.Locale

@Composable
internal fun TagOnlineSearchSheet(
    show: Boolean,
    initialTitle: String,
    initialArtist: String,
    initialAlbum: String,
    currentDraft: AudioTagDocument?,
    onDismiss: () -> Unit,
    onPreviewCoverUrl: (String, String) -> Unit,
    onApply: (fields: Map<AudioTagField, String>, cover: TagCover?) -> Unit,
) {
    val backdrop = LocalToolbarBackdrop.current
    val foreground = sheetForeground()
    val scheme = MiuixTheme.colorScheme
    val dark = scheme.surface.luminance() < 0.5f
    val expressive = if (LocalAppUiStyle.current == AppUiStyle.MATERIAL) {
        LocalAuraExpressiveScheme.current?.toPlayerExpressiveColors()
    } else null
    val keyboard = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()

    val defaultQuery = remember(initialTitle, initialArtist, initialAlbum) {
        listOf(initialTitle.trim(), initialArtist.trim()).filter { it.isNotEmpty() }.joinToString(" ")
            .ifBlank { initialAlbum.trim() }
    }

    var queryText by remember { mutableStateOf("") }
    var submittedQuery by remember { mutableStateOf("") }
    var selectedSource by remember { mutableStateOf(OnlineMetadataSource.NETEASE) }
    var resultsCache by remember { mutableStateOf<Map<Pair<OnlineMetadataSource, String>, List<OnlineTagCandidate>>>(emptyMap()) }
    var errorCache by remember { mutableStateOf<Map<Pair<OnlineMetadataSource, String>, String>>(emptyMap()) }
    var searchingKey by remember { mutableStateOf<Pair<OnlineMetadataSource, String>?>(null) }

    var selectedCandidate by remember { mutableStateOf<OnlineTagCandidate?>(null) }
    var enriching by remember { mutableStateOf(false) }
    var includeCover by remember { mutableStateOf(true) }
    var selectedFields by remember { mutableStateOf<Set<AudioTagField>>(emptySet()) }
    var applying by remember { mutableStateOf(false) }
    var applyError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(show) {
        if (show) {
            selectedCandidate = null
            applyError = null
            if (queryText.isBlank() && defaultQuery.isNotBlank()) {
                queryText = defaultQuery
                submittedQuery = defaultQuery
            } else if (submittedQuery.isBlank() && queryText.isNotBlank()) {
                submittedQuery = queryText.trim()
            }
        }
    }

    fun triggerSearch(source: OnlineMetadataSource, query: String, force: Boolean = false) {
        val clean = query.trim()
        if (clean.isEmpty()) return
        val key = source to clean
        if (!force && resultsCache.containsKey(key)) return
        searchingKey = key
        errorCache = errorCache - key
        scope.launch {
            try {
                val items = OnlineTagMetadataClient.search(source, clean)
                resultsCache = resultsCache + (key to items)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                errorCache = errorCache + (key to tr("tag_online_search_failed", "搜索失败，请检查网络或切换其他数据源"))
            } finally {
                if (searchingKey == key) searchingKey = null
            }
        }
    }

    LaunchedEffect(show, selectedSource, submittedQuery) {
        if (show && submittedQuery.isNotBlank()) {
            triggerSearch(selectedSource, submittedQuery)
        }
    }

    LaunchedEffect(selectedCandidate?.source, selectedCandidate?.id) {
        val cand = selectedCandidate ?: return@LaunchedEffect
        applyError = null
        includeCover = cand.bestCoverUrl.isNotBlank()
        selectedFields = cand.availableFields().toSet()
        if (!cand.detailsLoaded) {
            enriching = true
            try {
                val enriched = OnlineTagMetadataClient.enrichDetails(cand)
                if (selectedCandidate?.id == cand.id && selectedCandidate?.source == cand.source) {
                    val newlyAvailable = enriched.availableFields().toSet() - cand.availableFields().toSet()
                    selectedCandidate = enriched
                    if (enriched.bestCoverUrl.isNotBlank() && cand.bestCoverUrl.isBlank()) {
                        includeCover = true
                    }
                    if (newlyAvailable.isNotEmpty()) {
                        selectedFields = selectedFields + newlyAvailable
                    }
                }
            } finally {
                enriching = false
            }
        }
    }

    val sheetModifier = if (expressive != null) {
        val sheetShape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
        Modifier.clip(sheetShape).background(expressive.surfaceContainerLow, sheetShape)
    } else {
        Modifier.onlineSearchSheetMaterial(backdrop, dark)
    }

    val cardBg = when {
        expressive != null -> expressive.surfaceContainer
        LocalAppUiStyle.current == AppUiStyle.ONE -> Color(rememberActiveOneUiPalette().card)
        else -> if (dark) Color(0xFF28282C).copy(alpha = .78f) else Color.White.copy(alpha = .84f)
    }
    val secondaryInk = expressive?.secondaryInk ?: foreground.copy(alpha = .68f)
    val accent = expressive?.primary ?: scheme.primary
    val highlightBrush = remember(dark) {
        Brush.verticalGradient(
            listOf(
                Color.White.copy(alpha = if (dark) 0.24f else 0.78f),
                Color.White.copy(alpha = if (dark) 0.06f else 0.20f),
            ),
        )
    }

    OverlayBottomSheet(
        show = show,
        onDismissRequest = { if (!applying) onDismiss() },
        modifier = sheetModifier,
        backgroundColor = Color.Transparent,
        insideMargin = DpSize(0.dp, 0.dp),
        dragHandleColor = expressive?.dragHandleColor ?: foreground.copy(alpha = .45f),
        allowDismiss = !applying,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.86f)
                .navigationBarsPadding(),
        ) {
            AnimatedContent(
                targetState = selectedCandidate != null,
                transitionSpec = {
                    if (targetState) {
                        (slideInHorizontally { it / 4 } + fadeIn()) togetherWith (slideOutHorizontally { -it / 4 } + fadeOut())
                    } else {
                        (slideInHorizontally { -it / 4 } + fadeIn()) togetherWith (slideOutHorizontally { it / 4 } + fadeOut())
                    }
                },
                label = "tagOnlineSearchStep",
                modifier = Modifier.fillMaxSize(),
            ) { inDetail ->
                if (!inDetail) {
                    // ============================================================== STEP 1: Search & Results
                    Column(Modifier.fillMaxSize()) {
                        // Sheet title bar
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 20.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = tr("tag_fetch_online", "从互联网获取歌曲信息"),
                                color = expressive?.onSurface ?: foreground,
                                fontSize = 18.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        // Search input row (capsule input + circular search button with blur & specular highlight)
                        val searchBoxBg = if (dark) Color(0xFF2C2C31).copy(alpha = .86f) else Color.White.copy(alpha = .90f)
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Box(
                                Modifier
                                    .weight(1f)
                                    .glassControlSurface(backdrop, CircleShape, searchBoxBg, highlightBrush),
                            ) {
                                TextField(
                                    value = queryText,
                                    onValueChange = { queryText = it },
                                    singleLine = true,
                                    cornerRadius = 28.dp,
                                    colors = TextFieldDefaults.textFieldColors(backgroundColor = Color.Transparent),
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                    keyboardActions = KeyboardActions(
                                        onSearch = {
                                            keyboard?.hide()
                                            submittedQuery = queryText.trim()
                                            triggerSearch(selectedSource, submittedQuery, force = true)
                                        },
                                    ),
                                    trailingIcon = if (queryText.isNotEmpty()) {
                                        {
                                            IconButton(onClick = { queryText = "" }, modifier = Modifier.size(34.dp)) {
                                                Image(
                                                    imageVector = MiuixIcons.Symbol.Close1.toImageVector(),
                                                    contentDescription = tr("clear", "清除"),
                                                    modifier = Modifier.size(16.dp),
                                                    colorFilter = ColorFilter.tint(secondaryInk),
                                                )
                                            }
                                        }
                                    } else null,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                            val searchBtnHighlight = remember(dark) {
                                Brush.verticalGradient(
                                    listOf(
                                        Color.White.copy(alpha = if (dark) 0.36f else 0.55f),
                                        Color.White.copy(alpha = 0.08f),
                                    ),
                                )
                            }
                            Box(
                                Modifier
                                    .size(48.dp)
                                    .glassControlSurface(backdrop, CircleShape, accent.copy(alpha = .92f), searchBtnHighlight)
                                    .clickable(enabled = queryText.isNotBlank()) {
                                        keyboard?.hide()
                                        submittedQuery = queryText.trim()
                                        triggerSearch(selectedSource, submittedQuery, force = true)
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Image(
                                    imageVector = MiuixIcons.Symbol.Search.toImageVector(),
                                    contentDescription = tr("search", "搜索"),
                                    modifier = Modifier.size(20.dp),
                                    colorFilter = ColorFilter.tint(scheme.onPrimary),
                                )
                            }
                        }

                        // Quick query preset chips (only when useful)
                        val quickQueries = remember(initialTitle, initialArtist, initialAlbum) {
                            buildList {
                                val titleArtist = listOf(initialTitle.trim(), initialArtist.trim())
                                    .filter { it.isNotEmpty() }.joinToString(" ")
                                if (initialTitle.isNotBlank() && initialArtist.isNotBlank()) {
                                    add(tr("tag_query_title_artist", "歌名 + 歌手") to titleArtist)
                                }
                                if (initialTitle.isNotBlank()) {
                                    add(tr("tag_query_title_only", "仅歌名") to initialTitle.trim())
                                }
                                if (initialAlbum.isNotBlank() && initialAlbum.trim() != initialTitle.trim()) {
                                    add(tr("tag_query_album_only", "仅专辑") to initialAlbum.trim())
                                }
                            }
                        }
                        if (quickQueries.size > 1) {
                            LazyRow(
                                Modifier.fillMaxWidth().padding(top = 8.dp),
                                contentPadding = PaddingValues(horizontal = 16.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                items(quickQueries) { (label, value) ->
                                    val active = submittedQuery == value
                                    val pillBg = if (active) {
                                        lerp(cardBg, accent, if (dark) 0.30f else 0.18f).copy(alpha = 0.92f)
                                    } else {
                                        cardBg.copy(alpha = 0.88f)
                                    }
                                    Box(
                                        Modifier
                                            .clip(CircleShape)
                                            .background(pillBg)
                                            .border(1.dp, highlightBrush, CircleShape)
                                            .clickable {
                                                keyboard?.hide()
                                                queryText = value
                                                submittedQuery = value
                                                triggerSearch(selectedSource, value)
                                            }
                                            .padding(horizontal = 12.dp, vertical = 6.dp),
                                    ) {
                                        Text(
                                            text = label,
                                            color = if (active) accent else foreground.copy(alpha = .82f),
                                            fontSize = 12.sp,
                                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                        )
                                    }
                                }
                            }
                        }

                        // Data Source TabRow with official app icons
                        OnlineSourceTabRow(
                            selected = selectedSource,
                            onSelect = { source ->
                                selectedSource = source
                            },
                            dark = dark,
                            accent = accent,
                            foreground = foreground,
                            highlightBrush = highlightBrush,
                            modifier = Modifier.padding(top = 10.dp, bottom = 8.dp),
                        )

                        // Results body
                        val currentKey = selectedSource to submittedQuery
                        val isSearching = searchingKey == currentKey
                        val currentError = errorCache[currentKey]
                        val results = resultsCache[currentKey]

                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            when {
                                submittedQuery.isBlank() -> {
                                    EmptyStateMessage(
                                        title = tr("tag_online_enter_query", "输入关键词以开始搜索"),
                                        foreground = foreground,
                                        secondary = secondaryInk,
                                    )
                                }
                                isSearching && results == null -> {
                                    EmptyStateMessage(
                                        title = tr("tag_online_searching", "正在从 %s 搜索…")
                                            .replace("%s", tr(selectedSource.labelKey, selectedSource.fallbackLabel)),
                                        foreground = foreground,
                                        secondary = secondaryInk,
                                    )
                                }
                                currentError != null && results.isNullOrEmpty() -> {
                                    Column(
                                        Modifier.fillMaxSize().padding(horizontal = 24.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.Center,
                                    ) {
                                        Text(currentError, color = secondaryInk, fontSize = 14.sp, textAlign = TextAlign.Center)
                                        Spacer(Modifier.height(12.dp))
                                        GlassDialogButton(
                                            onClick = { triggerSearch(selectedSource, submittedQuery, force = true) },
                                            modifier = Modifier.widthIn(min = 120.dp),
                                        ) {
                                            Text(tr("retry", "重试"))
                                        }
                                    }
                                }
                                results != null && results.isEmpty() -> {
                                    EmptyStateMessage(
                                        title = tr("tag_online_no_results", "未找到匹配结果，可尝试简化关键词或切换其他数据源"),
                                        foreground = foreground,
                                        secondary = secondaryInk,
                                    )
                                }
                                else -> {
                                    WheelLazyColumn(
                                        Modifier.fillMaxSize(),
                                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        items(results.orEmpty(), key = { "${it.source.id}:${it.id}" }) { candidate ->
                                            OnlineCandidateRow(
                                                candidate = candidate,
                                                cardBg = cardBg,
                                                foreground = expressive?.onSurface ?: foreground,
                                                secondary = secondaryInk,
                                                onClick = { selectedCandidate = candidate },
                                            )
                                        }
                                        item { Spacer(Modifier.height(12.dp)) }
                                    }
                                }
                            }
                        }
                    }
                } else {
                    // ============================================================== STEP 2: Preview & Selective Apply
                    val cand = selectedCandidate!!
                    val fields = remember(cand) { cand.availableFields() }
                    val hasCover = cand.bestCoverUrl.isNotBlank()
                    val selectedCount = selectedFields.count { it in fields } + (if (hasCover && includeCover) 1 else 0)

                    Column(Modifier.fillMaxSize()) {
                        // Detail top bar
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .padding(start = 8.dp, end = 16.dp, top = 4.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            IconButton(
                                onClick = { if (!applying) selectedCandidate = null },
                                modifier = Modifier.size(40.dp),
                            ) {
                                Image(
                                    imageVector = MiuixIcons.Symbol.ChevronBackward.toImageVector(),
                                    contentDescription = tr("back", "返回"),
                                    modifier = Modifier.size(20.dp),
                                    colorFilter = ColorFilter.tint(foreground),
                                )
                            }
                            Image(
                                painter = painterResource(cand.source.iconRes),
                                contentDescription = null,
                                modifier = Modifier.size(20.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = tr("tag_online_preview_title", "预览与挑选"),
                                    color = expressive?.onSurface ?: foreground,
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = tr(cand.source.labelKey, cand.source.fallbackLabel) +
                                        if (enriching) " · ${tr("loading", "加载中…")}" else "",
                                    color = secondaryInk,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }

                        WheelLazyColumn(
                            Modifier.weight(1f).fillMaxWidth(),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            // Cover preview & toggle card
                            item("cover_card") {
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(20.dp))
                                        .background(cardBg)
                                        .padding(14.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Box(
                                        Modifier
                                            .size(88.dp)
                                            .clip(RoundedCornerShape(14.dp))
                                            .background(scheme.surfaceContainer)
                                            .clickable(enabled = hasCover) {
                                                onPreviewCoverUrl(
                                                    cand.bestCoverUrl,
                                                    "${cand.title} · ${tr(cand.source.labelKey, cand.source.fallbackLabel)}",
                                                )
                                            },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        if (hasCover) {
                                            AsyncImage(
                                                model = cand.bestCoverUrl,
                                                contentDescription = null,
                                                modifier = Modifier.fillMaxSize(),
                                                contentScale = ContentScale.Crop,
                                            )
                                        } else {
                                            Image(
                                                imageVector = MiuixIcons.Symbol.Music1.toImageVector(),
                                                contentDescription = null,
                                                modifier = Modifier.size(30.dp),
                                                colorFilter = ColorFilter.tint(secondaryInk),
                                            )
                                        }
                                    }
                                    Column(Modifier.weight(1f).padding(start = 14.dp, end = 8.dp)) {
                                        Text(
                                            text = cand.title,
                                            color = expressive?.onSurface ?: foreground,
                                            fontSize = 15.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        val sub = listOf(cand.artist, cand.album).filter { it.isNotBlank() }.joinToString(" · ")
                                        if (sub.isNotEmpty()) {
                                            Text(
                                                text = sub,
                                                color = secondaryInk,
                                                fontSize = 12.5.sp,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.padding(top = 2.dp),
                                            )
                                        }
                                        if (hasCover) {
                                            Text(
                                                text = tr("tag_online_tap_cover_zoom", "点击封面查看大图"),
                                                color = accent,
                                                fontSize = 11.5.sp,
                                                modifier = Modifier.padding(top = 6.dp),
                                            )
                                        }
                                    }
                                    if (hasCover) {
                                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                            AuraCheckbox(
                                                checked = includeCover,
                                                enabled = !applying,
                                                onCheckedChange = { includeCover = !includeCover },
                                            )
                                            Text(
                                                text = tr("tag_cover_short", "封面"),
                                                color = secondaryInk,
                                                fontSize = 11.sp,
                                            )
                                        }
                                    }
                                }
                            }

                            // Quick selection mode pills
                            item("quick_select") {
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    item {
                                        QuickSelectPill(
                                            label = tr("select_all", "全选"),
                                            selected = selectedFields.containsAll(fields) && (!hasCover || includeCover),
                                            accent = accent,
                                            cardBg = cardBg,
                                            secondaryInk = secondaryInk,
                                        ) {
                                            selectedFields = fields.toSet()
                                            includeCover = hasCover
                                        }
                                    }
                                    item {
                                        val emptyFields = fields.filter { currentDraft?.get(it).isNullOrBlank() }.toSet()
                                        val coverIsEmpty = currentDraft?.cover == null && hasCover
                                        QuickSelectPill(
                                            label = tr("tag_online_fill_empty", "仅填充空白"),
                                            selected = selectedFields == emptyFields && includeCover == coverIsEmpty,
                                            accent = accent,
                                            cardBg = cardBg,
                                            secondaryInk = secondaryInk,
                                        ) {
                                            selectedFields = emptyFields
                                            includeCover = coverIsEmpty
                                        }
                                    }
                                    if (hasCover) {
                                        item {
                                            QuickSelectPill(
                                                label = tr("tag_online_cover_only", "仅封面"),
                                                selected = selectedFields.isEmpty() && includeCover,
                                                accent = accent,
                                                cardBg = cardBg,
                                                secondaryInk = secondaryInk,
                                            ) {
                                                selectedFields = emptySet()
                                                includeCover = true
                                            }
                                        }
                                    }
                                }
                            }

                            // Field selection rows
                            items(fields, key = { it.name }) { field ->
                                val newValue = cand.fieldValue(field)
                                val currentValue = currentDraft?.get(field).orEmpty()
                                val checked = field in selectedFields
                                val displayNew = if (field.multiline) {
                                    newValue.replace('\n', ' ').replace('\r', ' ').take(100) +
                                        if (newValue.length > 100) "…" else ""
                                } else newValue

                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(16.dp))
                                        .background(cardBg)
                                        .clickable(enabled = !applying, role = Role.Checkbox) {
                                            selectedFields = if (checked) selectedFields - field else selectedFields + field
                                        }
                                        .padding(horizontal = 14.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    AuraCheckbox(
                                        checked = checked,
                                        enabled = !applying,
                                        onCheckedChange = {
                                            selectedFields = if (checked) selectedFields - field else selectedFields + field
                                        },
                                    )
                                    Column(Modifier.weight(1f).padding(start = 12.dp)) {
                                        Text(
                                            text = tagFieldTitle(field),
                                            color = secondaryInk,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Medium,
                                        )
                                        Text(
                                            text = displayNew,
                                            color = expressive?.onSurface ?: foreground,
                                            fontSize = 14.5.sp,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = if (field.multiline) 2 else 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (currentValue.isNotBlank() && currentValue != newValue) {
                                            val displayCurrent = if (field.multiline) {
                                                currentValue.replace('\n', ' ').replace('\r', ' ').take(60) +
                                                    if (currentValue.length > 60) "…" else ""
                                            } else currentValue
                                            Text(
                                                text = tr("tag_online_current_value", "当前: %s").replace("%s", displayCurrent),
                                                color = secondaryInk.copy(alpha = .75f),
                                                fontSize = 12.sp,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.padding(top = 2.dp),
                                            )
                                        }
                                    }
                                }
                            }

                            if (applyError != null) {
                                item("apply_error") {
                                    Text(
                                        text = applyError!!,
                                        color = scheme.error,
                                        fontSize = 13.sp,
                                        modifier = Modifier.padding(horizontal = 4.dp),
                                    )
                                }
                            }
                            item { Spacer(Modifier.height(8.dp)) }
                        }

                        // Bottom Apply Bar (capsule buttons with higher opacity + specular highlight)
                        val backBtnBg = if (dark) Color(0xFF323238).copy(alpha = .90f) else Color.White.copy(alpha = .92f)
                        val applyBtnBg = accent.copy(alpha = if (!applying && selectedCount > 0) .94f else .42f)
                        val actionShape = CircleShape
                        val applyHighlight = remember(dark) {
                            Brush.verticalGradient(
                                listOf(
                                    Color.White.copy(alpha = if (dark) 0.34f else 0.52f),
                                    Color.White.copy(alpha = 0.08f),
                                ),
                            )
                        }
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Box(
                                Modifier
                                    .weight(0.9f)
                                    .height(48.dp)
                                    .clip(actionShape)
                                    .background(backBtnBg)
                                    .border(1.dp, highlightBrush, actionShape)
                                    .clickable(enabled = !applying) { selectedCandidate = null },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = tr("back", "返回"),
                                    color = foreground,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                            Box(
                                Modifier
                                    .weight(1.4f)
                                    .height(48.dp)
                                    .clip(actionShape)
                                    .background(applyBtnBg)
                                    .border(1.dp, applyHighlight, actionShape)
                                    .clickable(enabled = !applying && selectedCount > 0) {
                                        if (applying || selectedCount == 0) return@clickable
                                        applying = true
                                        applyError = null
                                        scope.launch {
                                            try {
                                                val cover = if (hasCover && includeCover) {
                                                    OnlineTagMetadataClient.downloadCover(cand.bestCoverUrl, cand.coverUrl)
                                                } else null
                                                val map = selectedFields
                                                    .filter { it in fields }
                                                    .associateWith { cand.fieldValue(it) }
                                                onApply(map, cover)
                                                onDismiss()
                                            } catch (e: CancellationException) {
                                                throw e
                                            } catch (_: Exception) {
                                                applyError = tr("tag_online_cover_download_failed", "封面下载失败，可取消勾选封面或重试")
                                            } finally {
                                                applying = false
                                            }
                                        }
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = if (applying) {
                                        tr("tag_online_applying", "正在获取封面…")
                                    } else {
                                        tr("tag_online_apply_count", "应用所选 (%d)").replace("%d", selectedCount.toString())
                                    },
                                    color = scheme.onPrimary,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OnlineSourceTabRow(
    selected: OnlineMetadataSource,
    onSelect: (OnlineMetadataSource) -> Unit,
    dark: Boolean,
    accent: Color,
    foreground: Color,
    highlightBrush: Brush,
    modifier: Modifier = Modifier,
) {
    val scheme = MiuixTheme.colorScheme
    val selectedBg = lerp(scheme.primaryContainer, accent, if (dark) 0.34f else 0.18f).copy(alpha = 0.94f)
    val unselectedBg = if (dark) Color(0xFF2D2D33).copy(alpha = .86f) else Color.White.copy(alpha = .90f)
    val selectedTextColor = if (dark) scheme.onPrimaryContainer else accent
    val selectedBorder = Brush.verticalGradient(
        listOf(
            Color.White.copy(alpha = if (dark) 0.36f else 0.85f),
            accent.copy(alpha = 0.45f),
        ),
    )

    LazyRow(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(OnlineMetadataSource.entries, key = { it.id }) { source ->
            val isSelected = source == selected
            Row(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(if (isSelected) selectedBg else unselectedBg)
                    .border(1.dp, if (isSelected) selectedBorder else highlightBrush, CircleShape)
                    .clickable(role = Role.Tab) { onSelect(source) }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Image(
                    painter = painterResource(source.iconRes),
                    contentDescription = null,
                    modifier = Modifier.size(20.dp).clip(RoundedCornerShape(5.dp)),
                    contentScale = ContentScale.Crop,
                )
                Text(
                    text = tr(source.labelKey, source.fallbackLabel),
                    color = if (isSelected) selectedTextColor else foreground.copy(alpha = .86f),
                    fontSize = 13.sp,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun Modifier.onlineSearchSheetMaterial(backdrop: Backdrop?, dark: Boolean): Modifier {
    val shape = RoundedCornerShape(topStart = 40.dp, topEnd = 40.dp)
    Modifier.aliveAwareGlassSurface(backdrop, shape, if (dark) Color(0xFF1D1D20) else Color(0xFFF6F6F8))?.let { return it }
    if (usesHyperGlass()) {
        val base = GlassBottomSheetDefaults.material()
        val denseMaterial = remember(base) {
            base.copy(
                blurRadius = base.blurRadius * 2.4f,
                first = base.first.copy(color = base.first.color.copy(alpha = (base.first.color.alpha * 2.2f).coerceAtMost(0.95f))),
                second = base.second?.let { it.copy(color = it.color.copy(alpha = (it.color.alpha * 1.9f).coerceAtMost(0.90f))) },
                third = base.third?.let { it.copy(color = it.color.copy(alpha = (it.color.alpha * 1.8f).coerceAtMost(0.85f))) },
            )
        }
        val scrim = if (dark) Color(0xFF1A1A1E).copy(alpha = 0.56f) else Color(0xFFF6F6F8).copy(alpha = 0.64f)
        return hyperGlassSurface(
            backdrop = backdrop,
            shape = shape,
            material = denseMaterial,
            stroke = GlassBottomSheetDefaults.stroke(),
            shadow = null,
            fill = GlassBottomSheetDefaults.containerColor(),
        ).background(scrim, shape)
    }
    if (usesSoftGlass()) {
        val fill = if (dark) Color(0xFF1D1D20) else Color(0xFFF6F6F8)
        return softGlassSurface(backdrop, shape, fill = fill, thick = true, dark = dark)
    }
    if (LocalAppUiStyle.current == AppUiStyle.ONE) {
        val palette = rememberActiveOneUiPalette()
        val oneShape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp)
        return clip(oneShape).background(Color(palette.card), oneShape)
    }
    val solidSurface = if (dark) Color(0xFF1D1D20) else Color(0xFFF6F6F8)
    val tint = solidSurface.copy(alpha = if (dark) .88f else .90f)
    val overlay = if (usesMochiGlass()) tint.copy(alpha = .30f) else tint
    return if (backdrop == null || !LocalAdvancedMaterialEnabled.current) {
        clip(shape).background(if (!LocalAdvancedMaterialEnabled.current) solidSurface else tint, shape)
    } else drawLiquidGlassBackdrop(
        backdrop = backdrop,
        shape = { shape },
        effects = { vibrancy(); blur(18.dp.toPx()); lens(14.dp.toPx(), 22.dp.toPx(), chromaticAberration = true) },
        highlight = { Highlight.Default.copy(alpha = .72f) },
        onDrawSurface = { drawRect(overlay) },
        thick = true,
    )
}

@Composable
private fun Modifier.glassControlSurface(
    backdrop: Backdrop?,
    shape: Shape,
    fill: Color,
    highlightBrush: Brush,
): Modifier {
    val blurred = if (backdrop != null && LocalAdvancedMaterialEnabled.current) {
        Modifier.aliveAwareGlassSurface(backdrop, shape, fill)?.let { return it.border(1.dp, highlightBrush, shape) }
        if (usesHyperGlass()) {
            hyperGlassSurface(backdrop, shape, stroke = null, shadow = null, fill = fill)
                .clip(shape)
                .background(fill, shape)
        } else {
            drawLiquidGlassBackdrop(
                backdrop = backdrop,
                shape = { shape },
                effects = { vibrancy(); blur(14.dp.toPx()) },
                highlight = { Highlight.Default.copy(alpha = .65f) },
                onDrawSurface = { drawRect(fill) },
            )
        }
    } else {
        clip(shape).background(fill, shape)
    }
    return blurred.border(1.dp, highlightBrush, shape)
}

@Composable
private fun OnlineCandidateRow(
    candidate: OnlineTagCandidate,
    cardBg: Color,
    foreground: Color,
    secondary: Color,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(cardBg)
            .clickable(onClick = onClick)
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(54.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(MiuixTheme.colorScheme.surfaceContainer),
            contentAlignment = Alignment.Center,
        ) {
            val thumb = candidate.coverUrl.ifBlank { candidate.highResCoverUrl }
            if (thumb.isNotBlank()) {
                AsyncImage(
                    model = thumb,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            } else {
                Image(
                    imageVector = MiuixIcons.Symbol.Music1.toImageVector(),
                    contentDescription = null,
                    modifier = Modifier.size(22.dp),
                    colorFilter = ColorFilter.tint(secondary),
                )
            }
        }
        Column(Modifier.weight(1f).padding(start = 12.dp, end = 6.dp)) {
            Text(
                text = candidate.title,
                color = foreground,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val subtitle = listOf(candidate.artist, candidate.album).filter { it.isNotBlank() }.joinToString(" · ")
            if (subtitle.isNotEmpty()) {
                Text(
                    text = subtitle,
                    color = secondary,
                    fontSize = 12.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            val meta = buildList {
                if (candidate.durationMs > 0L) add(formatDurationMs(candidate.durationMs))
                if (candidate.year.isNotBlank()) add(candidate.year)
                if (candidate.trackNumber.isNotBlank()) add("#${candidate.trackNumber}")
            }.joinToString(" · ")
            if (meta.isNotEmpty()) {
                Text(
                    text = meta,
                    color = secondary.copy(alpha = .75f),
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
        Image(
            imageVector = MiuixIcons.Symbol.ChevronForward.toImageVector(),
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            colorFilter = ColorFilter.tint(secondary.copy(alpha = .7f)),
        )
    }
}

@Composable
private fun QuickSelectPill(
    label: String,
    selected: Boolean,
    accent: Color,
    cardBg: Color,
    secondaryInk: Color,
    onClick: () -> Unit,
) {
    val dark = MiuixTheme.colorScheme.surface.luminance() < 0.5f
    val pillBg = if (selected) {
        lerp(cardBg, accent, if (dark) 0.30f else 0.18f).copy(alpha = 0.94f)
    } else {
        cardBg.copy(alpha = 0.90f)
    }
    val borderBrush = Brush.verticalGradient(
        listOf(
            Color.White.copy(alpha = if (dark) 0.28f else 0.80f),
            if (selected) accent.copy(alpha = 0.45f) else Color.White.copy(alpha = if (dark) 0.06f else 0.18f),
        ),
    )
    Box(
        Modifier
            .clip(CircleShape)
            .background(pillBg)
            .border(1.dp, borderBrush, CircleShape)
            .clickable(onClick = onClick)
            .padding(horizontal = 13.dp, vertical = 7.dp),
    ) {
        Text(
            text = label,
            color = if (selected) accent else secondaryInk,
            fontSize = 12.5.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
        )
    }
}

@Composable
private fun EmptyStateMessage(title: String, foreground: Color, secondary: Color) {
    Box(Modifier.fillMaxSize().padding(horizontal = 28.dp), contentAlignment = Alignment.Center) {
        Text(
            text = title,
            color = secondary,
            fontSize = 14.sp,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
internal fun TagFullCoverDialog(
    model: Any?,
    caption: String,
    onDismiss: () -> Unit,
) {
    WindowDialog(
        show = model != null,
        title = tr("tag_cover_sheet_title", "歌曲封面"),
        titleTextAlign = TextAlign.Start,
        summary = caption.takeIf { it.isNotBlank() },
        summaryTextAlign = TextAlign.Start,
        onDismissRequest = onDismiss,
    ) {
        Column(
            Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .clip(RoundedCornerShape(18.dp))
                    .background(MiuixTheme.colorScheme.surfaceContainer),
                contentAlignment = Alignment.Center,
            ) {
                if (model != null) {
                    AsyncImage(
                        model = model,
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Fit,
                    )
                }
            }
            GlassDialogButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
                Text(tr("close", "关闭"))
            }
        }
    }
}

private fun formatDurationMs(durationMs: Long): String {
    val totalSeconds = (durationMs / 1000L).coerceAtLeast(0L)
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L
    return String.format(Locale.ROOT, "%02d:%02d", minutes, seconds)
}
