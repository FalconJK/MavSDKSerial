package com.falconjk.mavsdkserial

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.falconjk.mavsdkserial.ui.theme.MavSDKSerialTheme
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import io.mavsdk.MavsdkEventQueue
import io.mavsdk.System
import io.mavsdk.mavsdkserver.MavsdkServer
import io.reactivex.Completable
import io.reactivex.Single
import io.reactivex.android.schedulers.AndroidSchedulers
import io.reactivex.disposables.CompositeDisposable
import io.reactivex.schedulers.Schedulers
import java.io.IOException

enum class ConnectionMode { USB_SERIAL, UDP_IN }

data class SerialParameters(
    val baudRate: Int = 57600,
    val dataBits: Int = 8,
    val stopBits: Int = UsbSerialPort.STOPBITS_1,
    val parity: Int = UsbSerialPort.PARITY_NONE
)

data class UdpInParameters(val listenPort: Int = 14550)

data class UsbDeviceInfo(
    val device: UsbDevice?,
    val driver: UsbSerialDriver?,
    val name: String,
    val vid: String,
    val pid: String
)

class MainActivity : ComponentActivity() {

    private var usbSerialPort: UsbSerialPort? = null
    private lateinit var usbManager: UsbManager
    private var udpBridge: UsbSerialToUdpBridge? = null

    // ★ MavsdkServer 整個 App 只建一次，記錄目前跑的 port 和 address
    private var mavsdkServer: MavsdkServer? = null
    private var mavsdkServerGrpcPort: Int = -1
    private var mavsdkServerAddress: String = ""

    // drone 可以反覆 dispose / new
    private var drone: System? = null
    private val compositeDisposable = CompositeDisposable()

    // UI 狀態
    private var connectionMode by mutableStateOf(ConnectionMode.USB_SERIAL)
    private var connectionStatus by mutableStateOf("未連接")
    private var receivedData by mutableStateOf("")
    private var availableDevices by mutableStateOf<List<UsbDeviceInfo>>(emptyList())
    private var selectedDevice by mutableStateOf<UsbDeviceInfo?>(null)
    private var serialParams by mutableStateOf(SerialParameters())
    private var udpInParams by mutableStateOf(UdpInParameters())
    private var telemetryInfo by mutableStateOf("等待連接...")
    private var mavsdkStatus by mutableStateOf("MAVSDK 未啟動")

    companion object {
        private const val TAG = "MainActivity"
        private const val ACTION_USB_PERMISSION = "com.falconjk.mavsdkserial.USB_PERMISSION"
        private const val LOCAL_UDP_PORT = 14540
        private const val MAVSDK_SERVER_PORT = 14550
    }

    private val usbPermissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (ACTION_USB_PERMISSION == intent.action) {
                synchronized(this) {
                    val device: UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    }
                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                        device?.let {
                            selectedDevice?.let { deviceInfo ->
                                if (deviceInfo.device?.deviceName == device.deviceName) {
                                    connectToDevice(deviceInfo)
                                }
                            }
                        }
                    } else {
                        connectionStatus = "權限被拒絕"
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        usbManager = getSystemService(USB_SERVICE) as UsbManager

        val filter = IntentFilter(ACTION_USB_PERMISSION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbPermissionReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            registerReceiver(usbPermissionReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(usbPermissionReceiver, filter)
        }

        setContent {
            MavSDKSerialTheme {
                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    UsbSerialScreen(
                        modifier = Modifier.padding(innerPadding),
                        connectionMode = connectionMode,
                        connectionStatus = connectionStatus,
                        receivedData = receivedData,
                        availableDevices = availableDevices,
                        selectedDevice = selectedDevice,
                        serialParams = serialParams,
                        udpInParams = udpInParams,
                        telemetryInfo = telemetryInfo,
                        mavsdkStatus = mavsdkStatus,
                        onConnectionModeChange = { connectionMode = it },
                        onRefreshDevices = { refreshDeviceList() },
                        onSelectDevice = { selectedDevice = it },
                        onUpdateParams = { serialParams = it },
                        onUpdateUdpInParams = { udpInParams = it },
                        onConnect = { connectToSelectedDevice() },
                        onDisconnect = { disconnect() },
                        onSend = { message -> sendData(message) },
                        onClear = { receivedData = "" },
                        onArm = { armVehicle() },
                        onDisarm = { disarmVehicle() },
                        onTakeoff = { takeoff() },
                        onLand = { land() },
                        onClearTelemetry = { telemetryInfo = "等待連接..." }
                    )
                }
            }
        }

        refreshDeviceList()
        handleUsbIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleUsbIntent(intent)
    }

    private fun handleUsbIntent(intent: Intent) {
        if (UsbManager.ACTION_USB_DEVICE_ATTACHED == intent.action) refreshDeviceList()
    }

    private fun refreshDeviceList() {
        val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
        availableDevices = drivers.map { driver ->
            val device = driver.device
            UsbDeviceInfo(
                device = device, driver = driver,
                name = device.deviceName,
                vid = String.format("0x%04X", device.vendorId),
                pid = String.format("0x%04X", device.productId)
            )
        }
        connectionStatus = if (availableDevices.isEmpty()) "未找到 USB 設備"
        else "找到 ${availableDevices.size} 個設備"
    }

    private fun connectToSelectedDevice() {
        when (connectionMode) {
            ConnectionMode.USB_SERIAL -> connectViaUsbSerial()
            ConnectionMode.UDP_IN     -> connectViaUdpIn()
        }
    }

    // ========== USB Serial ==========

    private fun connectViaUsbSerial() {
        val deviceInfo = selectedDevice ?: run { connectionStatus = "請先選擇設備"; return }
        if (usbManager.hasPermission(deviceInfo.device)) {
            connectToDevice(deviceInfo)
        } else {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            usbManager.requestPermission(deviceInfo.device,
                PendingIntent.getBroadcast(this, 0, Intent(ACTION_USB_PERMISSION), flags))
            connectionStatus = "請求權限中..."
        }
    }

    private fun connectToDevice(deviceInfo: UsbDeviceInfo) {
        val connection = usbManager.openDevice(deviceInfo.device) ?: run {
            connectionStatus = "無法開啟設備連接"; return
        }
        try {
            usbSerialPort = deviceInfo.driver?.ports?.get(0)
            usbSerialPort?.open(connection)
            usbSerialPort?.setParameters(serialParams.baudRate, serialParams.dataBits,
                serialParams.stopBits, serialParams.parity)
            usbSerialPort?.let { port ->
                udpBridge = UsbSerialToUdpBridge(
                    usbSerialPort = port, localUdpPort = LOCAL_UDP_PORT,
                    remoteUdpPort = MAVSDK_SERVER_PORT, remoteHost = "127.0.0.1"
                )
                udpBridge?.start()
            }
            val parityStr = when (serialParams.parity) {
                UsbSerialPort.PARITY_NONE -> "N"; UsbSerialPort.PARITY_ODD -> "O"
                UsbSerialPort.PARITY_EVEN -> "E"; else -> "?"
            }
            connectionStatus = "已連接 (${serialParams.baudRate} ${serialParams.dataBits}${parityStr}1)"
            receivedData += "USB Serial 已連接\nUDP Bridge 已啟動 (Port: $LOCAL_UDP_PORT)\n"
            startMavsdkConnection("udp://:$MAVSDK_SERVER_PORT")
        } catch (e: IOException) {
            connectionStatus = "連接失敗: ${e.message}"; disconnect()
        }
    }

    // ========== UDP-in ==========

    private fun connectViaUdpIn() {
        val port = udpInParams.listenPort
        val systemAddress = "udpin://0.0.0.0:$port"
        connectionStatus = "UDP-in 監聽中 (Port: $port)"
        receivedData += "正在啟動 UDP-in 監聽...\n監聽地址: $systemAddress\n等待飛控主動連入...\n"
        startMavsdkConnection(systemAddress)
    }

    // ========== MAVSDK 核心邏輯 ==========

    /**
     * ★ 新策略：
     *   - 若 Server 從未啟動，或 address 改變 → 啟動新 Server（整個 App 只做一次）
     *   - 若 Server 已在跑且 address 相同 → 直接 new System() 重連，完全不動 Server
     *   - 每次都先 dispose 舊的 drone
     */
    private fun startMavsdkConnection(systemAddress: String) {
        mavsdkStatus = "連接中..."
        compositeDisposable.clear()

        // 先 dispose 舊 drone（不 stop Server）
        MavsdkEventQueue.executor().execute {
            try {
                drone?.dispose()
                drone = null
                Log.i(TAG, "Old drone disposed")
            } catch (e: Exception) {
                Log.e(TAG, "Error disposing drone", e)
            }
        }

        val serverAlreadyRunning = mavsdkServer != null
                && mavsdkServerGrpcPort > 0
                && mavsdkServerAddress == systemAddress

        if (serverAlreadyRunning) {
            // ★ Server 已在跑，直接重新建立 System 即可
            Log.i(TAG, "Server already running on port $mavsdkServerGrpcPort, reconnecting drone...")
            runOnUiThread {
                receivedData += "重用現有 Server (gRPC: $mavsdkServerGrpcPort)\n"
                mavsdkStatus = "重連中..."
            }
            // 稍等 drone dispose 完成再建新的
            Schedulers.io().scheduleDirect({
                createDroneAndSubscribe(mavsdkServerGrpcPort)
            }, 300, java.util.concurrent.TimeUnit.MILLISECONDS)
        } else {
            // ★ 需要啟動新 Server（address 不同，或第一次啟動）
            // 若有舊 Server 先 stop（address 改變的情況）
            if (mavsdkServer != null) {
                Log.i(TAG, "Address changed, stopping old server...")
                MavsdkEventQueue.executor().execute {
                    try { mavsdkServer?.stop() } catch (e: Exception) { Log.e(TAG, "stop error", e) }
                    mavsdkServer = null
                    mavsdkServerGrpcPort = -1
                    mavsdkServerAddress = ""
                }
                // 等舊 server 釋放
                Thread.sleep(2000)
            }
            launchNewMavsdkServer(systemAddress)
        }
    }

    private fun launchNewMavsdkServer(systemAddress: String) {
        receivedData += "正在啟動 MAVSDK Server...\n"
        Schedulers.io().scheduleDirect {
            MavsdkEventQueue.executor().execute {
                try {
                    val server = MavsdkServer()
                    Log.i(TAG, "Starting MavsdkServer: $systemAddress")
                    val grpcPort = server.run(systemAddress, 0)

                    if (grpcPort != null && grpcPort > 0) {
                        mavsdkServer = server
                        mavsdkServerGrpcPort = grpcPort
                        mavsdkServerAddress = systemAddress
                        Log.i(TAG, "MavsdkServer started, gRPC port: $grpcPort")
                        runOnUiThread {
                            mavsdkStatus = "Server 運行中 (gRPC: $grpcPort)"
                            receivedData += "MAVSDK Server 已啟動 (gRPC: $grpcPort)\n"
                        }
                        createDroneAndSubscribe(grpcPort)
                    } else {
                        Log.e(TAG, "Invalid gRPC port: $grpcPort")
                        runOnUiThread {
                            mavsdkStatus = "Server 啟動失敗"
                            receivedData += "❌ Server 返回無效端口\n"
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Server launch failed", e)
                    runOnUiThread {
                        mavsdkStatus = "❌ Server 錯誤: ${e.message}"
                        receivedData += "❌ Server 啟動失敗: ${e.message}\n"
                    }
                }
            }
        }
    }

    private fun createDroneAndSubscribe(grpcPort: Int) {
        val d = Single.fromCallable {
            Log.i(TAG, "Creating System on gRPC port $grpcPort")
            System("127.0.0.1", grpcPort)
        }
            .subscribeOn(Schedulers.io())
            .observeOn(AndroidSchedulers.mainThread())
            .subscribe({ system ->
                drone = system
                receivedData += "MAVSDK System 已建立\n"
                startTelemetrySubscriptions()
            }, { error ->
                Log.e(TAG, "System creation failed", error)
                mavsdkStatus = "❌ System 建立失敗: ${error.message}"
                receivedData += "❌ System 建立失敗: ${error.message}\n"
            })
        compositeDisposable.add(d)
    }

    private fun startTelemetrySubscriptions() {
        drone?.let { system ->
            compositeDisposable.add(
                system.core.connectionState
                    .subscribeOn(Schedulers.io()).observeOn(AndroidSchedulers.mainThread())
                    .subscribe({ state ->
                        mavsdkStatus = if (state.isConnected) "✅ 已連接到飛控" else "⏳ 等待飛控連接..."
                    }, { Log.e(TAG, "connectionState error", it) })
            )
            compositeDisposable.add(
                system.telemetry.position
                    .subscribeOn(Schedulers.io()).observeOn(AndroidSchedulers.mainThread())
                    .subscribe({ pos ->
                        telemetryInfo = "📍 位置\n緯度: ${"%.6f".format(pos.latitudeDeg)}°\n" +
                                "經度: ${"%.6f".format(pos.longitudeDeg)}°\n" +
                                "絕對高度: ${"%.1f".format(pos.absoluteAltitudeM)} m\n" +
                                "相對高度: ${"%.1f".format(pos.relativeAltitudeM)} m"
                    }, { Log.e(TAG, "position error", it) })
            )
            compositeDisposable.add(
                system.telemetry.battery
                    .subscribeOn(Schedulers.io()).observeOn(AndroidSchedulers.mainThread())
                    .subscribe({ bat ->
                        telemetryInfo += "\n\n🔋 電池: ${"%.0f".format(bat.remainingPercent * 100)}%  ${
                            "%.2f".format(bat.voltageV)} V"
                    }, { Log.e(TAG, "battery error", it) })
            )
            compositeDisposable.add(
                system.telemetry.flightMode
                    .subscribeOn(Schedulers.io()).observeOn(AndroidSchedulers.mainThread())
                    .subscribe({ mode -> telemetryInfo += "\n✈️ 飛行模式: $mode" },
                        { Log.e(TAG, "flightMode error", it) })
            )
            compositeDisposable.add(
                system.telemetry.armed
                    .subscribeOn(Schedulers.io()).observeOn(AndroidSchedulers.mainThread())
                    .subscribe({ armed -> telemetryInfo += "\n🔐 Armed: ${if (armed) "是" else "否"}" },
                        { Log.e(TAG, "armed error", it) })
            )
            compositeDisposable.add(
                system.telemetry.gpsInfo
                    .subscribeOn(Schedulers.io()).observeOn(AndroidSchedulers.mainThread())
                    .subscribe({ gps ->
                        telemetryInfo += "\n\n🛰️ GPS: ${gps.numSatellites} 顆  Fix: ${gps.fixType}"
                    }, { Log.e(TAG, "gpsInfo error", it) })
            )
            compositeDisposable.add(
                system.telemetry.attitudeEuler
                    .subscribeOn(Schedulers.io()).observeOn(AndroidSchedulers.mainThread())
                    .subscribe({ att ->
                        telemetryInfo += "\n\n🎯 Roll: ${"%.1f".format(att.rollDeg)}°  " +
                                "Pitch: ${"%.1f".format(att.pitchDeg)}°  Yaw: ${"%.1f".format(att.yawDeg)}°"
                    }, { Log.e(TAG, "attitude error", it) })
            )
            compositeDisposable.add(
                system.telemetry.velocityNed
                    .subscribeOn(Schedulers.io()).observeOn(AndroidSchedulers.mainThread())
                    .subscribe({ vel ->
                        val gs = kotlin.math.sqrt(vel.northMS * vel.northMS + vel.eastMS * vel.eastMS)
                        telemetryInfo += "\n🚀 地速: ${"%.1f".format(gs)} m/s  垂直: ${"%.1f".format(-vel.downMS)} m/s"
                    }, { Log.e(TAG, "velocity error", it) })
            )
        }
    }

    // ========== 斷開連接 ==========

    /**
     * ★ disconnect 只 dispose drone + 停 bridge/serial
     *   不 stop MavsdkServer，讓它繼續持有 UDP port
     */
    private fun disconnect() {
        Log.i(TAG, "Disconnecting (keeping Server alive)...")
        compositeDisposable.clear()

        MavsdkEventQueue.executor().execute {
            try { drone?.dispose(); drone = null; Log.i(TAG, "drone disposed") }
            catch (e: Exception) { Log.e(TAG, "dispose error", e) }
        }

        udpBridge?.stop(); udpBridge = null
        try { usbSerialPort?.close() } catch (ignored: IOException) {}
        usbSerialPort = null

        connectionStatus = "已斷開連接"
        mavsdkStatus = if (mavsdkServerGrpcPort > 0) "Server 待機中 (gRPC: $mavsdkServerGrpcPort)" else "MAVSDK 未啟動"
        telemetryInfo = "等待連接..."
        receivedData += "已斷開（Server 保持運行）\n"
    }

    // ========== 飛控命令 ==========

    private fun armVehicle() {
        drone?.action?.arm()?.subscribeOn(Schedulers.io())?.observeOn(AndroidSchedulers.mainThread())
            ?.subscribe({ receivedData += "✅ ARM\n" }, { receivedData += "❌ ARM: ${it.message}\n" })
            ?.let { compositeDisposable.add(it) }
    }

    private fun disarmVehicle() {
        drone?.action?.disarm()?.subscribeOn(Schedulers.io())?.observeOn(AndroidSchedulers.mainThread())
            ?.subscribe({ receivedData += "✅ DISARM\n" }, { receivedData += "❌ DISARM: ${it.message}\n" })
            ?.let { compositeDisposable.add(it) }
    }

    private fun takeoff() {
        drone?.action?.setTakeoffAltitude(2.5f)
            ?.andThen(drone?.action?.takeoff() ?: Completable.error(RuntimeException("no system")))
            ?.subscribeOn(Schedulers.io())?.observeOn(AndroidSchedulers.mainThread())
            ?.subscribe({ receivedData += "✅ TAKEOFF (2.5m)\n" }, { receivedData += "❌ TAKEOFF: ${it.message}\n" })
            ?.let { compositeDisposable.add(it) }
    }

    private fun land() {
        drone?.action?.land()?.subscribeOn(Schedulers.io())?.observeOn(AndroidSchedulers.mainThread())
            ?.subscribe({ receivedData += "✅ LAND\n" }, { receivedData += "❌ LAND: ${it.message}\n" })
            ?.let { compositeDisposable.add(it) }
    }

    private fun sendData(message: String) {
        if (connectionMode == ConnectionMode.UDP_IN) { receivedData += "⚠️ UDP-in 模式請透過 MAVSDK 發送\n"; return }
        if (usbSerialPort == null) { connectionStatus = "未連接設備"; return }
        compositeDisposable.add(
            Single.fromCallable { usbSerialPort?.write(message.toByteArray(), 2000); message }
                .subscribeOn(Schedulers.io()).observeOn(AndroidSchedulers.mainThread())
                .subscribe({ receivedData += "發送: $it\n" }, { connectionStatus = "發送失敗: ${it.message}" })
        )
    }

    override fun onDestroy() {
        super.onDestroy()
        compositeDisposable.dispose()
        // App 真正結束才 stop Server
        MavsdkEventQueue.executor().execute {
            try { drone?.dispose() } catch (e: Exception) {}
            try { mavsdkServer?.stop() } catch (e: Exception) {}
        }
        udpBridge?.stop()
        try { usbSerialPort?.close() } catch (ignored: IOException) {}
        try { unregisterReceiver(usbPermissionReceiver) } catch (e: IllegalArgumentException) {}
    }
}

// ========== UI ==========

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UsbSerialScreen(
    modifier: Modifier = Modifier,
    connectionMode: ConnectionMode,
    connectionStatus: String,
    receivedData: String,
    availableDevices: List<UsbDeviceInfo>,
    selectedDevice: UsbDeviceInfo?,
    serialParams: SerialParameters,
    udpInParams: UdpInParameters,
    telemetryInfo: String,
    mavsdkStatus: String,
    onConnectionModeChange: (ConnectionMode) -> Unit,
    onRefreshDevices: () -> Unit,
    onSelectDevice: (UsbDeviceInfo) -> Unit,
    onUpdateParams: (SerialParameters) -> Unit,
    onUpdateUdpInParams: (UdpInParameters) -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onSend: (String) -> Unit,
    onClear: () -> Unit,
    onArm: () -> Unit,
    onDisarm: () -> Unit,
    onTakeoff: () -> Unit,
    onLand: () -> Unit,
    onClearTelemetry: () -> Unit,
) {
    var messageText by remember { mutableStateOf("") }
    val scrollState = rememberScrollState()
    var baudRateExpanded by remember { mutableStateOf(false) }
    var dataBitsExpanded by remember { mutableStateOf(false) }
    var parityExpanded by remember { mutableStateOf(false) }
    var deviceExpanded by remember { mutableStateOf(false) }

    val baudRates = listOf(9600, 19200, 38400, 57600, 115200, 230400, 460800, 921600)
    val dataBitsList = listOf(5, 6, 7, 8)
    val parityList = mapOf("None" to UsbSerialPort.PARITY_NONE, "Odd" to UsbSerialPort.PARITY_ODD, "Even" to UsbSerialPort.PARITY_EVEN)

    Column(
        modifier = modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("MAVSDK Serial Bridge", style = MaterialTheme.typography.headlineMedium)

        // 連接模式
        Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("連接模式", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(12.dp))
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    SegmentedButton(selected = connectionMode == ConnectionMode.USB_SERIAL,
                        onClick = { onConnectionModeChange(ConnectionMode.USB_SERIAL) },
                        shape = SegmentedButtonDefaults.itemShape(0, 2)) { Text("🔌 USB Serial") }
                    SegmentedButton(selected = connectionMode == ConnectionMode.UDP_IN,
                        onClick = { onConnectionModeChange(ConnectionMode.UDP_IN) },
                        shape = SegmentedButtonDefaults.itemShape(1, 2)) { Text("📡 UDP-in") }
                }
            }
        }

        // USB 設定
        if (connectionMode == ConnectionMode.USB_SERIAL) {
            Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("USB 設備", style = MaterialTheme.typography.titleMedium)
                        IconButton(onClick = onRefreshDevices) { Text("🔄") }
                    }
                    Spacer(Modifier.height(8.dp))
                    ExposedDropdownMenuBox(expanded = deviceExpanded, onExpandedChange = { deviceExpanded = it }) {
                        OutlinedTextField(
                            value = selectedDevice?.let { "${it.name} (${it.vid}:${it.pid})" } ?: "選擇設備",
                            onValueChange = {}, readOnly = true,
                            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(deviceExpanded) },
                            modifier = Modifier.fillMaxWidth().menuAnchor(),
                            colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors()
                        )
                        ExposedDropdownMenu(expanded = deviceExpanded, onDismissRequest = { deviceExpanded = false }) {
                            if (availableDevices.isEmpty()) DropdownMenuItem(text = { Text("無可用設備") }, onClick = {})
                            else availableDevices.forEach { dev ->
                                DropdownMenuItem(text = { Column { Text(dev.name); Text("VID:${dev.vid} PID:${dev.pid}", style = MaterialTheme.typography.bodySmall) } },
                                    onClick = { onSelectDevice(dev); deviceExpanded = false })
                            }
                        }
                    }
                }
            }
            Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("串口參數", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(12.dp))
                    ExposedDropdownMenuBox(expanded = baudRateExpanded, onExpandedChange = { baudRateExpanded = it }) {
                        OutlinedTextField(value = "${serialParams.baudRate}", onValueChange = {}, readOnly = true,
                            label = { Text("波特率") }, trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(baudRateExpanded) },
                            modifier = Modifier.fillMaxWidth().menuAnchor(), colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors())
                        ExposedDropdownMenu(expanded = baudRateExpanded, onDismissRequest = { baudRateExpanded = false }) {
                            baudRates.forEach { rate -> DropdownMenuItem(text = { Text("$rate") }, onClick = { onUpdateParams(serialParams.copy(baudRate = rate)); baudRateExpanded = false }) }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ExposedDropdownMenuBox(expanded = dataBitsExpanded, onExpandedChange = { dataBitsExpanded = it }, modifier = Modifier.weight(1f)) {
                            OutlinedTextField(value = "${serialParams.dataBits}", onValueChange = {}, readOnly = true, label = { Text("資料位元") },
                                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(dataBitsExpanded) },
                                modifier = Modifier.fillMaxWidth().menuAnchor(), colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors())
                            ExposedDropdownMenu(expanded = dataBitsExpanded, onDismissRequest = { dataBitsExpanded = false }) {
                                dataBitsList.forEach { bits -> DropdownMenuItem(text = { Text("$bits") }, onClick = { onUpdateParams(serialParams.copy(dataBits = bits)); dataBitsExpanded = false }) }
                            }
                        }
                        ExposedDropdownMenuBox(expanded = parityExpanded, onExpandedChange = { parityExpanded = it }, modifier = Modifier.weight(1f)) {
                            OutlinedTextField(value = parityList.entries.find { it.value == serialParams.parity }?.key ?: "None",
                                onValueChange = {}, readOnly = true, label = { Text("校驗位") },
                                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(parityExpanded) },
                                modifier = Modifier.fillMaxWidth().menuAnchor(), colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors())
                            ExposedDropdownMenu(expanded = parityExpanded, onDismissRequest = { parityExpanded = false }) {
                                parityList.forEach { (name, value) -> DropdownMenuItem(text = { Text(name) }, onClick = { onUpdateParams(serialParams.copy(parity = value)); parityExpanded = false }) }
                            }
                        }
                    }
                }
            }
        }

        // UDP-in 設定
        if (connectionMode == ConnectionMode.UDP_IN) {
            Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("UDP-in 設定", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(value = udpInParams.listenPort.toString(),
                        onValueChange = { onUpdateUdpInParams(udpInParams.copy(listenPort = it.toIntOrNull() ?: udpInParams.listenPort)) },
                        label = { Text("本地監聽 Port") }, placeholder = { Text("預設: 14550") },
                        singleLine = true, modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(8.dp))
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text("ℹ️ UDP-in 模式說明", style = MaterialTheme.typography.labelLarge)
                            Spacer(Modifier.height(4.dp))
                            Text("• 監聽: udpin://0.0.0.0:${udpInParams.listenPort}", style = MaterialTheme.typography.bodySmall)
                            Text("• 飛控需主動連入此 Port", style = MaterialTheme.typography.bodySmall)
                            Text("• 斷開後 Server 保持運行，重連無需重啟", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }

        // 狀態卡
        Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = when {
            connectionStatus.contains("已連接") && mavsdkStatus.contains("已連接") -> MaterialTheme.colorScheme.primaryContainer
            connectionStatus.contains("已連接") || connectionStatus.contains("監聽中") -> MaterialTheme.colorScheme.tertiaryContainer
            else -> MaterialTheme.colorScheme.errorContainer
        })) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("🔌 USB: $connectionStatus", style = MaterialTheme.typography.bodyLarge)
                Spacer(Modifier.height(4.dp))
                Text("📡 MAVSDK: $mavsdkStatus", style = MaterialTheme.typography.bodyMedium)
            }
        }

        // 連接/斷開
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onConnect, modifier = Modifier.weight(1f)) {
                Text(if (connectionMode == ConnectionMode.UDP_IN) "開始監聽" else "連接設備")
            }
            Button(onClick = onDisconnect, modifier = Modifier.weight(1f),
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)) { Text("斷開連接") }
        }

        // 遙測
        Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("📊 MAVLink 遙測", style = MaterialTheme.typography.titleMedium)
                    TextButton(onClick = onClearTelemetry) { Text("清除") }
                }
                Spacer(Modifier.height(8.dp))
                Card(modifier = Modifier.fillMaxWidth().height(200.dp)) {
                    Text(telemetryInfo, modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp), style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        // 飛控
        Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("🎮 飛控控制", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(12.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onArm, modifier = Modifier.weight(1f), colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary)) { Text("🔓 ARM") }
                    Button(onClick = onDisarm, modifier = Modifier.weight(1f), colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.secondary)) { Text("🔒 DISARM") }
                }
                Spacer(Modifier.height(8.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onTakeoff, modifier = Modifier.weight(1f), colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.tertiary)) { Text("🛫 起飛") }
                    Button(onClick = onLand, modifier = Modifier.weight(1f), colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)) { Text("🛬 降落") }
                }
            }
        }

        if (connectionMode == ConnectionMode.USB_SERIAL) {
            OutlinedTextField(value = messageText, onValueChange = { messageText = it },
                label = { Text("輸入訊息 (Raw Data)") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
            Button(onClick = { if (messageText.isNotEmpty()) { onSend(messageText); messageText = "" } }, modifier = Modifier.fillMaxWidth()) { Text("發送") }
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("📋 日誌", style = MaterialTheme.typography.titleMedium)
            TextButton(onClick = onClear) { Text("清除") }
        }
        Card(modifier = Modifier.fillMaxWidth().height(150.dp)) {
            Text(receivedData.ifEmpty { "等待資料..." }, modifier = Modifier.fillMaxSize().verticalScroll(scrollState).padding(16.dp), style = MaterialTheme.typography.bodySmall)
        }
    }
}