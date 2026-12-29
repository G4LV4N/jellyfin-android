package org.jellyfin.mobile.offline

/**
 * Natural alphanumeric comparator for offline books, comics, manga volumes/chapters,
 * TV seasons/episodes, and music tracks.
 * Sorts:
 *   - "Volume 1", "Volume 2", "Volume 10", "Volume 11", "Volume 20" (never "1, 11, 12, 2, 20")
 *   - Leading zeros ("01" vs "1") cleanly
 *   - Decimal chapters ("1.5" between "1" and "2"; "10.2" before "10.10")
 *   - Specials ("Volume 0", "Special") safely
 */
object NaturalOrderComparator : Comparator<String> {
    override fun compare(a: String, b: String): Int {
        var ia = 0
        var ib = 0
        val lenA = a.length
        val lenB = b.length

        while (ia < lenA && ib < lenB) {
            val ca = a[ia]
            val cb = b[ib]

            if (ca.isDigit() && cb.isDigit()) {
                val startA = ia
                while (ia < lenA && a[ia].isDigit()) ia++
                val startB = ib
                while (ib < lenB && b[ib].isDigit()) ib++

                val digitsA = a.substring(startA, ia)
                val digitsB = b.substring(startB, ib)

                val trimmedA = digitsA.trimStart('0')
                val trimmedB = digitsB.trimStart('0')

                // Compare integer magnitudes first.
                if (trimmedA.length != trimmedB.length) {
                    return trimmedA.length.compareTo(trimmedB.length)
                }
                val magCmp = trimmedA.compareTo(trimmedB)
                if (magCmp != 0) {
                    return magCmp
                }
                // Tie-break identical numeric values deterministically by raw length ("01" vs "1").
                if (digitsA.length != digitsB.length) {
                    return digitsA.length.compareTo(digitsB.length)
                }
            } else {
                val cmp = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (cmp != 0) {
                    return cmp
                }
                ia++
                ib++
            }
        }

        return lenA.compareTo(lenB)
    }

    /**
     * Compares two offline items using numeric metadata first (seasonNumber / sortOrder / episodeNumber),
     * then falls back to natural alphanumeric ordering on title.
     */
    fun compareItems(a: OfflineItemCard, b: OfflineItemCard): Int {
        val seasonA = a.seasonNumber
        val seasonB = b.seasonNumber
        if (seasonA != null && seasonB != null && seasonA != seasonB) {
            return seasonA.compareTo(seasonB)
        }

        val idxA = a.sortOrder ?: a.episodeNumber?.toDouble()
        val idxB = b.sortOrder ?: b.episodeNumber?.toDouble()
        if (idxA != null && idxB != null && idxA != idxB) {
            return idxA.compareTo(idxB)
        }

        return compare(a.title, b.title)
    }
}
