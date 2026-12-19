package com.cineflix.android.ui.player

/**
 * Represents one segment of a multipart video stored across multiple Telegram messages/files.
 */
data class FilePart(val fileId: Int, val size: Long, val msgId: Long = 0L)
