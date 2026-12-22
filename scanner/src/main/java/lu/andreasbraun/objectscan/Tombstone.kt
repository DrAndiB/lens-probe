package lu.andreasbraun.objectscan

/**
 * Turns Android's record of a crash in C++ code into text. The format is tombstone.proto of the Android
 * project; only the parts that help to find the cause are read, no memory contents.
 */
fun readTombstone(data: ByteArray): String = buildString {
    val all = Fields(data)
    val crashed = all.number(6)
    all.message(10)?.let { s ->
        append("signal ").append(s.number(1)).append(' ').append(s.text(2)).append(", ").append(s.text(4))
        if (s.number(8) != 0L) append(", address 0x").append(java.lang.Long.toHexString(s.number(9)))
        append('\n')
    }
    all.text(14).takeIf { it.isNotEmpty() }?.let { append("message: ").append(it).append('\n') }
    for (c in all.messages(15)) append("cause: ").append(c.text(1)).append('\n')
    // Threads are stored as pairs of number (1) and content (2)
    val threads = all.messages(16).mapNotNull { e -> e.message(2)?.let { e.number(1) to it } }
    val main = threads.firstOrNull { it.first == crashed } ?: threads.firstOrNull() ?: return@buildString
    append("thread ").append(main.second.text(2)).append('\n')
    for ((i, f) in main.second.messages(4).take(25).withIndex()) {
        append("  #").append(i).append(" 0x").append(java.lang.Long.toHexString(f.number(1))).append(' ')
            .append(f.text(6).substringAfterLast('/')).append(' ').append(f.text(4).take(160)).append('+').append(f.number(5)).append('\n')
    }
}

/** The fields of one protobuf message. Unknown or damaged parts are skipped. */
private class Fields(private val b: ByteArray, from: Int = 0, private val to: Int = b.size) {
    private val numbers = HashMap<Int, Long>()
    private val blocks = HashMap<Int, MutableList<IntRange>>()

    init {
        var at = from
        fun varint(): Long {
            var v = 0L
            var shift = 0
            while (at < to && shift < 64) {
                val x = b[at++].toLong()
                v = v or ((x and 0x7F) shl shift)
                if (x >= 0) return v
                shift += 7
            }
            at = to
            return v
        }
        while (at < to) {
            val key = varint().toInt()
            when (key and 7) {
                0 -> numbers[key ushr 3] = varint()
                1 -> at += 8
                2 -> {
                    val size = varint()
                    if (size < 0 || size > to - at) break
                    blocks.getOrPut(key ushr 3) { mutableListOf() } += at until at + size.toInt()
                    at += size.toInt()
                }
                5 -> at += 4
                else -> break
            }
        }
    }

    fun number(field: Int): Long = numbers[field] ?: 0
    fun text(field: Int): String = blocks[field]?.firstOrNull()?.let { String(b, it.first, it.last - it.first + 1) }.orEmpty()
    fun messages(field: Int): List<Fields> = blocks[field].orEmpty().map { Fields(b, it.first, it.last + 1) }
    fun message(field: Int): Fields? = messages(field).firstOrNull()
}
