package cloud.trotter.log.gig.core.data.capture

import cloud.trotter.log.gig.domain.capture.CaptureBus
import cloud.trotter.log.gig.domain.capture.CaptureFileNames
import cloud.trotter.log.gig.domain.capture.CensusEnvelopeSink
import cloud.trotter.log.gig.domain.census.CensusUploadStats
import cloud.trotter.log.gig.domain.pipeline.PipelineRegistry
import cloud.trotter.log.gig.domain.pipeline.UNKNOWN_TARGET
import cloud.trotter.log.gig.domain.state.Platform
import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.File
import java.time.Clock
import java.time.format.DateTimeFormatter
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import cloud.trotter.log.gig.domain.di.IoDispatcher
import kotlinx.coroutines.CoroutineDispatcher

/**
 * Disk-based capture bus. Writes pre-serialized [cloud.trotter.log.gig.domain.capture.CaptureEnvelope] JSON to
 * the external files directory for debugging and regression-test corpus building.
 *
 * Layout: `captures/PLATFORM/SOURCE/CLASSIFICATION/<name>`, the name from [CaptureFileNames.fileName].
 *
 * Deduplicates by contentHash per bucket — only the first occurrence of a
 * structurally unique payload is saved per session.
 */
@Singleton
class DiskCaptureBus internal constructor(
    private val context: Context,
    ioDispatcher: CoroutineDispatcher,
    private val envelopeSink: CensusEnvelopeSink,
    private val stats: CensusUploadStats,
    /** The file-name timestamp's clock; a test pins it to write two captures in one millisecond. */
    private val clock: Clock,
) : CaptureBus {

    @Inject constructor(
        @ApplicationContext context: Context,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
        envelopeSink: CensusEnvelopeSink,
        stats: CensusUploadStats,
    ) : this(context, ioDispatcher, envelopeSink, stats, Clock.systemUTC())

    private val scope = CoroutineScope(ioDispatcher + SupervisorJob())

    // DateTimeFormatter is thread-safe (#364) — the old shared SimpleDateFormat
    // could garble filenames when capture coroutines overlapped.
    private val timestampFormat = DateTimeFormatter
        .ofPattern("yyyy-MM-dd_HH-mm-ss-SSS", Locale.US)
        .withZone(ZoneId.systemDefault())

    /** Structural hash set per bucket. Prevents duplicate writes within a session. */
    private val seenHashes = ConcurrentHashMap<String, MutableSet<Int>>()

    /**
     * #1722: hashes written by [offerDiskOnly], per bucket, kept apart from [seenHashes]. A layout first saved while
     * `FrameGate` refused it still reaches [offer] as new when the gate later admits it, so it is written and held
     * for census pairing exactly as before; the cost is at most one extra file per such layout.
     */
    private val diskOnlyHashes = ConcurrentHashMap<String, MutableSet<Int>>()

    private val baseDir: File by lazy {
        File(context.getExternalFilesDir(null) ?: context.filesDir, "captures")
    }

    override fun offer(
        captureId: String,
        source: String,
        classification: String?,
        platform: String,
        envelopeJson: String,
        contentHash: Int?,
    ): String? {
        val sub = classification ?: "UNKNOWN"
        val bucket = "$platform/$source/$sub"

        // Dedup: skip if we've already saved this structural hash for this bucket
        if (contentHash != null) {
            val seen = seenHashes.getOrPut(bucket) { ConcurrentHashMap.newKeySet() }
            if (!seen.add(contentHash)) return null
        }

        try {
            // The writer currently sends UNKNOWN_TARGET; null is also the bus contract's UNKNOWN form.
            if ((classification == null || classification == UNKNOWN_TARGET) &&
                source == PipelineRegistry.SCREEN_PIPELINE_ID && envelopeSink.isEnabled
            ) {
                Platform.fromWire(platform)?.let { envelopeSink.hold(captureId, it, envelopeJson) }
            }
        } catch (_: Throwable) {
            stats.envelopesDropped.incrementAndGet()
        }

        write(captureId, bucket, platform, source, sub, envelopeJson, contentHash)
        return captureId
    }

    /** #1722: disk only; never held for the census, and deduped apart from [offer] (see [diskOnlyHashes]). */
    override fun offerDiskOnly(
        captureId: String,
        source: String,
        classification: String?,
        platform: String,
        envelopeJson: String,
        contentHash: Int?,
    ): String? {
        val sub = classification ?: "UNKNOWN"
        val bucket = "$platform/$source/$sub"
        if (contentHash != null) {
            if (seenHashes[bucket]?.contains(contentHash) == true) return null
            val seen = diskOnlyHashes.getOrPut(bucket) { ConcurrentHashMap.newKeySet() }
            if (!seen.add(contentHash)) return null
        }
        write(captureId, bucket, platform, source, sub, envelopeJson, contentHash)
        return captureId
    }

    private fun write(
        captureId: String,
        bucket: String,
        platform: String,
        source: String,
        sub: String,
        envelopeJson: String,
        contentHash: Int?,
    ) {
        val ts = timestampFormat.format(clock.instant())
        scope.launch {
            try {
                val dir = File(baseDir, bucket)
                dir.mkdirs()

                val fileName = CaptureFileNames.fileName(
                    ts, platform, source, sub, contentHash ?: envelopeJson.hashCode(), captureId,
                )

                File(dir, fileName).writeText(envelopeJson)
                Timber.d("Captured: %s/%s (captureId=%s)", bucket, fileName, captureId)
            } catch (e: Exception) {
                Timber.e(e, "Capture write failed: %s", bucket)
            }
        }
    }
}
