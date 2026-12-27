fun main(args: Array<String>) {
    val link = args.getOrNull(1) ?: readln()
    // ruleid: pairing-link-in-arguments
    Pairing(link)
    // ruleid: pairing-link-in-arguments
    Pairing(args[1])
    // ok: pairing-link-in-arguments
    Pairing(readln())
    // ok: pairing-link-in-arguments
    Pairing(pairWithPin(args[1], "JVM", readln()))
    // ruleid: checkpoint-outside-writer
    Files.move(tmp, file, ATOMIC_MOVE)
}

class Checkpoint {
    private var uncertain = false

    fun unsafeRetry() {
        // ruleid: checkpoint-recovery-barrier
        uncertain = false
    }

    fun confirmReplacement(reopen: () -> Unit) {
        syncDirectory(directory)
        reopen()
        // ok: checkpoint-recovery-barrier
        uncertain = false
    }
}

class ReplicaLocation {
    fun open(allowDownload: Boolean, open: (Path) -> Replica): Replica {
        // ruleid: replica-selector-recovery
        val active = current()
        // ruleid: replica-selector-recovery
        val pending = read(download)
        // ruleid: replica-selector-recovery
        val previous = read(selection)
        // ruleid: replica-selector-recovery
        val fallback = read(recovery)
        // ruleid: replica-selector-recovery
        val unsafe = selected(fallback)
        // ok: replica-selector-recovery
        val choice = resolve(allowDownload)
        return open(choice.active)
    }
}
