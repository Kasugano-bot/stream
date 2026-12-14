package io.github.kasuganobot.stream.updater

import io.github.kasuganobot.stream.core.model.ReleaseUpdateInfo
import java.io.File

sealed interface UpdateDownloadState {
    data object Idle : UpdateDownloadState

    data object Checking : UpdateDownloadState

    data class UpToDate(val version: String) : UpdateDownloadState

    data class Available(val info: ReleaseUpdateInfo) : UpdateDownloadState

    data class Downloading(
        val info: ReleaseUpdateInfo,
        val bytesRead: Long,
        val totalBytes: Long,
        val progress: Float
    ) : UpdateDownloadState

    data class ReadyToInstall(
        val info: ReleaseUpdateInfo,
        val apkFile: File
    ) : UpdateDownloadState

    data class Error(
        val message: String,
        val isPrivateOrNotFound: Boolean = false
    ) : UpdateDownloadState
}
