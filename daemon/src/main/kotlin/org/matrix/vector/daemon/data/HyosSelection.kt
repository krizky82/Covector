package org.matrix.vector.daemon.data

import org.matrix.vector.daemon.env.HyosProtocol

// Pure Kotlin (no `android.*`): the decisions behind the HyperOS module service, kept apart from
// the database, the package manager and the socket so they can be tested on the host by
// `daemon/src/test-host/run.sh`. [HyosModules] and `HyosSocketServer` only gather inputs for these
// functions and act on what they return.

/** One native_init library of one Xposed module to load into a target, as served by `HyosSocketServer`. */
data class HyosModule(
    /** The protocol's entry id: `"<modulePkg>:<libName>"`, never containing `/`. */
    val id: String,
    val modulePkg: String,
    val apkPath: String,
    /** The zip entry holding the library, e.g. `lib/arm64-v8a/libfoo.so`. */
    val libEntry: String,
    /** The library's basename, sent as `lib_name`. */
    val libName: String,
    val config: String,
    /**
     * Where the library sits inside [apkPath] when it is stored uncompressed and aligned (so the
     * linker can map it in place), else 0/0. Set on the served copy to what was actually sent.
     */
    val libOffset: Long = 0,
    val libSize: Long = 0,
)

/** One `modules` x `scope` row, as read from the database. */
data class HyosScopeRow(
    val modulePkg: String,
    val apkPath: String?,
    val enabled: Boolean,
    val appPkg: String,
    val userId: Int,
)

object HyosSelection {
  /** The framework's own row in `modules`, never a module. */
  const val SELF = "lspd"

  /**
   * The rows that make a module load into ([pkg], [userId]): enabled, and a scope row naming
   * exactly that package and user. One per module, ordered by module package so the reply is
   * stable. Not truncated: the protocol limit applies to libraries, see [cap].
   */
  fun select(rows: List<HyosScopeRow>, pkg: String, userId: Int): List<HyosScopeRow> =
      rows
          .asSequence()
          .filter { it.enabled }
          .filter { it.appPkg == pkg && it.userId == userId }
          // No apk_path test: the stored path may be "" or stale; HyosModules finds the APK
          // through [apkCandidates] and skips the module only when there is none anywhere.
          .filter { it.modulePkg != SELF }
          .distinctBy { it.modulePkg }
          .sortedBy { it.modulePkg }
          .toList()

  /**
   * The library basenames a `native_init.list` / `assets/native_init` declares: one per line,
   * trimmed, `#` comments and blanks dropped. Anything that is not a plain `*.so` basename
   * (path separators, `..`) is dropped, so a module cannot name another path.
   */
  fun parseNativeList(text: String): List<String> =
      text
          .lineSequence()
          .map { it.trim() }
          .filter { it.isNotEmpty() && !it.startsWith("#") }
          .filter { '/' !in it && '\\' !in it && ".." !in it && it.endsWith(".so") }
          .distinct()
          .toList()

  /**
   * The libraries a module declares: the modern list ([modern], `META-INF/xposed/native_init.list`)
   * when it yields any, else the legacy one ([legacy], `assets/native_init`). Null means the file
   * is absent or unreadable.
   */
  fun nativeLibs(modern: String?, legacy: String?): List<String> =
      modern?.let(::parseNativeList)?.takeIf { it.isNotEmpty() }
          ?: legacy?.let(::parseNativeList).orEmpty()

  /**
   * The APKs to search for a module's libraries, in order: what the package manager reports now
   * (base, then splits) first, then the path stored in `modules.apk_path`, which may be stale or
   * "". Empty means no APK anywhere, and the module is skipped.
   */
  fun apkCandidates(pmPaths: List<String?>, storedPath: String?): List<String> =
      (pmPaths + storedPath).filterNotNull().filter { it.isNotEmpty() }.distinct()

  /** The entry to extract for the first ABI in [abis] (preference order) the APK carries, or null. */
  fun libEntryFor(abis: List<String>, libName: String, hasEntry: (String) -> Boolean): String? =
      abis.asSequence().map { "lib/$it/$libName" }.firstOrNull(hasEntry)

  /** No more libraries than one reply can carry; order preserved. */
  fun cap(mods: List<HyosModule>): List<HyosModule> = mods.take(HyosProtocol.MAX_MODULES)

  fun toEntries(mods: List<HyosModule>): List<HyosProtocol.ModuleEntry> =
      mods.map { HyosProtocol.ModuleEntry(it.id, it.libName, it.config, it.libOffset, it.libSize) }
}

/**
 * Who may be served what.
 *
 * The socket is root-only, and the only legitimate peer is the root companion, which forwards the
 * app's uid (taken from SO_PEERCRED on its own socket to the app) in the Request. So Request.uid is
 * trusted ONLY when the peer's own uid is 0; any other peer is rejected. Request.package must then
 * be a package that uid really owns in its user, as the package manager says, or nothing is
 * served: an app never gets another app's modules.
 */
object HyosIdentity {
  const val PER_USER_RANGE = 100000
  const val FIRST_APPLICATION_UID = 10000
  private const val FIRST_ISOLATED_APP_ID = 90000
  private const val LAST_ISOLATED_APP_ID = 99999

  sealed interface Verdict {
    /** The peer is not root: send an empty reply and close. */
    data object RejectPeer : Verdict

    /** A well-formed request that gets no modules. */
    data object Empty : Verdict

    /** Serve the modules scoped to this package in this user. */
    data class Serve(val packageName: String, val userId: Int) : Verdict
  }

  /** An app uid, not a system uid and not an isolated process. */
  fun isTargetUid(uid: Int): Boolean {
    if (uid < 0) return false
    val appId = uid % PER_USER_RANGE
    return appId >= FIRST_APPLICATION_UID && appId !in FIRST_ISOLATED_APP_ID..LAST_ISOLATED_APP_ID
  }

  /**
   * [ownerUidOf] answers the uid that owns a package in a user (null when that user does not have
   * it). Any exception from it is an internal error and yields [Verdict.Empty].
   */
  fun verdict(peerUid: Int, req: HyosProtocol.Request, ownerUidOf: (String, Int) -> Int?): Verdict {
    if (peerUid != 0) return Verdict.RejectPeer
    if (!isTargetUid(req.uid) || req.packageName.isEmpty()) return Verdict.Empty
    val userId = req.uid / PER_USER_RANGE
    val owner = runCatching { ownerUidOf(req.packageName, userId) }.getOrNull()
    if (owner == null || owner != req.uid) return Verdict.Empty
    return Verdict.Serve(req.packageName, userId)
  }
}
