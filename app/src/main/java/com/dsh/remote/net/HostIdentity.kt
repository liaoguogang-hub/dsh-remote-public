package com.dsh.remote.net

import org.json.JSONObject

/**
 * Identity of a DSH Host, as this app remembers it.
 *
 * WHY THIS EXISTS — the lesson comes from DSH Go, which refuses to reuse a Host whose key
 * changed:
 *
 *   > A changed key always fails closed with `PEER_IDENTITY_MISMATCH`, before any socket is opened.
 *
 * The failure it prevents is concrete for a public build: the phone holds a launch token for
 * "my computer". If that token is later served by a DIFFERENT computer — a reinstalled Host with
 * a new authority, a rogue bridge that grabbed the same tunnel URL — the phone would silently
 * connect to it and start sending the user's prompts, credentials and files to a stranger.
 *
 * WHAT THE FINGERPRINT IS. The Host's `authority` — the host:port that issued the token. It
 * comes from `/_dsh-remote/health` and is also embedded in the token payload
 * (`{"version":1,"authority":"…","issuedAt":…,"expiresAt":…}`). It is NOT a cryptographic
 * identity: it names the Host, it does not prove the Host. DSH Go pins an X25519 public key and
 * gets a real guarantee; this Host does not expose one, so the guarantee here is narrower and
 * the UI says so.
 *
 * The fingerprint is stored per (url, mode) pair, because one phone legitimately talks to
 * several Hosts: the LAN bridge and the public tunnel are usually the same computer but can be
 * different ones.
 */
data class HostIdentity(
    /** The Host's authority, e.g. `127.0.0.1:1815`. */
    val authority: String,
    /** Where it was first seen, for the confirmation prompt. */
    val url: String,
) {
    /**
     * A short, human-checkable form.
     *
     * Six hex groups is enough to notice a different machine while staying readable on a phone
     * screen. It is deliberately NOT presented as a security guarantee — see [HostIdentity].
     */
    val fingerprint: String
        get() {
            val digest = HostIdentityPolicy.sha256Hex(authority)
            return digest.uppercase().chunked(4).take(6).joinToString(" ")
        }
}

/** What the app should do about the Host it just reached. */
sealed class IdentityVerdict {
    /** First contact with this Host: show [HostIdentity.fingerprint] and ask. */
    data class FirstUse(val identity: HostIdentity) : IdentityVerdict()

    /** Same Host as before. */
    data class Known(val identity: HostIdentity) : IdentityVerdict()

    /**
     * The authority CHANGED.
     *
     * This is the case that must never pass silently: it means the URL now reaches a different
     * Host than the one the user approved.
     */
    data class Changed(val identity: HostIdentity, val previousAuthority: String) : IdentityVerdict()

    /** The Host did not tell us who it is; we cannot pin anything. */
    data object Unknown : IdentityVerdict()
}

/**
 * Decides whether a Host is one the user has already approved.
 *
 * Pure and side-effect free so the policy is unit-testable: the store is passed in and returned,
 * never mutated here.
 */
object HostIdentityPolicy {

    /**
     * Extract the authority from a `/_dsh-remote/health` payload.
     *
     * @return the authority, or null when the payload does not carry one (an older bridge, or a
     *   different service on that port).
     */
    fun authorityFromHealth(healthJson: String?): String? {
        if (healthJson.isNullOrBlank()) return null
        val obj = runCatching { JSONObject(healthJson) }.getOrNull() ?: return null
        val authority = obj.optString("authority").trim()
        if (authority.isEmpty()) return null
        // An authority is host:port. Anything else (a URL, a path) means we are not talking to
        // the bridge we think we are.
        return authority.takeIf { it.contains(':') && !it.contains("://") && !it.contains('/') }
    }

    /**
     * Extract the authority from a launch token.
     *
     * The token's payload carries the issuing authority, which lets the app show a fingerprint
     * BEFORE the first authenticated request — useful when the bridge is unreachable but the
     * token came from that same computer.
     *
     * @return the authority, or null when the token is not in the expected shape.
     */
    fun authorityFromToken(token: String?): String? {
        if (token.isNullOrBlank()) return null
        // Accept both the bare token and a whole `…/connect?token=…` line.
        val raw = token.substringAfter("token=", token).trim()
        val payload = raw.substringAfter("=v1.", "")
        if (payload == raw) return null
        return runCatching {
            val json = String(java.util.Base64.getUrlDecoder().decode(padBase64(payload)))
            JSONObject(json).optString("authority").trim().ifEmpty { null }
        }.getOrNull()
    }

    /**
     * Compare a freshly reached Host against what we remembered.
     *
     * @param known the authority remembered for this (url, mode), or null when this is the first
     *   time we reach this Host.
     */
    fun verify(
        authority: String?,
        known: String?,
        url: String,
    ): IdentityVerdict {
        if (authority.isNullOrBlank()) return IdentityVerdict.Unknown
        val identity = HostIdentity(authority, url)
        if (known.isNullOrBlank()) return IdentityVerdict.FirstUse(identity)
        return if (known == authority) {
            IdentityVerdict.Known(identity)
        } else {
            IdentityVerdict.Changed(identity, known)
        }
    }

    private fun padBase64(s: String): String = when (s.length % 4) {
        0 -> s
        2 -> s + "=="
        3 -> s + "="
        else -> s
    }

    /** Lowercase hex SHA-256, computed without JCA so it is testable on the JVM. */
    internal fun sha256Hex(input: String): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        return md.digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
}
