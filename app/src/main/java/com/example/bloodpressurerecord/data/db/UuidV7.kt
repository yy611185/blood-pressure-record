package com.example.bloodpressurerecord.data.db

import java.security.SecureRandom
import java.util.UUID

/**
 * RFC 9562 UUIDv7 生成器：高 48 位为单调毫秒时间戳，低位为密码学随机数。
 * 保持标准 36 字符 UUID 格式（与现有备份/导入完全兼容），同时让 SQLite TEXT 主键
 * 近似顺序追加，避免 UUIDv4 随机插入造成的 B-Tree 页分裂与碎片化。
 */
internal object UuidV7 {
    private val random = SecureRandom()
    private val lock = Any()
    private var lastMillis = -1L
    private var lastSeq = 0

    fun nextString(nowMillis: Long = System.currentTimeMillis()): String {
        val ts: Long
        val seq: Int
        synchronized(lock) {
            if (nowMillis > lastMillis) {
                lastMillis = nowMillis
                lastSeq = random.nextInt(4096)
            } else {
                lastSeq = (lastSeq + 1) and 0xFFF
                if (lastSeq == 0) {
                    lastMillis += 1L
                }
            }
            ts = lastMillis
            seq = lastSeq
        }
        val randLow = random.nextLong()
        val msb = ((ts and 0xFFFFFFFFFFFFL) shl 16) or (0x7L shl 12) or (seq.toLong() and 0xFFFL)
        val lsb = (randLow and 0x3FFFFFFFFFFFFFFFL) or Long.MIN_VALUE // variant 10xx
        return UUID(msb, lsb).toString()
    }
}
