package dev.kitty.app.features.items.chat

import dev.kitty.app.data.KvStore.prefOption
import dev.kitty.app.utils.WeLogger
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Cache of sticker CDN documents.
 *
 * A sticker message that WeChat itself composed carries `<emojiinfo>` — the server-issued document
 * with the CDN urls, filekey and size needed to render the sticker as a sticker. A plain sticker
 * send (type 47) has none of that, so rebuilding one as an appmsg without the document renders a
 * card. Any such document we have already seen can be reused for the same md5, which is what makes
 * a re-sent sticker both renderable and taggable.
 */
object StickerDocCache {
    private const val TAG = "StickerDocCache"

    private const val MAX_ENTRIES = 200

    private var store by prefOption("sticker_doc_cache", "")

    private val memory = ConcurrentHashMap<String, Pair<String, String>>()

    private var loaded = false

    fun remember(xml: String): String? {
        val md5 = MD5.find(xml)?.groupValues?.get(1) ?: return null
        val info = EMOJI_INFO.find(xml)?.groupValues?.get(1) ?: return null
        val size = TOTAL_LEN.find(xml)?.groupValues?.get(1) ?: "0"
        ensureLoaded()
        if (memory.put(md5, info to size) != null) return md5
        if (memory.size > MAX_ENTRIES) {
            memory.keys.take(memory.size - MAX_ENTRIES).forEach(memory::remove)
        }
        persist()
        WeLogger.i(TAG, "cached sticker doc: md5=$md5, total=$size, entries=${memory.size}")
        return md5
    }

    fun find(md5: String): Pair<String, String>? {
        ensureLoaded()
        return memory[md5]
    }

    fun size(): Int {
        ensureLoaded()
        return memory.size
    }

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        if (store.isBlank()) return
        runCatching {
                val root = JSONObject(store)
                root.keys().forEach { key ->
                    val entry = root.getJSONObject(key)
                    memory[key] = entry.getString("e") to entry.getString("t")
                }
            }
            .onFailure { WeLogger.w(TAG, "failed to load cache", it) }
    }

    private fun persist() {
        runCatching {
                val root = JSONObject()
                memory.forEach { (md5, value) ->
                    root.put(
                        md5,
                        JSONObject().put("e", value.first).put("t", value.second),
                    )
                }
                store = root.toString()
            }
            .onFailure { WeLogger.w(TAG, "failed to persist cache", it) }
    }

    private val MD5 = Regex("""<emoticonmd5>([0-9a-fA-F]{32})</emoticonmd5>""")
    private val EMOJI_INFO = Regex("""<emojiinfo>([^<]+)</emojiinfo>""")
    private val TOTAL_LEN = Regex("""<totallen>(\d+)</totallen>""")
}
