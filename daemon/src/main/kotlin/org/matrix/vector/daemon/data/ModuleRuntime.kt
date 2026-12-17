package org.matrix.vector.daemon.data

// Pure Kotlin (no `android.*`), host-tested by `daemon/src/test-host/run.sh`.
//
// The manager carries an identical copy of this rule in
// `manager-ui/.../ui/module/ModuleRuntime.kt` (the two Gradle modules share no source set). Both
// must agree, so a change here is a change there, with the same tests.

/** Which runtime loads a module. Stored in `modules.runtime` as [HyosSelection.RUNTIME_XPOSED] / [HyosSelection.RUNTIME_HYOS]. */
enum class ModuleRuntime {
  XPOSED,
  HYOS,
}

/** Manifest `<meta-data>` key a HyperOS module sets to `true`. */
const val HYOS_META_KEY = "vector.hyos.module"

/** The APK entry a HyperOS module must carry: its arm64 library. */
const val HYOS_LIB_ENTRY = "lib/arm64-v8a/${HyosSelection.LIB_NAME}"

/**
 * Whether a `vector.hyos.module` meta-data value means "yes". `android:value="true"` arrives as a
 * Boolean; a string "true" (any case, trimmed) is accepted too. Anything else — "false", "1", a
 * number, absent — is no.
 */
fun isHyosFlag(value: Any?): Boolean =
    when (value) {
      is Boolean -> value
      is String -> value.trim().equals("true", ignoreCase = true)
      else -> false
    }

/**
 * The runtime a package is a module for, or null when it is not a module.
 *
 * - Xposed markers (legacy meta-data or the modern libxposed entries) win ties: [ModuleRuntime.XPOSED].
 * - Otherwise the HyperOS flag AND the arm64 library [HYOS_LIB_ENTRY] in [apkEntries]: [ModuleRuntime.HYOS].
 * - The flag without the library is not a module.
 *
 * [hyosFlag] is already parsed by the caller (see [isHyosFlag]).
 */
fun classifyRuntime(
    xposedMarkers: Boolean,
    hyosFlag: Boolean,
    apkEntries: Collection<String>,
): ModuleRuntime? =
    when {
      xposedMarkers -> ModuleRuntime.XPOSED
      hyosFlag && HYOS_LIB_ENTRY in apkEntries -> ModuleRuntime.HYOS
      else -> null
    }
