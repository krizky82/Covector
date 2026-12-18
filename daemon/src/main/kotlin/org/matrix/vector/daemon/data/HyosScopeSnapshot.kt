package org.matrix.vector.daemon.data

// Pure Kotlin (no `android.*`): host-tested by `daemon/src/test-host/run.sh`.

/**
 * The scope snapshot: a small file the daemon writes so the root companion can answer "nothing
 * is scoped to this app" without asking the daemon.
 *
 * ```
 * VXS1
 * t0 <ms>                      wall clock taken BEFORE the data below was read
 * file <inode> <path>          each config database file (inode 0: absent); journal/WAL included
 * app <user> <package>         every app with at least one enabled module scoped to it
 * ```
 *
 * It is valid while none of the listed files was modified at or after [t0] (less [MARGIN_MS], which
 * covers the coarse kernel clock behind file times) and every inode is unchanged. A write after the
 * snapshot was read therefore always invalidates it; the companion then asks the daemon, which
 * rewrites it. The rule is implemented twice (here and in `companion.cpp`, `ScopeSnapshot`).
 */
object HyosScopeSnapshot {
  const val MAGIC = "VXS1"

  /** A file counts as modified "after t0" if its time is within this much before t0. */
  const val MARGIN_MS = 25L

  data class FileStamp(val path: String, val inode: Long)

  /** What a file looks like right now: its inode and modification time (ms), or null if absent. */
  data class Current(val inode: Long, val mtimeMs: Long)

  fun format(t0Ms: Long, files: List<FileStamp>, apps: Collection<Pair<String, Int>>): String =
      buildString {
        append(MAGIC).append('\n')
        append("t0 ").append(t0Ms).append('\n')
        for (f in files) append("file ").append(f.inode).append(' ').append(f.path).append('\n')
        for ((pkg, user) in apps.toSortedSet(compareBy({ it.second }, { it.first })))
            append("app ").append(user).append(' ').append(pkg).append('\n')
      }

  fun isValid(t0Ms: Long, files: List<FileStamp>, now: (String) -> Current?): Boolean {
    for (f in files) {
      val cur = now(f.path)
      if (f.inode == 0L) {
        if (cur != null) return false // appeared since
      } else {
        if (cur == null || cur.inode != f.inode) return false
        if (cur.mtimeMs + MARGIN_MS > t0Ms) return false
      }
    }
    return true
  }
}
