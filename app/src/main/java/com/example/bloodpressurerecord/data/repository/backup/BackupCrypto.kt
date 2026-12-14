package com.example.bloodpressurerecord.data.repository.backup

import java.io.OutputStream
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** 加密备份容器口令错误或密文被篡改。 */
class BackupPassphraseException(message: String, cause: Throwable? = null) :
    GeneralSecurityException(message, cause)

/** 加密备份容器结构损坏、版本不支持或缺少口令。 */
open class BackupContainerFormatException(message: String, cause: Throwable? = null) :
    IllegalArgumentException(message, cause)

/** 文件是加密容器但调用方未提供口令，UI 应弹出输入框后重试。 */
class BackupPassphraseRequiredException(message: String) :
    BackupContainerFormatException(message)

/**
 * 加密备份容器（.bpx）编解码。
 *
 * 布局：magic(4) + formatVersion(1) + kdfId(1) + iterations(4 BE) +
 * salt(16) + nonce(12)，共 38 字节；随后是 AES-256-GCM 密文（含 128 位认证标签）。
 * 头部整体作为 GCM AAD，防止参数被替换。口令只经 PBKDF2 派生，不落盘。
 */
object BackupCrypto {

    const val FILE_EXTENSION = "bpx"
    const val FORMAT_VERSION = 1
    const val KDF_PBKDF2_HMAC_SHA256 = 1
    const val ITERATIONS = 310_000
    const val SALT_BYTES = 16
    const val NONCE_BYTES = 12
    const val KEY_BITS = 256
    const val GCM_TAG_BITS = 128

    private val MAGIC = byteArrayOf(0x42, 0x50, 0x52, 0x58) // "BPRX"
    const val HEADER_SIZE = 4 + 1 + 1 + 4 + SALT_BYTES + NONCE_BYTES

    private val random = SecureRandom()

    fun isEncryptedContainer(bytes: ByteArray): Boolean {
        if (bytes.size < HEADER_SIZE) return false
        for (index in MAGIC.indices) {
            if (bytes[index] != MAGIC[index]) return false
        }
        return true
    }

    fun encrypt(plaintext: ByteArray, passphrase: CharArray): ByteArray {
        require(passphrase.isNotEmpty()) { "加密备份需要非空口令" }
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val header = buildHeader(FORMAT_VERSION, KDF_PBKDF2_HMAC_SHA256, ITERATIONS, salt, nonce)
        val key = deriveKey(passphrase, salt, ITERATIONS)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, nonce))
        cipher.updateAAD(header)
        val output = ByteArray(HEADER_SIZE + cipher.getOutputSize(plaintext.size))
        header.copyInto(output, 0)
        val written = cipher.doFinal(plaintext, 0, plaintext.size, output, HEADER_SIZE)
        return if (HEADER_SIZE + written == output.size) output else output.copyOf(HEADER_SIZE + written)
    }

    /**
     * 流式加密到 [output]：先写入 38 字节 .bpx v1 头部并绑定为 GCM AAD，
     * 再将 [writePlaintext] 写入的明文分块加密并追加 128 位认证标签，
     * 输出与 [encrypt] 100% 字节格式兼容，且不在堆上保留完整明文副本。
     */
    fun encryptStream(
        output: OutputStream,
        passphrase: CharArray,
        writePlaintext: (OutputStream) -> Unit
    ) {
        require(passphrase.isNotEmpty()) { "加密备份需要非空口令" }
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val header = buildHeader(FORMAT_VERSION, KDF_PBKDF2_HMAC_SHA256, ITERATIONS, salt, nonce)
        val key = deriveKey(passphrase, salt, ITERATIONS)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, nonce))
        cipher.updateAAD(header)
        output.write(header)
        val cipherStream = GcmEncryptingOutputStream(output, cipher)
        writePlaintext(cipherStream)
        cipherStream.finish()
        output.flush()
    }

    fun decrypt(container: ByteArray, passphrase: CharArray): ByteArray {
        val minimumContainerSize = HEADER_SIZE + GCM_TAG_BITS / 8
        if (container.size < minimumContainerSize || !isEncryptedContainer(container)) {
            throw BackupContainerFormatException("不是有效的加密备份文件")
        }
        val version = container[MAGIC.size].toInt() and 0xFF
        if (version != FORMAT_VERSION) {
            throw BackupContainerFormatException("不支持的加密备份格式版本：$version")
        }
        val kdfId = container[MAGIC.size + 1].toInt() and 0xFF
        if (kdfId != KDF_PBKDF2_HMAC_SHA256) {
            throw BackupContainerFormatException("该加密备份文件的加密参数不受当前版本支持")
        }
        var offset = MAGIC.size + 2
        val iterations = readIntBe(container, offset)
        offset += 4
        if (iterations != ITERATIONS) {
            throw BackupContainerFormatException("该加密备份文件的加密参数不受当前版本支持")
        }
        val salt = container.copyOfRange(offset, offset + SALT_BYTES)
        offset += SALT_BYTES
        val nonce = container.copyOfRange(offset, offset + NONCE_BYTES)
        offset += NONCE_BYTES
        val ciphertextLength = container.size - offset
        if (ciphertextLength < GCM_TAG_BITS / 8) {
            throw BackupContainerFormatException("加密备份内容已截断")
        }
        val key = try {
            deriveKey(passphrase, salt, iterations)
        } catch (throwable: GeneralSecurityException) {
            throw BackupContainerFormatException("解密备份失败", throwable)
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, nonce))
        cipher.updateAAD(container, 0, offset)
        return try {
            cipher.doFinal(container, offset, ciphertextLength)
        } catch (throwable: GeneralSecurityException) {
            throw BackupPassphraseException(
                "备份口令错误或文件已损坏，请重新输入。",
                throwable
            )
        }
    }

    private class GcmEncryptingOutputStream(
        private val target: OutputStream,
        private val cipher: Cipher
    ) : OutputStream() {
        private val singleByte = ByteArray(1)
        private var finished = false

        override fun write(b: Int) {
            singleByte[0] = b.toByte()
            write(singleByte, 0, 1)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len <= 0) return
            val encrypted = cipher.update(b, off, len)
            if (encrypted != null && encrypted.isNotEmpty()) {
                target.write(encrypted)
            }
        }

        override fun flush() {
            target.flush()
        }

        fun finish() {
            if (finished) return
            finished = true
            val finalBlock = cipher.doFinal()
            if (finalBlock != null && finalBlock.isNotEmpty()) {
                target.write(finalBlock)
            }
        }
    }

    private fun buildHeader(
        version: Int,
        kdfId: Int,
        iterations: Int,
        salt: ByteArray,
        nonce: ByteArray
    ): ByteArray {
        val header = ByteArray(HEADER_SIZE)
        MAGIC.copyInto(header)
        header[MAGIC.size] = version.toByte()
        header[MAGIC.size + 1] = kdfId.toByte()
        writeIntBe(header, MAGIC.size + 2, iterations)
        salt.copyInto(header, MAGIC.size + 6)
        nonce.copyInto(header, MAGIC.size + 6 + SALT_BYTES)
        return header
    }

    private fun deriveKey(
        passphrase: CharArray,
        salt: ByteArray,
        iterations: Int
    ): SecretKeySpec {
        val spec = PBEKeySpec(passphrase, salt, iterations, KEY_BITS)
        return try {
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            val key = factory.generateSecret(spec).encoded
            try {
                SecretKeySpec(key, "AES")
            } finally {
                key.fill(0)
            }
        } finally {
            spec.clearPassword()
        }
    }

    private fun readIntBe(bytes: ByteArray, offset: Int): Int {
        return ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)
    }

    private fun writeIntBe(target: ByteArray, offset: Int, value: Int) {
        target[offset] = (value ushr 24).toByte()
        target[offset + 1] = (value ushr 16).toByte()
        target[offset + 2] = (value ushr 8).toByte()
        target[offset + 3] = value.toByte()
    }
}
