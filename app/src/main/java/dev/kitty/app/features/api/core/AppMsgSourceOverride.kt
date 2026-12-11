package dev.kitty.app.features.api.core

/**
 * Source-app ("尾巴") override applied to outgoing documents that carry an `<appinfo>` block.
 *
 * The settings feature `CustomAppMsgSource` writes the configured pair here when it is enabled, and
 * the send paths apply it right before the payload is handed to the host. Keeping the state in the
 * API layer means the send code never has to reach into a feature object.
 *
 * Two shapes exist in practice and both are handled:
 * - appmsg (stickers, links, mini programs): `<appmsg appid="…">` plus `<appinfo><appname>`;
 * - image messages: an `<img>` element plus `<appinfo><appid>…</appid><appname>…</appname>`.
 *
 * The client renders `<appname>` verbatim and resolves the source icon from the appid alone, so the
 * fields are independent: an unknown appid still shows the custom name with a fallback icon.
 */
object AppMsgSourceOverride {
    @Volatile var appId: String = ""

    @Volatile var appName: String = ""

    /** Set by the owning feature; false leaves every outgoing document untouched. */
    @Volatile var enabled: Boolean = false

    /**
     * Marks "this send came from Kitty itself". The sticker hook reacts to the host's own emoji
     * sends, and Kitty calls the same host method for a plain replay, so the two must not recurse.
     */
    val ownSend: ThreadLocal<Boolean> = ThreadLocal.withInitial { false }

    fun applyTo(xml: String): String = if (enabled) rewrite(xml, appId, appName) else xml

    /**
     * Rewrites [xml] so it carries [appId]/[appName] as its source app. Blank arguments keep the
     * document's own value, which makes "only rename the label" and "only swap the icon" both work.
     */
    fun rewrite(xml: String, appId: String, appName: String): String {
        if (appId.isBlank() && appName.isBlank()) return xml
        var result = xml
        if (appId.isNotBlank()) result = replaceAppId(result, appId.trim())
        if (appName.isNotBlank()) result = replaceAppName(result, appName)
        return result
    }

    /**
     * Sticker shells. A sticker send is `<msg><emoji md5="…"/></msg>`: type 47 (or 1048625 for the
     * sogou variant), which carries no appmsg and therefore no source line at all. Rendering one
     * requires the appmsg shape, so the shell below is the whole document with the sticker's md5
     * filled in; the host then stores it as a normal appmsg type 8.
     */
    fun buildStickerShell(
        md5: String,
        appId: String,
        appName: String,
        emojiInfo: String? = null,
        totalLen: String? = null,
    ): String {
        val id = if (appId.isBlank()) "" else " appid=\"${escape(appId)}\"" 
        val info =
            if (appId.isBlank() && appName.isBlank()) {
                ""
            } else {
                "<appinfo><version>$DEFAULT_APP_VERSION</version>" +
                    (if (appName.isBlank()) "" else "<appname>${escape(appName)}</appname>") +
                    "</appinfo>"
            }
        val title = if (appName.isBlank()) "" else "<title>${escape(appName)}</title>"
        // The client only treats the row as a sticker when <emojiinfo> is present; carrying the
        // md5 alone is enough for it to resolve the resource from the local emoji store.
        val emojiBlock = "<emojiinfo>${emojiInfo ?: stickerEmojiInfo(md5)}</emojiinfo>"
        return "<msg>" +
            "<appmsg$id sdkver=\"0\">$title<type>8</type>" +
            "<appattach><totallen>${totalLen ?: "0"}</totallen><emoticonmd5>$md5</emoticonmd5>" +
            "<fileext>pic</fileext><attachid>0:0:$md5</attachid><aeskey></aeskey>" +
            "$emojiBlock</appattach>" +
            "</appmsg>$info</msg>"
    }

    /**
     * Minimal emojiinfo document: protobuf field 1 holds the md5 string, which is the only part the
     * sender's client needs to look the sticker up locally.
     */
    private fun stickerEmojiInfo(md5: String): String {
        // field 1 is the md5 as a 32-character ASCII string, not the 16 raw bytes: real payloads
        // decode to `0a 20 <ascii md5>`, and the raw-byte form is what made the client fall back to
        // a card.
        val ascii = md5.toByteArray(Charsets.US_ASCII)
        val bytes = ByteArray(2 + ascii.size)
        bytes[0] = 0x0a
        bytes[1] = ascii.size.toByte()
        ascii.copyInto(bytes, 2)
        return java.util.Base64.getEncoder().encodeToString(bytes)
    }

    /** True when [content] is a sticker document (`<msg><emoji …>`). */
    fun isStickerContent(content: String): Boolean = EMOJI_CONTENT.containsMatchIn(content)

    fun stickerMd5(content: String): String? {
        EMOJI_MD5.find(content)?.groupValues?.get(1)?.takeIf { it.length == 32 }?.let { return it }
        // Stored sticker rows are not XML: `talker:timestamp:flag:md5::mode`.
        return COMPACT_MD5.find(content)?.groupValues?.get(1)
    }

    private fun replaceAppId(xml: String, appId: String): String {
        val value = escape(appId)
        APPID_ATTR.find(xml)?.let {
            return xml.replaceRange(it.range, "appid=\"$value\"")
        }
        // Image messages carry the appid as an <appinfo> child instead of an <appmsg> attribute.
        APPID_ELEMENT.find(xml)?.let {
            return xml.replaceRange(it.range, "<appid>$value</appid>")
        }
        val tag = APPMSG_TAG.find(xml) ?: return xml
        return xml.replaceRange(tag.range, "<appmsg appid=\"$value\"${tag.groupValues[1]}>")
    }

    private fun replaceAppName(xml: String, appName: String): String {
        val value = escape(appName)
        val block = APPINFO_BLOCK.find(xml)
        if (block != null) {
            val blockText = block.value
            val nameTag = APPNAME_TAG.find(blockText)
            val patched =
                if (nameTag != null) {
                    blockText.replaceRange(nameTag.range, "<appname>$value</appname>")
                } else {
                    blockText.replace("</appinfo>", "<appname>$value</appname></appinfo>")
                }
            return xml.replaceRange(block.range, patched)
        }
        // No <appinfo> yet: insert one just before the root element closes.
        val close = MESSAGE_CLOSE.find(xml) ?: return xml
        val info =
            "<appinfo><version>$DEFAULT_APP_VERSION</version>" +
                "<appname>$value</appname></appinfo>"
        return xml.substring(0, close.range.first) + info + xml.substring(close.range.first)
    }

    private fun escape(value: String): String =
        value
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")

    private const val DEFAULT_APP_VERSION = "1"

    private val APPMSG_TAG = Regex("""<appmsg\b([^>]*)>""")
    private val APPID_ATTR = Regex("""\bappid\s*=\s*"[^"]*"""")
    private val APPID_ELEMENT = Regex("""<appid>.*?</appid>""", RegexOption.DOT_MATCHES_ALL)
    private val APPINFO_BLOCK = Regex("""<appinfo>.*?</appinfo>""", RegexOption.DOT_MATCHES_ALL)
    private val APPNAME_TAG = Regex("""<appname>.*?</appname>""", RegexOption.DOT_MATCHES_ALL)
    private val MESSAGE_CLOSE = Regex("""</msg>""")
    private val EMOJI_CONTENT = Regex("""<emoji\b[^>]*>""")
    private val EMOJI_MD5 = Regex("""\bmd5="([0-9a-fA-F]{32})"""")
    private val COMPACT_MD5 = Regex("""(?:^|:)([0-9a-fA-F]{32})(?::|$)""")
}
