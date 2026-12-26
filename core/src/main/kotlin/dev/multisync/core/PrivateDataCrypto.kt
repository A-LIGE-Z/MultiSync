package dev.multisync.core

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import org.bouncycastle.jce.provider.BouncyCastleProvider

/**
 * Streaming chunked AES-256-GCM encryption for private-data archives (`MSENC1` format).
 *
 * Wire layout:
 * - 6 bytes: ASCII magic `"MSENC1"`
 * - 16 bytes: PBKDF2-HMAC-SHA256 salt
 * - 8 bytes: random nonce prefix (combined with 4-byte big-endian chunk index -> 12-byte GCM IV)
 * - Repeated chunks until EOF:
 *   - 4 bytes: plaintext/ciphertext payload length (`int`, <= 64 KiB + 16 tag bytes)
 *   - 1 byte: flags (`1` = final chunk, `0` = intermediate chunk)
 *   - N bytes: AES-256-GCM ciphertext + 16-byte authentication tag (AAD = magic || chunkIndex || flags)
 */
object PrivateDataCrypto {
    private val MAGIC = "MSENC1".toByteArray(Charsets.US_ASCII)
    private const val SALT_BYTES = 16
    private const val NONCE_PREFIX_BYTES = 8
    private const val CHUNK_PLAIN_BYTES = 64 * 1024
    private const val GCM_TAG_BYTES = 16
    private const val KDF_ITERATIONS = 100_000

    fun isEncryptedArchive(file: File): Boolean {
        if (!file.isFile || file.length() < MAGIC.size + SALT_BYTES + NONCE_PREFIX_BYTES) return false
        return runCatching {
            file.inputStream().use { input ->
                val header = ByteArray(MAGIC.size)
                input.read(header) == MAGIC.size && header.contentEquals(MAGIC)
            }
        }.getOrDefault(false)
    }

    fun encryptFile(input: File, output: File, password: CharArray) {
        require(password.size in 4..1024) { "加密密码需为 4～1024 个字符" }
        require(input.isFile) { "待加密归档不存在" }
        val random = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        val noncePrefix = ByteArray(NONCE_PREFIX_BYTES).also(random::nextBytes)
        val key = deriveKey(password, salt)
        try {
            val secretKey = SecretKeySpec(key, "AES")
            input.inputStream().buffered(CHUNK_PLAIN_BYTES).use { src ->
                DataOutputStream(output.outputStream().buffered(CHUNK_PLAIN_BYTES)).use { dst ->
                    dst.write(MAGIC)
                    dst.write(salt)
                    dst.write(noncePrefix)
                    val current = ByteArray(CHUNK_PLAIN_BYTES)
                    val lookahead = ByteArray(1)
                    var chunkIndex = 0
                    var pendingByte = src.read()
                    while (true) {
                        checkCancellation()
                        var filled = 0
                        if (pendingByte >= 0) {
                            current[filled++] = pendingByte.toByte()
                            pendingByte = -1
                        }
                        while (filled < CHUNK_PLAIN_BYTES) {
                            val n = src.read(current, filled, CHUNK_PLAIN_BYTES - filled)
                            if (n < 0) break
                            filled += n
                        }
                        val nextRead = if (filled == CHUNK_PLAIN_BYTES) src.read(lookahead, 0, 1) else -1
                        val isFinal = nextRead < 0
                        if (nextRead == 1) pendingByte = lookahead[0].toInt() and 0xFF
                        val flag: Byte = if (isFinal) 1 else 0
                        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                        cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(128, buildIv(noncePrefix, chunkIndex)))
                        cipher.updateAAD(buildAad(chunkIndex, flag))
                        val encrypted = cipher.doFinal(current, 0, filled)
                        dst.writeInt(encrypted.size)
                        dst.writeByte(flag.toInt())
                        dst.write(encrypted)
                        if (isFinal) break
                        chunkIndex++
                    }
                    dst.flush()
                }
            }
        } catch (e: Throwable) {
            output.delete()
            throw e
        } finally {
            key.fill(0)
        }
    }

    fun decryptFile(input: File, output: File, password: CharArray) {
        require(password.isNotEmpty()) { "请输入私有目录归档解密密码" }
        require(input.isFile) { "待解密归档不存在" }
        var key: ByteArray? = null
        try {
            DataInputStream(input.inputStream().buffered(CHUNK_PLAIN_BYTES)).use { src ->
                val magic = ByteArray(MAGIC.size)
                src.readFully(magic)
                require(magic.contentEquals(MAGIC)) { "归档加密头格式不受支持" }
                val salt = ByteArray(SALT_BYTES).also(src::readFully)
                val noncePrefix = ByteArray(NONCE_PREFIX_BYTES).also(src::readFully)
                val derived = deriveKey(password, salt).also { key = it }
                val secretKey = SecretKeySpec(derived, "AES")
                output.outputStream().buffered(CHUNK_PLAIN_BYTES).use { dst ->
                    var chunkIndex = 0
                    while (true) {
                        checkCancellation()
                        val cipherLen = src.readInt()
                        require(cipherLen in GCM_TAG_BYTES..(CHUNK_PLAIN_BYTES + GCM_TAG_BYTES)) {
                            "加密归档分块长度异常"
                        }
                        val flag = src.readByte()
                        require(flag == 0.toByte() || flag == 1.toByte()) { "加密归档分块标志无效" }
                        val ciphertext = ByteArray(cipherLen).also(src::readFully)
                        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                        cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, buildIv(noncePrefix, chunkIndex)))
                        cipher.updateAAD(buildAad(chunkIndex, flag))
                        val plain = try {
                            cipher.doFinal(ciphertext)
                        } catch (_: GeneralSecurityException) {
                            throw IllegalStateException("私有目录备份密码错误或归档已损坏")
                        }
                        if (plain.isNotEmpty()) dst.write(plain)
                        if (flag == 1.toByte()) {
                            require(src.read() == -1) { "加密归档尾部存在未授权附加数据" }
                            break
                        }
                        chunkIndex++
                    }
                    dst.flush()
                }
            }
        } catch (e: Throwable) {
            output.delete()
            throw e
        } finally {
            key?.fill(0)
        }
    }

    private fun deriveKey(password: CharArray, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(password, salt, KDF_ITERATIONS, 256)
        try {
            val factory = try {
                SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            } catch (_: java.security.NoSuchAlgorithmException) {
                SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256", BouncyCastleProvider())
            }
            return factory.generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    private fun buildIv(prefix: ByteArray, chunkIndex: Int): ByteArray =
        ByteBuffer.allocate(12).put(prefix).putInt(chunkIndex).array()

    private fun buildAad(chunkIndex: Int, flag: Byte): ByteArray =
        ByteBuffer.allocate(MAGIC.size + 5).put(MAGIC).putInt(chunkIndex).put(flag).array()
}
