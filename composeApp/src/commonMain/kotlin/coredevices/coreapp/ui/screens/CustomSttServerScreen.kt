package coredevices.coreapp.ui.screens

import CoreNav
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import co.touchlab.kermit.Logger
import coreapp.composeapp.generated.resources.Res
import coreapp.composeapp.generated.resources.custom_stt_address
import coreapp.composeapp.generated.resources.custom_stt_address_hint
import coreapp.composeapp.generated.resources.custom_stt_address_invalid
import coreapp.composeapp.generated.resources.custom_stt_address_unencrypted
import coreapp.composeapp.generated.resources.custom_stt_api_key
import coreapp.composeapp.generated.resources.custom_stt_error_api_not_found
import coreapp.composeapp.generated.resources.custom_stt_error_http
import coreapp.composeapp.generated.resources.custom_stt_error_not_a_transcription
import coreapp.composeapp.generated.resources.custom_stt_error_save
import coreapp.composeapp.generated.resources.custom_stt_error_unreachable
import coreapp.composeapp.generated.resources.custom_stt_hide_key
import coreapp.composeapp.generated.resources.custom_stt_intro
import coreapp.composeapp.generated.resources.custom_stt_language
import coreapp.composeapp.generated.resources.custom_stt_language_hint
import coreapp.composeapp.generated.resources.custom_stt_model
import coreapp.composeapp.generated.resources.custom_stt_model_hint
import coreapp.composeapp.generated.resources.custom_stt_show_key
import coreapp.composeapp.generated.resources.custom_stt_success
import coreapp.composeapp.generated.resources.custom_stt_test_and_use
import coreapp.composeapp.generated.resources.custom_stt_testing
import coreapp.composeapp.generated.resources.custom_stt_title
import coreapp.util.generated.resources.Res as UtilRes
import coreapp.util.generated.resources.back
import coreapp.util.generated.resources.custom_stt_warning
import coredevices.ui.SuccessBanner
import coredevices.ui.WarningBanner
import coredevices.util.CoreConfigHolder
import coredevices.util.CustomSttServer
import coredevices.util.transcription.CustomSttServerError
import coredevices.util.transcription.CustomSttServerService
import coredevices.util.transcription.isValidSttServerUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject
import kotlin.time.Duration

private val logger = Logger.withTag("CustomSttServerScreen")

private sealed interface ServerTest {
    data object NotRun : ServerTest
    data object Running : ServerTest
    data class Passed(val elapsed: Duration) : ServerTest
    data class Failed(val error: Exception) : ServerTest
}

@Composable
fun CustomSttServerScreen(coreNav: CoreNav) {
    val service: CustomSttServerService = koinInject()
    val configHolder: CoreConfigHolder = koinInject()
    val scope = rememberCoroutineScope()
    val savedConfig = remember { configHolder.config.value.sttConfig }
    val savedServer = savedConfig.customServer
    var url by remember { mutableStateOf(savedServer?.url.orEmpty()) }
    var model by remember { mutableStateOf(savedServer?.model.orEmpty()) }
    var language by remember {
        mutableStateOf(if (savedServer == null) savedConfig.spokenLanguage.orEmpty() else savedServer.language)
    }
    // Null until the saved key is loaded, so that testing can't replace it with an empty one.
    var apiKey by remember { mutableStateOf<String?>(null) }
    var test by remember { mutableStateOf<ServerTest>(ServerTest.NotRun) }
    LaunchedEffect(Unit) {
        apiKey = try {
            service.savedApiKey()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(e) { "Couldn't read the saved API key, it has to be entered again" }
            ""
        }
    }

    val address = url.trim()
    val editable = test != ServerTest.Running

    fun testAndUse(key: String) {
        test = ServerTest.Running
        scope.launch {
            test = try {
                val elapsed = service.testAndUse(
                    CustomSttServer(address, model.trim(), language.trim()),
                    key.filterNot { it.isWhitespace() },
                )
                url = configHolder.config.value.sttConfig.customServer?.url.orEmpty()
                ServerTest.Passed(elapsed)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.w(e) { "Custom speech server test failed" }
                ServerTest.Failed(e)
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(Res.string.custom_stt_title)) },
                navigationIcon = {
                    IconButton(onClick = coreNav::goBack) {
                        Icon(
                            Icons.AutoMirrored.Default.ArrowBack,
                            contentDescription = stringResource(UtilRes.string.back),
                        )
                    }
                },
            )
        },
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            WarningBanner(stringResource(UtilRes.string.custom_stt_warning))
            Text(stringResource(Res.string.custom_stt_intro), style = MaterialTheme.typography.bodyMedium)
            AddressField(
                url = url,
                address = address,
                enabled = editable,
                onChange = {
                    url = it
                    test = ServerTest.NotRun
                },
            )
            ApiKeyField(
                apiKey = apiKey.orEmpty(),
                enabled = editable && apiKey != null,
                onChange = {
                    apiKey = it
                    test = ServerTest.NotRun
                },
            )
            OutlinedTextField(
                value = model,
                onValueChange = {
                    model = it
                    test = ServerTest.NotRun
                },
                enabled = editable,
                label = { Text(stringResource(Res.string.custom_stt_model)) },
                supportingText = { Text(stringResource(Res.string.custom_stt_model_hint)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = language,
                onValueChange = {
                    language = it
                    test = ServerTest.NotRun
                },
                enabled = editable,
                label = { Text(stringResource(Res.string.custom_stt_language)) },
                supportingText = { Text(stringResource(Res.string.custom_stt_language_hint)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = { apiKey?.let(::testAndUse) },
                enabled = editable && apiKey != null && isValidSttServerUrl(address),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    stringResource(
                        if (test == ServerTest.Running) Res.string.custom_stt_testing
                        else Res.string.custom_stt_test_and_use
                    )
                )
            }
            TestResult(test)
        }
    }
}

@Composable
private fun AddressField(url: String, address: String, enabled: Boolean, onChange: (String) -> Unit) {
    val invalid = address.isNotEmpty() && !isValidSttServerUrl(address)
    OutlinedTextField(
        value = url,
        onValueChange = onChange,
        enabled = enabled,
        label = { Text(stringResource(Res.string.custom_stt_address)) },
        supportingText = {
            Text(
                stringResource(
                    when {
                        invalid -> Res.string.custom_stt_address_invalid
                        address.startsWith("http://", ignoreCase = true) -> Res.string.custom_stt_address_unencrypted
                        else -> Res.string.custom_stt_address_hint
                    }
                )
            )
        },
        isError = invalid,
        singleLine = true,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun ApiKeyField(apiKey: String, enabled: Boolean, onChange: (String) -> Unit) {
    var revealed by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = apiKey,
        onValueChange = onChange,
        enabled = enabled,
        label = { Text(stringResource(Res.string.custom_stt_api_key)) },
        singleLine = true,
        visualTransformation = if (revealed) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            IconButton(onClick = { revealed = !revealed }) {
                Icon(
                    if (revealed) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                    contentDescription = stringResource(
                        if (revealed) Res.string.custom_stt_hide_key else Res.string.custom_stt_show_key
                    ),
                )
            }
        },
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun TestResult(test: ServerTest) {
    when (test) {
        ServerTest.NotRun, ServerTest.Running -> Unit
        is ServerTest.Passed -> SuccessBanner(
            stringResource(Res.string.custom_stt_success, test.elapsed.inWholeMilliseconds.toString())
        )
        is ServerTest.Failed -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(errorText(test.error), color = MaterialTheme.colorScheme.error)
            (test.error as? CustomSttServerError)?.detail?.let { ErrorDetail(it) }
            (test.error as? CustomSttServerError.ApiNotFound)?.attempts?.forEach { attempt ->
                ErrorDetail(
                    listOfNotNull(attempt.url, errorText(attempt.error), attempt.error.detail).joinToString("\n")
                )
            }
        }
    }
}

@Composable
private fun ErrorDetail(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun errorText(error: Exception): String = when (error) {
    is CustomSttServerError.Unreachable -> stringResource(Res.string.custom_stt_error_unreachable)
    is CustomSttServerError.HttpError -> stringResource(Res.string.custom_stt_error_http, error.status.toString())
    is CustomSttServerError.NotATranscription -> stringResource(Res.string.custom_stt_error_not_a_transcription)
    is CustomSttServerError.ApiNotFound -> stringResource(Res.string.custom_stt_error_api_not_found)
    else -> stringResource(Res.string.custom_stt_error_save)
}
