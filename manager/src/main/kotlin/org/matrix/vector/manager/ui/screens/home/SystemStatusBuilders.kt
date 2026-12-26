package org.matrix.vector.manager.ui.screens.home

import android.content.Context
import android.os.Build
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.ui.graphics.vector.ImageVector
import org.matrix.vector.ipc.IManagerService
import org.matrix.vector.manager.BuildConfig
import org.matrix.vector.manager.R
import org.matrix.vector.manager.data.model.buildStamp
import org.matrix.vector.manager.ui.components.FrameworkState
import org.matrix.vector.ui.R as UiR



internal enum class Health {
    Good,
    Warn,
    Bad,
}

internal data class FeatureCheck(
    val icon: ImageVector,
    val title: String,
    val value: String,
    val health: Health,
)

internal data class InfoItem(
    val label: String,
    val value: String,
    val detail: String? = null,
    val monospace: Boolean = true,
)

internal fun rootManagerName(presence: ManagerPresence): String =
    when (presence.rootImplementation) {
        IManagerService.ROOT_MAGISK -> "Magisk"
        IManagerService.ROOT_KERNELSU -> "KernelSU"
        IManagerService.ROOT_APATCH -> "APatch"
        else -> "Magisk / KernelSU"
    }

internal fun buildFeatureChecks(
    status: FrameworkStatus,
    device: DeviceInfo,
    context: Context,
): List<FeatureCheck> {
    fun str(id: Int) = context.getString(id)
    val hyosHealth =
        when (status.hyosState) {
            IManagerService.HYOS_READY -> Health.Good
            IManagerService.HYOS_DEGRADED -> Health.Warn
            IManagerService.HYOS_DISABLED -> Health.Warn
            else -> Health.Bad
        }
    val hyosLabel =
        when (status.hyosState) {
            IManagerService.HYOS_READY -> str(UiR.string.status_hyos_ready)
            IManagerService.HYOS_DEGRADED -> str(UiR.string.status_hyos_degraded)
            IManagerService.HYOS_DISABLED -> str(UiR.string.status_hyos_disabled)
            else -> str(UiR.string.status_hyos_unavailable)
        }
    val scopedText =
        if (status.hyosScopedApps >= 0) {
            context.getString(UiR.string.status_hyos_scoped_apps, status.hyosScopedApps)
        } else {
            str(UiR.string.status_hyos_scope_unknown)
        }

    return buildList {
        add(
            FeatureCheck(
                icon = Icons.Rounded.Extension,
                title = str(UiR.string.home_chip_xposed),
                value = status.apiVersion?.let { "API $it" } ?: str(UiR.string.status_inactive),
                health = if (status.state == FrameworkState.Active) Health.Good else Health.Bad,
            )
        )
        add(
            FeatureCheck(
                icon = Icons.Rounded.VerifiedUser,
                title = str(UiR.string.home_chip_zygisk),
                value =
                    if (status.systemServerInjected) str(R.string.info_injected)
                    else str(R.string.info_not_injected),
                health = if (status.systemServerInjected) Health.Good else Health.Bad,
            )
        )
        add(
            FeatureCheck(
                icon = Icons.Rounded.Security,
                title = str(R.string.info_selinux),
                value =
                    if (status.sepolicyLoaded) str(R.string.info_loaded)
                    else str(R.string.info_not_loaded),
                health = if (status.sepolicyLoaded) Health.Good else Health.Bad,
            )
        )
        if (device.sdkInt >= Build.VERSION_CODES.Q) {
            add(
                FeatureCheck(
                    icon = Icons.Rounded.Speed,
                    title = str(UiR.string.home_chip_dex2oat),
                    value = dex2oatLabel(context, status.dex2oatWrapperState),
                    health =
                        if (status.dex2oatWrapperState == IManagerService.DEX2OAT_OK) Health.Good
                        else Health.Bad,
                )
            )
        }
        add(
            FeatureCheck(
                icon = Icons.Rounded.Memory,
                title = str(UiR.string.home_chip_hyperos),
                value = hyosLabel,
                health = hyosHealth,
            )
        )
        add(
            FeatureCheck(
                icon = Icons.Rounded.Apps,
                title = "HyperOS scope",
                value = scopedText,
                health = if (status.hyosScopedApps >= 0) Health.Good else Health.Warn,
            )
        )
    }
}

internal fun buildRow(label: String, number: String, reported: String?): InfoItem {
    val stamp = reported?.let { buildStamp(it) }
    val detail = stamp?.commit?.let { c -> if (stamp.modified) "$c (modified)" else c }
    return InfoItem(label = label, value = number, detail = detail)
}

internal fun buildReportSections(
    status: FrameworkStatus,
    device: DeviceInfo,
    context: Context,
): List<Pair<String, List<InfoItem>>> {
    fun str(id: Int) = context.getString(id)
    val checks = buildFeatureChecks(status, device, context)
    return listOf(
        str(R.string.info_section_build) to
            listOf(
                buildRow(str(R.string.info_framework_version), status.versionLabel ?: "—", status.commit),
                buildRow(
                    str(R.string.info_manager_version),
                    "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                    BuildConfig.VERSION_HASH,
                ),
                InfoItem(str(R.string.info_manager_package), context.packageName),
            ),
        str(R.string.info_section_health) to
            checks.map { InfoItem(it.title, it.value, monospace = false) },
        str(R.string.info_section_device) to
            listOf(
                InfoItem(str(R.string.info_android), "${device.androidRelease} (API ${device.sdkInt})"),
                InfoItem(str(R.string.info_device), device.device, monospace = false),
                InfoItem(str(R.string.info_abi), device.abi),
                InfoItem(str(UiR.string.home_kernel), System.getProperty("os.version") ?: "?"),
            ),
    )
}

internal fun dex2oatLabel(context: Context, state: Int): String =
    context.getString(
        when (state) {
            IManagerService.DEX2OAT_OK -> R.string.info_supported
            IManagerService.DEX2OAT_CRASHED -> R.string.info_dex2oat_crashed
            IManagerService.DEX2OAT_MOUNT_FAILED -> R.string.info_dex2oat_mount_failed
            IManagerService.DEX2OAT_SELINUX_PERMISSIVE -> R.string.info_dex2oat_selinux_permissive
            IManagerService.DEX2OAT_SEPOLICY_INCORRECT -> R.string.info_dex2oat_sepolicy_incorrect
            else -> R.string.info_unsupported
        }
    )
