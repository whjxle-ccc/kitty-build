package dev.kitty.app.features.items.chat

import com.composables.icons.materialsymbols.MaterialSymbols
import com.composables.icons.materialsymbols.outlined.Exposure_plus_1
import dev.kitty.app.R
import dev.kitty.app.features.api.core.AppMsgSourceOverride
import dev.kitty.app.features.api.core.WeMessageApi
import dev.kitty.app.features.api.core.WeServiceApi
import dev.kitty.app.features.api.core.models.MessageInfo
import dev.kitty.app.features.api.core.models.MessageType
import dev.kitty.app.features.api.ui.WeChatMessageContextMenuApi
import dev.kitty.app.features.core.FeatureCategoryIds
import dev.kitty.app.features.core.SwitchFeature
import dev.kitty.app.i18n.localizedString
import dev.kitty.app.ui.utils.ExposurePlus1Icon
import dev.kitty.app.utils.AudioUtils
import dev.kitty.app.utils.WeLogger
import dev.kitty.app.utils.serialization.XmlUtils
import dev.kitty.app.utils.android.showToastSuspend
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

object RepeatMessages : SwitchFeature(), WeChatMessageContextMenuApi.IMenuItemsProvider {
    override val technicalId = "消息复读"
    override val nameRes = R.string.feature_repeat_messages_name
    override val categoryIds = listOf(FeatureCategoryIds.CHAT)
    override val descriptionRes = R.string.feature_repeat_messages_description

    private const val TAG = "RepeatMessages"

    override fun onEnable() {
        WeChatMessageContextMenuApi.addProvider(this)
    }

    override fun onDisable() {
        WeChatMessageContextMenuApi.removeProvider(this)
    }

    @Suppress("DEPRECATION")
    private val SUPPORTED_MSG_TYPES =
        setOf(
            MessageType.TEXT,
            MessageType.QUOTE,
            MessageType.APP,
            MessageType.IMAGE,
            MessageType.VOICE,
            MessageType.VIDEO,
            MessageType.MICRO_VIDEO,
            MessageType.STICKER,
            MessageType.SO_GOU_EMOJI,
        )

    fun isSupported(msgInfo: MessageInfo): Boolean = msgInfo.type in SUPPORTED_MSG_TYPES

    override fun getMenuItems(): List<WeChatMessageContextMenuApi.MenuItem> =
        listOf(
            WeChatMessageContextMenuApi.MenuItem(
                777008,
                localizedString(R.string.chat_repeat_menu),
                ExposurePlus1Icon,
                MaterialSymbols.Outlined.Exposure_plus_1,
                isSupported = ::isSupported,
                onClick = { view, _, msgInfo ->
                    val context = view.context

                    CoroutineScope(Dispatchers.IO).launch {
                        val sent = repeatMessage(msgInfo)
                        if (!sent) {
                            showToastSuspend(
                                context,
                                context.localizedString(R.string.chat_repeat_failed),
                            )
                        }
                    }
                },
            ),
        )

    @Suppress("DEPRECATION")
    fun repeatMessage(msgInfo: MessageInfo): Boolean = runCatching {
        when (msgInfo.type) {
            MessageType.TEXT -> {
                WeMessageApi.sendText(msgInfo.talker, msgInfo.actualContent)
            }

            MessageType.IMAGE -> {
                repeatImage(msgInfo)
            }

            MessageType.VOICE -> {
                repeatVoice(msgInfo)
            }

            MessageType.VIDEO,
            MessageType.MICRO_VIDEO -> {
                repeatVideo(msgInfo)
            }

            MessageType.STICKER,
            MessageType.SO_GOU_EMOJI -> {
                repeatEmoji(msgInfo)
            }

            // Links, mini programs and files carry an <appmsg> document; replaying it is the same
            // path WeChat uses when the message is forwarded.
            MessageType.APP -> {
                val stickerMd5 =
                    if (XmlUtils.extractXmlTag(msgInfo.actualContent, "type").trim() == "8") {
                        AppMsgSourceOverride.stickerMd5(msgInfo.actualContent)
                    } else {
                        null
                    }
                if (stickerMd5 != null) {
                    val sent = WeMessageApi.sendEmojiByMd5(msgInfo.talker, stickerMd5)
                    WeLogger.i(TAG, "repeat appmsg sticker: md5=$stickerMd5 accepted=$sent")
                    sent
                } else {
                    val sent = WeMessageApi.sendXmlAppMsg(msgInfo.talker, msgInfo.actualContent)
                    WeLogger.i(TAG, "repeat xml message: type=${msgInfo.typeCode} accepted=$sent")
                    sent
                }
            }

            // Locations and cards put a <msg> document here, not an <appmsg> one. Sending it through
            // sendXmlAppMsg made WeChat render an empty card with a red exclamation mark, which is
            // worse than reporting a failure: refuse instead.
            MessageType.CARD,
            MessageType.LOCATION,
            MessageType.SYSTEM_LOCATION -> {
                WeLogger.w(TAG, "repeat: type ${msgInfo.typeCode} has no appmsg body, skipped")
                false
            }

            MessageType.QUOTE -> {
                val quote = msgInfo.toQuoteMessage()!!
                val content = quote.title
                WeLogger.i(
                    TAG,
                    "repeat quote: destination=${msgInfo.talker}, messageId=${msgInfo.id}, " +
                        "quotedMsgSvrId=${quote.svrid}, contentLength=${content.length}",
                )
                val sent = WeMessageApi.sendQuoteText(msgInfo.talker, quote.svrid, content)
                WeLogger.i(TAG, "repeat quote result: accepted=$sent")
                sent
            }

            else -> {
                // WeChat encodes some appmsg variants as `(subtype shl 16) or 49`, e.g. file
                // messages arrive as 1090519089, which no enum value matches. Their content is the
                // same appmsg XML, so replay it the way the APP branch does.
                val content = msgInfo.actualContent
                if (content.trimStart().startsWith("<")) {
                    val sent = WeMessageApi.sendXmlAppMsg(msgInfo.talker, content)
                    WeLogger.i(
                        TAG,
                        "repeat type ${msgInfo.typeCode} as appmsg xml: accepted=$sent",
                    )
                    sent
                } else {
                    WeLogger.w(TAG, "repeat: unsupported message type ${msgInfo.typeCode}")
                    false
                }
            }
        }
    }
        .getOrElse {
            WeLogger.e(TAG, "failed to repeat message: type=${msgInfo.typeCode}", it)
            false
        }

    private fun repeatImage(msgInfo: MessageInfo): Boolean {
        WeLogger.i(TAG, "repeat image: caching source image")
        val imagePath =
            WeMessageApi.cacheImage(msgInfo.serverId)
                ?: run {
                    WeLogger.w(TAG, "repeat image failed: source image is unavailable")
                    return false
                }
        WeLogger.i(TAG, "repeat image: submitting cached image through normal send path")
        return WeMessageApi.sendImage(msgInfo.talker, imagePath)
    }

    private fun repeatVoice(msgInfo: MessageInfo): Boolean {
        val encPath = msgInfo.imagePath ?: return false
        val voicePath = WeMessageApi.getVoiceFullPath(encPath)
        val durationMs = AudioUtils.getDurationMs(voicePath).toInt()
        return WeMessageApi.sendVoice(msgInfo.talker, voicePath, durationMs)
    }

    private fun repeatVideo(msgInfo: MessageInfo): Boolean {
        val mp4Path = WeServiceApi.getVideoMp4PathFromMsgInfo(msgInfo)
        return WeMessageApi.sendVideo(msgInfo.talker, mp4Path)
    }

    private fun repeatEmoji(msgInfo: MessageInfo): Boolean {
        val md5 = msgInfo.stickerMd5 ?: return false
        return WeMessageApi.sendEmojiByMd5(msgInfo.talker, md5)
    }
}
