package dev.behradhz.meowzix.data.telegram

/** TDLib downloads are per file, not per consumer. Protect all currently open audio readers. */
internal object ActiveTelegramStreams {
    private val readers = mutableMapOf<Any, Int>()

    @Synchronized fun opened(reader: Any, fileId: Int) { readers[reader] = fileId }
    @Synchronized fun closed(reader: Any) { readers.remove(reader) }
    @Synchronized fun hasReader(fileId: Int): Boolean = readers.containsValue(fileId)
}
