package dev.kitty.app.features.items.chat

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.composables.icons.materialsymbols.MaterialSymbols
import com.composables.icons.materialsymbols.outlined.Extension
import dev.ujhhgtg.dexsql.matcher.DexMatcherSession
import dev.ujhhgtg.reflekt.reflekt
import dev.ujhhgtg.reflekt.utils.createInstance
import dev.ujhhgtg.reflekt.utils.isBuiltin
import dev.kitty.app.R
import dev.kitty.app.data.KvStore.prefOption
import dev.kitty.app.dex.asMethod
import dev.kitty.app.dex.withDexSql
import dev.kitty.app.features.api.core.AppMsgSourceOverride
import dev.kitty.app.features.api.core.WeAppMsgApi
import dev.kitty.app.features.api.core.WeMessageApi
import dev.kitty.app.features.api.core.WeServiceApi
import dev.kitty.app.features.api.core.models.MessageInfo
import dev.kitty.app.features.api.core.models.SourceAppPresets
import dev.kitty.app.features.api.ui.WeChatMessageContextMenuApi
import dev.kitty.app.features.core.ClickableFeature
import dev.kitty.app.features.core.FeatureCategoryIds
import dev.kitty.app.i18n.localizedString
import dev.kitty.app.ui.content.AlertDialogContent
import dev.kitty.app.ui.content.Button
import dev.kitty.app.ui.content.DefaultColumn
import dev.kitty.app.ui.content.TextButton
import dev.kitty.app.ui.content.m3.SwitchWidget
import dev.kitty.app.ui.utils.ExtensionIcon
import dev.kitty.app.ui.utils.ListItem
import dev.kitty.app.ui.utils.showComposeDialog
import dev.kitty.app.utils.HookParam
import dev.kitty.app.utils.reflection.BString
import dev.kitty.app.utils.WeLogger
import dev.kitty.app.utils.android.showToastSuspend
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Attaches a custom source app to chat media: `<appinfo><appname>` is the tail text under the
 * bubble and the appid selects the icon.
 *
 * Two things are covered here:
 * - the host's own sends, hooked so photos and appmsg shares typed in WeChat itself carry the pair
 *   (the module API only ever sees messages Kitty sends, which is why the first cut looked inert);
 * - the long-press action, which replays one message and is the only path for an explicit retag.
 */
object CustomAppMsgSource : ClickableFeature(), WeChatMessageContextMenuApi.IMenuItemsProvider {
    override val technicalId = "聊天自定义尾巴"
    override val nameRes = R.string.feature_custom_app_msg_source_name
    override val categoryIds = listOf(FeatureCategoryIds.CHAT)
    override val descriptionRes = R.string.feature_custom_app_msg_source_description

    private const val TAG = "CustomAppMsgSource"

    private const val MENU_ID = 777009

    /** Message type of an appmsg row. */
    private const val APPMSG_TYPE = 49

    /** appmsg content type of a sticker. */
    private const val APPMSG_TYPE_STICKER = 8

    private const val MAX_PROBES = 40

    /** Message types that carry a sticker: plain sticker and the sogou variant. */
    private val STICKER_TYPES = setOf(47, 1048625)

    private val APP_ID_PATTERN = Regex("""^w[wx][0-9a-fA-F]{16}$""")

    private var appId by prefOption("chat_custom_source_app_id", "")

    private var appName by prefOption("chat_custom_source_app_name", "")

    private var autoApply by prefOption("chat_custom_source_auto_apply", true)

    /** Rewrite an outgoing sticker row into an appmsg shell so it can carry a tail. */
    private var stickerShell by prefOption("chat_custom_source_sticker_shell_v2", false)

    /** Debug switch: install one logging hook per emoji-service candidate method. */
    private var probeMethods by prefOption("chat_custom_source_probe", false)

    private var hostHooked = false

    override fun onEnable() {
        pushOverride()
        WeChatMessageContextMenuApi.addProvider(this)
        hookHostSends()
    }

    override fun onDisable() {
        WeChatMessageContextMenuApi.removeProvider(this)
        AppMsgSourceOverride.enabled = false
    }

    private fun pushOverride() {
        AppMsgSourceOverride.appId = appId
        AppMsgSourceOverride.appName = appName
        AppMsgSourceOverride.enabled = autoApply && (appId.isNotBlank() || appName.isNotBlank())
    }

    /**
     * Registers the host-side hooks once. They stay installed across toggles and only act while
     * [AppMsgSourceOverride.enabled] is set, so disabling restores untouched sends immediately.
     */
    private fun hookHostSends() {
        if (hostHooked) return
        hostHooked = true

        // Every optional target is probed first: holding a delegate that this host does not have
        // throws at hook time, and one throw used to abort the rest of the registrations.
        WeAppMsgApi.appMsgSendTarget.hookBefore { tagHostAppMsg() }
        if (WeMessageApi.imageUploadSendTarget.isFound) {
            WeMessageApi.imageUploadSendTarget.hookBefore { tagHostImage() }
        }
        if (WeMessageApi.netSceneSendMsgTarget.isFound) {
            WeMessageApi.netSceneSendMsgTarget.hookBefore { tagNetSceneSendMsg() }
        }
        if (WeMessageApi.imageUploadSceneTarget.isFound) {
            WeMessageApi.imageUploadSceneTarget.hookBefore { tagImageScene() }
        }
        WeMessageApi.imageTaskConstructor.hookBefore { tagImageTask() }
        WeMessageApi.emojiSendTarget.hookBefore { tagHostEmojiSend() }
        // Probes stay behind a debug preference: while enabled they flood the run log.
        if (probeMethods) {
            WeLogger.i(TAG, "probes enabled; enumeration runs in the background")
            Thread {
                    runCatching {
                            probeEmojiInfoMethods()
                            probeSendScenes()
                        }
                        .onFailure { WeLogger.e(TAG, "probe failed", it) }
                }
                .start()
        }
        WeMessageApi.msgInfoInsertTarget.hookBefore { tagInsertedMessage() }
        installStorageRewrite()
        if (WeMessageApi.imageSendEntryTarget.isFound) {
            WeMessageApi.imageSendEntryTarget.hookBefore { tagImageSendEntry() }
        }
        WeLogger.i(
            TAG,
            "host send hooks installed: uploadPath=${WeMessageApi.imageUploadSendTarget.isFound}, " +
                "sendMsg=${WeMessageApi.netSceneSendMsgTarget.isFound}, " +
                "uploadScene=${WeMessageApi.imageUploadSceneTarget.isFound}",
        )
    }

    /**
     * Every plain send funnels through `NetSceneSendMsg(toUser, content, …)`; the content is the
     * outgoing `<msg>` document, which is the only place an `<appinfo>` block can be added to a
     * message that never had one (stickers sent from the panel carry no app info at all).
     */
    private fun HookParam.tagNetSceneSendMsg() {
        val content = args[1] as? String ?: return
        if (!content.startsWith("<msg")) return
        WeLogger.i(TAG, "send msg ctor: ${content.take(160)}")
        if (!AppMsgSourceOverride.enabled) return

        val patched = AppMsgSourceOverride.rewrite(content, appId, appName)
        if (patched == content) return
        args[1] = patched
        WeLogger.i(
            TAG,
            "tagged send msg ctor: appId=${appId.ifBlank { "<unchanged>" }}, appName=$appName",
        )
    }

    /**
     * The image send task is built for both the host UI and Kitty, so tagging its `crossParams`
     * here covers plain photo sends that never reach the upload service method directly.
     */
    private fun HookParam.tagImageTask() {
        WeLogger.i(TAG, "image task ctor: args=${args.size}")
        if (!AppMsgSourceOverride.enabled) return

        val id = AppMsgSourceOverride.appId
        val name = AppMsgSourceOverride.appName
        if (id.isBlank() && name.isBlank()) return
        val crossParams = args.getOrNull(4) ?: return
        attachAppInfo(crossParams, id)
        WeLogger.i(TAG, "tagged image task ctor: appId=${id.ifBlank { "<unchanged>" }}, appName=$name")
    }

    /**
     * Sticker rows are created here and only here, so the rewrite has to be installed for every
     * session rather than inside the diagnostic enumeration.
     */
    private fun installStorageRewrite() {
        val msgInfo = msgInfoClassName()
        WeMessageApi.msgInfoStorageClass.declaredMethods
            .filter { method -> method.parameterTypes.any { it.name == msgInfo } }
            .forEach { method ->
                method.isAccessible = true
                runCatching {
                        method.hookBefore {
                            if (!AppMsgSourceOverride.enabled || !stickerShell) return@hookBefore
                            val info = args.firstOrNull { it != null } ?: return@hookBefore
                            val type = fieldValue(info, "field_type") as? Int
                            if (type !in STICKER_TYPES) return@hookBefore
                            val isSend = fieldValue(info, "field_isSend") as? Int
                            if (isSend != null && isSend == 0) return@hookBefore
                            val content = fieldValue(info, "field_content") as? String ?: return@hookBefore
                            val md5 = AppMsgSourceOverride.stickerMd5(content) ?: return@hookBefore
                            val doc = StickerDocCache.find(md5)
                            if (doc == null) {
                                // Without the server-issued document the shell renders as a card,
                                // so keep the native sticker instead of breaking the send.
                                WeLogger.i(TAG, "sticker send kept native: no cached cdn doc for $md5")
                                return@hookBefore
                            }
                            val rewritten =
                                AppMsgSourceOverride.buildStickerShell(
                                    md5,
                                    appId,
                                    appName,
                                    doc.first,
                                    doc.second,
                                )
                            if (setFieldValue(info, "field_content", rewritten) &&
                                setFieldValue(info, "field_type", APPMSG_TYPE)
                            ) {
                                WeLogger.i(TAG, "storage row rewritten: md5=$md5")
                            } else {
                                WeLogger.w(TAG, "storage rewrite failed: md5=$md5")
                            }
                        }
                    }
                    .onFailure { WeLogger.w(TAG, "storage hook skipped: ${method.name}") }
            }
        WeLogger.i(TAG, "storage rewrite installed")
    }

    /**
     * The host stores every message before it goes out, so the stored row is the last place that
     * still has both the content and the type of a sticker send. Rewriting there is the only way
     * left to give a plain sticker an appmsg body; the switch exists because a wrong rewrite means
     * the sticker never reaches the network at all.
     */
    private fun HookParam.tagInsertedMessage() {
        val info = args.firstOrNull { it != null && it.javaClass.name == msgInfoClassName() }
        if (info == null) {
            WeLogger.d(TAG, "insert args: " + args.joinToString(",") { it?.javaClass?.simpleName ?: "null" })
            return
        }

        val typeField = runCatching { info.reflekt().firstFieldOrNull { name = "field_type" } }.getOrNull()
        val type = typeField?.get() as? Int
        val contentField =
            runCatching { info.reflekt().firstFieldOrNull { name = "field_content" } }.getOrNull()
        val content = contentField?.get() as? String

        if (type in STICKER_TYPES) {
            WeLogger.i(
                TAG,
                "inserted sticker row: type=$type, content=${content?.take(60)}",
            )
        }

    }

    private fun msgInfoStickerMd5(info: Any): String? =
        runCatching {
                val content =
                    info.reflekt().firstFieldOrNull { name = "field_content" }?.get() as? String
                AppMsgSourceOverride.stickerMd5(content.orEmpty())
            }
            .getOrNull()

    private fun fieldValue(target: Any?, fieldName: String): Any? =
        runCatching {
                target
                    ?.reflekt()
                    ?.firstFieldOrNull {
                        name = fieldName
                        superclass()
                    }
                    ?.get()
            }
            .getOrNull()

    private fun setFieldValue(target: Any, fieldName: String, value: Any?): Boolean =
        runCatching {
                target
                    .reflekt()
                    .firstField {
                        name = fieldName
                        superclass()
                    }
                    .set(value)
                true
            }
            .getOrDefault(false)

    private fun msgInfoClassName(): String = WeMessageApi.classMsgInfo.clazz.name

    /**
     * Brute-force enumeration for the send path: every constructor of the host send scene and every
     * storage method that takes a `MsgInfo`. One sticker send then names the real entry.
     */
    private fun probeSendScenes() {
        val msgInfo = msgInfoClassName()

        var ctors = 0
        WeMessageApi.netSceneSendMsgClass.declaredConstructors.forEach { ctor ->
            ctor.isAccessible = true
            val shape = ctor.parameterTypes.joinToString(",") { it.simpleName }
            runCatching {
                    ctor.hookBefore {
                        ctors++
                        val content = args.firstOrNull { it is String } as? String
                        if (ctors <= MAX_PROBES) {
                            WeLogger.i(
                                TAG,
                                "send scene ctor($shape): content=${content?.take(70)}",
                            )
                        }
                    }
                }
                .onFailure { WeLogger.w(TAG, "ctor hook skipped: $shape") }
        }

        var storageHooks = 0
        WeMessageApi.msgInfoStorageClass.declaredMethods
            .filter { method -> method.parameterTypes.any { it.name == msgInfo } }
            .forEach { method ->
                method.isAccessible = true
                runCatching {
                        method.hookBefore {
                            storageHooks++
                            val info = args.firstOrNull { it != null } ?: return@hookBefore
                            val type = fieldValue(info, "field_type") as? Int
                            val content = fieldValue(info, "field_content") as? String
                            if (storageHooks <= MAX_PROBES) {
                                WeLogger.i(
                                    TAG,
                                    "storage ${method.name}/${method.parameterCount}: " +
                                        "arg=${info.javaClass.simpleName} type=$type " +
                                        "content=${content?.take(40)}",
                                )
                            }
                            if (type == APPMSG_TYPE) {
                                val xml = content.orEmpty()
                                if (xml.contains("<emojiinfo>")) {
                                    StickerDocCache.remember(xml)
                                }
                                return@hookBefore
                            }
                            if (type !in STICKER_TYPES) return@hookBefore
                            if (!stickerShell || !AppMsgSourceOverride.enabled) return@hookBefore
                            val isSend = fieldValue(info, "field_isSend") as? Int
                            if (isSend != null && isSend == 0) return@hookBefore
                            val md5 = AppMsgSourceOverride.stickerMd5(content.orEmpty())
                            if (md5 == null) return@hookBefore
                            if (setFieldValue(info, "field_content", AppMsgSourceOverride.buildStickerShell(md5, appId, appName)) &&
                                setFieldValue(info, "field_type", APPMSG_TYPE)
                            ) {
                                WeLogger.i(TAG, "storage row rewritten: md5=$md5")
                            } else {
                                WeLogger.w(TAG, "storage rewrite failed: md5=$md5")
                            }
                        }
                    }
                    .onFailure { WeLogger.w(TAG, "storage hook skipped: ${method.name}") }
            }
        WeLogger.i(
            TAG,
            "enumeration installed: ctors=${WeMessageApi.netSceneSendMsgClass.declaredConstructors.size}, " +
                "storage=${WeMessageApi.msgInfoStorageClass.declaredMethods.count { m -> m.parameterTypes.any { it.name == msgInfo } }}",
        )
    }

    /**
     * Static search: every 1-3 argument method in the emoji plugin that takes an `EmojiInfo`.
     * Sending a sticker starts from one of these, so the log names the real entry instead of
     * relying on an obfuscated method name guessed from a signature.
     */
    private fun probeEmojiInfoMethods() {
        val managerClass =
            runCatching { WeServiceApi.emojiMgrImpl.javaClass.name }.getOrElse { "<unresolved>" }
        WeLogger.i(TAG, "emojiMgrImpl class=$managerClass")

        withDexSql { runtime ->
            val session = DexMatcherSession(runtime.bridge, runtime.metadata)
            try {
                // No package filter: the panel may hand the EmojiInfo to a UI or storage helper
                // outside plugin.emoji, and a wrong package is exactly what hid the entry before.
                val methods =
                    session.findMethods {
                        paramTypes("com.tencent.mm.storage.emotion.EmojiInfo")
                        paramCount = 1..4
                    }
                WeLogger.i(TAG, "emojiinfo candidates: ${methods.size}")

                // The host's emoji manager is the class that owns the send; other classes with the
                // same signature only decode or render. Log its field layout once so the md5 can be
                // read with the right accessor.
                var fieldsDumped = false
                methods.filter { info ->
                    val owner =
                        info.descriptor
                            .removePrefix("L")
                            .substringBefore(';')
                            .replace('/', '.')
                    owner == managerClass
                }
                    .forEach { info ->
                        WeLogger.i(TAG, "manager candidate: ${info.descriptor}")
                        runCatching {
                                val method = info.asMethod
                                method.isAccessible = true
                                method.hookBefore {
                                    val emoji = args.firstOrNull()
                                    if (!fieldsDumped) {
                                        fieldsDumped = true
                                        val fields =
                                            runCatching {
                                                    emoji?.javaClass?.declaredFields
                                                        ?.take(16)
                                                        ?.joinToString(", ") { f ->
                                                            f.isAccessible = true
                                                            f.name + "=" + runCatching { f.get(emoji) }
                                                                .getOrNull()
                                                                .toString()
                                                                .take(24)
                                                        }
                                                }
                                                .getOrNull()
                                        WeLogger.i(TAG, "emoji fields: $fields")
                                    }
                                    val frames =
                                        Throwable()
                                            .stackTrace
                                            .asSequence()
                                            .filter { it.className.startsWith("com.tencent.mm") }
                                            .take(8)
                                            .joinToString(" < ") {
                                                it.className.substringAfterLast('.') + "." + it.methodName
                                            }
                                    WeLogger.i(
                                        TAG,
                                        "manager hit: ${info.descriptor} stack=$frames",
                                    )
                                }
                            }
                            .onFailure {
                                WeLogger.w(TAG, "manager hook skipped: ${info.descriptor}")
                            }
                    }
            } finally {
                session.close()
            }
        }
    }

    /**
     * The emoji service exposes many overloads and the panel picks one we have not identified yet.
     * Hook every candidate that takes a target as its first argument, so one sticker send in the
     * log names the real method instead of another round of guessing.
     */
    private fun probeEmojiMethods() {
        val manager = WeServiceApi.emojiMgrImpl
        var installed = 0
        manager.javaClass.declaredMethods.forEach { method ->
            if (installed >= MAX_PROBES) return@forEach
            val first = method.parameterTypes.firstOrNull() ?: return@forEach
            if (first != BString::class.java && first != String::class.java) return@forEach
            method.isAccessible = true
            val signature =
                method.name + "/" + method.parameterCount + "(" +
                    method.parameterTypes.joinToString(",") { it.simpleName } + ")"
            method.hookBefore {
                val frames =
                    Throwable()
                        .stackTrace
                        .asSequence()
                        .map { it.className.substringAfterLast('.') }
                        .filterNot { it.contains("CustomAppMsgSource") || it.contains("HookUtils") }
                        .take(3)
                        .joinToString(" < ")
                WeLogger.i(TAG, "emoji probe hit: $signature  stack=$frames")
            }
            installed++
        }
        WeLogger.i(TAG, "emoji probes installed: $installed")
    }

    /**
     * Sticker panel sends call the host emoji service directly and never touch an appmsg document,
     * so the only way to give them a tail is to replace the send: build the appmsg shell from the
     * sticker's md5, send that instead, and skip the original call.
     */
    private fun HookParam.tagHostEmojiSend() {
        if (AppMsgSourceOverride.ownSend.get()) return
        if (!AppMsgSourceOverride.enabled || !stickerShell) return

        val toUser = (args[0] as? CharSequence)?.toString() ?: return
        val emoji = args[1] ?: return
        val md5 =
            runCatching { emoji.reflekt().firstFieldOrNull { name = "field_md5" }?.get() as? String }
                .getOrNull() ?: return
        if (md5.length != 32) return
        if (appId.isBlank() && appName.isBlank()) return

        WeLogger.i(TAG, "host emoji send replaced with appmsg shell: md5=$md5, to=$toUser")
        WeMessageApi.sendXmlAppMsg(
            toUser,
            AppMsgSourceOverride.buildStickerShell(md5, appId, appName),
        )
        // Setting result skips the original call in the bridge (earlyReturn).
        result = null
    }

    /** Diagnostic for the host image dispatcher: logs the argument shape once per send. */
    private fun HookParam.tagImageSendEntry() {
        val shape = args.joinToString(", ") { it?.javaClass?.name ?: "null" }
        WeLogger.i(TAG, "image send entry: args=[$shape]")
        if (!AppMsgSourceOverride.enabled) return
        val id = AppMsgSourceOverride.appId
        if (id.isBlank() && AppMsgSourceOverride.appName.isBlank()) return
        args.forEachIndexed { index, argument ->
            if (argument == null) return@forEachIndexed
            if (attachAppInfoDeep(argument, id, 2)) {
                WeLogger.i(TAG, "tagged image send entry: arg[$index] appId=$id")
            }
        }
    }

    /** Depth-limited search for a crossParams-like object carrying the appinfo field. */
    private fun attachAppInfoDeep(root: Any, id: String, depth: Int): Boolean {
        val appInfoClass = WeMessageApi.appInfoSetAppIdTarget.method.declaringClass
        val direct =
            runCatching { root.reflekt().firstFieldOrNull { type = appInfoClass } }.getOrNull()
        if (direct != null) {
            attachAppInfo(root, id)
            return true
        }
        if (depth == 0) return false
        val nested =
            runCatching {
                    root.javaClass.declaredFields
                        .asSequence()
                        .filterNot { it.type.isPrimitive }
                        .filter { it.name.startsWith("field_") || it.name.startsWith("m") }
                        .mapNotNull { field ->
                            runCatching {
                                    field.isAccessible = true
                                    field.get(root)?.takeIf { it.javaClass.name.contains("Params") }
                                }
                                .getOrNull()
                        }
                        .toList()
                }
                .getOrDefault(emptyList())
        return nested.any { attachAppInfoDeep(it, id, depth - 1) }
    }

    private fun attachAppInfo(crossParams: Any, id: String) {
        val appInfoClass = WeMessageApi.appInfoSetAppIdTarget.method.declaringClass
        val appInfo =
            crossParams.reflekt().firstFieldOrNull { type = appInfoClass }?.get()
                ?: appInfoClass.createInstance()
        if (id.isNotBlank()) WeMessageApi.appInfoSetAppIdTarget.method.invoke(appInfo, id)
        if (appName.isNotBlank()) {
            if (WeMessageApi.appInfoSetAppNameTarget.isFound) {
                WeMessageApi.appInfoSetAppNameTarget.method.invoke(appInfo, appName)
            } else {
                WeLogger.w(TAG, "image appinfo: host upload params has no appname setter")
            }
        }
        crossParams.reflekt().firstField { type = appInfoClass }.set(appInfo)
    }

    /** Legacy upload scene carries the appinfo document as the 8th constructor argument. */
    private fun HookParam.tagImageScene() {
        if (!AppMsgSourceOverride.enabled) return
        val id = appId
        if (id.isBlank() && appName.isBlank()) return
        val current = args.getOrNull(7) as? String
        WeLogger.i(TAG, "image upload ctor: appinfo=${current?.take(80) ?: "<null>"}")
        args[7] = AppMsgSourceOverride.rewrite(current.orEmpty(), id, appName)
    }

    private fun HookParam.tagHostAppMsg() {
        val existing = args[1] as? String
        val existingTitle = args[2] as? String
        val content = args[0]
        val contentType =
            content
                ?.let {
                    runCatching {
                            it.reflekt().firstFieldOrNull { name = "field_type" }?.get() as? Int
                        }
                        .getOrNull()
                }
        val contentMd5 =
            content
                ?.let {
                    runCatching {
                            it.reflekt().firstFieldOrNull { name = "field_md5" }?.get() as? String
                        }
                        .getOrNull()
                }
        // Logged before any decision so a sticker send that already carries an appid is visible
        // instead of silently skipped.
        WeLogger.i(
            TAG,
            "host appmsg send: class=${content?.javaClass?.name}, type=$contentType, " +
                "md5=$contentMd5, appId=${existing ?: "<null>"}, " +
                "title=${existingTitle ?: "<null>"}, enabled=${AppMsgSourceOverride.enabled}",
        )
        if (!AppMsgSourceOverride.enabled) return

        // A sticker reaching this funnel has no appmsg body, so tagging appId/title alone shows
        // nothing. Rebuild it as an appmsg document and hand that to the host instead.
        if (contentMd5 != null && contentMd5.length == 32 && contentType != APPMSG_TYPE_STICKER) {
            val parsed =
                WeAppMsgApi.parseAppMsgXml(
                    AppMsgSourceOverride.buildStickerShell(contentMd5, appId, appName),
                )
            if (parsed != null) {
                args[0] = parsed
                if (appId.isNotBlank()) args[1] = appId
                if (appName.isNotBlank()) args[2] = appName
                WeLogger.i(TAG, "sticker promoted to appmsg shell: md5=$contentMd5")
                return
            }
        }

        // Only tag sends that carry no source app of their own: links, mini programs and shared
        // cards already name their app and must keep it.
        if (!existing.isNullOrBlank()) return

        val id = AppMsgSourceOverride.appId
        val name = AppMsgSourceOverride.appName
        if (id.isNotBlank()) args[1] = id
        if (name.isNotBlank()) args[2] = name
        WeLogger.i(TAG, "tagged host appmsg send: appId=${id.ifBlank { "<unchanged>" }}, appName=$name")
    }

    private fun HookParam.tagHostImage() {
        if (!AppMsgSourceOverride.enabled) return
        val id = AppMsgSourceOverride.appId
        if (id.isBlank() && AppMsgSourceOverride.appName.isBlank()) return

        val params = args[0] ?: return
        val crossParams =
            params.javaClass.reflekt().firstField { type { !it.isBuiltin } }.get() ?: return
        attachAppInfo(crossParams, id)
        WeLogger.i(TAG, "tagged host image send: appId=${id.ifBlank { "<unchanged>" }}, appName=$appName")
    }

    override fun onClick(context: ComponentActivity) {
        showConfigDialog(context)
    }

    fun showConfigDialog(context: Context) {
        showComposeDialog(context) {
            var appIdInput by remember { mutableStateOf(appId) }
            var appNameInput by remember { mutableStateOf(appName) }
            var autoApplyInput by remember { mutableStateOf(autoApply) }
            var stickerShellInput by remember { mutableStateOf(stickerShell) }

            AlertDialogContent(
                title = { Text(stringResource(R.string.chat_custom_source_title)) },
                text = {
                    DefaultColumn {
                        OutlinedTextField(
                            value = appNameInput,
                            onValueChange = { appNameInput = it },
                            label = { Text(stringResource(R.string.chat_custom_source_app_name)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )

                        OutlinedTextField(
                            value = appIdInput,
                            onValueChange = { appIdInput = it },
                            label = { Text(stringResource(R.string.chat_custom_source_app_id)) },
                            singleLine = true,
                            isError = !isValidAppId(appIdInput),
                            supportingText = {
                                Text(
                                    stringResource(
                                        if (isValidAppId(appIdInput)) {
                                            R.string.chat_custom_source_app_id_hint
                                        } else {
                                            R.string.chat_custom_source_app_id_invalid
                                        },
                                    ),
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )

                        SwitchWidget(
                            iconPlaceholder = false,
                            title = stringResource(R.string.chat_custom_source_sticker_shell),
                            description =
                                stringResource(R.string.chat_custom_source_sticker_shell_summary),
                            checked = stickerShellInput,
                            onCheckedChange = { stickerShellInput = it },
                        )

                        SwitchWidget(
                            iconPlaceholder = false,
                            title = stringResource(R.string.chat_custom_source_auto_apply),
                            description =
                                stringResource(R.string.chat_custom_source_auto_apply_summary),
                            checked = autoApplyInput,
                            onCheckedChange = { autoApplyInput = it },
                        )

                        Button(
                            onClick = {
                                showPresetPicker(context) { preset ->
                                    appIdInput = preset.appId
                                    appNameInput = preset.appName
                                }
                            },
                        ) {
                            Text(stringResource(R.string.chat_custom_source_presets))
                        }
                    }
                },
                dismissButton = {
                    TextButton(onDismiss) { Text(stringResource(R.string.dialog_cancel)) }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            appId = appIdInput.trim()
                            appName = appNameInput.trim()
                            autoApply = autoApplyInput
                            stickerShell = stickerShellInput
                            pushOverride()
                            WeLogger.i(
                                TAG,
                                "configured source app: appId=${appId.ifBlank { "<unchanged>" }}, " +
                                    "appName=${appName.ifBlank { "<unchanged>" }}, " +
                                    "autoApply=$autoApply",
                            )
                            onDismiss()
                        },
                    ) {
                        Text(stringResource(R.string.action_save))
                    }
                },
            )
        }
    }

    private fun showPresetPicker(
        context: Context,
        onSelect: (SourceAppPresets.Entry) -> Unit,
    ) {
        showComposeDialog(context) {
            var keyword by remember { mutableStateOf("") }
            val filtered =
                remember(keyword) {
                    val query = keyword.trim()
                    if (query.isEmpty()) {
                        SourceAppPresets.all
                    } else {
                        SourceAppPresets.all.filter {
                            it.appId.contains(query, ignoreCase = true) ||
                                it.appName.contains(query, ignoreCase = true)
                        }
                    }
                }

            AlertDialogContent(
                title = { Text(stringResource(R.string.chat_custom_source_preset_title)) },
                text = {
                    DefaultColumn {
                        OutlinedTextField(
                            value = keyword,
                            onValueChange = { keyword = it },
                            label = { Text(stringResource(R.string.chat_custom_source_search)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )

                        LazyColumn(modifier = Modifier.fillMaxWidth().height(360.dp)) {
                            items(filtered) { preset ->
                                ListItem(
                                    modifier =
                                        Modifier.fillMaxWidth().clickable {
                                            onSelect(preset)
                                            onDismiss()
                                        },
                                    supportingContent = { Text(preset.appId) },
                                    content = { Text(preset.appName) },
                                )
                            }
                        }
                    }
                },
                dismissButton = {
                    TextButton(onDismiss) { Text(stringResource(R.string.dialog_cancel)) }
                },
                confirmButton = {},
            )
        }
    }

    override fun getMenuItems(): List<WeChatMessageContextMenuApi.MenuItem> =
        listOf(
            WeChatMessageContextMenuApi.MenuItem(
                id = MENU_ID,
                text = localizedString(R.string.chat_custom_source_resend),
                drawable = ExtensionIcon,
                imageVector = MaterialSymbols.Outlined.Extension,
                isSupported = ::isSupported,
                onClick = { view, _, msgInfo ->
                    val context = view.context

                    CoroutineScope(Dispatchers.IO).launch {
                        val sent = resend(msgInfo)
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

    /** Stickers arrive as `<emoji>` rows; images as `<img>`; other shares as `<appmsg>`. */
    private fun isSupported(msgInfo: MessageInfo): Boolean {
        val content = msgInfo.actualContent
        return content.contains("<appmsg") ||
            content.contains("<img") ||
            msgInfo.stickerMd5 != null
    }

    private fun resend(msgInfo: MessageInfo): Boolean {
        if (appId.isBlank() && appName.isBlank()) {
            WeLogger.w(TAG, "resend skipped: the source app pair is empty")
            return false
        }

        val content = msgInfo.actualContent
        val target = msgInfo.talker
        WeLogger.i(
            TAG,
            "resend with custom source: appId=${appId.ifBlank { "<unchanged>" }}, " +
                "appName=${appName.ifBlank { "<unchanged>" }}",
        )

        return when {
            content.contains("<appmsg") ->
                WeMessageApi.sendXmlAppMsg(
                    target,
                    AppMsgSourceOverride.rewrite(content, appId, appName),
                )

            content.contains("<img") -> {
                val md5 = WeServiceApi.getImageMd5FromMsgInfo(msgInfo)
                WeMessageApi.sendImageByMd5(target, md5, appId.ifBlank { null })
                true
            }

            else -> {
                val md5 = msgInfo.stickerMd5
                if (md5 == null) {
                    WeLogger.w(TAG, "resend: message has no sticker md5 and no appmsg body")
                    false
                } else if (stickerShell) {
                    WeLogger.i(TAG, "resend sticker as appmsg shell: md5=$md5")
                    WeMessageApi.sendXmlAppMsg(
                        target,
                        AppMsgSourceOverride.buildStickerShell(md5, appId, appName),
                    )
                } else {
                    WeLogger.i(TAG, "resend sticker natively without appmsg shell: md5=$md5")
                    WeMessageApi.sendEmojiByMd5(target, md5)
                }
            }
        }
    }

    /** Blank means "keep the document's own appid", which is a valid configuration. */
    private fun isValidAppId(value: String): Boolean {
        val trimmed = value.trim()
        return trimmed.isEmpty() || APP_ID_PATTERN.matches(trimmed)
    }
}
