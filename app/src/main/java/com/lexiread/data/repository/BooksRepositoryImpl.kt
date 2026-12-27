package com.lexiread.data.repository

import android.util.Log
import com.lexiread.core.util.CatalogDeduper
import com.lexiread.core.util.RetryPolicy
import com.lexiread.core.util.runSuspendCatching
import com.lexiread.data.local.CatalogCacheSerializer
import com.lexiread.data.local.dao.CatalogCacheDao
import com.lexiread.data.local.entity.CatalogCacheEntity
import com.lexiread.data.mapper.toCatalogBook
import com.lexiread.data.mapper.toDomainBook
import com.lexiread.data.source.AnnasArchiveBookSource
import com.lexiread.data.source.AnnasArchiveBookSource.Companion.toCatalogBook
import com.lexiread.data.source.ChallengeRequiredException
import com.lexiread.data.source.MyLibBookSource
import com.lexiread.data.source.MyLibConfig
import com.lexiread.data.source.PgaBookSource
import com.lexiread.data.remote.mylib.toEntry
import com.lexiread.data.remote.api.MyLibEapiApi
import com.lexiread.data.remote.googlebooks.GoogleBooksApi
import com.lexiread.data.remote.gutendex.GutendexApi
import com.lexiread.data.remote.openlibrary.OpenLibraryApi
import com.lexiread.domain.model.Author
import com.lexiread.domain.model.Book
import com.lexiread.domain.model.BookFormat
import com.lexiread.domain.model.BookIdentifiers
import com.lexiread.domain.model.CatalogBook
import com.lexiread.domain.model.CatalogPage
import com.lexiread.domain.model.Category
import com.lexiread.domain.model.SourceKind
import com.lexiread.domain.repository.BookRepository
import com.lexiread.domain.repository.BookSource
import com.lexiread.domain.repository.BooksRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * One catalogue façade over three very different APIs.
 *
 * Responsibilities kept here rather than in a ViewModel:
 * - firing the selected sources concurrently and isolating their failures;
 * - merging and deduplicating the results;
 * - paging;
 * - falling back to the last cached page when the network is unavailable.
 *
 * Downloads are delegated to the existing [BookSource] implementations, so the
 * reader, Room and progress tracking keep working exactly as before.
 */
class BooksRepositoryImpl(
    private val gutendexApi: GutendexApi,
    private val openLibraryApi: OpenLibraryApi,
    private val googleBooksApi: GoogleBooksApi,
    private val internetArchiveApi: com.lexiread.data.remote.api.InternetArchiveApi,
    private val standardEbooksApi: com.lexiread.data.remote.api.StandardEbooksApi,
    private val pgaApi: com.lexiread.data.remote.api.PgaApi,
    private val myLibEapiApi: MyLibEapiApi,
    private val catalogCacheDao: CatalogCacheDao,
    private val bookRepository: BookRepository,
    private val sources: List<BookSource>,
    private val googleBooksApiKey: String? = null,
    private val serializer: CatalogCacheSerializer = CatalogCacheSerializer(),
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO
) : BooksRepository {
    override fun categories(): List<Category> = DEFAULT_CATEGORIES

    override suspend fun search(query: String, page: Int, sources: Set<SourceKind>): CatalogPage {
        val normalized = query.trim()
        if (normalized.isBlank()) return CatalogPage.empty(page)

        return load(CacheKind.SEARCH, normalized, page, sources) { active ->
            gather(page, buildList {
                if (SourceKind.GUTENDEX in active) add(source(SourceKind.GUTENDEX) { fetchGutendex(normalized, page) })
                if (SourceKind.OPEN_LIBRARY in active) add(source(SourceKind.OPEN_LIBRARY) { fetchOpenLibrary(normalized, page) })
                if (SourceKind.GOOGLE_BOOKS in active) add(source(SourceKind.GOOGLE_BOOKS) { fetchGoogleBooks(normalized, page) })
                if (SourceKind.INTERNET_ARCHIVE in active) add(source(SourceKind.INTERNET_ARCHIVE) { fetchInternetArchive(normalized, page) })
                if (SourceKind.STANDARD_EBOOKS in active) add(source(SourceKind.STANDARD_EBOOKS) { fetchStandardEbooks(normalized, page) })
                if (SourceKind.GUTENDEX_AUSTRALIA in active) add(source(SourceKind.GUTENDEX_AUSTRALIA) { fetchGutenbergAustralia(normalized, page) })
                if (SourceKind.MY_LIB in active) add(source(SourceKind.MY_LIB) { fetchMyLib(normalized, page) })
                if (SourceKind.ANNAS_ARCHIVE in active) add(source(SourceKind.ANNAS_ARCHIVE) { fetchAnnasArchive(normalized, page) })
            })
        }
    }

    override suspend fun getPopular(page: Int, sources: Set<SourceKind>): CatalogPage =
        load(CacheKind.POPULAR, POPULAR_CACHE_KEY, page, sources) { active ->
            gather(page, buildList {
                if (SourceKind.GUTENDEX in active) add(source(SourceKind.GUTENDEX) { fetchGutendexPopular(page) })
                if (SourceKind.OPEN_LIBRARY in active) add(source(SourceKind.OPEN_LIBRARY) { fetchOpenLibrary(POPULAR_OPEN_LIBRARY_QUERY, page) })
                if (SourceKind.GOOGLE_BOOKS in active) add(source(SourceKind.GOOGLE_BOOKS) { fetchGoogleBooks(POPULAR_GOOGLE_BOOKS_QUERY, page) })
                if (SourceKind.INTERNET_ARCHIVE in active) add(source(SourceKind.INTERNET_ARCHIVE) { fetchInternetArchive(POPULAR_IA_QUERY, page) })
                if (SourceKind.STANDARD_EBOOKS in active) add(source(SourceKind.STANDARD_EBOOKS) { fetchStandardEbooks(POPULAR_SE_QUERY, page) })
                if (SourceKind.GUTENDEX_AUSTRALIA in active) add(source(SourceKind.GUTENDEX_AUSTRALIA) { fetchGutenbergAustralia(POPULAR_PGA_QUERY, page) })
                if (SourceKind.MY_LIB in active) add(source(SourceKind.MY_LIB) { fetchMyLib(POPULAR_MY_LIB_QUERY, page) })
                // No "popular" route either; the blank-query guard makes it a no-op.
                if (SourceKind.ANNAS_ARCHIVE in active) add(source(SourceKind.ANNAS_ARCHIVE) { fetchAnnasArchive(POPULAR_ANNAS_ARCHIVE_QUERY, page) })
            })
        }

    override suspend fun getByCategory(
        category: Category,
        page: Int,
        sources: Set<SourceKind>
    ): CatalogPage = load(CacheKind.CATEGORY, category.id, page, sources) { active ->
        gather(page, buildList {
            if (SourceKind.GUTENDEX in active) add(source(SourceKind.GUTENDEX) { fetchGutendex(category.query, page) })
            if (SourceKind.OPEN_LIBRARY in active) add(source(SourceKind.OPEN_LIBRARY) { fetchOpenLibrary("subject:${category.query}", page) })
            if (SourceKind.GOOGLE_BOOKS in active) add(source(SourceKind.GOOGLE_BOOKS) { fetchGoogleBooks("subject:${category.query}", page) })
            if (SourceKind.INTERNET_ARCHIVE in active) add(source(SourceKind.INTERNET_ARCHIVE) { fetchInternetArchive(category.query, page) })
            if (SourceKind.STANDARD_EBOOKS in active) add(source(SourceKind.STANDARD_EBOOKS) { fetchStandardEbooks(category.query, page) })
            if (SourceKind.GUTENDEX_AUSTRALIA in active) add(source(SourceKind.GUTENDEX_AUSTRALIA) { fetchGutenbergAustralia(category.query, page) })
            if (SourceKind.MY_LIB in active) add(source(SourceKind.MY_LIB) { fetchMyLib(category.query, page) })
            if (SourceKind.ANNAS_ARCHIVE in active) add(source(SourceKind.ANNAS_ARCHIVE) { fetchAnnasArchive(category.query, page) })
            })
        }

    override suspend fun getBookDetails(id: String): CatalogBook? = withContext(dispatcher) {
        when {
            id.startsWith(GUTENDEX_PREFIX) -> id.removePrefix(GUTENDEX_PREFIX).toIntOrNull()?.let { bookId ->
                runSuspendCatching { gutendexApi.getBookById(bookId).toCatalogBook() }.getOrNull()
            }
            id.startsWith(OPEN_LIBRARY_PREFIX) -> id.removePrefix(OPEN_LIBRARY_PREFIX).let { workId ->
                runSuspendCatching { openLibraryApi.getWork(workId).toCatalogBook(workId) }.getOrNull()
            }
            id.startsWith(GOOGLE_BOOKS_PREFIX) -> id.removePrefix(GOOGLE_BOOKS_PREFIX).let { volumeId ->
                runSuspendCatching {
                    googleBooksApi.getVolume(volumeId, googleBooksApiKey).toCatalogBook()
                }.getOrNull()
            }
            id.startsWith(INTERNET_ARCHIVE_PREFIX) -> {
                val identifier = id.removePrefix(INTERNET_ARCHIVE_PREFIX)
                runSuspendCatching {
                    val item = internetArchiveApi.getMetadata(identifier)
                    val meta = item.metadata
                    CatalogBook(
                        id = id,
                        title = identifier, // Will be enriched from search results
                        authors = emptyList(),
                        source = SourceKind.INTERNET_ARCHIVE,
                        formats = listOf(
                            com.lexiread.domain.model.BookFormat(
                                com.lexiread.domain.model.FormatKind.EPUB,
                                "application/epub+zip",
                                "https://archive.org/download/$identifier"
                            )
                        ),
                        isPublicDomain = meta?.accessRestricted?.equals("true", ignoreCase = true) != true,
                        identifiers = com.lexiread.domain.model.BookIdentifiers()
                    )
                }.getOrNull()
            }
            id.startsWith(STANDARD_EBOOKS_PREFIX) -> null // SE details resolved from search results
            id.startsWith(PGA_PREFIX) -> null // PGA details resolved from search results
            id.startsWith(MY_LIB_PREFIX) -> null // MyLib details resolved from search results
            id.startsWith(ANNAS_ARCHIVE_PREFIX) -> null // Anna's Archive details resolved from search results
            else -> null
        }
    }

    override suspend fun downloadForReading(book: CatalogBook): Result<Book> = withContext(dispatcher) {
        runSuspendCatching {
            val edition = resolveReadableEdition(book)
            require(edition.canRead) {
                "No free, readable edition is available for '${book.title}'."
            }

            val domain = edition.toDomainBook()
            val local = bookRepository.getBookById(domain.id)
            if (local?.filePath?.let { java.io.File(it).isFile } == true) {
                return@runSuspendCatching local
            }
            val source = sources.firstOrNull { it.owns(domain) && it.canDownload(domain) }
                ?: throw UnsupportedOperationException(
                    "No source can supply the text of '${book.title}'."
                )

            val downloaded = source.downloadContent(domain.copy(isSaved = true))
            bookRepository.addBookToLibrary(downloaded)
            downloaded
        }
    }

    /**
     * An Open Library or Google Books record often carries a Project Gutenberg
     * id. Following it turns a metadata-only card into one the user can
     * actually read — this is the main payoff of merging the catalogues.
     */
    private suspend fun resolveReadableEdition(book: CatalogBook): CatalogBook {
        if (book.canRead) return book
        val gutenbergId = book.identifiers.gutenbergId ?: return book
        return runSuspendCatching { gutendexApi.getBookById(gutenbergId).toCatalogBook() }
            .onFailure { Log.w(TAG, "Could not resolve Gutenberg edition $gutenbergId", it) }
            .getOrNull()
            ?.takeIf { it.canRead }
            ?: book
    }

    // --- fetching -----------------------------------------------------------

    private suspend fun fetchGutendex(query: String, page: Int): CatalogPage {
        val response = gutendexApi.searchBooks(query = query, page = page)
        val books = response.results.orEmpty().map { it.toCatalogBook() }
        return CatalogPage(
            books = books,
            page = page,
            totalResults = response.count,
            hasMore = response.next != null
        )
    }

    /**
     * Gutendex's `sort` parameter is undocumented, so the page is also sorted
     * client-side. If the server ignores the parameter the result is still
     * ordered by popularity instead of by internal id.
     */
    private suspend fun fetchGutendexPopular(page: Int): CatalogPage {
        val response = gutendexApi.searchBooks(query = "", page = page, sort = "popular")
        val books = response.results.orEmpty()
            .map { it.toCatalogBook() }
            .sortedByDescending { it.downloadCount ?: 0 }
        return CatalogPage(
            books = books,
            page = page,
            totalResults = response.count,
            hasMore = response.next != null
        )
    }

    private suspend fun fetchOpenLibrary(query: String, page: Int): CatalogPage {
        val response = openLibraryApi.searchBooks(query = query, page = page)
        val books = response.docs.orEmpty().mapNotNull { it.toCatalogBook() }
        val total = response.numFound ?: books.size
        return CatalogPage(
            books = books,
            page = page,
            totalResults = total,
            hasMore = books.isNotEmpty() && page * OpenLibraryApi.DEFAULT_LIMIT < total
        )
    }

    private suspend fun fetchGoogleBooks(query: String, page: Int): CatalogPage {
        val startIndex = (page - 1) * GoogleBooksApi.DEFAULT_MAX_RESULTS
        val response = googleBooksApi.searchVolumes(
            query = query,
            startIndex = startIndex,
            apiKey = googleBooksApiKey
        )
        val books = response.items.orEmpty().mapNotNull { it.toCatalogBook() }
        val total = response.totalItems ?: books.size
        return CatalogPage(
            books = books,
            page = page,
            totalResults = total,
            hasMore = books.isNotEmpty() && startIndex + books.size < total
        )
    }

    private suspend fun fetchInternetArchive(query: String, page: Int): CatalogPage {
        val escaped = query.replace("\\", "\\\\").replace("\"", "\\\"")
        val searchQuery = "mediatype:texts AND format:EPUB AND (title:\"$escaped\" OR creator:\"$escaped\")"
        val response = internetArchiveApi.searchBooks(query = searchQuery, rows = IA_PAGE_SIZE, page = page)
        val books = response.response?.docs.orEmpty().mapNotNull { doc ->
            val identifier = doc.identifier?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val title = doc.title?.trim()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val author = when (val c = doc.creator) {
                is String -> c.trim().takeIf { it.isNotBlank() }
                is List<*> -> c.mapNotNull { it as? String }.joinToString(", ").trim()
                    .takeIf { it.isNotBlank() }
                else -> null
            } ?: "Unknown Author"
            CatalogBook(
                id = INTERNET_ARCHIVE_PREFIX + identifier,
                title = title,
                authors = listOf(com.lexiread.domain.model.Author(author)),
                coverUrl = "https://archive.org/services/img/$identifier",
                description = "Internet Archive edition",
                source = SourceKind.INTERNET_ARCHIVE,
                formats = listOf(
                    com.lexiread.domain.model.BookFormat(
                        com.lexiread.domain.model.FormatKind.EPUB,
                        "application/epub+zip",
                        "https://archive.org/download/$identifier"
                    )
                ),
                isPublicDomain = true,
                identifiers = com.lexiread.domain.model.BookIdentifiers()
            )
        }
        val total = response.response?.numFound ?: books.size
        return CatalogPage(
            books = books,
            page = page,
            totalResults = total,
            hasMore = books.isNotEmpty() && page * IA_PAGE_SIZE < total
        )
    }

    private suspend fun fetchStandardEbooks(query: String, page: Int = 1): CatalogPage =
        withContext(dispatcher) {
            val encoded = java.net.URLEncoder.encode(query, "UTF-8")
            val url = "https://standardebooks.org/feeds/atom/all?query=$encoded" +
                "&page=$page&per-page=$SE_PAGE_SIZE"
            // Closed explicitly: reading only byteStream() leaves the OkHttp
            // connection out of the pool until GC, and repeated paging then
            // exhausts it.
            val entries = standardEbooksApi.searchOpds(url).use { body ->
                com.lexiread.data.source.StandardEbooksBookSource.parseOpdsEntries(
                    body.byteStream()
                )
            }
            val books = entries.map { e ->
                CatalogBook(
                    id = STANDARD_EBOOKS_PREFIX + e.id,
                    title = e.title,
                    authors = e.author?.let { listOf(com.lexiread.domain.model.Author(it)) } ?: emptyList(),
                    coverUrl = e.coverUrl,
                    description = e.summary ?: "A Standard Ebooks edition.",
                    source = SourceKind.STANDARD_EBOOKS,
                    formats = listOf(
                        com.lexiread.domain.model.BookFormat(
                            com.lexiread.domain.model.FormatKind.EPUB,
                            "application/epub+zip",
                            e.epubUrl ?: "https://standardebooks.org/ebooks/${e.id.replace("~", "/")}"
                        )
                    ),
                    isPublicDomain = true,
                    identifiers = com.lexiread.domain.model.BookIdentifiers()
                )
            }
            CatalogPage(
                books = books,
                page = page,
                totalResults = books.size,
                hasMore = books.size >= SE_PAGE_SIZE
            )
        }

    /**
     * Runs every source concurrently. One catalogue failing degrades the result
     * set instead of failing the whole search; only a total failure propagates.
     */
    /** A fetch tied to the catalogue that produced it, so a failure can be named. */
    private class LabelledFetch(val label: String, val fetch: suspend () -> CatalogPage)

    private fun source(kind: SourceKind, fetch: suspend () -> CatalogPage) =
        LabelledFetch(kind.label, fetch)

    private suspend fun gather(page: Int, jobs: List<LabelledFetch>): CatalogPage {
        if (jobs.isEmpty()) return CatalogPage.empty(page)

        val results = coroutineScope {
            jobs.map { job ->
                async {
                    try {
                        Result.success(job.fetch())
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (error: Throwable) {
                        Result.failure(error)
                    }
                }
            }.awaitAll()
        }

        val pages = results.mapNotNull { it.getOrNull() }
        val failures = results.mapIndexedNotNull { index, result ->
            result.exceptionOrNull()?.let { jobs[index].label to it }
        }
        failures.forEach { (_, error) ->
            Log.w(TAG, "A book catalogue failed", error)
        }

        // A source behind a JavaScript browser check is not broken, it is
        // waiting for a browser. The URL travels with the page so the UI can
        // open a WebView on it and retry with the clearance cookie.
        val challengeUrl = failures.firstNotNullOfOrNull { (_, error) ->
            (error as? ChallengeRequiredException)?.url
        }

        if (pages.isEmpty()) {
            if (challengeUrl != null) {
                // Every source failed, but one of them only wants a browser
                // check: report the empty page with the check attached rather
                // than a dead "no catalogue could be reached".
                return CatalogPage(
                    books = emptyList(),
                    page = page,
                    totalResults = null,
                    hasMore = false,
                    challengeUrl = challengeUrl
                )
            }
            throw failures.firstOrNull()?.second
                ?: IOException("No book catalogue responded.")
        }

        return CatalogPage(
            // Readable editions first: a card the user can open is worth more
            // than a better-described one they cannot.
            books = CatalogDeduper.dedupe(pages.flatMap { it.books })
                .sortedWith(
                    compareByDescending<CatalogBook> { it.canRead }
                        .thenByDescending { it.downloadCount ?: 0 }
                ),
            page = page,
            totalResults = pages.mapNotNull { it.totalResults }.maxOrNull(),
            hasMore = pages.any { it.hasMore },
            // Names, not stack traces: the exception itself is in the log above.
            failedSources = failures.map { it.first },
            challengeUrl = challengeUrl
        )
    }

    private suspend fun fetchGutenbergAustralia(query: String, page: Int): CatalogPage =
        withContext(dispatcher) {
            val entries = PgaBookSource.parseIndex(pgaIndex())
            val q = query.trim().lowercase()
            val filtered = if (q.isBlank()) {
                entries
            } else {
                entries.filter { it.title.lowercase().contains(q) || it.author.lowercase().contains(q) }
            }
            val from = (page - 1) * PGA_PAGE_SIZE
            val to = (from + PGA_PAGE_SIZE).coerceAtMost(filtered.size)
            val pageEntries = if (from < filtered.size) filtered.subList(from, to) else emptyList()
            val books = pageEntries.map { e ->
                CatalogBook(
                    id = PGA_PREFIX + e.number,
                    title = e.title,
                    authors = listOf(com.lexiread.domain.model.Author(e.author)),
                    coverUrl = null,
                    description = null,
                    language = "en",
                    subjects = emptyList(),
                    source = SourceKind.GUTENDEX_AUSTRALIA,
                    formats = listOf(
                        BookFormat(
                            com.lexiread.domain.model.FormatKind.TXT,
                            "text/plain",
                            e.txtUrl ?: e.htmlUrl ?: "https://gutenberg.net.au/ebooks${e.number.take(2)}/${e.number}.txt"
                        )
                    ),
                    isPublicDomain = true,
                    identifiers = com.lexiread.domain.model.BookIdentifiers()
                )
            }
            CatalogPage(
                books = books,
                page = page,
                totalResults = filtered.size,
                hasMore = to < filtered.size
            )
        }

    /**
     * Fetches the PGA index once per session; later calls reuse the cached text.
     *
     * Sources are gathered concurrently on the IO dispatcher, so a plain field
     * would let two callers download and parse the index at the same time, and a
     * non-volatile write is not guaranteed to be visible to the other thread.
     */
    @Volatile
    private var pgaIndexCache: String? = null
    private val pgaIndexLock = kotlinx.coroutines.sync.Mutex()
    private suspend fun pgaIndex(): String {
        pgaIndexCache?.let { return it }
        return pgaIndexLock.withLock {
            pgaIndexCache?.let { return@withLock it }
            pgaApi.fetch(PGA_INDEX_URL).use { body ->
                body.byteStream().use { stream ->
                    val bytes = com.lexiread.core.util.TextEncoding.readCappedBytes(
                        stream,
                        MAX_PGA_INDEX_BYTES + 1
                    )
                    require(bytes.size <= MAX_PGA_INDEX_BYTES) {
                        "PGA index exceeds the ${MAX_PGA_INDEX_BYTES / (1024 * 1024)}MB limit."
                    }
                    com.lexiread.core.util.TextEncoding.decode(bytes)
                }
            }.also { pgaIndexCache = it }
        }
    }

    /**
     * Searches one MyLib mirror through the EAPI JSON endpoint.
     *
     * The HTML search pages sit behind a JS browser check that plain HTTP
     * clients cannot pass; `/eapi/book/search` answers the same mirrors
     * with JSON and needs no account for search, so it is the transport.
     * Mirrors are tried in order; anything but `success == 1` moves on.
     *
     * The blank-query guard matters: an empty message asks the site for its
     * whole catalogue, which is exactly what "Popular" would otherwise do on
     * every app start.
     */
    private suspend fun fetchMyLib(query: String, page: Int): CatalogPage =
        withContext(dispatcher) {
            if (query.isBlank()) return@withContext CatalogPage.empty(page)

            val hosts = (MyLibConfig.EAPI_HOSTS + MY_LIB_CONFIG.host + MY_LIB_CONFIG.fallbackHosts).distinct()
            var lastError: Throwable? = null

            for (host in hosts) {
                try {
                    val response = myLibEapiApi.search("https://$host/eapi/book/search", query, page)
                    if (response.success != 1) {
                        lastError = IOException("MyLib host $host answered success=0.")
                        continue
                    }
                    val entries = response.books.mapNotNull { it.toEntry(host) }

                    myLibSource()?.remember(entries)

                    return@withContext CatalogPage(
                        books = entries.map { entry ->
                            CatalogBook(
                                id = MY_LIB_PREFIX + entry.id,
                                title = entry.title,
                                authors = entry.author?.let { listOf(Author(it)) }
                                    ?: emptyList(),
                                coverUrl = entry.coverUrl,
                                description = entry.description,
                                language = entry.language,
                                subjects = emptyList(),
                                source = SourceKind.MY_LIB,
                                formats = entry.formats,
                                // Metadata-only: EAPI search answers anonymously
                                // but file download is JS-walled (GET on the `dl`
                                // link returns 503 "Checking your browser...",
                                // reader fetch-config returns 401 without a
                                // session — probed 2026-09-23). Advertising
                                // canRead=true shows a Read button that can only
                                // fail, so cards stay discoverable while the
                                // reader resolves readable editions elsewhere.
                                isPublicDomain = false,
                                publishedYear = entry.year,
                                identifiers = BookIdentifiers()
                            )
                        },
                        page = page,
                        totalResults = response.pagination?.total_items,
                        hasMore = response.pagination?.let { it.current < it.total_pages } ?: false
                    )
                    // Retrofit throws HttpException (a RuntimeException, not an
                    // IOException) on error statuses, and Moshi throws on a
                    // block page where JSON was expected. Either must move on
                    // to the next mirror rather than escape the loop.
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastError = e
                }
            }

            throw lastError ?: IOException("No book catalogue could be reached.")
        }

    /**
     * The same instance the download path uses, so the links seen here are the
     * ones [MyLibBookSource.downloadContent] finds later.
     */
    private fun myLibSource(): MyLibBookSource? =
        sources.filterIsInstance<MyLibBookSource>().firstOrNull()

    /**
     * Anna's Archive, scraped. The fetch-and-parse lives in
     * [AnnasArchiveBookSource]; this only maps the parsed rows into the
     * catalogue model, exactly as [fetchMyLib] does for My Library.
     *
     * The source is resolved from [sources] rather than injected as a second
     * reference, so the instance that downloads is the instance that parsed.
     * A missing source is an error, not an empty page: silently contributing
     * nothing would look like "no results".
     */
    private suspend fun fetchAnnasArchive(query: String, page: Int): CatalogPage =
        withContext(dispatcher) {
            if (query.isBlank()) return@withContext CatalogPage.empty(page)

            val source = sources.filterIsInstance<AnnasArchiveBookSource>().firstOrNull()
                ?: throw IOException("The Anna's Archive source is not configured.")

            val entries = source.searchEntries(query, page)
            CatalogPage(
                books = entries.map { it.toCatalogBook(source.config) },
                page = page,
                // The site reports no total; a full page is the only signal that
                // more exist, which is what `hasMore` means everywhere else.
                totalResults = null,
                hasMore = entries.size >= ANNAS_ARCHIVE_PAGE_SIZE
            )
        }

    // --- caching ------------------------------------------------------------

    /**
     * Offline-first: a fresh non-empty page always wins and refreshes the cache.
     * Only when the network yields nothing do we fall back to what was cached
     * before, so a dead connection shows the previous results rather than an
     * error screen.
     */
    private suspend fun load(
        kind: String,
        cacheQuery: String,
        page: Int,
        sources: Set<SourceKind>,
        fetch: suspend (Set<SourceKind>) -> CatalogPage
    ): CatalogPage = withContext(dispatcher) {
        val key = cacheKey(kind, cacheQuery, page, sources)
        val cached = runSuspendCatching { catalogCacheDao.get(key) }.getOrNull()
        val fresh = runSuspendCatching { RetryPolicy.retryWithBackoff { fetch(sources) } }.getOrNull()

        // Offline-first: a fresh non-empty page always wins and refreshes the
        // cache. When the fetch returns nothing, the cache is still served for
        // the *same* query (the cache key includes the query, so a different
        // query is never shown in its place), which keeps the app usable on a
        // flaky connection. Only a total fetch failure falls through to the
        // error below.
        if (fresh != null && fresh.books.isNotEmpty()) {
            writeCache(key, kind, cacheQuery, page, fresh)
            return@withContext fresh
        }

        // A source waiting for a browser check outranks the cached page: the
        // check has to be cleared before this query can be refreshed with it.
        if (fresh?.challengeUrl != null) return@withContext fresh

        val fallback = cached?.let { entry ->
            serializer.deserialize(entry.payload)?.let { books -> entry to books }
        }
        if (fallback != null && fallback.second.isNotEmpty()) {
            Log.w(TAG, "Serving cached catalogue page '$key'.")
            val (entry, books) = fallback
            return@withContext CatalogPage(books, entry.page, entry.totalResults, entry.hasMore)
        }

        if (fresh != null) return@withContext fresh

        throw IOException("No book catalogue could be reached.")
    }

    private suspend fun writeCache(
        key: String,
        kind: String,
        query: String,
        page: Int,
        page1: CatalogPage
    ) {
        runSuspendCatching {
            catalogCacheDao.insert(
                CatalogCacheEntity(
                    cacheKey = key,
                    kind = kind,
                    query = query,
                    page = page,
                    payload = serializer.serialize(page1.books),
                    totalResults = page1.totalResults,
                    hasMore = page1.hasMore,
                    timestamp = System.currentTimeMillis()
                )
            )
        }.onFailure { Log.w(TAG, "Could not cache catalogue page '$key'", it) }
    }

    private fun cacheKey(kind: String, query: String, page: Int, sources: Set<SourceKind>): String =
        buildString {
            append(kind).append('|')
            append(query.lowercase()).append('|')
            append(page).append('|')
            append(sources.map { it.name }.sorted().joinToString(","))
        }

    private companion object {
        const val TAG = "BooksRepository"
        const val GUTENDEX_PREFIX = "gutenberg_"
        const val OPEN_LIBRARY_PREFIX = "ol_"
        const val GOOGLE_BOOKS_PREFIX = "gb_"
        const val INTERNET_ARCHIVE_PREFIX = "ia_"
        const val STANDARD_EBOOKS_PREFIX = "se_"
        const val PGA_PREFIX = "pga_"
        const val MY_LIB_PREFIX = "mylib_"
        const val ANNAS_ARCHIVE_PREFIX = "annas_"
        const val PGA_INDEX_URL = "https://gutenberg.net.au/gutindex_aus.txt"
        const val POPULAR_CACHE_KEY = "popular"
        const val POPULAR_OPEN_LIBRARY_QUERY = "subject:fiction"
        const val POPULAR_GOOGLE_BOOKS_QUERY = "subject:fiction"
        const val POPULAR_IA_QUERY = "fiction"
        const val POPULAR_SE_QUERY = "fiction"
        const val POPULAR_PGA_QUERY = ""
        /** The site has no "popular" route, so it simply contributes nothing there. */
        const val POPULAR_MY_LIB_QUERY = ""
        /** Same: no popular route, and a blank query is rejected before any request. */
        const val POPULAR_ANNAS_ARCHIVE_QUERY = ""
        /** Rows the source keeps per page; a full page means "ask for more". */
        const val ANNAS_ARCHIVE_PAGE_SIZE = 50

        /**
         * Host, route, filters and selectors for the scraped catalogue. This is
         * the one thing to change when the site moves or restyles — the parser
         * itself never hardcodes any of it.
         */
        val MY_LIB_CONFIG = MyLibConfig.defaultConfig()

        const val IA_PAGE_SIZE = 20
        const val SE_PAGE_SIZE = 20
        const val PGA_PAGE_SIZE = 20
        const val MAX_PGA_INDEX_BYTES = 10L * 1024 * 1024

        /**
         * Plain, provider-neutral terms. Each fetch wraps them into the query
         * syntax its own API expects.
         */
        val DEFAULT_CATEGORIES = listOf(
            Category("fiction", "Fiction", "fiction"),
            Category("adventure", "Adventure", "adventure"),
            Category("detective", "Detective", "detective"),
            Category("romance", "Romance", "romance"),
            Category("science", "Science", "science"),
            Category("history", "History", "history"),
            Category("philosophy", "Philosophy", "philosophy"),
            Category("poetry", "Poetry", "poetry")
        )
    }
}

/** Cache-key namespace, so a search and a category browse never collide. */
private object CacheKind {
    const val SEARCH = "search"
    const val POPULAR = "popular"
    const val CATEGORY = "category"
}
