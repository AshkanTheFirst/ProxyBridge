package com.proxybridge.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.proxybridge.app.proxy.NetworkCandidate
import com.proxybridge.app.proxy.NetworkUtils
import com.proxybridge.app.proxy.ProxyStats
import com.proxybridge.app.proxy.UpstreamConnector
import com.proxybridge.app.service.ProxyForegroundService
import com.proxybridge.app.service.ProxyState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val BgDark = Color(0xFF0F172A)
private val CardBg = Color(0xFF1E293B)
private val CardStroke = Color(0xFF334155)
private val InsetBg = Color(0xFF0B1220)
private val PrimaryBlue = Color(0xFF38BDF8)
private val OnPrimaryDark = Color(0xFF082F49)
private val AccentGreen = Color(0xFF10B981)
private val AccentRed = Color(0xFFEF4444)
private val AccentRedBg = Color(0xFF450A0A)
private val AccentAmber = Color(0xFFF59E0B)
private val TextPrimary = Color(0xFFF8FAFC)
private val TextSecondary = Color(0xFF94A3B8)
private val TextMuted = Color(0xFFCBD5E1)

private val ProxyBridgeColors = darkColorScheme(
    primary = PrimaryBlue,
    onPrimary = OnPrimaryDark,
    secondary = AccentGreen,
    background = BgDark,
    surface = CardBg,
    onBackground = TextPrimary,
    onSurface = TextPrimary,
    error = AccentRed
)

class MainActivity : ComponentActivity() {

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            // Foreground service still runs on Android 10 and below regardless.
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestNotificationPermissionIfNeeded()

        setContent {
            MaterialTheme(colorScheme = ProxyBridgeColors) {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = BgDark
                    ) {
                        ProxyBridgeScreen(
                            onStartService = { httpEnabled, socksEnabled, httpPort, socksPort, upstreamEnabled, upstreamPort, hostIp ->
                                startProxyService(httpEnabled, socksEnabled, httpPort, socksPort, upstreamEnabled, upstreamPort, hostIp)
                            },
                            onStopService = { stopProxyService() },
                            onOpenBatterySettings = { openBatteryOptimizationSettings() }
                        )
                    }
                }
            }
        }
    }

    private fun startProxyService(
        httpEnabled: Boolean,
        socksEnabled: Boolean,
        httpPort: Int,
        socksPort: Int,
        upstreamEnabled: Boolean,
        upstreamPort: Int,
        hostIp: String
    ) {
        ProxyForegroundService.clearError()
        val intent = Intent(this, ProxyForegroundService::class.java).apply {
            action = ProxyForegroundService.ACTION_START
            putExtra(ProxyForegroundService.EXTRA_HTTP_ENABLED, httpEnabled)
            putExtra(ProxyForegroundService.EXTRA_SOCKS_ENABLED, socksEnabled)
            putExtra(ProxyForegroundService.EXTRA_HTTP_PORT, httpPort)
            putExtra(ProxyForegroundService.EXTRA_SOCKS_PORT, socksPort)
            putExtra(ProxyForegroundService.EXTRA_UPSTREAM_ENABLED, upstreamEnabled)
            putExtra(ProxyForegroundService.EXTRA_UPSTREAM_PORT, upstreamPort)
            putExtra(ProxyForegroundService.EXTRA_HOST_IP, hostIp)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopProxyService() {
        val intent = Intent(this, ProxyForegroundService::class.java).apply {
            action = ProxyForegroundService.ACTION_STOP
        }
        startService(intent)
    }

    @SuppressLint("BatteryLife")
    private fun openBatteryOptimizationSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm != null && !pm.isIgnoringBatteryOptimizations(packageName)) {
                try {
                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(intent)
                    return
                } catch (_: Exception) {
                    // Fallback below.
                }
            }
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
                Toast.makeText(this, "از تنظیمات گوشی بخش باتری را باز کنید", Toast.LENGTH_SHORT).show()
            }
        } else {
            Toast.makeText(this, "در این نسخه اندروید نیازی به این تنظیم نیست", Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}

@Composable
private fun ProxyBridgeScreen(
    onStartService: (Boolean, Boolean, Int, Int, Boolean, Int, String) -> Unit,
    onStopService: () -> Unit,
    onOpenBatterySettings: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val coroutineScope = rememberCoroutineScope()
    val serviceState by ProxyForegroundService.state.collectAsStateWithLifecycle()

    val prefs = remember { context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }
    var httpEnabled by remember { mutableStateOf(prefs.getBoolean(KEY_HTTP_ENABLED, true)) }
    var socksEnabled by remember { mutableStateOf(prefs.getBoolean(KEY_SOCKS_ENABLED, true)) }
    var httpPortText by remember { mutableStateOf(prefs.getString(KEY_HTTP_PORT, "8080") ?: "8080") }
    var socksPortText by remember { mutableStateOf(prefs.getString(KEY_SOCKS_PORT, "1080") ?: "1080") }
    var upstreamEnabled by remember { mutableStateOf(prefs.getBoolean(KEY_UPSTREAM_ENABLED, false)) }
    var upstreamPortText by remember { mutableStateOf(prefs.getString(KEY_UPSTREAM_PORT, "10810") ?: "10810") }
    var upstreamHint by remember { mutableStateOf<String?>(null) }
    var scanningUpstream by remember { mutableStateOf(false) }

    var candidates by remember { mutableStateOf(NetworkUtils.getLocalIpCandidates()) }
    var selectedIp by remember { mutableStateOf(candidates.firstOrNull()?.ip ?: "192.168.43.1") }
    var selectedLabel by remember {
        mutableStateOf(
            candidates.firstOrNull()?.let { "تشخیص داده‌شده: ${it.label}" }
                ?: "هاتسپات فعال تشخیص داده نشد؛ مقدار پیش‌فرض نمایش داده شده است."
        )
    }
    var vpnActive by remember { mutableStateOf(NetworkUtils.isVpnActive(context)) }
    var showIpDialog by remember { mutableStateOf(false) }

    fun savePrefs() {
        prefs.edit()
            .putBoolean(KEY_HTTP_ENABLED, httpEnabled)
            .putBoolean(KEY_SOCKS_ENABLED, socksEnabled)
            .putString(KEY_HTTP_PORT, httpPortText.ifBlank { "8080" })
            .putString(KEY_SOCKS_PORT, socksPortText.ifBlank { "1080" })
            .putBoolean(KEY_UPSTREAM_ENABLED, upstreamEnabled)
            .putString(KEY_UPSTREAM_PORT, upstreamPortText.ifBlank { "10810" })
            .putBoolean(KEY_UPSTREAM_TOUCHED, true)
            .apply()
    }

    fun scanUpstreamPorts(autoEnableIfUntouched: Boolean, showToast: Boolean) {
        if (scanningUpstream) return
        scanningUpstream = true
        coroutineScope.launch {
            val exclude = buildSet {
                parsePort(httpPortText, 8080)?.let { add(it) }
                parsePort(socksPortText, 1080)?.let { add(it) }
            }
            val detected = withContext(Dispatchers.IO) {
                UpstreamConnector.scanLocalVpnPorts(exclude)
            }
            scanningUpstream = false
            val first = detected.firstOrNull()
            if (first != null) {
                upstreamPortText = first.port.toString()
                upstreamHint = "پورت داخلی پیدا شد: ${first.port} (${first.label})"
                if (autoEnableIfUntouched && !prefs.getBoolean(KEY_UPSTREAM_TOUCHED, false)) {
                    upstreamEnabled = true
                }
                prefs.edit()
                    .putString(KEY_UPSTREAM_PORT, upstreamPortText)
                    .putBoolean(KEY_UPSTREAM_ENABLED, upstreamEnabled)
                    .apply()
                if (showToast) toast(context, "پورت ${first.port} (${first.label}) شناسایی شد")
            } else {
                upstreamHint = "پورت SOCKS5 داخلی فعالی روی 127.0.0.1 پیدا نشد."
                if (showToast) toast(context, "پورت داخلی فیلترشکن پیدا نشد")
            }
        }
    }

    LaunchedEffect(Unit) {
        if (!ProxyForegroundService.state.value.isRunning) {
            scanUpstreamPorts(autoEnableIfUntouched = true, showToast = false)
        }
    }

    fun refreshNetwork() {
        val list = NetworkUtils.getLocalIpCandidates()
        candidates = list
        val best = list.firstOrNull()
        if (best != null) {
            selectedIp = best.ip
            selectedLabel = "تشخیص داده‌شده: ${best.label}"
        } else {
            selectedIp = "192.168.43.1"
            selectedLabel = "هاتسپات فعال تشخیص داده نشد؛ مقدار پیش‌فرض نمایش داده شده است."
        }
        vpnActive = NetworkUtils.isVpnActive(context)
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                vpnActive = NetworkUtils.isVpnActive(context)
                if (!ProxyForegroundService.state.value.isRunning) {
                    refreshNetwork()
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val displayIp = if (serviceState.isRunning) serviceState.hostIp else selectedIp
    val previewHttpPort = if (serviceState.isRunning) {
        serviceState.httpPort
    } else {
        parsePort(httpPortText, 8080) ?: 8080
    }
    val pacUrl = "http://$displayIp:$previewHttpPort/proxy.pac"

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Header
        Column {
            Text(
                text = "ProxyBridge",
                color = PrimaryBlue,
                fontSize = 28.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "اشتراک‌گذاری فیلترشکن روی هاتسپات (بدون روت)",
                color = TextSecondary,
                fontSize = 13.sp
            )
        }

        // 1. Status & Control Card
        StatusControlCard(
            state = serviceState,
            vpnActive = vpnActive,
            displayIp = displayIp,
            ipLabel = selectedLabel,
            onToggle = {
                if (serviceState.isRunning) {
                    onStopService()
                } else {
                    val hp = parsePort(httpPortText, 8080)
                    val sp = parsePort(socksPortText, 1080)
                    val up = parsePort(upstreamPortText, 10810)
                    when {
                        httpEnabled && hp == null -> toast(context, "پورت HTTP نامعتبر است (۱ تا ۶۵۵۳۵)")
                        socksEnabled && sp == null -> toast(context, "پورت SOCKS5 نامعتبر است (۱ تا ۶۵۵۳۵)")
                        upstreamEnabled && up == null -> toast(context, "پورت داخلی فیلترشکن نامعتبر است")
                        !httpEnabled && !socksEnabled -> toast(context, "حداقل یکی از پروتکل‌ها را فعال کنید")
                        httpEnabled && socksEnabled && hp == sp -> toast(context, "پورت HTTP و SOCKS5 نباید یکسان باشند")
                        else -> {
                            savePrefs()
                            onStartService(
                                httpEnabled,
                                socksEnabled,
                                hp ?: 8080,
                                sp ?: 1080,
                                upstreamEnabled,
                                up ?: 10810,
                                selectedIp
                            )
                        }
                    }
                }
            },
            onSelectIp = {
                candidates = NetworkUtils.getLocalIpCandidates()
                if (candidates.isEmpty()) {
                    toast(context, "آی‌پی محلی دیگری پیدا نشد. ابتدا هاتسپات را روشن کنید.")
                } else {
                    showIpDialog = true
                }
            },
            onRefreshIp = {
                refreshNetwork()
                toast(context, "آدرس شبکه بروزرسانی شد")
            },
            onCopyIp = { copyToClipboard(context, "Hotspot IP", displayIp) }
        )

        // 2. Proxy Settings Card
        ProxyConfigCard(
            isRunning = serviceState.isRunning,
            httpEnabled = httpEnabled,
            socksEnabled = socksEnabled,
            httpPortText = httpPortText,
            socksPortText = socksPortText,
            upstreamEnabled = upstreamEnabled,
            upstreamPortText = upstreamPortText,
            upstreamHint = upstreamHint,
            scanningUpstream = scanningUpstream,
            pacUrl = pacUrl,
            onHttpEnabledChange = {
                httpEnabled = it
                savePrefs()
            },
            onSocksEnabledChange = {
                socksEnabled = it
                savePrefs()
            },
            onHttpPortChange = {
                httpPortText = it.filter { ch -> ch.isDigit() }.take(5)
                savePrefs()
            },
            onSocksPortChange = {
                socksPortText = it.filter { ch -> ch.isDigit() }.take(5)
                savePrefs()
            },
            onUpstreamEnabledChange = {
                upstreamEnabled = it
                savePrefs()
            },
            onUpstreamPortChange = {
                upstreamPortText = it.filter { ch -> ch.isDigit() }.take(5)
                savePrefs()
            },
            onScanUpstream = {
                scanUpstreamPorts(autoEnableIfUntouched = false, showToast = true)
            },
            onCopyPac = { copyToClipboard(context, "PAC URL", pacUrl) }
        )

        // 3. Live Stats Card
        LiveStatsCard(state = serviceState)

        // 4. iPhone Setup Card
        IphoneGuideCard()

        // 5. Huawei EMUI 10 Battery Card
        HuaweiBatteryCard(onOpenBatterySettings = onOpenBatterySettings)

        Spacer(modifier = Modifier.height(12.dp))
    }

    if (showIpDialog) {
        AlertDialog(
            onDismissRequest = { showIpDialog = false },
            containerColor = CardBg,
            title = {
                Text(
                    text = "انتخاب آی‌پی هاتسپات / شبکه",
                    color = TextPrimary,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    candidates.forEach { candidate ->
                        IpOptionRow(candidate = candidate) {
                            selectedIp = candidate.ip
                            selectedLabel = "انتخاب‌شده: ${candidate.label}"
                            showIpDialog = false
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showIpDialog = false }) {
                    Text("بستن", color = PrimaryBlue)
                }
            }
        )
    }
}

@Composable
private fun IpOptionRow(candidate: NetworkCandidate, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(InsetBg)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Text(
                text = candidate.ip,
                color = PrimaryBlue,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 15.sp
            )
        }
        Text(
            text = candidate.label,
            color = TextSecondary,
            fontSize = 12.sp
        )
    }
}

@Composable
private fun SectionCard(content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = CardBg),
        border = BorderStroke(1.dp, CardStroke),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
        ) {
            content()
        }
    }
}

@Composable
private fun StatusControlCard(
    state: ProxyState,
    vpnActive: Boolean,
    displayIp: String,
    ipLabel: String,
    onToggle: () -> Unit,
    onSelectIp: () -> Unit,
    onRefreshIp: () -> Unit,
    onCopyIp: () -> Unit
) {
    SectionCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = if (state.isRunning) "در حال اجرا" else "متوقف",
                color = if (state.isRunning) AccentGreen else TextPrimary,
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold
            )

            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(InsetBg)
                    .padding(horizontal = 10.dp, vertical = 5.dp)
            ) {
                Text(
                    text = if (vpnActive) "فیلترشکن فعال ✓" else "فیلترشکن غیرفعال!",
                    color = if (vpnActive) AccentGreen else AccentAmber,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        if (!state.errorMessage.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(10.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(AccentRedBg)
                    .padding(10.dp)
            ) {
                Text(
                    text = state.errorMessage,
                    color = Color(0xFFFCA5A5),
                    fontSize = 12.sp,
                    lineHeight = 18.sp
                )
            }
        }

        Spacer(modifier = Modifier.height(14.dp))

        Button(
            onClick = onToggle,
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp),
            shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (state.isRunning) AccentRed else PrimaryBlue,
                contentColor = if (state.isRunning) TextPrimary else OnPrimaryDark
            )
        ) {
            Text(
                text = if (state.isRunning) "توقف سرویس" else "شروع اشتراک‌گذاری",
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold
            )
        }

        Spacer(modifier = Modifier.height(14.dp))

        Text(
            text = "آی‌پی هاتسپات (Server در آیفون):",
            color = TextSecondary,
            fontSize = 12.sp
        )

        Spacer(modifier = Modifier.height(6.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(InsetBg)
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Text(
                    text = displayIp,
                    modifier = Modifier.weight(1f),
                    color = TextPrimary,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 16.sp,
                    textAlign = TextAlign.Start
                )
            }

            SmallActionTextButton("تغییر", PrimaryBlue, onSelectIp)
            SmallActionTextButton("بروزرسانی", AccentGreen, onRefreshIp)
            SmallActionTextButton("کپی", TextPrimary, onCopyIp)
        }

        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = ipLabel,
            color = TextSecondary,
            fontSize = 11.sp
        )
    }
}

@Composable
private fun SmallActionTextButton(label: String, color: Color, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
    ) {
        Text(
            text = label,
            color = color,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
private fun ProxyConfigCard(
    isRunning: Boolean,
    httpEnabled: Boolean,
    socksEnabled: Boolean,
    httpPortText: String,
    socksPortText: String,
    upstreamEnabled: Boolean,
    upstreamPortText: String,
    upstreamHint: String?,
    scanningUpstream: Boolean,
    pacUrl: String,
    onHttpEnabledChange: (Boolean) -> Unit,
    onSocksEnabledChange: (Boolean) -> Unit,
    onHttpPortChange: (String) -> Unit,
    onSocksPortChange: (String) -> Unit,
    onUpstreamEnabledChange: (Boolean) -> Unit,
    onUpstreamPortChange: (String) -> Unit,
    onScanUpstream: () -> Unit,
    onCopyPac: () -> Unit
) {
    SectionCard {
        Text(
            text = "تنظیمات پروتکل‌ها و پورت",
            color = TextPrimary,
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold
        )

        Spacer(modifier = Modifier.height(10.dp))

        ProtocolPortRow(
            title = "HTTP / HTTPS + PAC",
            checked = httpEnabled,
            portText = httpPortText,
            enabled = !isRunning,
            onCheckedChange = onHttpEnabledChange,
            onPortChange = onHttpPortChange
        )

        Spacer(modifier = Modifier.height(10.dp))

        ProtocolPortRow(
            title = "SOCKS5 (تمام اپ‌ها)",
            checked = socksEnabled,
            portText = socksPortText,
            enabled = !isRunning,
            onCheckedChange = onSocksEnabledChange,
            onPortChange = onSocksPortChange
        )

        Spacer(modifier = Modifier.height(12.dp))
        HorizontalDivider(color = CardStroke, thickness = 1.dp)
        Spacer(modifier = Modifier.height(12.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "حالت پل به پورت داخلی فیلترشکن (Upstream)",
                modifier = Modifier.weight(1f),
                color = PrimaryBlue,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold
            )
            SmallActionTextButton(
                label = if (scanningUpstream) "در حال اسکن..." else "اسکن خودکار",
                color = AccentGreen,
                onClick = { if (!isRunning && !scanningUpstream) onScanUpstream() }
            )
        }

        Spacer(modifier = Modifier.height(6.dp))

        ProtocolPortRow(
            title = "127.0.0.1 (پورت SOCKS5 فیلترشکن)",
            checked = upstreamEnabled,
            portText = upstreamPortText,
            enabled = !isRunning,
            onCheckedChange = onUpstreamEnabledChange,
            onPortChange = onUpstreamPortChange
        )

        if (!upstreamHint.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = upstreamHint,
                color = AccentGreen,
                fontSize = 11.sp
            )
        }

        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "نکته: وقتی این گزینه روشن است، در تنظیمات فیلترشکن (Split Tunneling / استثنا کردن برنامه‌ها) تیک ProxyBridge را بزنید تا آیفون بدون قطعی وصل شود.",
            color = TextSecondary,
            fontSize = 11.5.sp,
            lineHeight = 17.sp
        )

        Spacer(modifier = Modifier.height(14.dp))

        Text(
            text = "لینک تنظیم خودکار آیفون (PAC URL):",
            color = TextSecondary,
            fontSize = 12.sp
        )

        Spacer(modifier = Modifier.height(6.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(InsetBg)
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Text(
                    text = pacUrl,
                    modifier = Modifier.weight(1f),
                    color = PrimaryBlue,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    textAlign = TextAlign.Start
                )
            }
            Spacer(modifier = Modifier.width(6.dp))
            SmallActionTextButton("کپی", TextPrimary, onCopyPac)
        }
    }
}

@Composable
private fun ProtocolPortRow(
    title: String,
    checked: Boolean,
    portText: String,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    onPortChange: (String) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
            colors = SwitchDefaults.colors(
                checkedThumbColor = OnPrimaryDark,
                checkedTrackColor = PrimaryBlue
            )
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = title,
            modifier = Modifier.weight(1f),
            color = TextPrimary,
            fontSize = 13.5.sp
        )
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            OutlinedTextField(
                value = portText,
                onValueChange = onPortChange,
                enabled = enabled,
                singleLine = true,
                modifier = Modifier.width(88.dp),
                textStyle = MaterialTheme.typography.bodyMedium.copy(
                    fontFamily = FontFamily.Monospace,
                    textAlign = TextAlign.Center,
                    color = TextPrimary
                ),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                shape = RoundedCornerShape(10.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = InsetBg,
                    unfocusedContainerColor = InsetBg,
                    disabledContainerColor = InsetBg,
                    focusedBorderColor = PrimaryBlue,
                    unfocusedBorderColor = CardStroke,
                    disabledBorderColor = CardStroke
                )
            )
        }
    }
}

@Composable
private fun LiveStatsCard(state: ProxyState) {
    SectionCard {
        Text(
            text = "آمار زنده اتصال",
            color = TextPrimary,
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(modifier = Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            StatBox(
                modifier = Modifier.weight(1f),
                value = state.activeConnections.toString(),
                label = "اتصال فعال",
                valueColor = PrimaryBlue
            )
            StatBox(
                modifier = Modifier.weight(1f),
                value = ProxyStats.formatBytes(state.bytesSent),
                label = "ارسال ↑",
                valueColor = AccentGreen
            )
            StatBox(
                modifier = Modifier.weight(1f),
                value = ProxyStats.formatBytes(state.bytesReceived),
                label = "دریافت ↓",
                valueColor = AccentAmber
            )
        }
    }
}

@Composable
private fun StatBox(
    modifier: Modifier = Modifier,
    value: String,
    label: String,
    valueColor: Color
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(InsetBg)
            .padding(vertical = 10.dp, horizontal = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Text(
                text = value,
                color = valueColor,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp
            )
        }
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = label,
            color = TextSecondary,
            fontSize = 11.sp
        )
    }
}

@Composable
private fun IphoneGuideCard() {
    SectionCard {
        Text(
            text = "راهنمای اتصال آیفون",
            color = TextPrimary,
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "۱) اول در گوشی هواوی فیلترشکن و هاتسپات را روشن کنید.\n" +
                "۲) در آیفون به هاتسپات وصل شوید و روی علامت (i) کنار اسم وای‌فای بزنید.\n\n" +
                "روش A (خودکار با PAC - پیشنهادشده):\n" +
                "Configure Proxy ← Automatic و لینک PAC بالا را جای‌گذاری کنید.\n\n" +
                "روش B (دستی HTTP/HTTPS):\n" +
                "Configure Proxy ← Manual ← فیلد Server را آی‌پی بالا و Port را 8080 بزنید.\n\n" +
                "روش C (تمام اپ‌ها و بازی‌ها با SOCKS5):\n" +
                "در آیفون با اپ‌هایی مثل Shadowrocket یا Streisand یک کانفیگ SOCKS5 با آی‌پی بالا و پورت 1080 بسازید.",
            color = TextMuted,
            fontSize = 12.5.sp,
            lineHeight = 20.sp
        )
    }
}

@Composable
private fun HuaweiBatteryCard(onOpenBatterySettings: () -> Unit) {
    SectionCard {
        Text(
            text = "تنظیمات ضدهوشمند باتری هواوی (EMUI 10)",
            color = TextPrimary,
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "در گوشی هواوی نوا 7 آی برای اینکه با قفل شدن صفحه اینترنت آیفون قطع نشود:\n" +
                "• دکمه زیر را بزنید و ProxyBridge را از بهینه‌سازی باتری مستثنی کنید.\n" +
                "• سپس بروید به: تنظیمات ← باتری ← راه‌اندازی برنامه (App Launch) ← ProxyBridge را روی «مدیریت دستی» بگذارید و هر ۳ گزینه را روشن کنید.",
            color = TextMuted,
            fontSize = 12.5.sp,
            lineHeight = 20.sp
        )
        Spacer(modifier = Modifier.height(10.dp))
        OutlinedButton(
            onClick = onOpenBatterySettings,
            modifier = Modifier
                .fillMaxWidth()
                .height(46.dp),
            shape = RoundedCornerShape(10.dp),
            border = BorderStroke(1.dp, PrimaryBlue)
        ) {
            Text(
                text = "غیرفعال کردن محدودیت باتری",
                color = PrimaryBlue,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

private fun parsePort(raw: String, fallback: Int): Int? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return fallback
    val value = trimmed.toIntOrNull() ?: return null
    return if (value in 1..65535) value else null
}

private fun copyToClipboard(context: Context, label: String, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
    toast(context, "کپی شد: $text")
}

private fun toast(context: Context, message: String) {
    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
}

private const val PREFS_NAME = "proxybridge_prefs"
private const val KEY_HTTP_ENABLED = "http_enabled"
private const val KEY_SOCKS_ENABLED = "socks_enabled"
private const val KEY_HTTP_PORT = "http_port"
private const val KEY_SOCKS_PORT = "socks_port"
private const val KEY_UPSTREAM_ENABLED = "upstream_enabled"
private const val KEY_UPSTREAM_PORT = "upstream_port"
private const val KEY_UPSTREAM_TOUCHED = "upstream_touched"
