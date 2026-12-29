package com.monroeworld.dirduo.update

/** A version like 0.1.0 or 0.1.0-beta.2, ordered by the rules of semantic versioning. */
class Version private constructor(val text: String, private val core: List<Int>, private val pre: List<String>) : Comparable<Version> {
    val beta get() = pre.isNotEmpty()

    override fun compareTo(other: Version): Int {
        for (i in 0..2) if (core[i] != other.core[i]) return core[i].compareTo(other.core[i])
        if (pre.isEmpty() || other.pre.isEmpty()) return (if (pre.isEmpty()) 1 else 0) - (if (other.pre.isEmpty()) 1 else 0)
        for ((a, b) in pre.zip(other.pre)) {
            if (a == b) continue
            val x = a.toLongOrNull(); val y = b.toLongOrNull()
            val c = when {
                x != null && y != null -> x.compareTo(y)
                x != null -> -1 // numbers come before words
                y != null -> 1
                else -> a.compareTo(b)
            }
            if (c != 0) return c
        }
        return pre.size.compareTo(other.pre.size)
    }
    override fun equals(other: Any?) = other is Version && compareTo(other) == 0
    override fun hashCode() = text.hashCode()
    override fun toString() = text

    companion object {
        private val shape = Regex("""(\d{1,6})\.(\d{1,6})\.(\d{1,6})(?:-([0-9A-Za-z]+(?:\.[0-9A-Za-z]+)*))?""")
        fun of(s: String): Version? = shape.matchEntire(s)?.let { m ->
            Version(s, m.groupValues.subList(1, 4).map(String::toInt), m.groupValues[4].split('.').filter(String::isNotEmpty))
        }
    }
}

/** One entry of the releases page. [files] holds only what has finished uploading. */
class Release(val tag: String, val draft: Boolean, val prerelease: Boolean, val files: Set<String>)

fun apkName(v: Version) = "DirDuo-$v.apk"

/** The newest complete version after [current], or null. */
fun newest(list: List<Release>, current: Version, betas: Boolean): Version? = list.mapNotNull { r ->
    if (r.draft || !r.tag.startsWith("v")) null
    else Version.of(r.tag.drop(1))?.takeIf { v -> (betas || !(r.prerelease || v.beta)) && apkName(v) in r.files && v > current }
}.maxOrNull()
