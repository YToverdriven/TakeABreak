package com.takeabreak.controller

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.io.File
import java.security.KeyStore
import java.time.LocalDate
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Compact, hardware-keystore-encrypted on-device storage for daily per-app screen time.
 *
 * File format (`filesDir/usage_history.bin`):
 *   - Byte 0: magic (`0x54` = encrypted AES-256-GCM, `0x47` = gzip fallback if Keystore unavailable)
 *   - Byte 1: version (`0x01`)
 *   - Encrypted mode: Byte 2 = IV length, next bytes = IV, remaining = AES-256-GCM(GZIP payload)
 *
 * Writes are atomic (temp file + rename) and in-memory cached so reads are instant.
 */
object UsageHistoryStore {
    private const val TAG = "TakeABreak"
    private const val FILE_NAME = "usage_history.bin"
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "takeabreak_usage_history_v1"
    private const val MAGIC_ENCRYPTED: Byte = 0x54 // 'T'
    private const val MAGIC_GZIP_FALLBACK: Byte = 0x47 // 'G'
    private const val FORMAT_VERSION: Byte = 0x01
    private const val GCM_TAG_BITS = 128

    private var cached: UsageHistoryCodec.HistoryData? = null

    /** Saves (merging max per package) a day's usage in milliseconds into encrypted storage. */
    @Synchronized
    fun saveDayUsageMs(
        context: Context,
        dateKey: String,
        usageMs: Map<String, Long>,
        replaceExact: Boolean = false,
    ) {
        if (UsageHistoryCodec.parseDateKey(dateKey) == null) return
        val app = context.applicationContext
        val current = loadLocked(app)
        val mutableDays = current.days.mapValues { it.value.toMutableMap() }.toMutableMap()

        val incomingSec = LinkedHashMap<String, Long>()
        for ((pkg, ms) in usageMs) {
            val sec = ms / 1000L
            if (sec > 0L) incomingSec[pkg] = sec
        }

        if (replaceExact) {
            if (incomingSec.isEmpty()) {
                mutableDays.remove(dateKey)
            } else {
                mutableDays[dateKey] = incomingSec
            }
        } else if (incomingSec.isNotEmpty()) {
            val existing = mutableDays.getOrPut(dateKey) { LinkedHashMap() }
            for ((pkg, sec) in incomingSec) {
                existing[pkg] = maxOf(existing[pkg] ?: 0L, sec)
            }
        }

        val firstTracked = resolveFirstTracked(current.firstTrackedDate, dateKey, mutableDays)
        val updated = UsageHistoryCodec.pruneOldDays(
            UsageHistoryCodec.HistoryData(firstTracked, mutableDays),
        )
        if (updated == current) return
        saveLocked(app, updated)
    }

    /** Clears a specific day's stored usage (used by debug "clear today" action). */
    @Synchronized
    fun clearDay(context: Context, dateKey: String) {
        val app = context.applicationContext
        val current = loadLocked(app)
        if (!current.days.containsKey(dateKey)) return
        val mutableDays = current.days.toMutableMap()
        mutableDays.remove(dateKey)
        val updated = UsageHistoryCodec.HistoryData(current.firstTrackedDate, mutableDays)
        saveLocked(app, updated)
    }

    /** Loads a previously archived day's usage in milliseconds (used to restore on clock-jump back). */
    @Synchronized
    fun loadDayUsageMs(context: Context, dateKey: String): Map<String, Long> {
        val daySec = loadLocked(context.applicationContext).days[dateKey] ?: return emptyMap()
        return daySec.mapValues { (_, sec) -> sec * 1000L }
    }

    /** Checkpoints today's live Prefs usage into encrypted history storage. */
    @Synchronized
    fun checkpointToday(context: Context) {
        val app = context.applicationContext
        val today = Prefs.currentDateKey()
        val live = Prefs.getAllUsageMs(app)
        if (live.isEmpty()) return
        saveDayUsageMs(app, today, live, replaceExact = false)
    }

    /**
     * Returns the complete history merged with today's live usage from [Prefs], so summaries
     * and exports always include up-to-the-second data for today.
     */
    @Synchronized
    fun loadWithLiveToday(context: Context): UsageHistoryCodec.HistoryData {
        val app = context.applicationContext
        val stored = loadLocked(app)
        val todayKey = Prefs.currentDateKey()
        val liveMs = Prefs.getAllUsageMs(app)
        val mutableDays = stored.days.mapValues { it.value.toMutableMap() }.toMutableMap()

        if (liveMs.isNotEmpty()) {
            val todayMap = mutableDays.getOrPut(todayKey) { LinkedHashMap() }
            for ((pkg, ms) in liveMs) {
                val sec = ms / 1000L
                if (sec > 0L) {
                    todayMap[pkg] = maxOf(todayMap[pkg] ?: 0L, sec)
                }
            }
        }

        val firstTracked = resolveFirstTracked(stored.firstTrackedDate, todayKey, mutableDays)
        return UsageHistoryCodec.HistoryData(firstTracked, mutableDays)
    }

    /** Current encrypted history file size in bytes (for UI transparency). */
    @Synchronized
    fun storageSizeBytes(context: Context): Long {
        val file = historyFile(context.applicationContext)
        return if (file.isFile) file.length() else 0L
    }

    /** Number of recorded days currently stored (including live today if non-empty). */
    @Synchronized
    fun recordedDayCount(context: Context): Int =
        loadWithLiveToday(context).days.size

    private fun resolveFirstTracked(
        existingFirst: String?,
        candidateDate: String,
        days: Map<String, Map<String, Long>>,
    ): String? {
        val parsedExisting = existingFirst?.let { UsageHistoryCodec.parseDateKey(it) }
        val earliestDay = days.keys.mapNotNull { UsageHistoryCodec.parseDateKey(it) }.minOrNull()
        val parsedCandidate = if (days.containsKey(candidateDate)) {
            UsageHistoryCodec.parseDateKey(candidateDate)
        } else {
            null
        }
        val minDate = listOfNotNull(parsedExisting, earliestDay, parsedCandidate).minOrNull()
            ?: parsedExisting
            ?: UsageHistoryCodec.parseDateKey(candidateDate)
        return minDate?.let { UsageHistoryCodec.formatDateKey(it) }
    }

    private fun historyFile(context: Context): File = File(context.filesDir, FILE_NAME)

    private fun loadLocked(context: Context): UsageHistoryCodec.HistoryData {
        cached?.let { return it }
        val file = historyFile(context)
        if (!file.isFile) {
            val empty = UsageHistoryCodec.HistoryData(
                firstTrackedDate = UsageHistoryCodec.formatDateKey(LocalDate.now()),
                days = emptyMap(),
            )
            cached = empty
            return empty
        }
        val loaded = try {
            val raw = file.readBytes()
            val gzipBytes = unwrapBytes(raw)
            UsageHistoryCodec.decodeGzip(gzipBytes)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read usage history; starting fresh", e)
            UsageHistoryCodec.HistoryData(
                firstTrackedDate = UsageHistoryCodec.formatDateKey(LocalDate.now()),
                days = emptyMap(),
            )
        }
        cached = loaded
        return loaded
    }

    private fun saveLocked(context: Context, data: UsageHistoryCodec.HistoryData) {
        try {
            val gzipBytes = UsageHistoryCodec.encodeGzip(data)
            val wireBytes = wrapBytes(gzipBytes)
            val target = historyFile(context)
            val tmp = File(context.filesDir, "$FILE_NAME.tmp")
            tmp.writeBytes(wireBytes)
            if (!tmp.renameTo(target)) {
                target.writeBytes(wireBytes)
                tmp.delete()
            }
            cached = data
        } catch (e: Exception) {
            Log.e(TAG, "Failed to write usage history", e)
        }
    }

    private fun wrapBytes(gzipBytes: ByteArray): ByteArray {
        return try {
            val key = getOrCreateSecretKey()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val ciphertext = cipher.doFinal(gzipBytes)
            val out = ByteArray(3 + iv.size + ciphertext.size)
            out[0] = MAGIC_ENCRYPTED
            out[1] = FORMAT_VERSION
            out[2] = iv.size.toByte()
            System.arraycopy(iv, 0, out, 3, iv.size)
            System.arraycopy(ciphertext, 0, out, 3 + iv.size, ciphertext.size)
            out
        } catch (e: Exception) {
            Log.w(TAG, "Keystore encryption unavailable; storing compressed in private filesDir", e)
            val out = ByteArray(2 + gzipBytes.size)
            out[0] = MAGIC_GZIP_FALLBACK
            out[1] = FORMAT_VERSION
            System.arraycopy(gzipBytes, 0, out, 2, gzipBytes.size)
            out
        }
    }

    private fun unwrapBytes(raw: ByteArray): ByteArray {
        if (raw.size < 3) return ByteArray(0)
        return when (raw[0]) {
            MAGIC_ENCRYPTED -> {
                val ivLen = raw[2].toInt() and 0xFF
                if (raw.size <= 3 + ivLen) return ByteArray(0)
                val iv = raw.copyOfRange(3, 3 + ivLen)
                val ciphertext = raw.copyOfRange(3 + ivLen, raw.size)
                val key = getOrCreateSecretKey()
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
                cipher.doFinal(ciphertext)
            }
            MAGIC_GZIP_FALLBACK -> raw.copyOfRange(2, raw.size)
            else -> ByteArray(0)
        }
    }

    private fun getOrCreateSecretKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry
        if (existing != null) return existing.secretKey

        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(false)
            .build()
        gen.init(spec)
        return gen.generateKey()
    }
}
