package com.lexiread.presentation.reader

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FormatListNumbered
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lexiread.data.remote.RetrofitClient
import com.lexiread.presentation.common.ChallengeWebViewDialog
import com.lexiread.domain.model.ReaderSettings
import com.lexiread.domain.model.ReaderThemeOption

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReaderScreen(
    viewModel: ReaderViewModel,
    onBackClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val settings = uiState.readerSettings
    val clipboard = LocalClipboardManager.current

    if (uiState.highlightSaveFailed) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = viewModel::dismissHighlightError,
            title = { Text("Could not save highlight") },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = viewModel::dismissHighlightError) { Text("OK") }
            }
        )
    }

    // Reader colors based on active theme
    val (backgroundColor, textColor) = when (settings.theme) {
        ReaderThemeOption.LIGHT -> Pair(Color(0xFFFFFFFF), Color(0xFF1A1A1A))
        ReaderThemeOption.DARK -> Pair(Color(0xFF121212), Color(0xFFE2E8F0))
        ReaderThemeOption.SEPIA -> Pair(Color(0xFFFBF0D9), Color(0xFF3D2C1E))
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(backgroundColor)
            .testTag("reader_screen")
    ) {
        // Pagination must use the text field's own bounds, not this outer box:
        // the column's padding, header and footer are not part of the page canvas.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    var totalDragX = 0f
                    var lastDragX = 0f
                    var lastMoveTime = 0L
                    var velocityX = 0f
                    detectHorizontalDragGestures(
                        onDragStart = {
                            totalDragX = 0f
                            lastDragX = 0f
                            velocityX = 0f
                            lastMoveTime = System.currentTimeMillis()
                        },
                        onHorizontalDrag = { change, dragAmount ->
                            change.consume()
                            totalDragX += dragAmount
                            val now = System.currentTimeMillis()
                            val elapsed = now - lastMoveTime
                            // Recent speed only: an earlier fast move must not
                            // turn the page after the finger has slowed down.
                            velocityX = if (elapsed in 1..100) {
                                (totalDragX - lastDragX) * 1000f / elapsed
                            } else 0f
                            lastDragX = totalDragX
                            lastMoveTime = now
                        },
                        // A quick flick turns the page even when it fell short of
                        // the distance threshold — the gesture should not feel ignored.
                        onDragEnd = {
                            if (totalDragX < -50f || velocityX <= -500f) {
                                viewModel.nextPage()
                            } else if (totalDragX > 50f || velocityX >= 500f) {
                                viewModel.previousPage()
                            }
                        }
                    )
                }
        ) {
            if (uiState.isLoadingBook || uiState.isPaginating) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = textColor)
                }
            } else if (uiState.challengeUrl != null) {
                val challengeUrl = uiState.challengeUrl!!
                ChallengeWebViewDialog(
                    url = challengeUrl,
                    onPassed = {
                        RetrofitClient.syncWebViewCookies(challengeUrl)
                        viewModel.retryAfterChallenge()
                    },
                    onDismiss = { viewModel.dismissChallenge() }
                )
            } else if (uiState.errorMessage != null) {                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = uiState.errorMessage ?: "Failed to load book.",
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(20.dp)
                    )
                }
            } else {
                // Tap zones must be BEHIND the text content, otherwise they
                // intercept every tap and word selection never opens.
                Row(modifier = Modifier.fillMaxSize()) {
                    Box(
                        modifier = Modifier
                            .weight(0.3f)
                            .fillMaxHeight()
                            .semantics { contentDescription = "Previous page" }
                            .clickable(
                                interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                                indication = null
                            ) { viewModel.previousPage() }
                    )
                    Box(
                        modifier = Modifier
                            .weight(0.4f)
                            .fillMaxHeight()
                            .semantics { contentDescription = "Show or hide controls" }
                            .clickable(
                                interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                                indication = null
                            ) { viewModel.toggleControlsOverlay() }
                    )
                    Box(
                        modifier = Modifier
                            .weight(0.3f)
                            .fillMaxHeight()
                            .semantics { contentDescription = "Next page" }
                            .clickable(
                                interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                                indication = null
                            ) { viewModel.nextPage() }
                    )
                }

                val currentPage = uiState.pagesForCurrentChapter.getOrNull(uiState.currentPageIndex)
                
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = settings.marginDp.dp, vertical = 12.dp)
                ) {
                    // Header Chapter Title
                    Text(
                        text = currentPage?.chapterTitle ?: "Chapter ${uiState.currentChapterIndex + 1}",
                        style = MaterialTheme.typography.labelMedium,
                        color = textColor.copy(alpha = 0.85f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 28.dp, bottom = 8.dp)
                    )

                    // Page Text Canvas — read-only selectable field: long-press or
                    // mouse drag selects an arbitrary range (highlight bar),
                    // a plain tap still resolves the tapped word (bottom sheet).
                    // Highlights render as background spans from chapter-anchored
                    // offsets, so repagination never moves them.
                    val pageText = currentPage?.text ?: "No page content."
                    val pageStart = currentPage?.startOffsetInChapter ?: 0
                    val pageChapterIndex = currentPage?.chapterIndex
                        ?: uiState.currentChapterIndex
                    val pageIndex = uiState.currentPageIndex

                    val pageHighlights = remember(
                        uiState.highlights, pageChapterIndex, pageStart, pageText
                    ) {
                        uiState.highlights.filter {
                            it.chapterIndex == pageChapterIndex &&
                                it.endOffset > pageStart &&
                                it.startOffset < pageStart + pageText.length
                        }
                    }
                    val annotatedPageText = remember(pageText, pageHighlights) {
                        buildAnnotatedString {
                            append(pageText)
                            pageHighlights.forEach { highlight ->
                                val start = (highlight.startOffset - pageStart)
                                    .coerceIn(0, pageText.length)
                                val end = (highlight.endOffset - pageStart)
                                    .coerceIn(0, pageText.length)
                                if (start < end) {
                                    addStyle(
                                        style = SpanStyle(
                                            background = HighlightColors
                                                .color(highlight.colorKey)
                                                .copy(alpha = 0.45f)
                                        ),
                                        start = start,
                                        end = end
                                    )
                                }
                            }
                        }
                    }
                    var pageSelection by remember(pageText) {
                        mutableStateOf(TextRange.Zero)
                    }

                    // A new page must never inherit the previous selection bar.
                    //
                    // `dismissHighlightBar()` does not suspend, so `LaunchedEffect`
                    // here allocated a coroutine, dispatched it, and tore it down
                    // again on every single page turn — the one thing a reader does
                    // most. This Compose version (BOM 2024.09) has no keyed
                    // `SideEffect`, so the key comparison lives in a remembered
                    // holder and the call runs in the apply phase instead.
                    val lastDismissedPage = remember { IntArray(2) { -1 } }
                    SideEffect {
                        if (lastDismissedPage[0] != pageChapterIndex ||
                            lastDismissedPage[1] != pageIndex
                        ) {
                            lastDismissedPage[0] = pageChapterIndex
                            lastDismissedPage[1] = pageIndex
                            viewModel.dismissHighlightBar()
                        }
                    }

                    val textStyle = MaterialTheme.typography.bodyLarge.copy(
                        fontSize = settings.fontSizeSp.sp,
                        lineHeight = (settings.fontSizeSp * settings.lineHeightMultiplier).sp,
                        fontFamily = when (settings.fontFamilyName.lowercase()) {
                            "serif" -> FontFamily.Serif
                            "sans-serif", "sans" -> FontFamily.SansSerif
                            "monospace", "mono" -> FontFamily.Monospace
                            else -> FontFamily.Serif
                        },
                        color = textColor
                    )

                    CompositionLocalProvider(LocalTextToolbar provides NoOpTextToolbar) {
                        BasicTextField(
                            value = TextFieldValue(annotatedPageText, pageSelection),
                            onValueChange = { fieldValue ->
                                val newSelection = fieldValue.selection
                                if (newSelection != pageSelection) {
                                    pageSelection = newSelection
                                    if (newSelection.collapsed) {
                                        viewModel.dismissHighlightBar()
                                        val offset = newSelection.start
                                        if (offset in pageText.indices) {
                                            resolveTappedWord(
                                                pageText = pageText,
                                                offset = offset,
                                                pageStart = pageStart,
                                                pageChapterIndex = pageChapterIndex,
                                                pageHighlights = pageHighlights,
                                                viewModel = viewModel
                                            )
                                        }
                                    } else {
                                        val start = minOf(newSelection.start, newSelection.end)
                                            .coerceIn(0, pageText.length)
                                        val end = maxOf(newSelection.start, newSelection.end)
                                            .coerceIn(0, pageText.length)
                                        if (start < end) {
                                            val chapterStart = pageStart + start
                                            val chapterEnd = pageStart + end
                                            val existing = pageHighlights.firstOrNull { highlight ->
                                                highlight.startOffset <= chapterStart &&
                                                    highlight.endOffset >= chapterEnd
                                            }
                                            viewModel.onHighlightSelected(
                                                chapterIndex = pageChapterIndex,
                                                startOffset = chapterStart,
                                                endOffset = chapterEnd,
                                                selectedText = pageText.substring(start, end),
                                                existingHighlightId = existing?.id
                                            )
                                        }
                                    }
                                }
                            },
                            readOnly = true,
                            textStyle = textStyle,
                            cursorBrush = SolidColor(Color.Transparent),
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .onSizeChanged { size ->
                                    // Ignore the transient shrink while the highlight bar
                                    // is open; repaginate only from the stable text bounds.
                                    if (uiState.highlightBar == null) {
                                        viewModel.onTextAreaDimensionsChanged(
                                            size.width, size.height
                                        )
                                    }
                                }
                        )
                    }

                    // Highlight action bar: colors apply immediately, delete
                    // removes an existing highlight, X just closes the bar.
                    AnimatedVisibility(visible = uiState.highlightBar != null) {
                        val bar = uiState.highlightBar
                        if (bar != null) {
                            HighlightBar(
                                selectedText = bar.selectedText,
                                canDelete = bar.existingHighlightId != null,
                                onColorClick = { colorKey ->
                                    viewModel.applyHighlight(colorKey)
                                    pageSelection = TextRange.Zero
                                },
                                onCopyClick = {
                                    clipboard.setText(
                                        AnnotatedString(bar.selectedText.trim())
                                    )
                                    viewModel.dismissHighlightBar()
                                    pageSelection = TextRange.Zero
                                },
                                onDeleteClick = {
                                    viewModel.deleteHighlightSelection()
                                    pageSelection = TextRange.Zero
                                },
                                onCloseClick = {
                                    viewModel.dismissHighlightBar()
                                    pageSelection = TextRange.Zero
                                }
                            )
                        }
                    }

                    // Footer Page Counter
                    val totalPages = uiState.pagesForCurrentChapter.size.coerceAtLeast(1)
                    val currentPageNum = uiState.currentPageIndex + 1
                    Text(
                        text = "$currentPageNum / $totalPages",
                        style = MaterialTheme.typography.labelSmall,
                        color = textColor.copy(alpha = 0.85f),
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 12.dp)
                    )

                    if (currentPage == null) {
                        TextButton(onClick = { viewModel.retryLoad() }) {
                            Text("Retry", color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }

                // Interactive Tap Zones removed from here: they were drawn above the
                // text and intercepted all word taps (translation sheet never opened).
            }

                // Top Bar Controls Overlay
            AnimatedVisibility(
                visible = uiState.showControlsOverlay,
                enter = slideInVertically(initialOffsetY = { -it }) + fadeIn(),
                exit = slideOutVertically(targetOffsetY = { -it }) + fadeOut(),
                modifier = Modifier.align(Alignment.TopCenter)
            ) {
                TopAppBar(
                    title = {
                        Text(
                            text = uiState.book?.title ?: "Reading",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                        )
                    },
                    navigationIcon = {
                        IconButton(onClick = onBackClick) {
                            Icon(imageVector = Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    },
                    actions = {
                        IconButton(onClick = { viewModel.toggleTocDialog(true) }) {
                            Icon(imageVector = Icons.Filled.FormatListNumbered, contentDescription = "Table of Contents")
                        }
                        IconButton(onClick = { viewModel.toggleBookmarksDialog(true) }) {
                            Icon(imageVector = Icons.Filled.BookmarkBorder, contentDescription = "Bookmarks")
                        }
                        IconButton(onClick = { viewModel.toggleSettingsDialog(true) }) {
                            Icon(imageVector = Icons.Filled.Settings, contentDescription = "Reader Settings")
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.95f)
                    )
                )
            }

            // Bottom Navigation & Progress Controls Overlay
            AnimatedVisibility(
                visible = uiState.showControlsOverlay,
                enter = slideInVertically(initialOffsetY = { it }) + fadeIn(),
                exit = slideOutVertically(targetOffsetY = { it }) + fadeOut(),
                modifier = Modifier.align(Alignment.BottomCenter)
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.95f),
                    tonalElevation = 8.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 12.dp)
                    ) {
                        val totalPages = uiState.pagesForCurrentChapter.size.coerceAtLeast(1)
                        val sliderPosition = (uiState.currentPageIndex.toFloat() / (totalPages - 1).coerceAtLeast(1)).coerceIn(0f, 1f)

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                // `chapters` holds only the lazily loaded chapter,
                                // so it usually has one element while the book has
                                // dozens; the real total is `totalChapterCount`.
                                text = "Chapter ${uiState.currentChapterIndex + 1} / ${uiState.totalChapterCount.coerceAtLeast(1)}",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )

                            Text(
                                text = "Page ${uiState.currentPageIndex + 1} of $totalPages",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }

                        Slider(
                            value = sliderPosition,
                            onValueChange = { percent ->
                                val targetPage = (percent * (totalPages - 1)).toInt()
                                viewModel.goToPage(targetPage, saveProgress = false)
                            },
                            onValueChangeFinished = { viewModel.commitProgress() },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }

            // Word Context Bottom Sheet
            uiState.selectedWordState?.let { selected ->
                WordContextBottomSheet(
                    selectedState = selected,
                    onSpeak = { text -> viewModel.speakWord(text) },
                    onAiExplainClick = { viewModel.requestAiExplanation() },
                    onDismiss = { viewModel.dismissWordSelection() }
                )
            }

            // P1-6: first-tap consent — which third parties receive the text.
            if (uiState.showCloudConsentDialog) {
                CloudConsentDialog(
                    onAllow = { viewModel.onCloudConsentResult(true) },
                    onStayOffline = { viewModel.onCloudConsentResult(false) }
                )
            }

            // AI Explanation Dialog
            if (uiState.showAiExplanationDialog) {
                uiState.selectedWordState?.let { selected ->
                    AiExplanationDialog(
                        selectedState = selected,
                        onSpeak = { text -> viewModel.speakWord(text) },
                        onClose = { viewModel.toggleAiExplanationDialog(false) }
                    )
                }
            }

            // Table of Contents Sheet
            if (uiState.showTocDialog) {
                // P1-3: TOC comes from cheap title-only query (tocTitles), not
                // from the lazily loaded chapter window (which holds 1 chapter
                // + blank placeholders). Falls back to chapters for legacy books.
                val tocChapters = uiState.tocTitles.ifEmpty { uiState.chapters }
                TableOfContentsSheet(
                    chapters = tocChapters,
                    currentChapterIndex = uiState.currentChapterIndex,
                    onChapterSelected = { index -> viewModel.goToChapter(index) },
                    onDismiss = { viewModel.toggleTocDialog(false) }
                )
            }

            // Reader Settings Sheet
            if (uiState.showSettingsDialog) {
                ReaderSettingsSheet(
                    settings = uiState.readerSettings,
                    onUpdateTheme = { theme -> viewModel.updateTheme(theme) },
                    onUpdateFontSize = { size -> viewModel.updateFontSize(size) },
                    onUpdateFontFamily = { family -> viewModel.updateFontFamily(family) },
                    onUpdateMarginDp = { margin -> viewModel.updateMarginDp(margin) },
                    onUpdateLineHeight = { lineHeight -> viewModel.updateLineHeight(lineHeight) },
                    onUpdateVolumeKeysPageTurn = { enabled -> viewModel.updateVolumeKeysPageTurn(enabled) },
                    onDismiss = { viewModel.toggleSettingsDialog(false) }
                )
            }

            // Bookmarks Sheet
            if (uiState.showBookmarksDialog) {
                BookmarksSheet(
                    bookmarks = uiState.bookmarks,
                    onBookmarkSelected = viewModel::openBookmark,
                    onDeleteBookmark = { id -> viewModel.deleteBookmark(id) },
                    onAddBookmark = { viewModel.addBookmarkSnippet("Chapter ${uiState.currentChapterIndex + 1}, Page ${uiState.currentPageIndex + 1}") },
                    onDismiss = { viewModel.toggleBookmarksDialog(false) }
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CloudConsentDialog(
    onAllow: () -> Unit,
    onStayOffline: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onStayOffline,
        title = { Text(androidx.compose.ui.res.stringResource(com.lexiread.R.string.cloud_consent_title)) },
        text = {
            Text(androidx.compose.ui.res.stringResource(com.lexiread.R.string.cloud_consent_body))
        },
        confirmButton = {
            TextButton(onClick = onAllow) {
                Text(androidx.compose.ui.res.stringResource(com.lexiread.R.string.cloud_consent_allow))
            }
        },
        dismissButton = {
            TextButton(onClick = onStayOffline) {
                Text(androidx.compose.ui.res.stringResource(com.lexiread.R.string.cloud_consent_offline))
            }
        }
    )
}

/** Suppresses the system copy toolbar — the selection bar carries copy/highlight actions. */
private object NoOpTextToolbar : TextToolbar {
    override val status: TextToolbarStatus = TextToolbarStatus.Hidden
    override fun showMenu(
        rect: Rect,
        onCopyRequested: (() -> Unit)?,
        onPasteRequested: (() -> Unit)?,
        onCutRequested: (() -> Unit)?,
        onSelectAllRequested: (() -> Unit)?
    ) = Unit
    override fun hide() = Unit
}

/**
 * Plain tap on the page text: resolves the tapped word exactly like the old
 * tap detector did, or opens the highlight bar when the tap landed inside a
 * saved highlight (offers recolor/delete).
 */
private fun resolveTappedWord(
    pageText: String,
    offset: Int,
    pageStart: Int,
    pageChapterIndex: Int,
    pageHighlights: List<com.lexiread.domain.model.Highlight>,
    viewModel: ReaderViewModel
) {
    runCatching {
        val chapterOffset = pageStart + offset
        val existing = pageHighlights.firstOrNull { highlight ->
            highlight.startOffset <= chapterOffset && chapterOffset < highlight.endOffset
        }
        if (existing != null) {
            viewModel.onHighlightSelected(
                chapterIndex = pageChapterIndex,
                startOffset = existing.startOffset,
                endOffset = existing.endOffset,
                selectedText = pageText.substring(
                    (existing.startOffset - pageStart).coerceIn(0, pageText.length),
                    (existing.endOffset - pageStart).coerceIn(0, pageText.length)
                ),
                existingHighlightId = existing.id
            )
            return
        }

        var start = offset
        var end = offset
        while (start > 0 && !pageText[start - 1].isWhitespace()) start--
        while (end < pageText.length && !pageText[end].isWhitespace()) end++
        val cleanWord = pageText.substring(start, end)
            .trim { !it.isLetterOrDigit() }

        if (cleanWord.isNotEmpty()) {
            val paragraphStart = pageText.lastIndexOf("\n\n", offset)
                .let { if (it == -1) 0 else it + 2 }
            val paragraphEnd = pageText.indexOf("\n\n", offset)
                .let { if (it == -1) pageText.length else it }
            viewModel.onWordSelected(
                cleanWord,
                pageText.substring(paragraphStart, paragraphEnd)
            )
        }
    }.onFailure {
        android.util.Log.e("ReaderScreen", "Word tap failed", it)
    }
}

/**
 * Compact selection action bar: four color dots apply a highlight immediately,
 * the copy icon puts the selection on the clipboard, the trash icon deletes an
 * existing highlight, X closes without changes.
 */
@Composable
private fun HighlightBar(
    selectedText: String,
    canDelete: Boolean,
    onColorClick: (String) -> Unit,
    onCopyClick: () -> Unit,
    onDeleteClick: () -> Unit,
    onCloseClick: () -> Unit
) {
    Surface(
        tonalElevation = 6.dp,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 4.dp)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = selectedText.trim().replace(Regex("\\s+"), " "),
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            HighlightColors.allKeys.forEach { key ->
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(androidx.compose.foundation.shape.CircleShape)
                        .background(HighlightColors.color(key))
                        .semantics { contentDescription = "Highlight $key" }
                        .clickable(role = androidx.compose.ui.semantics.Role.Button) { onColorClick(key) }
                )
            }
            IconButton(onClick = onCopyClick, modifier = Modifier.size(32.dp)) {
                Icon(
                    imageVector = Icons.Filled.ContentCopy,
                    contentDescription = "Копировать"
                )
            }
            if (canDelete) {
                IconButton(onClick = onDeleteClick, modifier = Modifier.size(32.dp)) {
                    Icon(
                        imageVector = Icons.Filled.Delete,
                        contentDescription = "Удалить выделение"
                    )
                }
            }
            IconButton(onClick = onCloseClick, modifier = Modifier.size(32.dp)) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = "Закрыть"
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TableOfContentsSheet(
    chapters: List<com.lexiread.domain.model.BookChapter>,
    currentChapterIndex: Int,
    onChapterSelected: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        // P1-3: drop blank lazy placeholders — TOC must show real titles only.
        val visibleChapters = remember(chapters) { chapters.filter { it.title.isNotBlank() } }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 12.dp)
        ) {
            Text(
                text = "Table of Contents",
                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(bottom = 16.dp)
            )

            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(350.dp)
            ) {
                // Keyed by chapter.index, not by position: the list is a padded
                // window, so positions shift when a chapter above is loaded.
                // `index` is an Int (Bundle-saveable) and unique — every position
                // holds either the real chapter with index == position or a
                // blank placeholder that is filtered out above.
                itemsIndexed(
                    visibleChapters,
                    key = { _, chapter -> chapter.index },
                    contentType = { _, _ -> "toc_chapter" }
                ) { _, chapter ->
                    // P1-3: resolve by chapter.index, not list position — the
                    // lazy window pads placeholders whose positions != indices.
                    val chapterIdx = chapter.index
                    val isCurrent = chapterIdx == currentChapterIndex
                    Card(
                        onClick = { onChapterSelected(chapterIdx) },
                        colors = CardDefaults.cardColors(
                            containerColor = if (isCurrent) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = chapter.title,
                                style = MaterialTheme.typography.bodyMedium.copy(
                                    fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal
                                ),
                                color = if (isCurrent) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f)
                            )

                            if (isCurrent) {
                                Text(
                                    text = "Reading",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReaderSettingsSheet(
    settings: com.lexiread.domain.model.ReaderSettings,
    onUpdateTheme: (ReaderThemeOption) -> Unit,
    onUpdateFontSize: (Float) -> Unit,
    onUpdateFontFamily: (String) -> Unit,
    onUpdateMarginDp: (Int) -> Unit,
    onUpdateLineHeight: (Float) -> Unit,
    onUpdateVolumeKeysPageTurn: (Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(bottom = 32.dp)
        ) {
            Text(
                text = "Reader Settings",
                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(bottom = 16.dp)
            )

            // Theme Options
            Text(text = "Theme", style = MaterialTheme.typography.labelLarge)
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                listOf(
                    Triple(ReaderThemeOption.SEPIA, "Sepia", Color(0xFFFBF0D9)),
                    Triple(ReaderThemeOption.LIGHT, "Light", Color(0xFFFFFFFF)),
                    Triple(ReaderThemeOption.DARK, "Dark", Color(0xFF121212))
                ).forEach { (theme, label, bg) ->
                    val selected = settings.theme == theme
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(44.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(bg)
                            .clickable { onUpdateTheme(theme) }
                            .padding(4.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = label,
                            color = if (theme == ReaderThemeOption.DARK) Color.White else Color.Black,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                            fontSize = 13.sp
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Font Size Slider
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(text = "Font Size", style = MaterialTheme.typography.labelLarge)
                Text(text = "${settings.fontSizeSp.toInt()} sp", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
            }
            Slider(
                value = settings.fontSizeSp,
                onValueChange = onUpdateFontSize,
                // M22: shared with the settings screen so the two sliders cannot drift.
                valueRange = ReaderSettings.FONT_SIZE_RANGE,
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(modifier = Modifier.height(8.dp))

            // Font Family Selector
            Text(text = "Font Family", style = MaterialTheme.typography.labelLarge)
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf("Serif", "Sans", "Mono").forEach { font ->
                    val selected = settings.fontFamilyName.equals(font, ignoreCase = true)
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant)
                            .clickable { onUpdateFontFamily(font) }
                            .padding(vertical = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = font,
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                fontFamily = when (font) {
                                    "Serif" -> FontFamily.Serif
                                    "Sans" -> FontFamily.SansSerif
                                    else -> FontFamily.Monospace
                                }
                            )
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Page Margins Slider
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(text = "Page Margins", style = MaterialTheme.typography.labelLarge)
                Text(text = "${settings.marginDp} dp", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
            }
            Slider(
                value = settings.marginDp.toFloat(),
                onValueChange = { onUpdateMarginDp(it.toInt()) },
                valueRange = 12f..40f,
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(modifier = Modifier.height(8.dp))

            // Volume Keys Page Turn Switch
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(text = "Volume Keys Page Turn", style = MaterialTheme.typography.labelLarge)
                    Text(text = "Use Volume Up / Down to turn pages", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(
                    checked = settings.volumeKeysPageTurn,
                    onCheckedChange = onUpdateVolumeKeysPageTurn
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BookmarksSheet(
    bookmarks: List<com.lexiread.domain.model.Bookmark>,
    onBookmarkSelected: (com.lexiread.domain.model.Bookmark) -> Unit,
    onDeleteBookmark: (Int) -> Unit,
    onAddBookmark: () -> Unit,
    onDismiss: () -> Unit
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Bookmarks",
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.primary
                )

                IconButton(onClick = onAddBookmark) {
                    Icon(imageVector = Icons.Filled.Bookmark, contentDescription = "Add Bookmark", tint = MaterialTheme.colorScheme.primary)
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            if (bookmarks.isEmpty()) {
                Text(
                    text = "No bookmarks added yet.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 24.dp)
                )
            } else {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(280.dp)
                ) {
                    // Deleting a bookmark shifts every later row, so without a
                    // key each one would be rebuilt from its neighbour's slot
                    // (and lose its ripple/interaction state).
                    itemsIndexed(
                        bookmarks,
                        key = { _, bookmark -> bookmark.id },
                        contentType = { _, _ -> "bookmark" }
                    ) { _, bookmark ->
                        Card(
                            onClick = { onBookmarkSelected(bookmark) },
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(12.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = bookmark.snippet.ifBlank { "Bookmark" },
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )

                                IconButton(onClick = { onDeleteBookmark(bookmark.id) }) {
                                    Icon(
                                        imageVector = Icons.Filled.BookmarkBorder,
                                        contentDescription = "Delete Bookmark",
                                        tint = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
