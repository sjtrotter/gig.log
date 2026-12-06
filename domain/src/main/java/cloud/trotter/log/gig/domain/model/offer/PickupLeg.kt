package cloud.trotter.log.gig.domain.model.offer

import java.util.Locale

/**
 * #1729: the street address of the store an offer picks up from, as the offer screen draws it ("300 Sample St").
 *
 * Read for one purpose, the store distance lookup, and held in memory for one evaluation: it never enters an offer's
 * hash, an event, a state snapshot or a log line. [toString] is redacted, so an effect, a state or an observation
 * printed at any level cannot leak it. Only [parse] builds one, so every instance has an address's shape.
 */
class PickupAddress private constructor(
    /** The address, trimmed and with its whitespace collapsed. Sent only to the geocoder. */
    val value: String,
) {
    /** The leading house number, "300" of "300 Sample St". */
    val houseNumber: String get() = value.substringBefore(' ')

    /** Everything after the house number, "Sample St" of "300 Sample St". */
    val street: String get() = value.substringAfter(' ')

    /** The in-memory cache key: lowercase, whitespace collapsed. Never logged. */
    val cacheKey: String get() = value.lowercase(Locale.ROOT)

    override fun equals(other: Any?): Boolean = other is PickupAddress && other.value == value

    override fun hashCode(): Int = value.hashCode()

    override fun toString(): String = "PickupAddress(redacted)"

    companion object {
        const val MIN_LENGTH = 5
        const val MAX_LENGTH = 80

        /** A house number (one trailing letter allowed), whitespace, then the street. */
        private val SHAPE = Regex("^\\d+[A-Za-z]?\\s+\\S")
        private val WHITESPACE = Regex("\\s+")

        /**
         * [raw] as an address, or null when it does not have an address's shape: a masked `[redacted:xxxx]`, "Map
         * Marker", "Google Map" or any other label is null.
         */
        fun parse(raw: String?): PickupAddress? {
            val collapsed = raw?.trim()?.replace(WHITESPACE, " ") ?: return null
            if (collapsed.length !in MIN_LENGTH..MAX_LENGTH || !SHAPE.containsMatchIn(collapsed)) return null
            return PickupAddress(collapsed)
        }
    }
}

/**
 * #1729: present on an offer exactly when its rule declares `distanceBasis: "delivery_leg"` (the platform's miles leave
 * out the drive to the store); null on every other offer, which is evaluated on its parsed miles as it always was.
 *
 * [address] is the store's street address when the frame showed exactly one; null on a frame that showed none (a
 * visit's first frame draws its map pin a moment later) or more than one ([ambiguous]): two titled pins could be a
 * store and a customer, so the lookup fails closed and sends nothing.
 */
data class PickupLeg(
    val address: PickupAddress?,
    val ambiguous: Boolean = false,
) {
    companion object {
        /** The leg from every value the rule read for the address: exactly one distinct address, or none. */
        fun fromCandidates(raw: List<String?>): PickupLeg {
            val addresses = raw.mapNotNull(PickupAddress::parse).distinct()
            return when (addresses.size) {
                1 -> PickupLeg(addresses.single())
                0 -> PickupLeg(null)
                else -> PickupLeg(null, ambiguous = true)
            }
        }
    }
}
