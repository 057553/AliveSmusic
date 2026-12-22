package btm.m.auraplayer.auramix

import android.content.Context
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Persistent LRU cache of per-track loudness measurements (integrated LUFS + sample peak).
 *
 * Keys are derived from the logical song identity (mediaId + duration), not from the resolved
 * playback URL, so a signed URL change or a smart-source swap still hits the same profile.
 * Profiles are stored in a small TSV file under filesDir; disk IO happens on a background
 * daemon thread and is debounced, while lookups are served from memory.
 */
class LoudnessProfileStore private constructor(private val file: File) {
    data class Profile(val loudnessLufs: Double, val peakDb: Double)

    private val lock = Any()
    private val entries = object : LinkedHashMap<String, Profile>(256, 0.75f, true) {}
    @Volatile private var loaded = false
    @Volatile private var latestSnapshot: List<String> = emptyList()

    private val writer = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "aura-loudness-store").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }
    private var pendingWrite = false

    /** Loads persisted profiles once; safe to call from a background dispatcher. */
    fun warmUp() {
        if (loaded) return
        synchronized(lock) {
            if (loaded) return
            runCatching {
                if (file.isFile) {
                    file.forEachLine { line ->
                        val parts = line.split('\t')
                        if (parts.size >= 2) {
                            val lufs = parts[1].toDoubleOrNull()
                            val peak = parts.getOrNull(2)?.toDoubleOrNull() ?: Double.NaN
                            if (parts[0].isNotBlank() && lufs != null && lufs.isFinite() &&
                                (peak.isFinite() || peak.isNaN())
                            ) {
                                entries[parts[0]] = Profile(lufs, peak)
                            }
                        }
                        while (entries.size > MAX_ENTRIES) {
                            val it = entries.entries.iterator()
                            if (it.hasNext()) {
                                it.next()
                                it.remove()
                            } else {
                                break
                            }
                        }
                    }
                }
            }
            loaded = true
        }
    }

    /** Returns a cached profile, or null while the store is still warming up / on a miss. */
    fun peek(key: String): Profile? {
        if (!loaded || key.isBlank()) return null
        synchronized(lock) { return entries[key] }
    }

    fun put(key: String, loudnessLufs: Double, peakDb: Double) {
        if (key.isBlank() || !loudnessLufs.isFinite() || loudnessLufs <= -70.0) return
        warmUp()
        val peak = if (peakDb.isFinite() && peakDb > -70.0) peakDb else Double.NaN
        synchronized(lock) {
            entries[key] = Profile(loudnessLufs, peak)
            while (entries.size > MAX_ENTRIES) {
                val it = entries.entries.iterator()
                if (it.hasNext()) {
                    it.next()
                    it.remove()
                } else {
                    break
                }
            }
            latestSnapshot = entries.map { (k, v) ->
                "$k\t${v.loudnessLufs}\t${if (v.peakDb.isFinite()) v.peakDb else ""}"
            }
            if (!pendingWrite) {
                pendingWrite = true
                writer.schedule({ flush() }, WRITE_DEBOUNCE_MS, TimeUnit.MILLISECONDS)
            }
        }
    }

    private fun flush() {
        val snapshot = synchronized(lock) {
            pendingWrite = false
            latestSnapshot
        }
        if (snapshot.isEmpty()) return
        runCatching {
            val parent = file.parentFile
            if (parent != null && !parent.exists()) parent.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(snapshot.joinToString("\n"))
            if (file.exists()) file.delete()
            if (!tmp.renameTo(file)) {
                file.writeText(snapshot.joinToString("\n"))
                tmp.delete()
            }
        }
    }

    companion object {
        private const val MAX_ENTRIES = 3000
        private const val WRITE_DEBOUNCE_MS = 800L

        @Volatile private var instance: LoudnessProfileStore? = null

        fun get(context: Context): LoudnessProfileStore {
            val app = context.applicationContext
            return instance ?: synchronized(this) {
                instance ?: LoudnessProfileStore(File(app.filesDir, "aura_loudness_profiles_v1.tsv"))
                    .also { instance = it }
            }
        }
    }
}