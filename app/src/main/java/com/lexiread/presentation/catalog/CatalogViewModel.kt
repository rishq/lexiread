package com.lexiread.presentation.catalog

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.lexiread.core.util.UserErrorMessages
import com.lexiread.data.mapper.toDomainBook
import com.lexiread.data.source.ChallengeRequiredException
import com.lexiread.domain.model.CatalogBook
import com.lexiread.domain.model.CatalogPage
import com.lexiread.domain.model.Category
import com.lexiread.domain.model.SourceKind
import com.lexiread.domain.repository.BookRepository
import com.lexiread.domain.usecase.DEFAULT_SOURCES
import com.lexiread.domain.usecase.GetBooksByCategoryUseCase
import com.lexiread.domain.usecase.GetPopularBooksUseCase
import com.lexiread.domain.usecase.OpenBookForReadingUseCase
import com.lexiread.domain.usecase.SearchBooksUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class CatalogUiState(
    val query: String = "",
    val books: List<CatalogBook> = emptyList(),
    val page: Int = 1,
    val hasMore: Boolean = false,
    val isLoading: Boolean = false,
    val isLoadingMore: Boolean = false,
    val errorMessage: String? = null,
    val partialFailureMessage: String? = null,
    /** Readable sources are on by default so the first load returns books. */
    val sources: Set<SourceKind> = DEFAULT_SOURCES,
    val activeCategory: Category? = null,
    val openingBookId: String? = null
)

/** One-shot events: navigation and transient messages must not survive rotation. */
sealed interface CatalogEffect {
    data class OpenReader(val bookId: String) : CatalogEffect
    data class OpenDetails(val bookId: String) : CatalogEffect
    data class ShowMessage(val message: String) : CatalogEffect
    data class ShowChallenge(val url: String) : CatalogEffect
}

class CatalogViewModel(
    private val searchBooks: SearchBooksUseCase,
    private val getPopularBooks: GetPopularBooksUseCase,
    private val getBooksByCategory: GetBooksByCategoryUseCase,
    private val openBookForReading: OpenBookForReadingUseCase,
    private val bookRepository: BookRepository
) : ViewModel() {

    private val _uiState = MutableStateFlow(CatalogUiState())
    val uiState: StateFlow<CatalogUiState> = _uiState.asStateFlow()

    private val _effects = MutableSharedFlow<CatalogEffect>(extraBufferCapacity = 4)
    val effects: SharedFlow<CatalogEffect> = _effects.asSharedFlow()

    val categories: List<Category> = getBooksByCategory.categories()

    private var loadJob: Job? = null
    private var searchJob: Job? = null

    init {
        loadPopular()
    }

    fun onQueryChange(value: String) {
        _uiState.update { it.copy(query = value, activeCategory = null, books = emptyList(), hasMore = false, errorMessage = null) }
        searchJob?.cancel()
        // An in-flight category/popular load must not overwrite the search results.
        loadJob?.cancel()
        challengeShown = false

        if (value.isBlank()) {
            loadPopular()
            return
        }
        searchJob = viewModelScope.launch {
            delay(SEARCH_DEBOUNCE_MS)
            execute(page = 1, append = false) { state ->
                searchBooks(state.query, 1, state.sources)
            }
        }
    }

    fun selectCategory(category: Category?) {
        searchJob?.cancel()
        _uiState.update { it.copy(activeCategory = category, query = "") }
        loadJob?.cancel()
        challengeShown = false
        if (category == null) {
            loadPopular()
        } else {
            loadJob = viewModelScope.launch {
                execute(page = 1, append = false) { state ->
                    getBooksByCategory(category, 1, state.sources)
                }
            }
        }
    }

    fun toggleSource(kind: SourceKind) {
        val updated = _uiState.value.sources.toMutableSet().apply {
            if (!add(kind)) remove(kind)
        }
        _uiState.update { it.copy(sources = updated) }
        retry()
    }

    /** Appends the next page. Guarded against overlapping requests. */
    fun loadNextPage() {
        val state = _uiState.value
        if (!state.hasMore || state.isLoading || state.isLoadingMore) return
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            execute(page = state.page + 1, append = true) { current ->
                val category = current.activeCategory
                when {
                    category != null -> getBooksByCategory(category, current.page + 1, current.sources)
                    current.query.isNotBlank() -> searchBooks(current.query, current.page + 1, current.sources)
                    else -> getPopularBooks(current.page + 1, current.sources)
                }
            }
        }
    }

    fun retry() {
        searchJob?.cancel()
        loadJob?.cancel()
        val state = _uiState.value
        val category = state.activeCategory
        loadJob = viewModelScope.launch {
            execute(page = 1, append = false) { current ->
                when {
                    category != null -> getBooksByCategory(category, 1, current.sources)
                    current.query.isNotBlank() -> searchBooks(current.query, 1, current.sources)
                    else -> getPopularBooks(1, current.sources)
                }
            }
        }
    }

    private fun loadPopular() {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            execute(page = 1, append = false) { state -> getPopularBooks(1, state.sources) }
        }
    }

    private suspend fun execute(page: Int, append: Boolean, request: suspend (CatalogUiState) -> CatalogPage) {
        _uiState.update {
            it.copy(
                books = if (append) it.books else emptyList(),
                isLoading = !append,
                isLoadingMore = append,
                errorMessage = null,
                partialFailureMessage = null
            )
        }

        val result: CatalogPage = try {
            request(_uiState.value)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            currentCoroutineContext().ensureActive()
            _uiState.update {
                it.copy(
                    isLoading = false,
                    isLoadingMore = false,
                    hasMore = false,
                    partialFailureMessage = if (append) "Could not load more books." else null,
                    errorMessage = UserErrorMessages.messageFor(error, "Could not reach any book catalogue.")
                )
            }
            return
        }

        currentCoroutineContext().ensureActive()
        _uiState.update { state ->
            val merged = if (append) (state.books + result.books).distinctBy { it.id } else result.books
            state.copy(
                books = merged,
                page = result.page,
                hasMore = result.hasMore,
                isLoading = false,
                isLoadingMore = false,
                partialFailureMessage = if (result.failedSources.isNotEmpty()) {
                    "Some sources failed: ${result.failedSources.joinToString(", ")}"
                } else null
            )
        }

        // A source behind a browser check needs one WebView pass. The retry
        // runs this same query again with the clearance cookie attached, so
        // the source contributes its books instead of failing silently.
        result.challengeUrl?.let { url ->
            if (!challengeShown) {
                challengeShown = true
                pendingSearchChallenge = true
                _effects.tryEmit(CatalogEffect.ShowChallenge(url))
            }
        }
    }

    fun openBook(book: CatalogBook) {
        viewModelScope.launch {
            _uiState.update { it.copy(openingBookId = book.id) }
            val result = openBookForReading(book)
            _uiState.update { it.copy(openingBookId = null) }
            result
                .onSuccess { saved -> _effects.tryEmit(CatalogEffect.OpenReader(saved.id)) }
                .onFailure { error ->
                    if (error is ChallengeRequiredException) {
                        pendingChallengeBook = book
                        _effects.tryEmit(CatalogEffect.ShowChallenge(error.url))
                        return@onFailure
                    }
                    _effects.tryEmit(
                        CatalogEffect.ShowMessage(
                            UserErrorMessages.messageFor(error, "This book could not be opened for reading.")
                        )
                    )
                }
        }
    }

    private var pendingChallengeBook: CatalogBook? = null

    /** The search that hit a browser check, to be run again once it is cleared. */
    private var pendingSearchChallenge = false

    /**
     * Whether the browser check has already been offered for this query.
     *
     * Without it the auto-retry after a cleared check would reopen the dialog
     * forever on a site that still refuses. A new query or a dismissed dialog
     * offers the check again.
     */
    private var challengeShown = false

    /**
     * Retries what raised the browser challenge: the book that was being
     * opened, or the search that was running.
     */
    fun retryOpenAfterChallenge() {
        val book = pendingChallengeBook
        pendingChallengeBook = null
        if (book != null) {
            openBook(book)
            return
        }
        if (pendingSearchChallenge) {
            pendingSearchChallenge = false
            retry()
        }
    }

    fun dismissChallenge() {
        pendingChallengeBook = null
        pendingSearchChallenge = false
        // Dismissing means the user wants another go at the check.
        challengeShown = false
    }

    /** Saves metadata only, without waiting for a download. */
    fun addToLibrary(book: CatalogBook) {
        viewModelScope.launch {
            runCatching {
                val metadata = book.toDomainBook()
                val gutenbergId = book.identifiers.gutenbergId
                val edition = if (!book.canRead && gutenbergId != null) {
                    metadata.copy(id = "gutenberg_$gutenbergId")
                } else metadata
                bookRepository.addBookToLibrary(edition)
            }
                .onSuccess { _effects.tryEmit(CatalogEffect.ShowMessage("Saved to your library.")) }
                .onFailure { error ->
                    if (error is CancellationException) throw error
                    _effects.tryEmit(CatalogEffect.ShowMessage("Could not save '${book.title}'."))
                }
        }
    }

    class Factory(
        private val searchBooks: SearchBooksUseCase,
        private val getPopularBooks: GetPopularBooksUseCase,
        private val getBooksByCategory: GetBooksByCategoryUseCase,
        private val openBookForReading: OpenBookForReadingUseCase,
        private val bookRepository: BookRepository
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return CatalogViewModel(
                searchBooks,
                getPopularBooks,
                getBooksByCategory,
                openBookForReading,
                bookRepository
            ) as T
        }
    }

    private companion object {
        const val SEARCH_DEBOUNCE_MS = 500L
    }
}
