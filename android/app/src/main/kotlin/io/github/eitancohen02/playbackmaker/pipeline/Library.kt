package io.github.eitancohen02.playbackmaker.pipeline

import android.app.RecoverableSecurityException
import android.content.ContentUris
import android.content.Context
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.provider.MediaStore

/** A file in `Music/Playback Maker`. */
data class LibraryItem(
    val uri: Uri,
    val displayName: String,
    val durationMs: Long,
    val dateAddedSec: Long,
) {
    /** "Song (Playback) (-2)" for "Song (Playback) (-2).mp3". */
    val name: String get() = displayName.substringBeforeLast('.')
    val extension: String get() = displayName.substringAfterLast('.', "").lowercase()
}

/**
 * Lists and deletes what [MediaSaver] saved. Files this install created are always visible; files from
 * before a reinstall (or copied in by hand) need the read-audio permission.
 */
object Library {
    val collection: Uri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI

    /** Newest first. */
    fun list(context: Context): List<LibraryItem> {
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.DATE_ADDED,
        )
        val items = mutableListOf<LibraryItem>()
        context.contentResolver.query(
            collection,
            projection,
            "${MediaStore.Audio.Media.RELATIVE_PATH} = ?",
            arrayOf("${MediaSaver.folder}/"),
            "${MediaStore.Audio.Media.DATE_ADDED} DESC",
        )?.use { c ->
            while (c.moveToNext()) {
                items += LibraryItem(
                    uri = ContentUris.withAppendedId(collection, c.getLong(0)),
                    displayName = c.getString(1) ?: continue,
                    durationMs = c.getLong(2),
                    dateAddedSec = c.getLong(3),
                )
            }
        }
        return items
    }

    /**
     * Deletes [item]. Returns null when done, or an [IntentSender] for the system's confirmation dialog
     * (always on Android 11+, and on Android 10 for files this install didn't create).
     */
    fun delete(context: Context, item: LibraryItem): IntentSender? {
        val resolver = context.contentResolver
        if (Build.VERSION.SDK_INT >= 30) {
            return MediaStore.createDeleteRequest(resolver, listOf(item.uri)).intentSender
        }
        return try {
            resolver.delete(item.uri, null, null)
            null
        } catch (e: RecoverableSecurityException) {
            e.userAction.actionIntent.intentSender
        }
    }
}
