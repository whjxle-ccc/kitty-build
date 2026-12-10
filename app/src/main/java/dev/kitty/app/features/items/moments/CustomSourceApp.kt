package dev.kitty.app.features.items.moments

import android.content.Context
import android.view.View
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
import dev.kitty.app.R
import dev.kitty.app.data.KvStore.prefOption
import dev.kitty.app.dex.dsl.dexMethod
import dev.kitty.app.features.api.core.models.SourceAppPresets
import dev.kitty.app.features.api.ui.WeMomentsApi
import dev.kitty.app.features.core.ClickableFeature
import dev.kitty.app.features.core.FeatureCategoryIds
import dev.kitty.app.ui.content.AlertDialogContent
import dev.kitty.app.ui.content.Button
import dev.kitty.app.ui.content.DefaultColumn
import dev.kitty.app.ui.content.TextButton
import dev.kitty.app.ui.utils.ListItem
import dev.kitty.app.ui.utils.showComposeDialog
import dev.kitty.app.utils.WeLogger
import dev.ujhhgtg.reflekt.reflekt
import java.util.LinkedList

private typealias SourceApp = SourceAppPresets.Entry

object CustomSourceApp : ClickableFeature() {
    override val technicalId = "自定义尾巴"
    override val nameRes = R.string.feature_custom_source_app_name
    override val categoryIds = listOf(FeatureCategoryIds.MOMENTS)
    override val descriptionRes = R.string.feature_custom_source_app_description

    private const val TAG = "CustomSourceApp"

    private val methodSnsUploadUIInitView by dexMethod {
        declaredClass = "com.tencent.mm.plugin.sns.ui.SnsUploadUI"
        usingEqStrings(
            "initView",
            "customizeInputView",
            "com.tencent.mm.plugin.sns.ui.SnsUploadUI",
        )
    }

    private var appId by prefOption("custom_app_id", "")
    private var appName by prefOption("custom_app_name", "")

    override fun onEnable() {
        methodSnsUploadUIInitView.hookAfter {
            val controller = thisObject!!.reflekt().getField("mController", true)!!
            val elements =
                controller
                    .reflekt()
                    .firstField {
                        type = LinkedList::class
                        superclass()
                    }
                    .get()!!
                    as LinkedList<*>
            elements
                .last()
                .reflekt()
                .firstField { type = View.OnLongClickListener::class }
                .set(
                    View.OnLongClickListener { view ->
                        showConfigDialog(view.context)
                        return@OnLongClickListener true
                    },
                )
        }

        WeMomentsApi.methodCommit.hookBefore {
            if (appId.isNotBlank()) {
                WeMomentsApi.methodSetSdkId.method.invoke(thisObject, appId)
                WeLogger.i(TAG, "modified app id: $appId")
            }
            if (appName.isNotBlank()) {
                WeMomentsApi.methodSetSdkAppName.method.invoke(thisObject, appName)
                WeLogger.i(TAG, "modified app name: $appName")
            }
        }
    }

    override fun onClick(context: ComponentActivity) {
        showConfigDialog(context)
    }

    fun showConfigDialog(context: Context) {
        showComposeDialog(context) {
            var appIdInput by remember { mutableStateOf(appId) }
            var appNameInput by remember { mutableStateOf(appName) }

            AlertDialogContent(
                title = { Text(stringResource(R.string.moments_custom_source_title)) },
                text = {
                    DefaultColumn {
                        OutlinedTextField(
                            value = appIdInput,
                            onValueChange = { appIdInput = it },
                            label = { Text(stringResource(R.string.moments_custom_source_app_id)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )

                        OutlinedTextField(
                            value = appNameInput,
                            onValueChange = { appNameInput = it },
                            label = {
                                Text(stringResource(R.string.moments_custom_source_app_name))
                            },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )

                        Button(
                            onClick = {
                                showSourceAppPicker(context) { sourceApp ->
                                    appIdInput = sourceApp.appId
                                    appNameInput = sourceApp.appName
                                }
                            },
                        ) {
                            Text(stringResource(R.string.moments_custom_source_choose_preset))
                        }
                    }
                },
                dismissButton = {
                    TextButton(onDismiss) { Text(stringResource(R.string.dialog_cancel)) }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            appId = appIdInput
                            appName = appNameInput
                            onDismiss()
                        },
                    ) {
                        Text(stringResource(R.string.action_save))
                    }
                },
            )
        }
    }

    private fun showSourceAppPicker(context: Context, onSelect: (SourceApp) -> Unit) {
        showComposeDialog(context) {
            var keyword by remember { mutableStateOf("") }
            val filteredApps =
                remember(keyword) {
                    val query = keyword.trim()
                    if (query.isEmpty()) {
                        sourceApps
                    } else {
                        sourceApps.filter {
                            it.appId.contains(query, ignoreCase = true) ||
                                it.appName.contains(query, ignoreCase = true)
                        }
                    }
                }

            AlertDialogContent(
                title = { Text(stringResource(R.string.moments_custom_source_preset_title)) },
                text = {
                    DefaultColumn {
                        OutlinedTextField(
                            value = keyword,
                            onValueChange = { keyword = it },
                            label = { Text(stringResource(R.string.moments_custom_source_search)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )

                        LazyColumn(
                            modifier = Modifier.fillMaxWidth().height(420.dp),
                        ) {
                            items(filteredApps) { sourceApp ->
                                ListItem(
                                    modifier =
                                        Modifier.fillMaxWidth().clickable {
                                            onSelect(sourceApp)
                                            onDismiss()
                                        },
                                    supportingContent = { Text(sourceApp.appId) },
                                    content = { Text(sourceApp.appName) },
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

    private val sourceApps: List<SourceApp> = SourceAppPresets.all
}
