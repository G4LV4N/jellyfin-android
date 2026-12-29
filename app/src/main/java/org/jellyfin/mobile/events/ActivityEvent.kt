package org.jellyfin.mobile.events

import org.jellyfin.mobile.player.interaction.PlayOptions
import org.jellyfin.mobile.player.interaction.PlayerWebPreferences
import org.json.JSONArray
import java.util.UUID

sealed class ActivityEvent {
    class ChangeFullscreen(val isFullscreen: Boolean) : ActivityEvent()
    class LaunchNativePlayer(val playOptions: PlayOptions, val preferences: PlayerWebPreferences? = null) : ActivityEvent()
    class OpenUrl(val uri: String, val grantReadPermission: Boolean = false) : ActivityEvent()
    class OpenOfflineReader(
        val itemId: UUID,
        val serverId: Long,
        val userId: Long,
        val title: String,
        val seriesName: String,
        val mode: String,
        val sourceUrl: String,
        val pageIndex: Int = 0,
        val epubCfi: String = "",
        val folderName: String = "",
        val contentUri: String = "",
    ) : ActivityEvent()
    class DownloadItems(val itemIds: Collection<UUID>) : ActivityEvent()
    class OpenOfflineItem(val itemId: UUID) : ActivityEvent()
    class DeleteOfflineItem(val itemId: UUID) : ActivityEvent()
    class CastMessage(val action: String, val args: JSONArray) : ActivityEvent()
    data object RequestBluetoothPermission : ActivityEvent()
    data object OpenSettings : ActivityEvent()
    data object SelectServer : ActivityEvent()
    data object ExitApp : ActivityEvent()
    data object OpenDownloads : ActivityEvent()
}
