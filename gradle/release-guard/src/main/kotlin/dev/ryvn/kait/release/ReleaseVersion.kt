package dev.ryvn.kait.release

class ReleaseVersion private constructor(
    val text: String,
    private val core: List<Int>,
    private val preRelease: List<String>,
) : Comparable<ReleaseVersion> {
    val isPreRelease: Boolean get() = preRelease.isNotEmpty()

    override fun compareTo(other: ReleaseVersion): Int {
        for (index in core.indices) {
            val byPart = core[index].compareTo(other.core[index])
            if (byPart != 0) return byPart
        }
        if (preRelease.isEmpty() || other.preRelease.isEmpty()) {
            return other.preRelease.size.coerceAtMost(1) - preRelease.size.coerceAtMost(1)
        }
        for (index in 0 until minOf(preRelease.size, other.preRelease.size)) {
            val byPart = compareIdentifiers(preRelease[index], other.preRelease[index])
            if (byPart != 0) return byPart
        }
        return preRelease.size.compareTo(other.preRelease.size)
    }

    override fun equals(other: Any?): Boolean = other is ReleaseVersion && compareTo(other) == 0

    override fun hashCode(): Int = 31 * core.hashCode() + preRelease.hashCode()

    override fun toString(): String = text

    companion object {
        private val pattern = Regex("""^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)(?:-([0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*))?$""")
        private val numeric = Regex("""^\d+$""")

        fun parse(text: String): ReleaseVersion? {
            val match = pattern.matchEntire(text) ?: return null
            val preRelease = match.groupValues[4].takeIf { it.isNotEmpty() }?.split('.').orEmpty()
            if (preRelease.any { numeric.matches(it) && it.length > 1 && it.startsWith('0') }) return null
            return ReleaseVersion(text, match.groupValues.subList(1, 4).map { it.toInt() }, preRelease)
        }

        private fun compareIdentifiers(left: String, right: String): Int {
            val leftNumeric = numeric.matches(left)
            val rightNumeric = numeric.matches(right)
            return when {
                leftNumeric && rightNumeric -> left.toBigInteger().compareTo(right.toBigInteger())
                leftNumeric -> -1
                rightNumeric -> 1
                else -> left.compareTo(right)
            }
        }
    }
}
