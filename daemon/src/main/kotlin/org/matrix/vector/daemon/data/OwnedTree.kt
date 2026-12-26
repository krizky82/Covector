package org.matrix.vector.daemon.data

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileDescriptor

/**
 * Changes owner, mode and label of a directory tree that somebody less privileged can write to.
 *
 * The daemon's binder threads are root, and the trees this is used on belong to a module app or to
 * the shell. Anything done by path there can be redirected: a symlink planted in the tree, or a
 * directory swapped for one between a check and the change, hands an arbitrary root file to whoever
 * planted it. So every entry is opened without following a link, relative to the descriptor of the
 * directory it was found in, and only the opened file is changed.
 */
internal object OwnedTree {
  /** Deeper than anything legitimate, and each level holds a descriptor. */
  private const val MAX_DEPTH = 32

  /**
   * @param modeOf the permission bits for an entry, or null to leave them alone; [depth] is 0 for
   *   [root] itself.
   */
  fun apply(
      root: File,
      uid: Int,
      label: String? = null,
      modeOf: (isDirectory: Boolean, depth: Int) -> Int? = { _, _ -> null },
  ) = visit(root.path, uid, label, modeOf, 0)

  private fun visit(
      path: String,
      uid: Int,
      label: String?,
      modeOf: (Boolean, Int) -> Int?,
      depth: Int,
  ) {
    val fd =
        try {
          // O_NONBLOCK: opening a planted FIFO must not hang the daemon.
          Os.open(path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK, 0)
        } catch (e: ErrnoException) {
          // A symlink (ELOOP), a socket (ENXIO), or gone meanwhile. Not ours to touch.
          if (depth == 0) throw e
          return
        }
    try {
      val stat = Os.fstat(fd)
      val isDirectory = OsConstants.S_ISDIR(stat.st_mode)
      // A second hard link means the file also has a name outside this tree.
      if (!isDirectory && (!OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink > 1)) return

      withProcPath(fd) { self ->
        // The magic link leads to the opened file itself, whatever its name points to by now.
        if (label != null) android.os.SELinux.setFileContext(self, label)
        if (stat.st_uid != uid || stat.st_gid != uid) Os.fchown(fd, uid, uid)
        modeOf(isDirectory, depth)?.let { Os.fchmod(fd, it) }

        if (isDirectory && depth < MAX_DEPTH) {
          File(self).list()?.forEach { name ->
            visit("$self/$name", uid, label, modeOf, depth + 1)
          }
        }
      }
    } finally {
      Os.close(fd)
    }
  }

  private inline fun withProcPath(fd: FileDescriptor, block: (String) -> Unit) =
      ParcelFileDescriptor.dup(fd).use { block("/proc/self/fd/${it.fd}") }
}
