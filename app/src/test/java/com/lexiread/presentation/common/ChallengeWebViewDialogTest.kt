package com.lexiread.presentation.common

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The browser check Anna's Archive answers with.
 *
 * The site sits behind DDoS-Guard, whose page is neither Cloudflare's "Just a
 * moment…" nor the site's own content, so the dialog has to recognise it
 * before it can tell "the check is still running" from "the check passed".
 */
class ChallengeWebViewDialogTest {

    @Test
    fun `recognises the ddos guard challenge page`() {
        assertTrue(isChallengePage("DDoS-Guard", ""))
        // The heading element is the reliable marker: the title is localised.
        assertTrue(isChallengePage("Whatever it is called", "ddg"))
    }

    @Test
    fun `recognises the cloudflare challenge page`() {
        assertTrue(isChallengePage("Just a moment...", ""))
        assertTrue(isChallengePage("Attention Required! | Cloudflare", ""))
    }

    @Test
    fun `a real page is not a challenge`() {
        assertFalse(isChallengePage("Search: dickens - Anna's Archive", ""))
        assertFalse(isChallengePage("", ""))
    }

    // --- navigation allow-list -------------------------------------------
    //
    // The dialog holds the source's session cookies and tells the user to log in
    // if asked, so an unrestricted hop is a credential-phishing surface.

    @Test
    fun `the check's own host and its subdomains are allowed`() {
        assertTrue(isTrustedNavigation("annas-archive.gl", "annas-archive.gl"))
        assertTrue(isTrustedNavigation("www.annas-archive.gl", "annas-archive.gl"))
        assertTrue(isTrustedNavigation("login.zlib.bz", "zlib.bz"))
    }

    @Test
    fun `the challenge providers are allowed`() {
        assertTrue(isTrustedNavigation("challenges.cloudflare.com", "zlib.bz"))
        assertTrue(isTrustedNavigation("cloudflare.com", "zlib.bz"))
        assertTrue(isTrustedNavigation("ddos-guard.net", "annas-archive.gl"))
    }

    @Test
    fun `an unrelated host is refused`() {
        assertFalse(isTrustedNavigation("evil.example", "annas-archive.gl"))
        // The lookalike case: a suffix match on the label boundary, not on the
        // string, so this must not be treated as a subdomain of the source.
        assertFalse(isTrustedNavigation("annas-archive.gl.evil.example", "annas-archive.gl"))
        assertFalse(isTrustedNavigation("zlib.bz.phish.example", "zlib.bz"))
    }

    @Test
    fun `a missing target host is refused`() {
        assertFalse(isTrustedNavigation(null, "annas-archive.gl"))
        assertFalse(isTrustedNavigation("", "annas-archive.gl"))
    }

    @Test
    fun `a shared public or private suffix does not establish site identity`() {
        assertTrue(isTrustedNavigation("login.books.co.uk", "www.books.co.uk"))
        assertFalse(isTrustedNavigation("other.co.uk", "books.co.uk"))
        assertFalse(isTrustedNavigation("other.github.io", "books.github.io"))
    }

    @Test
    fun `navigation requires an initial host and only exact matches work without a site`() {
        assertFalse(isTrustedNavigation("anything.example", null))
        assertFalse(isTrustedNavigation("anything.example", ""))
        assertTrue(isTrustedNavigation("localhost", "localhost"))
        assertFalse(isTrustedNavigation("other", "localhost"))
        assertFalse(isTrustedNavigation("books.co.uk", "co.uk"))
    }
}
