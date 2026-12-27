# LexiRead Privacy Policy

You can read local books offline. Network use depends on the features you use.

## Cloud word lookups (off by default)

With your consent, tapping a word can send it to api.dictionaryapi.dev for
definitions. For translation, if an API key is configured, the app may send
the word to your selected AI provider automatically, even without tapping
AI explain. Translation can also send the word and target language to
api.mymemory.translated.net. AI explain sends the selection and up to 500
characters of surrounding text to the selected provider (Google Gemini,
OpenAI, Anthropic Claude or DeepSeek).

Pronunciation uses the Android text-to-speech engine. Depending on the
engine and voice, it may send the spoken text to its network service.

## Online catalogue

Opening the catalogue can contact multiple sources by default. Searches,
cover requests and downloads may send queries, book identifiers and network
metadata to Project Gutenberg, Gutenberg Australia, Open Library, Internet
Archive, Standard Ebooks, Google Books, Anna?s Archive, My Library and
their file or image hosts. Browser checks may set cookies. The cloud word
lookup switch does not disable catalogue requests.

## Your control

- First word tap shows a consent dialog (Allow / Stay offline).
- `Settings → Privacy & Cloud Lookups` toggles cloud lookups anytime.
- API keys you enter in Settings are stored only on your device
  (encrypted with AES-256-GCM, key in Android Keystore) and are sent only
  to the official API of the selected provider.

## Play Data Safety (for the release checklist)

- Collected: user-entered API keys (stored on device), selected words and context
  (transmitted to the services above only with consent), search queries.
- Shared: with the API providers listed above, only while the feature is on.
- No data is sold. No advertising SDKs.
