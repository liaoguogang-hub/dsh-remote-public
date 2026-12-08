package com.dsh.remote.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Host-identity pin.
 *
 * This policy decides whether the phone is talking to the computer the user approved. It is the
 * public build's answer to the question DSH Go answers with a cryptographic pin
 * (`PEER_IDENTITY_MISMATCH`): if the URL starts reaching a different Host, the user has to be
 * told BEFORE prompts and files flow to it.
 *
 * The fingerprint here is the Host's authority (host:port), not a public key — see
 * [HostIdentity] for why that is a weaker guarantee and how the UI is worded accordingly.
 */
class HostIdentityPolicyTest {

    private val health = """
        {"ok":true,"service":"dsh-remote-bridge","pid":30580,"runtime":"electron",
         "relay":"https://43.143.76.55:10443","pairing":true,"bridgePort":6380,
         "authority":"127.0.0.1:1815","upstreamPort":1461}
    """.trimIndent()

    // --- authority extraction ---------------------------------------------------------------

    @Test
    fun `authority is read from the health payload`() {
        assertEquals("127.0.0.1:1815", HostIdentityPolicy.authorityFromHealth(health))
    }

    @Test
    fun `a health payload without an authority yields null`() {
        assertNull(HostIdentityPolicy.authorityFromHealth("""{"ok":true,"pid":1}"""))
    }

    @Test
    fun `a non-json health payload yields null instead of throwing`() {
        assertNull(HostIdentityPolicy.authorityFromHealth("<html>not json</html>"))
        assertNull(HostIdentityPolicy.authorityFromHealth(null))
        assertNull(HostIdentityPolicy.authorityFromHealth(""))
    }

    @Test
    fun `an authority that is not a host-port is refused`() {
        // A URL or a path means we are talking to something that is not the bridge.
        assertNull(HostIdentityPolicy.authorityFromHealth("""{"authority":"https://x/y"}"""))
        assertNull(HostIdentityPolicy.authorityFromHealth("""{"authority":"/api"}"""))
        assertNull(HostIdentityPolicy.authorityFromHealth("""{"authority":"hostonly"}"""))
    }

    // --- token payload ---------------------------------------------------------------------

    @Test
    fun `authority is read from a launch token payload`() {
        // The payload of the token we saw live: {"version":1,"authority":"127.0.0.1:1815",...}
        val token = "dsh-auth-f34-tBn8ecQIR1mTIruysXwQzf5Sw92V30F4BXH_RGQ=v1." +
            "eyJ2ZXJzaW9uIjoxLCJhdXRob3JpdHkiOiIxMjcuMC4wLjE6MTgxNSIsImlzc3VlZEF0IjoxNzk1MjUwNTA3MDg3LCJleHBpcmVzQXQiOjE3OTc4NDI1MDcwODd9"
        assertEquals("127.0.0.1:1815", HostIdentityPolicy.authorityFromToken(token))
    }

    @Test
    fun `a whole connect link is accepted`() {
        val link = "https://43.143.76.55:10443/connect?token=dsh-auth-f34-x=v1." +
            "eyJ2ZXJzaW9uIjoxLCJhdXRob3JpdHkiOiIxMjcuMC4wLjE6MTgxNSJ9"
        assertEquals("127.0.0.1:1815", HostIdentityPolicy.authorityFromToken(link))
    }

    @Test
    fun `a token that is not in the expected shape yields null`() {
        assertNull(HostIdentityPolicy.authorityFromToken(null))
        assertNull(HostIdentityPolicy.authorityFromToken(""))
        assertNull(HostIdentityPolicy.authorityFromToken("just-a-token"))
    }

    // --- the decision ----------------------------------------------------------------------

    @Test
    fun `an unseen host is a first use`() {
        val v = HostIdentityPolicy.verify("127.0.0.1:1815", known = null, url = "https://x")
        assertTrue(v is IdentityVerdict.FirstUse)
        assertEquals("127.0.0.1:1815", (v as IdentityVerdict.FirstUse).identity.authority)
    }

    @Test
    fun `the same host is known`() {
        val v = HostIdentityPolicy.verify("127.0.0.1:1815", known = "127.0.0.1:1815", url = "https://x")
        assertTrue(v is IdentityVerdict.Known)
    }

    @Test
    fun `a different host is a change`() {
        val v = HostIdentityPolicy.verify("127.0.0.1:9999", known = "127.0.0.1:1815", url = "https://x")
        assertTrue(v is IdentityVerdict.Changed)
        assertEquals("127.0.0.1:1815", (v as IdentityVerdict.Changed).previousAuthority)
        assertEquals("127.0.0.1:9999", v.identity.authority)
    }

    @Test
    fun `a blank authority is unknown, not a change`() {
        // No identity available must not masquerade as "the host changed".
        assertTrue(HostIdentityPolicy.verify(null, "127.0.0.1:1815", "https://x") is IdentityVerdict.Unknown)
        assertTrue(HostIdentityPolicy.verify("", "127.0.0.1:1815", "https://x") is IdentityVerdict.Unknown)
    }

    @Test
    fun `an empty known value is a first use, not a change`() {
        // "" means "never pinned", not "pinned to nothing".
        assertTrue(HostIdentityPolicy.verify("127.0.0.1:1815", "", "https://x") is IdentityVerdict.FirstUse)
    }

    // --- fingerprint -----------------------------------------------------------------------

    @Test
    fun `the fingerprint is stable for the same authority`() {
        val a = HostIdentity("127.0.0.1:1815", "https://x").fingerprint
        val b = HostIdentity("127.0.0.1:1815", "https://other").fingerprint
        assertEquals(a, b)
    }

    @Test
    fun `different authorities get different fingerprints`() {
        val a = HostIdentity("127.0.0.1:1815", "https://x").fingerprint
        val b = HostIdentity("127.0.0.1:9999", "https://x").fingerprint
        assertNotEquals(a, b)
    }

    @Test
    fun `the fingerprint is six readable groups`() {
        val f = HostIdentity("127.0.0.1:1815", "https://x").fingerprint
        assertEquals(6, f.split(" ").size)
        assertTrue(f.all { it.isDigit() || it in 'A'..'F' || it == ' ' })
    }

    @Test
    fun `sha256 hex is the standard digest`() {
        // Known vector: sha256("abc") = ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            HostIdentityPolicy.sha256Hex("abc"),
        )
    }
}
