package mby.selfpush.core.data

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import mby.selfpush.core.model.OutgoingFile

/**
 * The app's own copies of files waiting in the outbox. A shared file is
 * readable only while the share screen is open, so it is copied here before
 * it is queued and deleted once the server has it.
 */
class OutboxFiles internal constructor(private val dir: File) {
    /** Copies [input] and closes it. Returns null when it can't be read or stored. */
    suspend fun copy(input: InputStream, name: String, mediaType: String): OutgoingFile? = withContext(Dispatchers.IO) {
        val target = File(dir, UUID.randomUUID().toString())
        try {
            dir.mkdirs()
            val digest = MessageDigest.getInstance("SHA-256")
            var size = 0L
            input.use { source ->
                target.outputStream().use { out ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        ensureActive()
                        val read = source.read(buffer)
                        if (read < 0) break
                        digest.update(buffer, 0, read)
                        out.write(buffer, 0, read)
                        size += read
                    }
                }
            }
            OutgoingFile(target.path, name, mediaType, size, digest.digest().toHexString())
        } catch (e: IOException) {
            target.delete()
            null
        } catch (e: SecurityException) {
            target.delete()
            null
        } finally {
            if (!isActive) target.delete()
        }
    }

    /** Lowercase SHA-256 of [file], or null when it can't be read. */
    internal suspend fun checksum(file: File): String? = withContext(Dispatchers.IO) {
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { source ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val read = source.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            digest.digest().toHexString()
        } catch (e: IOException) {
            null
        }
    }

    /** Deletes a copy that will not be sent after all, such as that of a cancelled share. */
    fun discard(file: OutgoingFile) = delete(file.path)

    internal fun delete(path: String) {
        File(path).takeIf { it.parentFile == dir }?.delete()
    }

    /**
     * Deletes the copies that no outbox entry needs, such as those of an
     * interrupted share. A recent copy may belong to a share that is still
     * being queued, so it is left for a later run.
     */
    internal suspend fun keepOnly(paths: Set<String>) = withContext(Dispatchers.IO) {
        val cutoff = System.currentTimeMillis() - STRAY_AGE_MILLIS
        dir.listFiles()?.forEach { if (it.path !in paths && it.lastModified() < cutoff) it.delete() }
    }

    private companion object {
        const val STRAY_AGE_MILLIS = 60 * 60 * 1000L
    }
}