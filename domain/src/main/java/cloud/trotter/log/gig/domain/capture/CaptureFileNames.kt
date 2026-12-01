package cloud.trotter.log.gig.domain.capture

/**
 * The debug capture file naming (one owner): `TIMESTAMP__PLATFORM__SOURCE__CLASSIFICATION__HASH__ID.json`.
 *
 * `HASH` is [hashHex] of the layout hash, so a log line that names a skipped layout (#1722) matches the file of an
 * earlier save of that layout. `ID` is the first [ID_CHARS] characters of the captureId (#1722), so two saves in the
 * same millisecond with the same hash never overwrite each other. Tooling splits on `__` and reads the timestamp
 * (first segment) and the platform (second), so new segments only ever go at the end.
 */
object CaptureFileNames {
    const val ID_CHARS = 8

    fun hashHex(hash: Int): String = hash.toString(16).takeLast(6)

    fun fileName(
        timestamp: String,
        platform: String,
        source: String,
        classification: String,
        hash: Int,
        captureId: String,
    ): String = "${timestamp}__${platform}__${source}__${classification}__${hashHex(hash)}__${captureId.take(ID_CHARS)}.json"
}
