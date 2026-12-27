# Title and scope

Fix the 20 LexiRead audit findings. Preserve library records, document text and reading positions across updates, and make the catalog, cloud tools and release workflow report their actual results.

## Planning anchor

`CatalogViewModel.openDetails()` saves a fresh `Book` over a local copy. IDs also cross download, migration, bookmark and reader boundaries. This is a compatibility change affecting Room and Compose. Amend the partially outdated `code-review-hardening.md` for parser limits and reader state.

## Connected groups or observed existing logic

- Catalog and details: search jobs race; a metadata-only card is persisted before navigation. `BooksRepositoryImpl` and `BookRepositoryImpl` can download to the same path.
- Storage: `AppDatabase` treats four real Gutenberg IDs as seeds. `BookImporter` writes chapters separately from `LibraryViewModel`. `ReaderViewModel` re-inserts highlights and stores page-only bookmarks.
- Input and display: parsers can drop text, the reader retains previous chapters, and changing font alters page boundaries. Cloud cache errors escape the repository. CI computes a release tag after building.
- Validation: exercise Room migrations and rollback with Robolectric, parser fixtures and asynchronous ViewModel tests, then debug builds, lint and workflow checks. Device checks depend on available emulators.

## Use cases

### 1. Keep a library across updates and downloads (1–5, 17)
Catalog card --preview--> details --explicit save or read--> library entry

Implementation Logic:
Keep preview out of Room. Preserve user fields on re-save. Use a distinct download path and change cached chapters with the book transaction only after validation. Commit a new import together with its chapters; clean up new files on failure. Confirm deletion. Keep the original highlight ID and bounds on recolor.

### 2. Parse a readable document (6–7)
Document --check size and extract text--> [complete ordered chapters, explicit failure]

Input Validation And Contracts:
Reject empty and truncated content, keep existing limits, preserve source titles, line boundaries and FB2 verse. Test the last paragraph and invalid files.

### 3. Resume reading (8, 16, 19)
Saved location --load chapter and paginate--> page containing the saved offset

Implementation Logic:
Keep user rows in migrations 6→7 and 7→8. Add nullable `bookmarks.chapterIndex` in 8→9. New bookmarks use `scrollOffset` as chapter character offset. For existing bookmarks use page fallback and the old chapter label where unambiguous. Progress uses its existing offset and legacy page fallback. Bound chapter content, serialize final saves off the UI thread, filter library tabs from one flow. Label reader actions and improve small-text contrast.

### 4. Use current results (9, 11–15)
User action --validate current request and response--> [matching result, visible failure]

Implementation Logic:
Invalidate old searches and explanations; share edition availability rules in details and catalog. Cache failures are optional; reject incomplete AI data. Separate credential replacement from deletion. Document actual network recipients and consent.

### 5. Verify and publish the intended revision (10, 18, 20)
Event --validate publication flag, tag and SHA--> build and test --verify revision--> eligible assets

Validation:
Check manual and tag events without publishing, limit retries to infrastructure failures, retain reports and execute instrumented tests in CI. Remove unused Turbine and uncalled methods.

## Implementation checklist

1. [x] Map entry points, old specifications, tests and compatibility.
2. [x] Preserve Room data, transactional writes and verified file replacement (1–5).
3. [x] Correct parsers and import diagnostics (6–7).
4. [x] Correct reader, library, accessibility and deletion (8, 16–17, 19).
5. [x] Correct catalog previews, search and availability (1, 11–12).
6. [x] Correct settings, translation, explanations and policy (9, 13–15).
7. [x] Correct release workflow, CI coverage and cleanup (10, 18, 20).
8. [x] Verify regression suite, build, lint, diff and synchronize specs.

## Open questions

None blocking. No publishing, signing with release secrets or access to user data.

## Decision log

- The audit already traces the workflows; separate reverse documentation would duplicate it. The completeness and consistency checks include all 20 findings and the uncommitted Robolectric cache change.
- Keep ambiguous demo books: there is no reliable provenance field. Previously removed rows cannot be reconstructed. Keep the intentional removal of the retired vocabulary table.

## Local verification on 2026-12-27

- Offline Gradle debug build and test APK succeeded. All 285 JVM tests passed with no skips.
- Four AndroidJUnitRunner tests passed on the read-only Light_Phone emulator. ADB ran the APK directly because the offline Gradle cache lacked a UTP plugin. The launcher activity also cold-started successfully.
- Debug lint completed with zero errors and nine warnings about SDK and dependency versions, JavaScript in the challenge WebView and URI conversion.
- Workflow YAML and modified shell syntax passed local checks. Five simulated tag selections and four retry scenarios passed. No remote job, signing or publication was performed.
- The catalogue now uses a preview dialog. Saving a metadata-only card with a Gutenberg mapping uses that edition's ID. Legacy bookmarks without a recognizable label fall back to a page in the current chapter.
- Live network providers, TalkBack, physical devices and a signed release remain untested. Migration changes cannot restore previously deleted data.
