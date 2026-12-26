package me.haroldmartin.todos.sync

import java.io.DataOutputStream
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

// File fsync protects the bytes. The directory fsync protects the new name.
// The first write also has to persist the document directory, even when Repo
// created it immediately before this checkpoint.
internal class Checkpoint(
    private val file: Path,
    private val syncDirectory: (Path) -> Unit = { FileChannel.open(it).use { channel -> channel.force(true) } },
) {
    private val directory = file.toAbsolutePath().parent
    private var uncertain = false

    fun confirm() = syncDirectory(directory)

    fun confirmReplacement(reopen: () -> Unit) {
        check(uncertain)
        syncDirectory(directory)
        reopen()
        uncertain = false
    }

    val needsRecovery get() = uncertain

    fun write(prefix: String = "state", encode: (DataOutputStream) -> Unit) {
        check(!uncertain) { "Reopen the document after a failed directory sync" }
        if (!Files.exists(file)) {
            Files.createDirectories(directory)
            directory.parent?.let(syncDirectory)
        }
        val tmp = Files.createTempFile(directory, prefix, ".tmp")
        try {
            FileOutputStream(tmp.toFile()).use { stream ->
                val out = DataOutputStream(stream.buffered())
                encode(out)
                out.flush()
                stream.fd.sync()
            }
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            // A failed flush after rename leaves the new file visible. Never
            // overwrite it from an older in-memory branch in this process.
            uncertain = true
            confirmReplacement { }
        } finally {
            Files.deleteIfExists(tmp)
        }
    }
}
