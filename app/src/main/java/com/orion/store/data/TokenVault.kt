package com.orion.store.data

import kotlinx.serialization.Serializable
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

@Serializable
data class EncryptedTokenBundle(
    val v: Int = 1,
    val iter: Int = TokenVault.ITERATIONS,
    val salt: String,
    val iv: String,
    val ct: String,
)

@Serializable
data class TokenPayload(
    val githubToken: String = "",
    val gitlabToken: String = "",
    val codebergToken: String = "",
    val repoTokens: Map<String, String> = emptyMap(),
    /** Tokens set on single Orbit apps, by the app's source URL. */
    val appTokens: Map<String, String> = emptyMap(),
)

/**
 * Encrypts and decrypts host/repository tokens inside identity backups using
 * PBKDF2WithHmacSHA256 + AES-256-GCM. Uses a pure-Kotlin Base64 codec so both
 * Android API 24 and JVM unit tests produce identical output.
 */
object TokenVault {
    const val ITERATIONS = 120_000
    private const val MIN_ITERATIONS = 10_000
    private const val MAX_ITERATIONS = 600_000
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val KEY_BITS = 256
    private const val TAG_BITS = 128

    fun hasTokens(s: Settings, orbit: List<OrbitApp> = emptyList()): Boolean =
        s.githubToken.isNotBlank() ||
            s.gitlabToken.isNotBlank() ||
            s.codebergToken.isNotBlank() ||
            s.repoTokens.any { (k, v) -> k.isNotBlank() && v.isNotBlank() } ||
            orbit.any { it.token.isNotBlank() }

    fun payloadOf(s: Settings, orbit: List<OrbitApp> = emptyList()): TokenPayload = TokenPayload(
        githubToken = s.githubToken.trim(),
        gitlabToken = s.gitlabToken.trim(),
        codebergToken = s.codebergToken.trim(),
        repoTokens = s.repoTokens.entries
            .filter { (k, v) -> k.isNotBlank() && v.isNotBlank() }
            .associate { (k, v) -> k.trim() to v.trim() },
        appTokens = appTokensOf(orbit),
    )

    private fun appTokensOf(orbit: List<OrbitApp>) = orbit.filter { it.token.isNotBlank() }.associate { it.url.trim() to it.token.trim() }

    /** Orbit apps as they may be written to a readable file: without their tokens. */
    fun withoutTokens(orbit: List<OrbitApp>): List<OrbitApp> = orbit.map { if (it.token.isEmpty()) it else it.copy(token = "") }

    /** Gives restored Orbit apps the tokens unlocked from the backup. A token only goes to the URL it was saved for. */
    fun applyAppTokens(orbit: List<OrbitApp>, tokens: Map<String, String>): List<OrbitApp> =
        orbit.map { o -> if (o.token.isNotBlank()) o else tokens[o.url.trim()]?.takeIf { it.isNotBlank() }?.let { o.copy(token = it) } ?: o }

    /** Restoring a backup without tokens must not wipe the ones already on this phone. */
    fun keepTokens(restored: List<OrbitApp>, current: List<OrbitApp>): List<OrbitApp> = applyAppTokens(restored, appTokensOf(current))

    fun encrypt(s: Settings, passphrase: String, orbit: List<OrbitApp> = emptyList()): EncryptedTokenBundle? {
        if (!hasTokens(s, orbit) || passphrase.isBlank()) return null
        val rng = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also(rng::nextBytes)
        val iv = ByteArray(IV_BYTES).also(rng::nextBytes)
        val key = deriveKey(passphrase, salt, ITERATIONS)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        val plain = json.encodeToString(TokenPayload.serializer(), payloadOf(s, orbit)).toByteArray(Charsets.UTF_8)
        val ct = cipher.doFinal(plain)
        return EncryptedTokenBundle(
            v = 1,
            iter = ITERATIONS,
            salt = b64Encode(salt),
            iv = b64Encode(iv),
            ct = b64Encode(ct),
        )
    }

    fun decrypt(bundle: EncryptedTokenBundle, passphrase: String): TokenPayload {
        require(passphrase.isNotBlank()) { "Passphrase is required" }
        require(bundle.v == 1) { "Unsupported token vault version" }
        require(bundle.iter in MIN_ITERATIONS..MAX_ITERATIONS) { "Invalid iteration count" }
        val salt = b64Decode(bundle.salt)
        val iv = b64Decode(bundle.iv)
        val ct = b64Decode(bundle.ct)
        require(salt.size == SALT_BYTES && iv.size == IV_BYTES && ct.size >= TAG_BITS / 8) { "Malformed encrypted token payload" }
        val key = deriveKey(passphrase, salt, bundle.iter)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        val plain = cipher.doFinal(ct)
        return json.decodeFromString(TokenPayload.serializer(), String(plain, Charsets.UTF_8))
    }

    fun applyTokens(s: Settings, p: TokenPayload): Settings {
        val mergedRepo = LinkedHashMap(s.repoTokens)
        p.repoTokens.forEach { (k, v) -> if (k.isNotBlank() && v.isNotBlank()) mergedRepo[k.trim()] = v.trim() }
        return s.copy(
            githubToken = p.githubToken.trim().ifEmpty { s.githubToken },
            gitlabToken = p.gitlabToken.trim().ifEmpty { s.gitlabToken },
            codebergToken = p.codebergToken.trim().ifEmpty { s.codebergToken },
            repoTokens = mergedRepo,
        )
    }

    private fun deriveKey(passphrase: String, salt: ByteArray, iter: Int): SecretKeySpec {
        val chars = passphrase.toCharArray()
        val spec = PBEKeySpec(chars, salt, iter, KEY_BITS)
        return try {
            val encoded = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            SecretKeySpec(encoded, "AES")
        } finally {
            spec.clearPassword()
            chars.fill('\u0000')
        }
    }

    private const val B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    internal fun b64Encode(data: ByteArray): String {
        val out = StringBuilder(((data.size + 2) / 3) * 4)
        var i = 0
        while (i < data.size) {
            val b0 = data[i].toInt() and 0xFF
            val has1 = i + 1 < data.size
            val has2 = i + 2 < data.size
            val b1 = if (has1) data[i + 1].toInt() and 0xFF else 0
            val b2 = if (has2) data[i + 2].toInt() and 0xFF else 0
            val n = (b0 shl 16) or (b1 shl 8) or b2
            out.append(B64[(n ushr 18) and 0x3F])
            out.append(B64[(n ushr 12) and 0x3F])
            out.append(if (has1) B64[(n ushr 6) and 0x3F] else '=')
            out.append(if (has2) B64[n and 0x3F] else '=')
            i += 3
        }
        return out.toString()
    }

    internal fun b64Decode(raw: String): ByteArray {
        val s = raw.filterNot { it.isWhitespace() }
        require(s.isNotEmpty() && s.length % 4 == 0) { "Invalid base64 length" }
        fun idx(c: Char): Int = when (c) {
            in 'A'..'Z' -> c - 'A'
            in 'a'..'z' -> c - 'a' + 26
            in '0'..'9' -> c - '0' + 52
            '+' -> 62
            '/' -> 63
            else -> throw IllegalArgumentException("Invalid base64 char")
        }
        val pad = when {
            s.endsWith("==") -> 2
            s.endsWith("=") -> 1
            else -> 0
        }
        val out = ByteArray((s.length / 4) * 3 - pad)
        var i = 0
        var o = 0
        while (i < s.length) {
            val c0 = idx(s[i])
            val c1 = idx(s[i + 1])
            val c2 = if (s[i + 2] == '=') 0 else idx(s[i + 2])
            val c3 = if (s[i + 3] == '=') 0 else idx(s[i + 3])
            val n = (c0 shl 18) or (c1 shl 12) or (c2 shl 6) or c3
            if (o < out.size) out[o++] = (n ushr 16).toByte()
            if (o < out.size) out[o++] = (n ushr 8).toByte()
            if (o < out.size) out[o++] = n.toByte()
            i += 4
        }
        return out
    }
}
