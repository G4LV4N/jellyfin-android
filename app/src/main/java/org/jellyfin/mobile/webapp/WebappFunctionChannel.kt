package org.jellyfin.mobile.webapp

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ChannelIterator

/**
 * Allows to call functions within the webapp
 */
class WebappFunctionChannel {
    private val internalChannel = Channel<String>()

    operator fun iterator(): ChannelIterator<String> = internalChannel.iterator()

    fun call(action: String) = internalChannel.trySend(action).isSuccess

    // Web component helpers
    fun callPlaybackManagerAction(action: String) = call("$PLAYBACK_MANAGER.$action();")
    fun setVolume(volume: Int) = call(
        "$PLAYBACK_MANAGER.sendCommand({" +
            "Name: 'SetVolume', Arguments: { Volume: $volume }" +
            "});",
    )

    fun seekTo(pos: Long) = call("$PLAYBACK_MANAGER.seekMs($pos);")
    fun goBack() = call("$NAVIGATION_HELPER.goBack();")
    fun notifyDownloadsChanged() = call("window.dispatchEvent(new CustomEvent('myjellyfin-downloads-changed'));")
    fun refreshHome() = call(
        "(function(){" +
            "window.dispatchEvent(new CustomEvent('myjellyfin-refresh-home'));" +
            "var active=document.querySelector('.page:not(.hide) .sections');" +
            "if(active && window.Events){try{window.Events.trigger(document,'viewshow');}catch(e){}}" +
            "if(window.location && /home/i.test(window.location.hash||'')){" +
            "try{document.dispatchEvent(new CustomEvent('myjellyfin-home-dirty'));}catch(e){}" +
            "}" +
            "})();",
    )

    companion object {
        private const val NAVIGATION_HELPER = "window.NavigationHelper"
        private const val PLAYBACK_MANAGER = "$NAVIGATION_HELPER.playbackManager"
    }
}
