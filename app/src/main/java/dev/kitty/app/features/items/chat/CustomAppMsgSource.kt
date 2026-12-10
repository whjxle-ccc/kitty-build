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
import dev.kitty.app.R
import dev.kitty.app.data.KvStore.prefOption
import dev.kitty.app.features.api.core.AppMsgSourceOverride
import dev.kitty.app.features.api.core.WeMessageApi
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
import dev.kitty.app.utils.WeLogger
import dev.kitty.app.utils.android.showToastSuspend
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Attaches a custom source app to appmsg payloads: `<appinfo><appname>` becomes the tail text under
 * the bubble and the appmsg `appid` selects the icon.
 *
 * Two entry points share one configuration:
 * - the settings row edits the pair and optionally applies it to every appmsg Kitty sends;
 * - the long-press menu replays a single message with the configured pair, which is the only way to
 *   keep the tail on stickers (their fast resend path drops the original `<appinfo>`).
 */
object CustomAppMsgSource : ClickableFeature(), WeChatMessageContextMenuApi.IMenuItemsProvider {
    override val technicalId = "聊天自定义尾巴"
    override val nameRes = R.string.feature_custom_app_msg_source_name
    override val categoryIds = listOf(FeatureCategoryIds.CHAT)
    override val descriptionRes = R.string.feature_custom_app_msg_source_description

    private const val TAG = "CustomAppMsgSource"

    private const val MENU_ID = 777009

    private val APP_ID_PATTERN = Regex("""^w[wx][0-9a-fA-F]{16}$""")

    private var appId by prefOption("chat_custom_source_app_id", "")

    private var appName by prefOption("chat_custom_source_app_name", "")

    private var autoApply by prefOption("chat_custom_source_auto_apply", false)

    override fun onEnable() {
        pushOverride()
        WeChatMessageContextMenuApi.addProvider(this)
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

    override fun onClick(context: ComponentActivity) {
        showConfigDialog(context)
    }

    fun showConfigDialog(context: Context) {
        showComposeDialog(context) {
            var appIdInput by remember { mutableStateOf(appId) }
            var appNameInput by remember { mutableStateOf(appName) }
            var autoApplyInput by remember { mutableStateOf(autoApply) }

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
                            pushOverride()
                            WeLogger.i(
                                TAG,
                                "configured source app: appId=${appId.ifBlank { "<unchanged>" }}, " +
                                    "appName=${appName.ifBlank { "<unchanged>" }}, autoApply=$autoApply",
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

    private fun isSupported(msgInfo: MessageInfo): Boolean =
        msgInfo.actualContent.contains("<appmsg")

    private fun resend(msgInfo: MessageInfo): Boolean {
        if (appId.isBlank() && appName.isBlank()) {
            WeLogger.w(TAG, "resend skipped: the source app pair is empty")
            return false
        }

        val rewritten = AppMsgSourceOverride.rewrite(msgInfo.actualContent, appId, appName)
        WeLogger.i(
            TAG,
            "resend with custom source: appId=${appId.ifBlank { "<unchanged>" }}, " +
                "appName=${appName.ifBlank { "<unchanged>" }}",
        )
        return WeMessageApi.sendXmlAppMsg(msgInfo.talker, rewritten)
    }

    /** Blank means "keep the document's own appid", which is a valid configuration. */
    private fun isValidAppId(value: String): Boolean {
        val trimmed = value.trim()
        return trimmed.isEmpty() || APP_ID_PATTERN.matches(trimmed)
    }
}
