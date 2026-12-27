package com.lexiread.data.repository

import androidx.room.withTransaction
import com.lexiread.core.util.runSuspendCatching
import com.lexiread.data.local.dao.BookDao
import com.lexiread.data.local.dao.BookmarkDao
import com.lexiread.data.local.dao.ChapterDao
import com.lexiread.data.local.dao.HighlightDao
import com.lexiread.data.local.dao.ReadingProgressDao
import com.lexiread.data.local.entity.BookEntity
import com.lexiread.data.local.entity.BookmarkEntity
import com.lexiread.data.local.entity.HighlightEntity
import com.lexiread.data.local.entity.ReadingProgressEntity
import com.lexiread.domain.repository.BookSource
import com.lexiread.domain.model.Book
import com.lexiread.domain.model.Bookmark
import com.lexiread.domain.model.Highlight
import com.lexiread.domain.model.ReadingProgress
import com.lexiread.domain.repository.BookRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first

class BookRepositoryImpl(
    private val database: com.lexiread.data.local.AppDatabase,
    private val bookDao: BookDao,
    private val chapterDao: ChapterDao,
    private val readingProgressDao: ReadingProgressDao,
    private val bookmarkDao: BookmarkDao,
    private val highlightDao: HighlightDao,
    private val sources: List<BookSource>,
    private val validateDownload: suspend (Book) -> Unit = {}
) : BookRepository {

    override fun getAllBooks(): Flow<List<Book>> {
        return bookDao.getAllBooks().map { entities -> entities.map { it.toDomain() } }
    }

    override fun getFavoriteBooks(): Flow<List<Book>> {
        return bookDao.getFavoriteBooks().map { entities -> entities.map { it.toDomain() } }
    }

    override fun getSavedBooks(): Flow<List<Book>> {
        return bookDao.getSavedBooks().map { entities -> entities.map { it.toDomain() } }
    }

    override fun getFinishedBooks(): Flow<List<Book>> {
        return bookDao.getFinishedBooks().map { entities -> entities.map { it.toDomain() } }
    }

    override suspend fun getBookById(id: String): Book? {
        return bookDao.getBookMetaById(id)?.toDomain()
    }

    override suspend fun canOpen(book: Book): Boolean =
        chapterDao.getChapterCount(book.id) > 0 ||
            sources.any { it.owns(book) && it.canDownload(book) } ||
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                book.filePath?.let { java.io.File(it).isFile } == true
            }

    override suspend fun fetchAndSaveFullBook(book: Book, forceRefresh: Boolean): Result<Book> {
        return runSuspendCatching {
            val existing = bookDao.getBookMetaById(book.id)
            if (!forceRefresh && existing != null && !existing.filePath.isNullOrBlank()) {
                return@runSuspendCatching existing.toDomain()
            }

            val source = sources.firstOrNull { it.owns(book) && it.canDownload(book) }
                ?: throw UnsupportedOperationException(
                    "No online source provides content for '${book.title}' (${book.id})."
                )

            val updatedBook = source.downloadContent(book.copy(isSaved = true))
            if (updatedBook.filePath.isNullOrBlank()) {
                throw IllegalStateException("Source returned no readable content for '${book.title}'.")
            }

            addBookToLibrary(updatedBook)
            getBookById(book.id) ?: updatedBook
        }
    }

    override suspend fun addBookToLibrary(book: Book) {
        val candidate = book.filePath?.takeUnless { book.isImported || it.isBlank() }
        val isDownload = candidate != null && candidate != getBookById(book.id)?.filePath
        try {
            if (isDownload) validateDownload(book)
            val replaced = database.withTransaction {
                val old = getBookById(book.id)
                val merged = when {
                    old == null -> book
                    !isDownload || old.isImported -> old
                    else -> old.copy(filePath = candidate, format = book.format)
                }
                if (old != null && old.filePath != merged.filePath) {
                    chapterDao.deleteChaptersForBook(book.id)
                }
                bookDao.insertBook(merged.copy(isSaved = true).toEntity())
                old?.filePath?.takeIf { it != merged.filePath }
            }
            if (replaced != null) discardDownload(replaced)
        } catch (error: Exception) {
            if (isDownload && candidate != null) {
                // A cancellation can arrive just after commit. Check ownership before cleanup.
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    runCatching {
                        if (getBookById(book.id)?.filePath != candidate) discardDownload(candidate)
                    }
                }
            }
            throw error
        }
    }

    private suspend fun discardDownload(path: String) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val file = java.io.File(path)
        val privateDownload = file.parentFile?.name == "downloaded_books" ||
            (file.parentFile?.name == "imported_books" && file.name.contains("_se_"))
        if (privateDownload) runCatching { file.delete() }
        Unit
    }

    override suspend fun deleteBook(id: String) {
        val book = bookDao.getBookMetaById(id)
        // Remove dependent rows and the book in one transaction, and let any
        // failure propagate so a partial cleanup never orphans rows.
        database.withTransaction {
            readingProgressDao.deleteProgressForBook(id)
            bookmarkDao.deleteBookmarksForBook(id)
            highlightDao.deleteHighlightsForBook(id)
            chapterDao.deleteChaptersForBook(id)
            bookDao.deleteBook(id)
        }
        // Delete files only after the DB deletion commits: deleting them first
        // left a saved book whose content file was already gone on a crash.
        if (book?.filePath != null) {
            runCatching { java.io.File(book.filePath).delete() }
        }
        deleteDerivedCover(book?.coverUrl)
    }

    /**
     * Deletes the app-private cover sidecar a parser wrote next to an imported
     * book (`<name>_cover.jpg`), whose path was persisted in `coverUrl`.
     *
     * Deleting the book file alone left every imported cover on disk forever,
     * and each import-failure path left one behind too. The guard is deliberate:
     * catalogue covers are `https://…` URLs and must never be touched, and the
     * `_cover.jpg` suffix check keeps this from ever deleting an arbitrary path
     * even if `coverUrl` were somehow attacker-influenced.
     */
    private fun deleteDerivedCover(coverUrl: String?) {
        val path = coverUrl?.takeIf { it.isNotBlank() } ?: return
        if (path.startsWith("http", ignoreCase = true)) return
        if (!path.endsWith(COVER_SIDECAR_SUFFIX, ignoreCase = true)) return
        runCatching { java.io.File(path).delete() }
    }

    override suspend fun toggleFavorite(bookId: String, isFavorite: Boolean) {
        bookDao.setFavorite(bookId, isFavorite)
    }

    override suspend fun toggleFinished(bookId: String, isFinished: Boolean) {
        bookDao.setFinished(bookId, isFinished)
    }

    override suspend fun saveReadingProgress(progress: ReadingProgress) {
        database.withTransaction {
            if (getBookById(progress.bookId) == null) return@withTransaction
            val previous = readingProgressDao.getProgressByBookId(progress.bookId).first()
            if (previous == null || previous.lastReadTimestamp <= progress.lastReadTimestamp) {
                readingProgressDao.saveProgress(progress.toEntity())
            }
        }
    }

    override fun getReadingProgress(bookId: String): Flow<ReadingProgress?> {
        return readingProgressDao.getProgressByBookId(bookId).map { it?.toDomain() }
    }

    override fun getLatestProgress(): Flow<ReadingProgress?> {
        return readingProgressDao.getLatestProgress().map { it?.toDomain() }
    }

    override fun getBookmarks(bookId: String): Flow<List<Bookmark>> {
        return bookmarkDao.getBookmarksByBook(bookId).map { entities -> entities.map { it.toDomain() } }
    }

    override suspend fun addBookmark(bookmark: Bookmark) {
        bookmarkDao.insertBookmark(bookmark.toEntity())
    }

    override suspend fun deleteBookmark(id: Int) {
        bookmarkDao.deleteBookmark(id)
    }

    override fun getHighlights(bookId: String): Flow<List<Highlight>> {
        return highlightDao.getHighlightsForBook(bookId).map { entities -> entities.map { it.toDomain() } }
    }

    override suspend fun addHighlight(highlight: Highlight) {
        if (highlight.id == 0L) {
            highlightDao.insertHighlight(highlight.toEntity())
        } else {
            check(highlightDao.recolor(highlight.id, highlight.bookId, highlight.colorKey) == 1) {
                "Highlight no longer exists."
            }
        }
    }

    override suspend fun deleteHighlight(id: Long) {
        highlightDao.deleteHighlight(id)
    }
}

// Mappers (BookMeta/BookEntity share fields; single helper avoids drift)
private fun bookToDomain(
    id: String,
    title: String,
    author: String,
    coverUrl: String?,
    description: String?,
    filePath: String?,
    format: String,
    language: String,
    subjects: String,
    isFavorite: Boolean,
    isSaved: Boolean,
    isFinished: Boolean,
    isImported: Boolean,
    addedTimestamp: Long
) = Book(
    id = id,
    title = title,
    author = author,
    coverUrl = coverUrl,
    description = description,
    fullText = null,
    filePath = filePath,
    format = format,
    language = language,
    subjects = if (subjects.isBlank()) emptyList() else subjects.split(", "),
    isFavorite = isFavorite,
    isSaved = isSaved,
    isFinished = isFinished,
    isImported = isImported,
    addedTimestamp = addedTimestamp
)

fun com.lexiread.data.local.entity.BookMeta.toDomain() = bookToDomain(
    id, title, author, coverUrl, description, filePath, format, language,
    subjects, isFavorite, isSaved, isFinished, isImported, addedTimestamp
)

fun Book.toEntity() = BookEntity(
    id = id,
    title = title,
    author = author,
    coverUrl = coverUrl,
    description = description,
    filePath = filePath,
    format = format,
    language = language,
    subjects = subjects.joinToString(", "),
    isFavorite = isFavorite,
    isSaved = isSaved,
    isFinished = isFinished,
    isImported = isImported,
    addedTimestamp = addedTimestamp
)

fun ReadingProgressEntity.toDomain() = ReadingProgress(
    bookId = bookId,
    scrollOffset = scrollOffset,
    currentChapter = currentChapter,
    currentPage = currentPage,
    totalPagesInChapter = totalPagesInChapter,
    totalLength = totalLength,
    percentCompleted = percentCompleted,
    lastReadTimestamp = lastReadTimestamp
)

fun ReadingProgress.toEntity() = ReadingProgressEntity(
    bookId = bookId,
    scrollOffset = scrollOffset,
    currentChapter = currentChapter,
    currentPage = currentPage,
    totalPagesInChapter = totalPagesInChapter,
    totalLength = totalLength,
    percentCompleted = percentCompleted,
    lastReadTimestamp = lastReadTimestamp
)

fun BookmarkEntity.toDomain() = Bookmark(
    id = id,
    bookId = bookId,
    scrollOffset = scrollOffset,
    snippet = snippet,
    note = note,
    timestamp = timestamp,
    chapterIndex = chapterIndex
)

fun Bookmark.toEntity() = BookmarkEntity(
    id = id,
    bookId = bookId,
    scrollOffset = scrollOffset,
    snippet = snippet,
    note = note,
    timestamp = timestamp,
    chapterIndex = chapterIndex
)

fun HighlightEntity.toDomain() = Highlight(
    id = id,
    bookId = bookId,
    chapterIndex = chapterIndex,
    startOffset = startOffset,
    endOffset = endOffset,
    colorKey = colorKey,
    createdAt = createdAt
)

fun Highlight.toEntity() = HighlightEntity(
    id = id,
    bookId = bookId,
    chapterIndex = chapterIndex,
    startOffset = startOffset,
    endOffset = endOffset,
    colorKey = colorKey,
    createdAt = createdAt
)

/** Suffix of the app-private cover sidecar written by the EPUB/FB2 parsers. */
private const val COVER_SIDECAR_SUFFIX = "_cover.jpg"
