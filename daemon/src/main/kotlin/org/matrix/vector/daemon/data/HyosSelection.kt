package org.matrix.vector.daemon.data

import java.nio.charset.StandardCharsets
import org.matrix.vector.daemon.env.HyosProtocol

// Pure Kotlin (no `android.*`): the decisions behind the HyperOS module service, kept apart from
// the database, the package manager and the socket so they can be tested on the host by
// `daemon/src/test-host/run.sh`. [HyosModules] and `HyosSocketServer` only gather inputs for these
// functions and act on what they return.

/** One HyperOS module to load into a target, as served by `HyosSocketServer`. */
data class HyosModule(
    /** The module's package name; the protocol's module id. */
    val id: String,
    val apkPath: String,
    /** The zip entry holding the library, e.g. `lib/arm64-v8a/libvxh_module.so`. */
    val libEntry: String,
    val config: String,
)

/** One `modules` x `scope` row, as read from the database. */
data class HyosScopeRow(
    val modulePkg: String,
    val apkPath: String?,
    val enabled: Boolean,
    val runtime: Int,
    val appPkg: String,
    val userId: Int,
)

object HyosSelection {
  /** Values of `modules.runtime`. */
  const val RUNTIME_XPOSED = 0
  const val RUNTIME_HYOS = 1

  /** The one library a HyperOS module ships per ABI, and the `lib_name` sent in a Reply. */
  const val LIB_NAME = "libvxh_module.so"

  /** The framework's own row in `modules`, never a module. */
  private const val SELF = "lspd"

  /**
   * The rows that make a module load into ([pkg], [userId]): enabled, HyperOS runtime, and a scope
   * row naming exactly that package and user. One per module, ordered by module package so the
   * reply is stable, and no more than the protocol can carry.
   */
  fun select(rows: List<HyosScopeRow>, pkg: String, userId: Int): List<HyosScopeRow> =
      rows
          .asSequence()
          .filter { it.enabled && it.runtime == RUNTIME_HYOS }
          .filter { it.appPkg == pkg && it.userId == userId }
          // No apk_path test here: enableModule stores "" and ConfigCache never fills it in for a
          // HyperOS APK (it has no xposed_init / java_init.list). HyosModules.resolve finds the
          // APK through [apkCandidates] and skips the row only when there is none anywhere.
          .filter { it.modulePkg != SELF }
          .distinctBy { it.modulePkg }
          .sortedBy { it.modulePkg }
          .take(HyosProtocol.MAX_MODULES)
          .toList()

  /**
   * The APKs to search for a module's library, in order: what the package manager reports now
   * (base, then splits) first, then the path stored in `modules.apk_path`, which may be stale or
   * "". Empty means no APK anywhere, and the module is skipped.
   */
  fun apkCandidates(pmPaths: List<String?>, storedPath: String?): List<String> =
      (pmPaths + storedPath).filterNotNull().filter { it.isNotEmpty() }.distinct()

  fun libEntryName(abi: String) = "lib/$abi/$LIB_NAME"

  /**
   * The entry to extract for the first ABI in [abis] (preference order) the APK carries, or null.
   */
  fun libEntryFor(abis: List<String>, hasEntry: (String) -> Boolean): String? =
      abis.asSequence().map(::libEntryName).firstOrNull(hasEntry)

  /** A config that does not fit a protocol string is dropped rather than truncated. */
  fun clampConfig(config: String?): String {
    if (config == null) return ""
    return if (config.toByteArray(StandardCharsets.UTF_8).size > HyosProtocol.MAX_STR) "" else config
  }

  fun toEntries(mods: List<HyosModule>): List<HyosProtocol.ModuleEntry> =
      mods.map { HyosProtocol.ModuleEntry(it.id, LIB_NAME, it.config) }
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
