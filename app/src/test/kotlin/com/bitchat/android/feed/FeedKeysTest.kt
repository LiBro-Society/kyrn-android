package com.bitchat.android.feed

import com.bitchat.android.nostr.NostrCrypto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Uses throwaway keys generated in the test and the public NIP-19 sample values. */
class FeedKeysTest {
    private val nip19NsecHex = "67dea2ed018072d675f5415ecfaed7d2597555e202d85b3d65ea4e58d2d92ffa"
    private val nip19Nsec = "nsec1vl029mgpspedva04g90vltkh6fvh240zqtv9k0t9af8935ke9laqsnlfe5"
    private val nip19NpubHex = "7e7e9c42a91bfef19fa929e5fda1b72e0ebc1a4c1141673e2794234d86addf4e"
    private val nip19Npub = "npub10elfcs4fr0l0r8af98jlmgdh9c8tcxjvz9qkw038js35mp4dma8qzvjptg"

    private fun ok(r: FeedKeys.ParseResult) = r as FeedKeys.ParseResult.Ok
    private fun problem(r: FeedKeys.ParseResult) = (r as FeedKeys.ParseResult.Error).problem

    @Test fun nsecSampleDecodesToKnownHex() {
        assertEquals(nip19NsecHex, ok(FeedKeys.parsePrivateKey(nip19Nsec)).privateKeyHex)
    }

    @Test fun exportEncodesKnownSamples() {
        assertEquals(nip19Nsec, FeedKeys.nsecOf(nip19NsecHex))
        assertEquals(nip19Npub, FeedKeys.npubOf(nip19NpubHex))
    }

    @Test fun generatedKeyRoundTripsThroughNsecAndHex() {
        repeat(5) {
            val (priv, pub) = NostrCrypto.generateKeyPair()
            val viaNsec = ok(FeedKeys.parsePrivateKey(FeedKeys.nsecOf(priv)))
            val viaHex = ok(FeedKeys.parsePrivateKey(priv))
            assertEquals(priv, viaNsec.privateKeyHex)
            assertEquals(pub, viaNsec.publicKeyHex)
            assertEquals(viaNsec, viaHex)
            assertEquals(pub, (FeedKeys.parsePublicKey(FeedKeys.npubOf(pub)) as FeedKeys.PublicParseResult.Ok).publicKeyHex)
        }
    }

    @Test fun acceptsWhitespacePrefixAndUpperCase() {
        assertEquals(nip19NsecHex, ok(FeedKeys.parsePrivateKey("  nostr:$nip19Nsec \n")).privateKeyHex)
        assertEquals(nip19NsecHex, ok(FeedKeys.parsePrivateKey(nip19Nsec.uppercase())).privateKeyHex)
        assertEquals(nip19NsecHex, ok(FeedKeys.parsePrivateKey(nip19NsecHex.uppercase())).privateKeyHex)
    }

    @Test fun rejectsMixedCaseBadChecksumAndWrongType() {
        val mixed = nip19Nsec.take(10).uppercase() + nip19Nsec.drop(10)
        assertEquals(FeedKeys.Problem.NOT_A_KEY, problem(FeedKeys.parsePrivateKey(mixed)))
        val bad = nip19Nsec.dropLast(1) + (if (nip19Nsec.last() == 'q') 'p' else 'q')
        assertEquals(FeedKeys.Problem.NOT_A_KEY, problem(FeedKeys.parsePrivateKey(bad)))
        assertEquals(FeedKeys.Problem.PUBLIC_KEY_GIVEN, problem(FeedKeys.parsePrivateKey(nip19Npub)))
        assertEquals(FeedKeys.Problem.NOT_A_KEY, problem(FeedKeys.parsePrivateKey("hello")))
        assertEquals(FeedKeys.Problem.EMPTY, problem(FeedKeys.parsePrivateKey("   ")))
        assertEquals(FeedKeys.Problem.ENCRYPTED_KEY, problem(FeedKeys.parsePrivateKey("ncryptsec1qqqq")))
        assertEquals(FeedKeys.Problem.NOT_A_KEY, problem(FeedKeys.parsePrivateKey(nip19NsecHex.dropLast(2))))
    }

    @Test fun rejectsOutOfRangeKeys() {
        assertEquals(FeedKeys.Problem.INVALID_KEY, problem(FeedKeys.parsePrivateKey("0".repeat(64))))
        assertEquals(FeedKeys.Problem.INVALID_KEY, problem(FeedKeys.parsePrivateKey("f".repeat(64))))
    }

    @Test fun publicKeyParsingRejectsSecretKeys() {
        assertTrue(FeedKeys.parsePublicKey(nip19Nsec) is FeedKeys.PublicParseResult.Error)
        assertTrue(FeedKeys.parsePublicKey("nope") is FeedKeys.PublicParseResult.Error)
        assertEquals(nip19NpubHex, (FeedKeys.parsePublicKey(nip19Npub) as FeedKeys.PublicParseResult.Ok).publicKeyHex)
    }

    @Test fun shortNpubKeepsStartAndEnd() {
        val s = FeedKeys.shortNpub(nip19NpubHex)
        assertTrue(s.startsWith("npub10elfc"))
        assertTrue(s.endsWith(nip19Npub.takeLast(6)))
        assertTrue(s.contains("…"))
    }
}
