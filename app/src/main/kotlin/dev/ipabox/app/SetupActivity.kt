// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app

import android.app.Activity
import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipabox.app.ui.theme.IpaBoxTheme
import dev.ipabox.app.ui.theme.IpaBoxThemeTokens
import dev.ipabox.app.ui.theme.htmlStringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * First-run setup wizard built with Jetpack Compose Material 3.
 * Persists the current step across configuration changes and background/foreground switches.
 */
class SetupActivity : ComponentActivity() {
    enum class Step { WELCOME, DEVICE, GPU, BACKGROUND, FIRMWARE, FIRST_BOOT }

    companion object {
        private var cachedGpu: GpuHost.Probe? = null
        private var probingGpu = false

        @JvmStatic
        fun installStep(c: Context): String {
            val step = FirmwareInstall.stepName() ?: return c.getString(R.string.install_starting)
            return when (step) {
                "system" -> c.getString(R.string.install_system)
                "cryptex" -> c.getString(R.string.install_cryptex)
                "cache" -> c.getString(R.string.install_cache)
                "registry" -> c.getString(R.string.install_registry)
                else -> c.getString(R.string.install_data)
            }
        }
    }

    private val currentStep = mutableStateOf(Step.WELCOME)

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLanguage.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        currentStep.value = resolveInitialStep(savedInstanceState)
        Setup.saveStep(this, currentStep.value.name)

        setContent {
            IpaBoxTheme {
                SetupScreen(
                    step = currentStep.value,
                    onGoStep = { target ->
                        currentStep.value = target
                        Setup.saveStep(this, target.name)
                    },
                    onFinishSetup = {
                        if (Setup.phantom(this) == Setup.Phantom.ON) {
                            currentStep.value = Step.BACKGROUND
                            Setup.saveStep(this, Step.BACKGROUND.name)
                        } else {
                            Setup.markDone(this)
                            finish()
                        }
                    },
                )
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("step", currentStep.value.name)
    }

    private fun resolveInitialStep(saved: Bundle?): Step {
        val fromBundle = saved?.getString("step")?.let { parseStep(it) }?.name
        val persisted = Setup.savedStep(this)?.let { parseStep(it) }?.name
        val name = Setup.resolveInitialStepName(
            fromBundle,
            DownloadService.running() || DownloadService.localRunning() || StreamedFirmwareService.isRunning(),
            Kernel.hasFirmware(this),
            Setup.phantom(this),
            FirmwareDownload.downloaded(this) || FirmwareDownload.have(this) > 0L || StreamedFirmwareService.hasPartial(this),
            persisted,
        )
        return parseStep(name) ?: Step.WELCOME
    }

    private fun parseStep(name: String): Step? {
        return try {
            Step.valueOf(name)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    internal fun probeGpuState(): GpuHost.Probe? = cachedGpu

    internal suspend fun ensureGpuProbed(): GpuHost.Probe {
        cachedGpu?.let { return it }
        return withContext(Dispatchers.IO) {
            cachedGpu?.let { return@withContext it }
            if (!probingGpu) {
                probingGpu = true
                try {
                    cachedGpu = GpuHost.probe(applicationContext)
                } finally {
                    probingGpu = false
                }
            } else {
                while (probingGpu && cachedGpu == null) {
                    Thread.sleep(50)
                }
            }
            cachedGpu ?: GpuHost.probe(applicationContext)
        }
    }
}

private enum class CheckTone { OK, WARNING, ERROR }

private enum class FirstBootInitState { IDLE, RUNNING, DONE, FAILED, TIMEOUT }

private data class FirmwareUiState(
    val hasFirmware: Boolean,
    val localRunning: Boolean,
    val running: Boolean,
    val installing: Boolean,
    val downloaded: Boolean,
    val haveBytes: Long,
    val dlPhase: FirmwareDownload.Phase,
    val dlDone: Long,
    val dlSpeed: Double,
    val dlRetryIn: Int,
    val dlNoSpace: Boolean,
    val dlError: String?,
    val instPhase: FirmwareInstall.Phase,
    val instDone: Long,
    val instRate: Double,
    val instStep: String,
    val instError: String?,
    val storageOk: Boolean,
    val storageOkLocal: Boolean,
    val storageOkStreamed: Boolean,
    val streamedAvailable: Boolean,
    val streamedRunning: Boolean,
    val streamedPartial: Boolean,
    val streamedPermille: Int,
    val streamedLine: String,
    val streamedError: String?,
    val freeBytes: Long,
    val metered: Boolean,
    val allFilesAccess: Boolean,
)

private data class BackgroundUiState(
    val phantom: Setup.Phantom,
    val developerOptions: Boolean,
    val batteryOk: Boolean,
)

private fun snapshotFirmware(c: Context): FirmwareUiState {
    val cm = c.getSystemService(ConnectivityManager::class.java)
    val dl = FirmwareDownload.status
    val inst = FirmwareInstall.status
    // Check the local path first: adopt complete members already on the
    // device (legacy internal dir or a local .ipsw) so an existing
    // download is shown as downloaded instead of being fetched again.
    val downloaded = if (DownloadService.running()) FirmwareDownload.downloaded(c)
        else FirmwareDownload.adoptLocal(c)
    val running = DownloadService.running()
    val have = if (running) dl.done else FirmwareDownload.have(c)
    return FirmwareUiState(
        hasFirmware = Kernel.hasFirmware(c),
        localRunning = DownloadService.localRunning(),
        running = running,
        installing = DownloadService.installing(),
        downloaded = downloaded,
        haveBytes = have,
        dlPhase = dl.phase,
        dlDone = dl.done,
        dlSpeed = dl.speed,
        dlRetryIn = dl.retryIn,
        dlNoSpace = dl.noSpace,
        dlError = dl.error,
        instPhase = inst.phase,
        instDone = inst.done,
        instRate = inst.rate,
        instStep = SetupActivity.installStep(c),
        instError = inst.error,
        storageOk = Setup.storageOk(c),
        storageOkLocal = Setup.storageOkLocal(c),
        storageOkStreamed = Setup.storageOkStreamed(c),
        streamedAvailable = StreamedFirmwareService.isAvailable(c),
        streamedRunning = StreamedFirmwareService.isRunning(),
        streamedPartial = StreamedFirmwareService.hasPartial(c),
        streamedPermille = StreamedFirmwareService.permille(),
        streamedLine = if (StreamedFirmwareService.isRunning()) StreamedFirmwareService.statusLine(c) else "",
        streamedError = StreamedFirmwareService.lastError(),
        freeBytes = Setup.freeStorage(c),
        metered = cm?.isActiveNetworkMetered == true,
        allFilesAccess = Setup.allFilesAccessGranted(c),
    )
}

private fun snapshotBackground(c: Context): BackgroundUiState {
    return BackgroundUiState(
        phantom = Setup.phantom(c),
        developerOptions = Setup.developerOptions(c),
        batteryOk = Setup.batteryUnrestricted(c),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SetupScreen(
    step: SetupActivity.Step,
    onGoStep: (SetupActivity.Step) -> Unit,
    onFinishSetup: () -> Unit,
) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val activity = context as SetupActivity
    val lifecycleOwner = LocalLifecycleOwner.current
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()

    var resumeTick by remember { mutableIntStateOf(0) }
    var manualRefreshTick by remember { mutableIntStateOf(0) }
    var gpuResult by remember { mutableStateOf(activity.probeGpuState()) }
    var copiedAdb by remember { mutableStateOf(false) }
    var backgroundUi by remember { mutableStateOf(snapshotBackground(appContext)) }
    var firmwareUi by remember { mutableStateOf(snapshotFirmware(appContext)) }
    var selectedDevice by remember { mutableStateOf(ContainerDevice.current(appContext)) }
    var firstBootInitState by remember { mutableStateOf(FirstBootInitState.IDLE) }

    LaunchedEffect(Unit) {
        if (!ContainerDevice.hasExplicitSelection(appContext)) {
            val rec = ContainerDevice.recommended(appContext)
            ContainerDevice.select(appContext, rec)
            selectedDevice = rec
        }
    }
    var firstBootElapsedSec by remember { mutableIntStateOf(0) }
    var firstBootIconReady by remember { mutableStateOf(false) }
    var firstBootOnCpu by remember { mutableStateOf(false) }
    var firstBootPhantomKilled by remember { mutableStateOf(false) }
    var firstBootNeeded by remember { mutableStateOf(true) }
    var firstBootAttempt by remember { mutableIntStateOf(0) }
    val firstBootRunning = step == SetupActivity.Step.FIRST_BOOT && firstBootInitState == FirstBootInitState.RUNNING

    BackHandler(enabled = firstBootRunning) { }

    DisposableEffect(firstBootRunning) {
        val window = (context as? Activity)?.window
        if (firstBootRunning) {
            window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            if (firstBootRunning) {
                window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                resumeTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(step) {
        scrollState.scrollTo(0)
        if (step == SetupActivity.Step.GPU && gpuResult == null) {
            gpuResult = activity.ensureGpuProbed()
        }
    }

    LaunchedEffect(step, resumeTick, manualRefreshTick) {
        if (step == SetupActivity.Step.BACKGROUND) {
            while (isActive) {
                backgroundUi = withContext(Dispatchers.IO) { snapshotBackground(appContext) }
                delay(800)
            }
        } else if (step == SetupActivity.Step.FIRMWARE) {
            while (isActive) {
                firmwareUi = withContext(Dispatchers.IO) { snapshotFirmware(appContext) }
                delay(300)
            }
        } else if (step == SetupActivity.Step.FIRST_BOOT) {
            val (fw, needed) = withContext(Dispatchers.IO) {
                snapshotFirmware(appContext) to Setup.firstBoot(appContext)
            }
            firmwareUi = fw
            firstBootNeeded = needed
            if (!needed && firstBootInitState == FirstBootInitState.IDLE) {
                firstBootInitState = FirstBootInitState.DONE
            }
        }
    }

    LaunchedEffect(step, firstBootInitState, firstBootAttempt) {
        if (step != SetupActivity.Step.FIRST_BOOT || firstBootInitState != FirstBootInitState.RUNNING) {
            return@LaunchedEffect
        }
        firstBootElapsedSec = 0
        firstBootIconReady = false
        firstBootOnCpu = false
        firstBootPhantomKilled = false
        val bootState = withContext(Dispatchers.IO) { Kernel.boot(appContext) }
        if (bootState != Kernel.State.RUNNING) {
            firstBootInitState = FirstBootInitState.FAILED
            return@LaunchedEffect
        }
        firstBootOnCpu = withContext(Dispatchers.IO) { Kernel.isRunningOnCpu(appContext) }
        val bootGen = Kernel.generation()
        val startMs = SystemClock.uptimeMillis()
        while (isActive) {
            val elapsedSec = ((SystemClock.uptimeMillis() - startMs) / 1000L).toInt()
            firstBootElapsedSec = elapsedSec
            val (iconReady, homeReady, running) = withContext(Dispatchers.IO) {
                Triple(!Setup.firstBoot(appContext), HomeReady.isReady(appContext), Kernel.isHealthy(appContext))
            }
            firstBootIconReady = iconReady
            if (iconReady && homeReady) {
                firstBootNeeded = false
                firstBootInitState = FirstBootInitState.DONE
                delay(400)
                onFinishSetup()
                break
            }
            // Give the kernel/GPU host time to come up before declaring a
            // phantom kill; a healthy-but-slow boot used to fail here.
            if (elapsedSec >= 20 && !running) {
                firstBootPhantomKilled = withContext(Dispatchers.IO) {
                    Kernel.awaitPhantomKill(bootGen, 1500L)
                }
                firstBootInitState = FirstBootInitState.FAILED
                break
            }
            // First boot (SpringBoard setup + home-ready marker) routinely
            // takes several minutes; the old 180s GPU / 300s CPU caps made
            // every retry time out on slower devices.
            val timeoutSec = 600
            if (elapsedSec >= timeoutSec) {
                firstBootInitState = FirstBootInitState.TIMEOUT
                break
            }
            delay(500)
        }
    }

    val notificationPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { }

    val pickLocalIpswLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null &&
            !DownloadService.running() &&
            !Kernel.hasFirmware(context) &&
            !FirmwareDownload.downloaded(context) &&
            FirmwareDownload.have(context) == 0L &&
            Setup.storageOkLocal(context)
        ) {
            DownloadService.startLocal(context, uri)
            manualRefreshTick++
        }
    }

    val deviceChecksOk = remember(resumeTick, manualRefreshTick, step, selectedDevice) {
        if (step != SetupActivity.Step.DEVICE) true
        else {
            val cpu = Setup.checkCpu()
            cpu.missingRequired == null && Setup.kernelOk(cpu.pauth) &&
                (Setup.storageOkLocal(context) || Setup.storageOkStreamed(context))
        }
    }

    val nextEnabled = when (step) {
        SetupActivity.Step.WELCOME -> true
        SetupActivity.Step.DEVICE -> deviceChecksOk
        SetupActivity.Step.GPU -> gpuResult != null
        // Advisory only: an unlifted phantom-process limit no longer blocks
        // proceeding. The step still warns and offers the ADB fix; if the
        // limit later kills a daemon, FIRST_BOOT reports it as a phantom kill.
        SetupActivity.Step.BACKGROUND -> true
        SetupActivity.Step.FIRMWARE -> firmwareUi.hasFirmware
        // On FAILED/TIMEOUT the user may still enter (the step keeps a
        // retry and a skip action); only an in-flight boot blocks the button.
        SetupActivity.Step.FIRST_BOOT -> firmwareUi.hasFirmware &&
            firstBootInitState != FirstBootInitState.RUNNING
    }

    val totalSteps = SetupActivity.Step.entries.size - 1
    val stepIndex = step.ordinal
    val stepTitle = when (step) {
        SetupActivity.Step.WELCOME -> stringResource(R.string.welcome_title)
        SetupActivity.Step.DEVICE -> stringResource(R.string.device_title)
        SetupActivity.Step.GPU -> stringResource(R.string.gpu_title)
        SetupActivity.Step.BACKGROUND -> stringResource(R.string.background_title)
        SetupActivity.Step.FIRMWARE -> stringResource(R.string.firmware_title)
        SetupActivity.Step.FIRST_BOOT -> stringResource(R.string.first_boot_title)
    }
    val nextLabel = when (step) {
        SetupActivity.Step.WELCOME -> stringResource(R.string.welcome_start)
        SetupActivity.Step.FIRST_BOOT ->
            if (firstBootNeeded && firstBootInitState == FirstBootInitState.IDLE) {
                stringResource(R.string.first_boot_init_start)
            } else {
                stringResource(R.string.first_boot_start)
            }
        else -> stringResource(R.string.next)
    }

    Scaffold(
        topBar = {
            Column {
                TopAppBar(
                    title = {
                        Column {
                            if (stepIndex > 0) {
                                Text(
                                    text = stringResource(R.string.setup_step, stepIndex, totalSteps),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                            Text(
                                text = stepTitle,
                                style = MaterialTheme.typography.headlineSmall,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface,
                    ),
                )
                if (stepIndex > 0) {
                    LinearProgressIndicator(
                        progress = { stepIndex.toFloat() / totalSteps.toFloat() },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        bottomBar = {
            Surface(tonalElevation = 2.dp) {
                Row(
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                ) {
                    if (stepIndex > 0) {
                        TextButton(
                            enabled = !firstBootRunning,
                            onClick = {
                                onGoStep(SetupActivity.Step.entries[stepIndex - 1])
                            },
                        ) {
                            Text(stringResource(R.string.back))
                        }
                    } else {
                        Spacer(modifier = Modifier.width(1.dp))
                    }

                    Button(
                        enabled = nextEnabled,
                        onClick = {
                            if (step == SetupActivity.Step.FIRST_BOOT) {
                                if (firstBootNeeded && firstBootInitState == FirstBootInitState.IDLE) {
                                    firstBootInitState = FirstBootInitState.RUNNING
                                    firstBootAttempt++
                                } else {
                                    onFinishSetup()
                                }
                            } else {
                                onGoStep(SetupActivity.Step.entries[stepIndex + 1])
                            }
                        },
                    ) {
                        Text(nextLabel)
                    }
                }
            }
        },
    ) { innerPadding ->
        Column(
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(scrollState)
                .padding(horizontal = 20.dp, vertical = 16.dp),
        ) {
            when (step) {
                SetupActivity.Step.WELCOME -> {
                    val dlTotal = FirmwareDownload.total(appContext)
                    Text(
                        text = stringResource(R.string.welcome_body, Setup.bytes(dlTotal)),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.setup_device_select_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    val recommended = remember { ContainerDevice.recommended(appContext) }
                    val busySwitch = DownloadService.running() || DownloadService.installing()
                    listOf(ContainerDevice.PHONE, ContainerDevice.PAD).forEach { dev ->
                        val selected = selectedDevice == dev
                        val installed = remember(dev, resumeTick, manualRefreshTick) { dev.isInstalled(appContext) }
                        val titleRes = if (dev == ContainerDevice.PAD) {
                            R.string.setup_device_pad_title
                        } else {
                            R.string.setup_device_phone_title
                        }
                        val descRes = if (dev == ContainerDevice.PAD) {
                            R.string.setup_device_pad_desc
                        } else {
                            R.string.setup_device_phone_desc
                        }
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = if (selected) {
                                    MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainerLow
                                },
                            ),
                            border = if (selected) {
                                BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
                            } else {
                                null
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = !busySwitch) {
                                    if (selectedDevice != dev) {
                                        ContainerDevice.select(appContext, dev)
                                        selectedDevice = dev
                                        firmwareUi = snapshotFirmware(appContext)
                                        manualRefreshTick++
                                    }
                                },
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(14.dp),
                            ) {
                                RadioButton(selected = selected, onClick = null)
                                Spacer(modifier = Modifier.width(8.dp))
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(
                                            text = stringResource(titleRes),
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                        if (dev == recommended) {
                                            Surface(
                                                color = MaterialTheme.colorScheme.primaryContainer,
                                                shape = RoundedCornerShape(6.dp),
                                            ) {
                                                Text(
                                                    text = stringResource(R.string.setup_device_recommended),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                                )
                                            }
                                        }
                                        if (installed) {
                                            Surface(
                                                color = MaterialTheme.colorScheme.tertiaryContainer,
                                                shape = RoundedCornerShape(6.dp),
                                            ) {
                                                Text(
                                                    text = stringResource(R.string.setup_device_installed),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                                )
                                            }
                                        }
                                    }
                                    Text(
                                        text = stringResource(descRes),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }

                SetupActivity.Step.DEVICE -> {
                    DeviceStepContent(
                        onRetry = { manualRefreshTick++ },
                    )
                }

                SetupActivity.Step.GPU -> {
                    GpuStepContent(probe = gpuResult)
                }

                SetupActivity.Step.BACKGROUND -> {
                    BackgroundStepContent(
                        ui = backgroundUi,
                        copiedAdb = copiedAdb,
                        onOpenSettings = { action -> openSystemSettings(context, action) },
                        onCopyAdb = {
                            context.getSystemService(ClipboardManager::class.java)
                                ?.setPrimaryClip(ClipData.newPlainText("adb", Setup.PHANTOM_ADB_COMMANDS))
                            copiedAdb = true
                        },
                        onConfirmedAdb = {
                            Setup.phantomLiftedWithAdb(context)
                            manualRefreshTick++
                        },
                        onRequestBatteryUnrestricted = {
                            try {
                                context.startActivity(
                                    Intent(
                                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                        Uri.parse("package:${context.packageName}"),
                                    ),
                                )
                            } catch (_: RuntimeException) {
                                openSystemSettings(context, Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                            }
                        },
                    )
                }

                SetupActivity.Step.FIRMWARE -> {
                    FirmwareStepContent(
                        ui = firmwareUi,
                        onPickLocalIpsw = { pickLocalIpswLauncher.launch(arrayOf("*/*")) },
                        onStartDownloadOrInstall = {
                            // Firmware is stored on the SD card (/sdcard/ipabox);
                            // on Android 11+ that needs all-files access first.
                            if (!Setup.allFilesAccessGranted(context)) {
                                try {
                                    context.startActivity(
                                        Intent(
                                            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                            Uri.parse("package:${context.packageName}"),
                                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                    )
                                } catch (_: RuntimeException) {
                                    context.startActivity(
                                        Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                    )
                                }
                            } else if (Build.VERSION.SDK_INT >= 33 &&
                                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                            ) {
                                notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }
                            if (FirmwareDownload.downloaded(context)) {
                                FirmwareInstall.status.phase = FirmwareInstall.Phase.RUNNING
                            } else {
                                FirmwareDownload.status.phase = FirmwareDownload.Phase.CONNECTING
                            }
                            DownloadService.start(context)
                            manualRefreshTick++
                        },
                        onPause = {
                            DownloadService.pause(context)
                            manualRefreshTick++
                        },
                        onDeleteDownload = {
                            FirmwareDownload.delete(context)
                            manualRefreshTick++
                        },
                        onRetry = { manualRefreshTick++ },
                    )
                }

                SetupActivity.Step.FIRST_BOOT -> {
                    Text(
                        text = stringResource(R.string.first_boot_body),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    if (!firmwareUi.hasFirmware) {
                        StatusCheckRow(
                            label = stringResource(R.string.firmware_title),
                            detail = stringResource(R.string.first_boot_no_firmware),
                            tone = CheckTone.ERROR,
                        )
                    } else {
                        when (firstBootInitState) {
                            FirstBootInitState.IDLE -> { }
                            FirstBootInitState.RUNNING -> {
                                Card(
                                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                        modifier = Modifier.padding(16.dp),
                                    ) {
                                        Text(
                                            text = stringResource(R.string.first_boot_init_running_title),
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                        Text(
                                            text = stringResource(
                                                if (firstBootIconReady || firstBootElapsedSec >= 4) {
                                                    R.string.first_boot_init_building
                                                } else {
                                                    R.string.first_boot_init_booting
                                                },
                                            ),
                                            style = MaterialTheme.typography.bodyMedium,
                                        )
                                        Text(
                                            text = stringResource(
                                                if (firstBootOnCpu) R.string.first_boot_init_elapsed_cpu else R.string.first_boot_init_elapsed,
                                                firstBootElapsedSec,
                                            ),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                            FirstBootInitState.DONE -> {
                                StatusCheckRow(
                                    label = stringResource(R.string.first_boot_title),
                                    detail = stringResource(R.string.first_boot_init_done),
                                    tone = CheckTone.OK,
                                )
                            }
                            FirstBootInitState.FAILED, FirstBootInitState.TIMEOUT -> {
                                val isTimeout = firstBootInitState == FirstBootInitState.TIMEOUT
                                StatusCheckRow(
                                    label = stringResource(R.string.first_boot_title),
                                    detail = stringResource(
                                        when {
                                            isTimeout -> R.string.first_boot_init_timeout
                                            firstBootPhantomKilled -> R.string.status_failed_phantom
                                            else -> R.string.first_boot_init_failed
                                        },
                                    ),
                                    tone = if (isTimeout) CheckTone.WARNING else CheckTone.ERROR,
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(onClick = {
                                        scope.launch(Dispatchers.IO) {
                                            Kernel.shutdown()
                                            withContext(Dispatchers.Main) {
                                                firstBootInitState = FirstBootInitState.RUNNING
                                                firstBootAttempt++
                                            }
                                        }
                                    }) {
                                        Text(stringResource(R.string.first_boot_init_retry))
                                    }
                                    OutlinedButton(onClick = onFinishSetup) {
                                        Text(stringResource(R.string.first_boot_init_skip))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DeviceStepContent(onRetry: () -> Unit) {
    val context = LocalContext.current
    Text(
        text = stringResource(R.string.device_body),
        style = MaterialTheme.typography.bodyLarge,
    )

    val cpu = remember { Setup.checkCpu() }
    val missing = cpu.missingRequired
    val cpuTone = when {
        missing != null -> CheckTone.ERROR
        cpu.emulated != null -> CheckTone.WARNING
        else -> CheckTone.OK
    }
    val cpuFinding = when {
        missing != null -> if (missing.isEmpty()) stringResource(R.string.device_cpu_not64)
        else stringResource(R.string.device_cpu_bad, missing)
        cpu.emulated != null -> stringResource(R.string.device_cpu_emulated, cpu.emulated)
        else -> stringResource(R.string.device_cpu_ok)
    }
    StatusCheckRow(stringResource(R.string.device_cpu), cpuFinding, cpuTone)

    val kernelOk = Setup.kernelOk(cpu.pauth)
    val shortRelease = Setup.kernelRelease().split("-")[0]
    val kernelDetail = when {
        kernelOk -> stringResource(R.string.device_kernel_ok, shortRelease)
        cpu.pauth == true -> stringResource(R.string.device_kernel_bad_pac)
        else -> stringResource(R.string.device_kernel_bad, shortRelease, Setup.kernelMinVersion(cpu.pauth))
    }
    StatusCheckRow(
        label = stringResource(R.string.device_kernel),
        detail = kernelDetail,
        tone = if (kernelOk) CheckTone.OK else CheckTone.ERROR,
    )

    val mem = Setup.totalMemory(context)
    val gib = mem / (1L shl 30).toDouble()
    val sold = intArrayOf(2, 3, 4, 6, 8, 10, 12, 16, 18, 20, 24).firstOrNull { it >= gib } ?: 32
    val memOk = mem >= Setup.MEMORY_RECOMMENDED
    StatusCheckRow(
        label = stringResource(R.string.device_memory),
        detail = stringResource(if (memOk) R.string.device_memory_ok else R.string.device_memory_low, "$sold GB"),
        tone = if (memOk) CheckTone.OK else CheckTone.WARNING,
    )

    val storage = Setup.storageOk(context)
    val storageLocal = Setup.storageOkLocal(context)
    val storageStreamed = Setup.storageOkStreamed(context)
    val free = Setup.bytes(Setup.freeStorage(context))
    val storageDetail = when {
        Kernel.hasFirmware(context) -> stringResource(R.string.device_storage_installed, free)
        storage -> stringResource(R.string.device_storage_ok, free)
        storageLocal -> stringResource(R.string.device_storage_local, free, Setup.bytes(Setup.storageNeededTotal(context)))
        storageStreamed -> stringResource(R.string.device_storage_streamed_only, free)
        else -> stringResource(R.string.device_storage_low, free, Setup.bytes(Setup.storageNeededLocal(context)))
    }
    val storageTone = when {
        storage -> CheckTone.OK
        storageLocal || storageStreamed -> CheckTone.WARNING
        else -> CheckTone.ERROR
    }
    StatusCheckRow(stringResource(R.string.device_storage), storageDetail, storageTone)

    val allOk = missing == null && kernelOk && (storageLocal || storageStreamed)
    if (!allOk) {
        if (missing == null && kernelOk) {
            FilledTonalButton(onClick = onRetry) {
                Text(stringResource(R.string.retry))
            }
        } else {
            Text(
                text = stringResource(R.string.device_unsupported),
                color = IpaBoxThemeTokens.status.error,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@Composable
private fun GpuStepContent(probe: GpuHost.Probe?) {
    Text(
        text = stringResource(R.string.gpu_body),
        style = MaterialTheme.typography.bodyLarge,
    )
    if (probe == null) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.padding(top = 8.dp),
        ) {
            CircularProgressIndicator(modifier = Modifier.size(28.dp))
            Text(
                text = stringResource(R.string.gpu_checking),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    } else {
        val (detailRes, tone) = when (probe) {
            GpuHost.Probe.YES, GpuHost.Probe.EXPERIMENTAL, GpuHost.Probe.APPS -> R.string.gpu_ok to CheckTone.OK
            GpuHost.Probe.NO_HOST -> R.string.gpu_no_host to CheckTone.WARNING
            GpuHost.Probe.SERVICES, GpuHost.Probe.REFUSED -> R.string.gpu_refused to CheckTone.WARNING
        }
        StatusCheckRow(stringResource(R.string.gpu_title), stringResource(detailRes), tone)
        if (probe != GpuHost.Probe.YES && probe != GpuHost.Probe.EXPERIMENTAL && probe != GpuHost.Probe.APPS) {
            val context = LocalContext.current
            val detail = remember(probe) { GpuHost.probeDetail(context, probe) }
            var copied by remember(probe) { mutableStateOf(false) }
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                SelectionContainer {
                    Text(
                        text = detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }
            FilledTonalButton(
                onClick = {
                    val cm = context.getSystemService(ClipboardManager::class.java)
                    cm?.setPrimaryClip(ClipData.newPlainText(context.getString(R.string.gpu_title), detail))
                    copied = true
                },
            ) {
                Text(stringResource(if (copied) R.string.phantom_copied else R.string.gpu_copy))
            }
        }
    }
}

@Composable
private fun BackgroundStepContent(
    ui: BackgroundUiState,
    copiedAdb: Boolean,
    onOpenSettings: (String) -> Unit,
    onCopyAdb: () -> Unit,
    onConfirmedAdb: () -> Unit,
    onRequestBatteryUnrestricted: () -> Unit,
) {
    val context = LocalContext.current
    val phantomState = ui.phantom
    Text(
        text = stringResource(R.string.background_body),
        style = MaterialTheme.typography.bodyLarge,
    )

    val (phantomText, phantomTone) = when (phantomState) {
        Setup.Phantom.NONE -> stringResource(R.string.phantom_not_needed) to CheckTone.OK
        Setup.Phantom.OFF -> stringResource(R.string.phantom_off) to CheckTone.OK
        Setup.Phantom.ADB -> stringResource(R.string.phantom_adb_confirmed) to CheckTone.OK
        Setup.Phantom.ON -> stringResource(R.string.phantom_on) to CheckTone.ERROR
    }
    StatusCheckRow(stringResource(R.string.phantom_item), phantomText, phantomTone)

    if (phantomState == Setup.Phantom.ON) {
        if (Build.VERSION.SDK_INT >= 33) {
            if (!ui.developerOptions) {
                Text(
                    text = htmlStringResource(R.string.phantom_how_devoptions),
                    style = MaterialTheme.typography.bodyMedium,
                )
                FilledTonalButton(onClick = { onOpenSettings(Settings.ACTION_DEVICE_INFO_SETTINGS) }) {
                    Text(stringResource(R.string.phantom_open_about))
                }
            } else {
                Text(
                    text = htmlStringResource(R.string.phantom_how_settings),
                    style = MaterialTheme.typography.bodyMedium,
                )
                FilledTonalButton(onClick = { onOpenSettings(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS) }) {
                    Text(stringResource(R.string.phantom_open_devoptions))
                }
            }
            Text(
                text = stringResource(R.string.phantom_how_adb_fallback),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Text(
                text = stringResource(R.string.phantom_how_adb),
                style = MaterialTheme.typography.bodyMedium,
            )
        }

        val maker = Build.MANUFACTURER.lowercase(Locale.ROOT)
        if (maker.contains("xiaomi") || maker.contains("redmi") || maker.contains("poco")) {
            Text(
                text = htmlStringResource(R.string.phantom_adb_xiaomi),
                style = MaterialTheme.typography.bodyMedium,
                color = IpaBoxThemeTokens.status.warning,
            )
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            modifier = Modifier.fillMaxWidth(),
        ) {
            SelectionContainer {
                Text(
                    text = Setup.PHANTOM_ADB_COMMANDS,
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(12.dp),
                )
            }
        }

        val computerOnly = Setup.phantomComputerOnly(Build.VERSION.SDK_INT)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton(onClick = onCopyAdb) {
                Text(stringResource(if (copiedAdb) R.string.phantom_copied else R.string.phantom_copy))
            }
            if (computerOnly) {
                FilledTonalButton(onClick = onConfirmedAdb) {
                    Text(stringResource(R.string.phantom_did_adb))
                }
            }
        }
        if (computerOnly) {
            Text(
                text = stringResource(R.string.phantom_adb_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    val batteryOk = ui.batteryOk
    StatusCheckRow(
        label = stringResource(R.string.battery_item),
        detail = stringResource(if (batteryOk) R.string.battery_off else R.string.battery_on),
        tone = if (batteryOk) CheckTone.OK else CheckTone.WARNING,
    )
    if (!batteryOk) {
        FilledTonalButton(onClick = onRequestBatteryUnrestricted) {
            Text(stringResource(R.string.battery_allow))
        }
    }

    val vendor = Build.MANUFACTURER.lowercase(Locale.ROOT)
    val oemHints = listOf("xiaomi", "redmi", "huawei", "honor", "oppo", "vivo", "realme", "oneplus", "meizu")
    if (oemHints.any { vendor.contains(it) }) {
        Text(
            text = stringResource(R.string.vendor_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FilledTonalButton(onClick = {
            try {
                context.startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", context.packageName, null),
                    ),
                )
            } catch (_: RuntimeException) {
                onOpenSettings(Settings.ACTION_SETTINGS)
            }
        }) {
            Text(stringResource(R.string.settings_open_app_info))
        }
    }
}

@Composable
private fun FirmwareStepContent(
    ui: FirmwareUiState,
    onPickLocalIpsw: () -> Unit,
    onStartDownloadOrInstall: () -> Unit,
    onPause: () -> Unit,
    onDeleteDownload: () -> Unit,
    onRetry: () -> Unit,
) {
    val context = LocalContext.current
    if (ui.hasFirmware) {
        StatusCheckRow(
            label = stringResource(R.string.firmware_title),
            detail = stringResource(R.string.firmware_installed),
            tone = CheckTone.OK,
        )
        return
    }

    val activeDevice = remember(ui) { ContainerDevice.current(context) }
    val dlTotal = activeDevice.downloadTotal()
    val totalStr = Setup.bytes(dlTotal)
    Text(
        text = stringResource(
            R.string.firmware_body,
            "${activeDevice.system} ${activeDevice.version}",
            activeDevice.build,
            activeDevice.name,
            totalStr,
        ),
        style = MaterialTheme.typography.bodyLarge,
    )

    if (!ui.allFilesAccess) {
        Text(
            text = stringResource(R.string.firmware_storage_permission),
            style = MaterialTheme.typography.bodyMedium,
            color = IpaBoxThemeTokens.status.warning,
        )
        FilledTonalButton(onClick = onStartDownloadOrInstall) {
            Text(stringResource(R.string.firmware_storage_permission_allow))
        }
    }

    if (ui.localRunning) {
        Text(text = stringResource(R.string.local_install), style = MaterialTheme.typography.bodyMedium)
        InstallProgressBlock(ui)
        OutlinedButton(onClick = onPause) {
            Text(stringResource(R.string.local_cancel))
        }
        return
    }

    val running = ui.running
    val downloaded = ui.downloaded
    val haveBytes = ui.haveBytes

    if (ui.streamedAvailable && !running && !ui.installing && !downloaded) {
        Card(
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f),
            ),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(14.dp),
            ) {
                Text(
                    text = stringResource(R.string.streamed_fw_card_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = stringResource(R.string.streamed_fw_card_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (ui.streamedRunning) {
                    if (ui.streamedPermille < 0) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    } else {
                        LinearProgressIndicator(
                            progress = { (ui.streamedPermille / 1000f).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    Text(
                        text = ui.streamedLine,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedButton(onClick = { StreamedFirmwareService.pause(context) }) {
                        Text(stringResource(R.string.firmware_pause))
                    }
                } else {
                    if (!ui.streamedError.isNullOrBlank()) {
                        Text(
                            text = stringResource(R.string.firmware_error, ui.streamedError),
                            color = IpaBoxThemeTokens.status.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    if (ui.storageOkStreamed) {
                        FilledTonalButton(onClick = { StreamedFirmwareService.start(context) }) {
                            Text(
                                stringResource(
                                    if (ui.streamedPartial) R.string.streamed_fw_resume
                                    else R.string.streamed_fw_start,
                                ),
                            )
                        }
                    }
                }
            }
        }
    }

    if (ui.streamedRunning) {
        return
    }

    if (!running && !downloaded && haveBytes == 0L && ui.storageOkLocal) {
        if (ui.instPhase == FirmwareInstall.Phase.FAILED) {
            Text(
                text = stringResource(R.string.install_failed, ui.instError ?: ""),
                color = IpaBoxThemeTokens.status.error,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        FilledTonalButton(onClick = onPickLocalIpsw) {
            Text(stringResource(R.string.local_open))
        }
        Text(
            text = stringResource(R.string.local_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    if (downloaded) {
        StatusCheckRow(
            label = stringResource(R.string.firmware_title),
            detail = stringResource(R.string.firmware_downloaded),
            tone = CheckTone.OK,
        )
        Text(
            text = stringResource(R.string.install_body),
            style = MaterialTheme.typography.bodyMedium,
        )
        if (ui.installing || running) {
            InstallProgressBlock(ui)
        } else {
            if (ui.instPhase == FirmwareInstall.Phase.FAILED) {
                Text(
                    text = stringResource(R.string.install_failed, ui.instError ?: ""),
                    color = IpaBoxThemeTokens.status.error,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onStartDownloadOrInstall) {
                    Text(stringResource(R.string.install_start))
                }
                OutlinedButton(onClick = onDeleteDownload) {
                    Text(stringResource(R.string.firmware_delete))
                }
            }
        }
        return
    }

    if (!running && ui.metered) {
        Text(
            text = stringResource(R.string.firmware_metered, totalStr),
            color = IpaBoxThemeTokens.status.warning,
            style = MaterialTheme.typography.bodyMedium,
        )
    }

    val doneBytes = if (running) ui.dlDone else haveBytes
    val fraction = (doneBytes.toFloat() / dlTotal.toFloat()).coerceIn(0f, 1f)
    if (running && (ui.dlPhase == FirmwareDownload.Phase.CONNECTING || ui.dlPhase == FirmwareDownload.Phase.VERIFYING)) {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    } else {
        LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
    }
    val pctText = String.format(Locale.ROOT, "%.1f%%", fraction * 100f)
    Text(
        text = "${stringResource(R.string.firmware_progress, Setup.bytes(doneBytes), totalStr)} · $pctText",
        style = MaterialTheme.typography.bodyMedium,
    )

    val (detailLine, detailColor) = when (ui.dlPhase) {
        FirmwareDownload.Phase.CONNECTING ->
            stringResource(R.string.firmware_connecting) to MaterialTheme.colorScheme.onSurfaceVariant
        FirmwareDownload.Phase.DOWNLOADING -> {
            val s = if (ui.dlSpeed > 0.0) {
                stringResource(
                    R.string.firmware_speed,
                    Setup.bytes(ui.dlSpeed.toLong()),
                    Setup.duration(context, ((dlTotal - doneBytes) / ui.dlSpeed).toLong()),
                )
            } else ""
            s to MaterialTheme.colorScheme.onSurfaceVariant
        }
        FirmwareDownload.Phase.WAITING ->
            stringResource(R.string.firmware_waiting, ui.dlRetryIn) to IpaBoxThemeTokens.status.warning
        FirmwareDownload.Phase.VERIFYING ->
            stringResource(R.string.firmware_verifying) to MaterialTheme.colorScheme.onSurfaceVariant
        FirmwareDownload.Phase.PAUSED ->
            stringResource(R.string.firmware_paused) to MaterialTheme.colorScheme.onSurfaceVariant
        FirmwareDownload.Phase.FAILED -> {
            val errMsg = if (ui.dlNoSpace) stringResource(R.string.firmware_no_space) else (ui.dlError ?: "")
            stringResource(R.string.firmware_error, errMsg) to IpaBoxThemeTokens.status.error
        }
        else -> "" to MaterialTheme.colorScheme.onSurfaceVariant
    }
    if (detailLine.isNotEmpty()) {
        Text(
            text = detailLine,
            color = detailColor,
            style = MaterialTheme.typography.bodySmall,
        )
    }

    Spacer(modifier = Modifier.height(4.dp))
    if (running) {
        OutlinedButton(onClick = onPause) {
            Text(stringResource(R.string.firmware_pause))
        }
    } else if (!ui.storageOk) {
        Text(
            text = stringResource(
                R.string.device_storage_low,
                Setup.bytes(ui.freeBytes),
                Setup.bytes(Setup.storageNeededTotal(context)),
            ),
            color = IpaBoxThemeTokens.status.error,
            style = MaterialTheme.typography.bodyMedium,
        )
        FilledTonalButton(onClick = onRetry) {
            Text(stringResource(R.string.retry))
        }
    } else {
        Button(onClick = onStartDownloadOrInstall) {
            Text(stringResource(if (haveBytes > 0L) R.string.firmware_resume else R.string.firmware_download))
        }
    }
}

@Composable
private fun InstallProgressBlock(ui: FirmwareUiState) {
    val context = LocalContext.current
    val active = ui.installing
    val instTotal = FirmwareInstall.total(context)
    val total = instTotal.toFloat().coerceAtLeast(1f)
    val fraction = if (active) (ui.instDone.toFloat() / total).coerceIn(0f, 1f) else 0f
    val pct = (fraction * 100f).toInt()

    LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
    if (active) {
        Text(
            text = "${ui.instStep} · $pct %",
            style = MaterialTheme.typography.bodyMedium,
        )
        val detail = if (ui.instRate > 0.0) {
            stringResource(
                R.string.time_left,
                Setup.duration(context, ((instTotal - ui.instDone) / ui.instRate).toLong()),
            )
        } else {
            stringResource(R.string.install_keep_open)
        }
        Text(
            text = detail,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun StatusCheckRow(label: String, detail: String, tone: CheckTone) {
    val statusColors = IpaBoxThemeTokens.status
    val (icon, tint) = when (tone) {
        CheckTone.OK -> Icons.Outlined.CheckCircle to statusColors.ok
        CheckTone.WARNING -> Icons.Outlined.WarningAmber to statusColors.warning
        CheckTone.ERROR -> Icons.Outlined.ErrorOutline to statusColors.error
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(14.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(22.dp),
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column {
                Text(
                    text = label,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (tone == CheckTone.OK) MaterialTheme.colorScheme.onSurfaceVariant else tint,
                )
            }
        }
    }
}

private fun openSystemSettings(context: Context, action: String) {
    try {
        context.startActivity(Intent(action))
    } catch (_: RuntimeException) {
        context.startActivity(Intent(Settings.ACTION_SETTINGS))
    }
}
