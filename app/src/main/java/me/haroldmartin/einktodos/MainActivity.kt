package me.haroldmartin.einktodos

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.haroldmartin.riso.RisoButton
import me.haroldmartin.riso.RisoButtonEmphasis
import me.haroldmartin.riso.RisoTextField
import me.haroldmartin.riso.RisoTheme
import me.haroldmartin.todos.sync.HostEvent
import me.haroldmartin.todos.sync.TodoItem
import java.net.URI

class MainActivity : ComponentActivity() {
    private val browser by viewModels<BrowserModel>()

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        browser.receive(intent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) browser.receive(intent)
        setContent {
            RisoTheme {
                Surface(Modifier.fillMaxSize(), color = RisoTheme.colors.background) {
                    Column(
                        Modifier.safeDrawingPadding().imePadding()
                            .padding(horizontal = RisoTheme.layout.screenPadding),
                    ) {
                        TodosApp(todos, browser)
                    }
                }
            }
        }
    }
}

@Composable
private fun TodosApp(repository: TodoRepository, browser: BrowserModel) {
    val state by repository.state.collectAsStateWithLifecycle()
    var isSettings by rememberSaveable(state.pairingRevision) { mutableStateOf(false) }
    var isPairAgain by remember(state.pairingRevision) { mutableStateOf(false) }
    OpenTarget(repository = repository, browser = browser, state = state) {
        isSettings = false
        isPairAgain = false
    }
    BackHandler(isSettings || isPairAgain) {
        isPairAgain = false
        isSettings = false
    }
    Column {
        AppHeader(state, isSettings || isPairAgain) {
            isSettings = !isSettings && !isPairAgain
            isPairAgain = false
        }
        Rule()
        state.problem?.let { Text(it, Modifier.padding(vertical = 8.dp), fontWeight = FontWeight.Bold) }
        when {
            !state.isReady -> Text("Opening lists…")
            state.startupBlock != null -> RetryStartup(state, repository)
            state.review != null -> ReviewActions(checkNotNull(state.review), repository)
            state.isSaveBlocked -> PausedSave(state, repository)
            !state.isPaired || isPairAgain -> PairScreen(repository, state)
            isSettings -> SettingsScreen(repository, state) {
                isSettings = false
                isPairAgain = true
            }
            browser.isOpeningTarget(state) -> Text("Opening reminder…")
            else -> TodosScreen(repository, state, browser)
        }
    }
}

@Composable
private fun AppHeader(state: ScreenState, isBack: Boolean, click: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = stringResource(R.string.app_name),
            modifier = Modifier.semantics { heading() },
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
        )
        if (state.isPaired && state.startupBlock == null && !state.isSaveBlocked) {
            RisoButton(onClick = click) { Text(if (isBack) "Back" else "Settings") }
        }
    }
}

@Composable
private fun OpenTarget(repository: TodoRepository, browser: BrowserModel, state: ScreenState, opened: () -> Unit) {
    val target = browser.pending ?: return
    val onOpened by rememberUpdatedState(opened)
    val isReady = state.isReady && !state.isSaveBlocked && state.local.initialized
    LaunchedEffect(target, isReady, state.pairingRevision) {
        if (isReady) {
            val session = target.quickList?.let { repository.edit(TodoItem("", it, "")) }
                ?: target.item?.let { repository.open(it) }
            browser.show(target, state.pairingRevision, session)
            onOpened()
        }
    }
}

@Composable
internal fun Rule() {
    HorizontalDivider(color = RisoTheme.colors.content)
}

@Composable
internal fun Form(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        content = content,
    )
}

@Composable
internal fun Heading(title: String) {
    Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
}

@Composable
private fun NetworkPermission(repository: TodoRepository) {
    val context = LocalContext.current
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        repository.retry()
    }
    if (Build.VERSION.SDK_INT >= NETWORK_PERMISSION_API) {
        Text("E-ink Todos needs local network access to find your Mac and sync over Wi-Fi.")
        RisoButton(onClick = { permission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK) }) {
            Text("Allow local network")
        }
        RisoButton(onClick = {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri()),
            )
        }) { Text("App permissions") }
    }
}

@Composable
private fun NearbyMacs(macs: List<Mac>, select: (Mac) -> Unit) {
    Column {
        Text(
            if (macs.isEmpty()) "Looking for Macs on this network…" else "Nearby Macs",
            fontWeight = FontWeight.Bold,
        )
        for (mac in macs) {
            RisoButton(onClick = { select(mac) }) {
                Text(mac.name)
            }
        }
    }
}

private const val PIN_LENGTH = 6

private val nearbyMacSaver = listSaver<Mac?, String>(
    save = { mac ->
        mac?.run {
            listOf(name, fingerprint, namedEndpoint?.toString().orEmpty()) + endpoints.map(URI::toString)
        }.orEmpty()
    },
    restore = { values ->
        val (name, fingerprint, host) = values
        Mac(
            name = name,
            fingerprint = fingerprint,
            endpoints = values.drop(3).map(URI::create),
            namedEndpoint = host.takeIf { it.isNotEmpty() }?.let(URI::create),
        )
    },
)

@Composable
internal fun PairScreen(repository: TodoRepository, state: ScreenState) {
    val macs by repository.macs.collectAsStateWithLifecycle()
    val address = rememberTextFieldState()
    var nearby by rememberSaveable(stateSaver = nearbyMacSaver) { mutableStateOf(null) }
    LaunchedEffect(address) {
        snapshotFlow { address.text.toString() }.collect { text ->
            if (nearby?.run { endpoint.authority } != text) nearby = null
        }
    }
    val pin = remember { TextFieldState() }
    val isValid = pin.text.length == PIN_LENGTH && pin.text.all { it in '0'..'9' }
    Form {
        Heading("Pair with your Mac")
        Text("Open Todos Sync on your Mac and choose “Pair device”. Keep the Mac awake while you connect.")
        if (state.isAccessMissing) {
            NetworkPermission(repository)
        } else {
            NearbyMacs(macs) { mac ->
                address.setTextAndPlaceCursorAtEnd(mac.endpoint.authority)
                nearby = mac
            }
            RisoTextField(
                state = address,
                label = "Mac address",
                modifier = Modifier.fillMaxWidth(),
                lineLimits = TextFieldLineLimits.SingleLine,
                supportingText = "Enter a hostname or IP address, with an optional port.",
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            )
            RisoTextField(
                state = pin,
                label = "Six-digit PIN",
                modifier = Modifier.fillMaxWidth(),
                lineLimits = TextFieldLineLimits.SingleLine,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
            )
            RisoButton(
                onClick = {
                    repository.pair(address.text.toString(), pin.text.toString(), nearby)
                    pin.setTextAndPlaceCursorAtEnd("")
                },
                enabled = isValid && address.text.isNotBlank() && !state.isPairing,
                modifier = Modifier.fillMaxWidth(),
                emphasis = RisoButtonEmphasis.Strong,
            ) { Text(if (state.isPairing) "Pairing…" else "Pair device") }
        }
    }
}

@Composable
private fun AlertSettings() {
    val context = LocalContext.current
    var isEnabled by remember { mutableStateOf(context.notificationsAllowed()) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        isEnabled = it
    }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Heading("Reminders")
        androidx.lifecycle.compose.LifecycleResumeEffect(context) {
            isEnabled = context.notificationsAllowed()
            onPauseOrDispose { }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !isEnabled) {
            RisoButton(onClick = { launcher.launch(Manifest.permission.POST_NOTIFICATIONS) }) {
                Text("Allow notifications")
            }
        }
        if (!isEnabled) {
            Text("Notifications are off. Deadlines are still visible in your lists.")
            RisoButton(onClick = {
                val action = Settings.ACTION_APP_NOTIFICATION_SETTINGS
                context.startActivity(Intent(action).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
            }) { Text("Notification settings") }
        } else {
            Text("Timed reminders have local alerts. Date-only reminders stay in the list.")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !context.exactAllowed()) {
            Text("Alerts may arrive late. Allow alarms and reminders for precise timing.")
            RisoButton(onClick = {
                context.startActivity(
                    Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, "package:${context.packageName}".toUri()),
                )
            }) { Text("Allow precise alarms") }
        }
    }
}

@Composable
private fun SettingsScreen(repository: TodoRepository, state: ScreenState, pairAgain: () -> Unit) {
    val vpn = rememberSaveable(state.pairingRevision, state.vpn, saver = TextFieldState.Saver) {
        TextFieldState(state.vpn)
    }
    Form {
        Heading(state.status)
        Text("${state.local.pending} changes waiting")
        if (state.hasWarning) {
            Text(
                if (state.isFresh) "Check Reminders on your Mac." else "Last report from Mac: check Reminders.",
            )
        }
        if (state.isAccessMissing) NetworkPermission(repository)
        if (state.event == HostEvent.UPDATE_MAC) {
            Text(
                "Your Mac needs support for Reminders status and pairing revocation.",
            )
        }
        if (state.isStopped) RisoButton(onClick = pairAgain) { Text("Pair again") }
        RisoTextField(
            state = vpn,
            label = "Tailscale or VPN address",
            modifier = Modifier.fillMaxWidth(),
            lineLimits = TextFieldLineLimits.SingleLine,
            supportingText = "Use host or host:port. The default port is 47321.",
        )
        RisoButton(onClick = {
            repository.vpn(vpn.text.toString().trim())
        }) {
            Text("Save and reconnect")
        }
        Rule()
        AlertSettings()
        Rule()
        UnpairControls(repository)
    }
}
