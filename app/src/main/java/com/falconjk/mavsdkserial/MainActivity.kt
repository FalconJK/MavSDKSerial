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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.tooling.preview.Preview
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

// ========== 連接模式 ==========

enum class ConnectionMode {
    USB_SERIAL,
    UDP_DIRECT
}

data class SerialParameters(
    val baudRate: Int = 57600,
    val dataBits: Int = 8,
    val stopBits: Int = UsbSerialPort.STOPBITS_1,
    val parity: Int = UsbSerialPort.PARITY_NONE
)

data class UdpParameters(
    val remoteHost: String = "192.168.1.1",
    val remotePort: Int = 14550
)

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

    // UDP Bridge
    private var udpBridge: UsbSerialToUdpBridge? = null

    // MAVSDK
    private var mavsdkServer: MavsdkServer? = null
    private var drone: System? = null
    private val compositeDisposable = CompositeDisposable()

    // UI 狀態
    private var connectionMode by mutableStateOf(ConnectionMode.USB_SERIAL)
    private var connectionStatus by mutableStateOf("未連接")
    private var receivedData by mutableStateOf("")
    private var availableDevices by mutableStateOf<List<UsbDeviceInfo>>(emptyList())
    private var selectedDevice by mutableStateOf<UsbDeviceInfo?>(null)
    private var serialParams by mutableStateOf(SerialParameters())
    private var udpParams by mutableStateOf(UdpParameters())
    private var telemetryInfo by mutableStateOf("等待連接...")
    private var mavsdkStatus by mutableStateOf("MAVSDK 未啟動")

    companion object {
        private const val TAG = "MainActivity"
        private const val ACTION_USB_PERMISSION = "com.falconjk.mavsdkserial.USB_PERMISSION"

        // UDP 端口配置
        private const val LOCAL_UDP_PORT = 14540      // Bridge 監聽端口
        private const val MAVSDK_SERVER_PORT = 14550  // MAVSDK Server 端口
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

        // 註冊 USB 權限廣播接收器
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
                        udpParams = udpParams,
                        telemetryInfo = telemetryInfo,
                        mavsdkStatus = mavsdkStatus,
                        onConnectionModeChange = { connectionMode = it },
                        onRefreshDevices = { refreshDeviceList() },
                        onSelectDevice = { selectedDevice = it },
                        onUpdateParams = { serialParams = it },
                        onUpdateUdpParams = { udpParams = it },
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

        // 初始掃描設備
        refreshDeviceList()

        // 處理 USB 設備插入
        handleUsbIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleUsbIntent(intent)
    }

    private fun handleUsbIntent(intent: Intent) {
        if (UsbManager.ACTION_USB_DEVICE_ATTACHED == intent.action) {
            refreshDeviceList()
        }
    }

    private fun refreshDeviceList() {
        val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)

        availableDevices = drivers.map { driver ->
            val device = driver.device
            UsbDeviceInfo(
                device = device,
                driver = driver,
                name = device.deviceName,
                vid = String.format("0x%04X", device.vendorId),
                pid = String.format("0x%04X", device.productId)
            )
        }

        connectionStatus = if (availableDevices.isEmpty()) {
            "未找到 USB 設備"
        } else {
            "找到 ${availableDevices.size} 個設備"
        }
    }

    private fun connectToSelectedDevice() {
        when (connectionMode) {
            ConnectionMode.USB_SERIAL -> connectViaUsbSerial()
            ConnectionMode.UDP_DIRECT -> connectViaUdpDirect()
        }
    }

    // ========== USB Serial 連接 ==========

    private fun connectViaUsbSerial() {
        val deviceInfo = selectedDevice
        if (deviceInfo == null) {
            connectionStatus = "請先選擇設備"
            return
        }

        if (usbManager.hasPermission(deviceInfo.device)) {
            connectToDevice(deviceInfo)
        } else {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE
            } else {
                0
            }
            val permissionIntent = PendingIntent.getBroadcast(
                this,
                0,
                Intent(ACTION_USB_PERMISSION),
                flags
            )
            usbManager.requestPermission(deviceInfo.device, permissionIntent)
            connectionStatus = "請求權限中..."
        }
    }

    private fun connectToDevice(deviceInfo: UsbDeviceInfo) {
        val connection = usbManager.openDevice(deviceInfo.device)
        if (connection == null) {
            connectionStatus = "無法開啟設備連接"
            return
        }

        try {
            usbSerialPort = deviceInfo.driver?.ports?.get(0)
            usbSerialPort?.open(connection)
            usbSerialPort?.setParameters(
                serialParams.baudRate,
                serialParams.dataBits,
                serialParams.stopBits,
                serialParams.parity
            )

            // 啟動 UDP Bridge
            usbSerialPort?.let { port ->
                udpBridge = UsbSerialToUdpBridge(
                    usbSerialPort = port,
                    localUdpPort = LOCAL_UDP_PORT,
                    remoteUdpPort = MAVSDK_SERVER_PORT,
                    remoteHost = "127.0.0.1"
                )
                udpBridge?.start()
            }

            val parityStr = when (serialParams.parity) {
                UsbSerialPort.PARITY_NONE -> "N"
                UsbSerialPort.PARITY_ODD -> "O"
                UsbSerialPort.PARITY_EVEN -> "E"
                else -> "?"
            }
            connectionStatus = "已連接 (${serialParams.baudRate} ${serialParams.dataBits}${parityStr}1)"
            receivedData += "USB Serial 已連接\n"
            receivedData += "UDP Bridge 已啟動 (Port: $LOCAL_UDP_PORT)\n"

            // 啟動 MAVSDK (監聽本地 Bridge 轉發的 UDP)
            initMavsdk("udp://:$MAVSDK_SERVER_PORT")

        } catch (e: IOException) {
            connectionStatus = "連接失敗: ${e.message}"
            disconnect()
        }
    }

    // ========== UDP Direct 連接 ==========

    private fun connectViaUdpDirect() {
        val host = udpParams.remoteHost.trim()
        val port = udpParams.remotePort

        if (host.isEmpty()) {
            connectionStatus = "請輸入遠端 IP 地址"
            return
        }

        connectionStatus = "UDP 連接中..."
        receivedData += "正在建立 UDP 直連...\n"
        receivedData += "目標: udp://$host:$port\n"

        // UDP 直連模式：MAVSDK Server 直接連接遠端地址
        val systemAddress = "udp://$host:$port"
        initMavsdk(systemAddress)
    }

    // ========== MAVSDK 初始化 ==========

    /**
     * 使用 MavsdkEventQueue 初始化 MAVSDK (官方推薦方式)
     * @param systemAddress MAVLink 系統地址，例如 "udp://:14550" 或 "udp://192.168.1.1:14550"
     */
    private fun initMavsdk(systemAddress: String) {
        mavsdkStatus = "MAVSDK 啟動中..."
        receivedData += "正在啟動 MAVSDK Server...\n"

        mavsdkServer = MavsdkServer()

        MavsdkEventQueue.executor().execute {
            try {
                Log.i(TAG, "Creating MavsdkServer...")
                Log.i(TAG, "Starting MavsdkServer with address: $systemAddress")

                val serverPort = mavsdkServer?.run(systemAddress, 50051)

                if (serverPort != null && serverPort > 0) {
                    Log.i(TAG, "MavsdkServer started on gRPC port: $serverPort")

                    runOnUiThread {
                        mavsdkStatus = "MAVSDK Server 運行中 (gRPC: $serverPort)"
                        receivedData += "MAVSDK Server 已啟動 (gRPC Port: $serverPort)\n"
                        receivedData += "監聽 MAVLink: $systemAddress\n"
                    }

                    createMavsdkSystemAndSubscribe(serverPort)
                } else {
                    Log.e(TAG, "MavsdkServer returned invalid port: $serverPort")
                    runOnUiThread {
                        mavsdkStatus = "MAVSDK Server 啟動失敗"
                        receivedData += "❌ MAVSDK Server 返回無效端口\n"
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "MAVSDK init failed", e)
                runOnUiThread {
                    mavsdkStatus = "MAVSDK 錯誤: ${e.message}"
                    receivedData += "❌ MAVSDK 啟動失敗: ${e.message}\n"
                }
            }
        }
    }

    /**
     * 創建 MAVSDK System 並開始訂閱遙測數據
     */
    private fun createMavsdkSystemAndSubscribe(serverPort: Int) {
        val systemDisposable = Single.fromCallable {
            Log.i(TAG, "Creating MAVSDK System...")
            System("127.0.0.1", serverPort)
        }
            .subscribeOn(Schedulers.io())
            .observeOn(AndroidSchedulers.mainThread())
            .subscribe({ system ->
                drone = system
                receivedData += "MAVSDK System 已創建\n"
                Log.i(TAG, "MAVSDK System created successfully")
                startTelemetrySubscriptions()
            }, { error ->
                Log.e(TAG, "Failed to create MAVSDK System", error)
                mavsdkStatus = "System 創建失敗: ${error.message}"
                receivedData += "❌ System 創建失敗: ${error.message}\n"
            })

        compositeDisposable.add(systemDisposable)
    }

    /**
     * 訂閱所有遙測數據流
     */
    private fun startTelemetrySubscriptions() {
        drone?.let { system ->
            Log.i(TAG, "Starting telemetry subscriptions...")

            val connectionStateDisposable = system.core.connectionState
                .subscribeOn(Schedulers.io())
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe({ state ->
                    mavsdkStatus = if (state.isConnected) {
                        Log.i(TAG, "Connected to flight controller")
                        "✅ 已連接到飛控"
                    } else {
                        Log.i(TAG, "Waiting for flight controller connection...")
                        "⏳ 等待飛控連接..."
                    }
                }, { error ->
                    Log.e(TAG, "Connection state error", error)
                })
            compositeDisposable.add(connectionStateDisposable)

            val positionDisposable = system.telemetry.position
                .subscribeOn(Schedulers.io())
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe({ position ->
                    telemetryInfo = """
                        📍 位置資訊
                        緯度: ${"%.6f".format(position.latitudeDeg)}°
                        經度: ${"%.6f".format(position.longitudeDeg)}°
                        絕對高度: ${"%.1f".format(position.absoluteAltitudeM)} m
                        相對高度: ${"%.1f".format(position.relativeAltitudeM)} m
                    """.trimIndent()
                }, { error ->
                    Log.e(TAG, "Position error", error)
                })
            compositeDisposable.add(positionDisposable)

            val batteryDisposable = system.telemetry.battery
                .subscribeOn(Schedulers.io())
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe({ battery ->
                    telemetryInfo += "\n\n🔋 電池: ${"%.0f".format(battery.remainingPercent * 100)}%"
                    telemetryInfo += "\n電壓: ${"%.2f".format(battery.voltageV)} V"
                }, { error ->
                    Log.e(TAG, "Battery error", error)
                })
            compositeDisposable.add(batteryDisposable)

            val flightModeDisposable = system.telemetry.flightMode
                .subscribeOn(Schedulers.io())
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe({ flightMode ->
                    telemetryInfo += "\n\n✈️ 飛行模式: $flightMode"
                }, { error ->
                    Log.e(TAG, "Flight mode error", error)
                })
            compositeDisposable.add(flightModeDisposable)

            val armedDisposable = system.telemetry.armed
                .subscribeOn(Schedulers.io())
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe({ armed ->
                    telemetryInfo += "\n🔐 Armed: ${if (armed) "是" else "否"}"
                }, { error ->
                    Log.e(TAG, "Armed error", error)
                })
            compositeDisposable.add(armedDisposable)

            val gpsInfoDisposable = system.telemetry.gpsInfo
                .subscribeOn(Schedulers.io())
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe({ gpsInfo ->
                    telemetryInfo += "\n\n🛰️ GPS: ${gpsInfo.numSatellites} 顆衛星"
                    telemetryInfo += "\nFix: ${gpsInfo.fixType}"
                }, { error ->
                    Log.e(TAG, "GPS info error", error)
                })
            compositeDisposable.add(gpsInfoDisposable)

            val attitudeDisposable = system.telemetry.attitudeEuler
                .subscribeOn(Schedulers.io())
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe({ attitude ->
                    telemetryInfo += "\n\n🎯 姿態"
                    telemetryInfo += "\nRoll: ${"%.1f".format(attitude.rollDeg)}°"
                    telemetryInfo += "\nPitch: ${"%.1f".format(attitude.pitchDeg)}°"
                    telemetryInfo += "\nYaw: ${"%.1f".format(attitude.yawDeg)}°"
                }, { error ->
                    Log.e(TAG, "Attitude error", error)
                })
            compositeDisposable.add(attitudeDisposable)

            val velocityDisposable = system.telemetry.velocityNed
                .subscribeOn(Schedulers.io())
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe({ velocity ->
                    val groundSpeed = kotlin.math.sqrt(
                        velocity.northMS * velocity.northMS +
                                velocity.eastMS * velocity.eastMS
                    )
                    telemetryInfo += "\n\n🚀 速度"
                    telemetryInfo += "\n地速: ${"%.1f".format(groundSpeed)} m/s"
                    telemetryInfo += "\n垂直: ${"%.1f".format(-velocity.downMS)} m/s"
                }, { error ->
                    Log.e(TAG, "Velocity error", error)
                })
            compositeDisposable.add(velocityDisposable)
        }
    }

    // ========== 飛控控制命令 ==========

    private fun armVehicle() {
        drone?.action?.arm()
            ?.subscribeOn(Schedulers.io())
            ?.observeOn(AndroidSchedulers.mainThread())
            ?.subscribe({
                receivedData += "✅ ARM 命令已發送\n"
                Log.i(TAG, "ARM command sent")
            }, { error ->
                receivedData += "❌ ARM 失敗: ${error.message}\n"
                Log.e(TAG, "ARM failed", error)
            })?.let { compositeDisposable.add(it) }
    }

    private fun disarmVehicle() {
        drone?.action?.disarm()
            ?.subscribeOn(Schedulers.io())
            ?.observeOn(AndroidSchedulers.mainThread())
            ?.subscribe({
                receivedData += "✅ DISARM 命令已發送\n"
                Log.i(TAG, "DISARM command sent")
            }, { error ->
                receivedData += "❌ DISARM 失敗: ${error.message}\n"
                Log.e(TAG, "DISARM failed", error)
            })?.let { compositeDisposable.add(it) }
    }

    private fun takeoff() {
        drone?.action?.setTakeoffAltitude(2.5f)
            ?.andThen(drone?.action?.takeoff() ?: Completable.error(RuntimeException("System not available")))
            ?.subscribeOn(Schedulers.io())
            ?.observeOn(AndroidSchedulers.mainThread())
            ?.subscribe({
                receivedData += "✅ TAKEOFF 命令已發送 (高度: 2.5m)\n"
                Log.i(TAG, "TAKEOFF command sent")
            }, { error ->
                receivedData += "❌ TAKEOFF 失敗: ${error.message}\n"
                Log.e(TAG, "TAKEOFF failed", error)
            })?.let { compositeDisposable.add(it) }
    }

    private fun land() {
        drone?.action?.land()
            ?.subscribeOn(Schedulers.io())
            ?.observeOn(AndroidSchedulers.mainThread())
            ?.subscribe({
                receivedData += "✅ LAND 命令已發送\n"
                Log.i(TAG, "LAND command sent")
            }, { error ->
                receivedData += "❌ LAND 失敗: ${error.message}\n"
                Log.e(TAG, "LAND failed", error)
            })?.let { compositeDisposable.add(it) }
    }

    private fun sendData(message: String) {
        if (connectionMode == ConnectionMode.UDP_DIRECT) {
            receivedData += "⚠️ UDP 直連模式下請透過 MAVSDK 發送指令\n"
            return
        }

        if (usbSerialPort == null) {
            connectionStatus = "未連接設備"
            return
        }

        val sendDisposable = Single.fromCallable {
            val data = message.toByteArray()
            usbSerialPort?.write(data, 2000)
            message
        }
            .subscribeOn(Schedulers.io())
            .observeOn(AndroidSchedulers.mainThread())
            .subscribe({ msg ->
                receivedData += "發送: $msg\n"
            }, { error ->
                connectionStatus = "發送失敗: ${error.message}"
            })

        compositeDisposable.add(sendDisposable)
    }

    private fun disconnect() {
        Log.i(TAG, "Disconnecting...")

        compositeDisposable.clear()

        MavsdkEventQueue.executor().execute {
            try {
                drone?.dispose()
                drone = null

                mavsdkServer?.stop()
                mavsdkServer = null

                Log.i(TAG, "MAVSDK stopped")
            } catch (e: Exception) {
                Log.e(TAG, "Error stopping MAVSDK", e)
            }
        }

        udpBridge?.stop()
        udpBridge = null

        try {
            usbSerialPort?.close()
        } catch (ignored: IOException) {
        }
        usbSerialPort = null

        connectionStatus = "已斷開連接"
        mavsdkStatus = "MAVSDK 未啟動"
        telemetryInfo = "等待連接..."
        receivedData += "已斷開所有連接\n"
    }

    override fun onDestroy() {
        super.onDestroy()

        Log.i(TAG, "Activity destroying...")

        compositeDisposable.dispose()

        MavsdkEventQueue.executor().execute {
            drone?.dispose()
            mavsdkServer?.stop()
        }

        udpBridge?.stop()

        try {
            usbSerialPort?.close()
        } catch (ignored: IOException) {
        }

        try {
            unregisterReceiver(usbPermissionReceiver)
        } catch (e: IllegalArgumentException) {
            // Receiver already unregistered
        }
    }
}

// ========== UI Composable ==========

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
    udpParams: UdpParameters,
    telemetryInfo: String,
    mavsdkStatus: String,
    onConnectionModeChange: (ConnectionMode) -> Unit,
    onRefreshDevices: () -> Unit,
    onSelectDevice: (UsbDeviceInfo) -> Unit,
    onUpdateParams: (SerialParameters) -> Unit,
    onUpdateUdpParams: (UdpParameters) -> Unit,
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
    val parityList = mapOf(
        "None" to UsbSerialPort.PARITY_NONE,
        "Odd" to UsbSerialPort.PARITY_ODD,
        "Even" to UsbSerialPort.PARITY_EVEN
    )

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 標題
        Text(
            text = "MAVSDK Serial Bridge",
            style = MaterialTheme.typography.headlineMedium
        )

        // ===== 連接模式選擇 =====
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer
            )
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "連接模式",
                    style = MaterialTheme.typography.titleMedium
                )
                Spacer(modifier = Modifier.height(12.dp))

                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    SegmentedButton(
                        selected = connectionMode == ConnectionMode.USB_SERIAL,
                        onClick = { onConnectionModeChange(ConnectionMode.USB_SERIAL) },
                        shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2)
                    ) {
                        Text("🔌 USB Serial")
                    }
                    SegmentedButton(
                        selected = connectionMode == ConnectionMode.UDP_DIRECT,
                        onClick = { onConnectionModeChange(ConnectionMode.UDP_DIRECT) },
                        shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2)
                    ) {
                        Text("📡 UDP 直連")
                    }
                }
            }
        }

        // ===== USB Serial 設定區塊 =====
        if (connectionMode == ConnectionMode.USB_SERIAL) {

            // 設備選擇
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer
                )
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "USB 設備",
                            style = MaterialTheme.typography.titleMedium
                        )
                        IconButton(onClick = onRefreshDevices) {
                            Text("🔄")
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    ExposedDropdownMenuBox(
                        expanded = deviceExpanded,
                        onExpandedChange = { deviceExpanded = it }
                    ) {
                        OutlinedTextField(
                            value = selectedDevice?.let { "${it.name} (${it.vid}:${it.pid})" } ?: "選擇設備",
                            onValueChange = {},
                            readOnly = true,
                            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = deviceExpanded) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .menuAnchor(),
                            colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors()
                        )

                        ExposedDropdownMenu(
                            expanded = deviceExpanded,
                            onDismissRequest = { deviceExpanded = false }
                        ) {
                            if (availableDevices.isEmpty()) {
                                DropdownMenuItem(
                                    text = { Text("無可用設備") },
                                    onClick = { }
                                )
                            } else {
                                availableDevices.forEach { device ->
                                    DropdownMenuItem(
                                        text = {
                                            Column {
                                                Text(device.name)
                                                Text(
                                                    "VID: ${device.vid} PID: ${device.pid}",
                                                    style = MaterialTheme.typography.bodySmall
                                                )
                                            }
                                        },
                                        onClick = {
                                            onSelectDevice(device)
                                            deviceExpanded = false
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 串口參數設定
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.tertiaryContainer
                )
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "串口參數",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Spacer(modifier = Modifier.height(12.dp))

                    ExposedDropdownMenuBox(
                        expanded = baudRateExpanded,
                        onExpandedChange = { baudRateExpanded = it }
                    ) {
                        OutlinedTextField(
                            value = "${serialParams.baudRate}",
                            onValueChange = {},
                            readOnly = true,
                            label = { Text("波特率 (Baud Rate)") },
                            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = baudRateExpanded) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .menuAnchor(),
                            colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors()
                        )

                        ExposedDropdownMenu(
                            expanded = baudRateExpanded,
                            onDismissRequest = { baudRateExpanded = false }
                        ) {
                            baudRates.forEach { rate ->
                                DropdownMenuItem(
                                    text = { Text("$rate") },
                                    onClick = {
                                        onUpdateParams(serialParams.copy(baudRate = rate))
                                        baudRateExpanded = false
                                    }
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        ExposedDropdownMenuBox(
                            expanded = dataBitsExpanded,
                            onExpandedChange = { dataBitsExpanded = it },
                            modifier = Modifier.weight(1f)
                        ) {
                            OutlinedTextField(
                                value = "${serialParams.dataBits}",
                                onValueChange = {},
                                readOnly = true,
                                label = { Text("資料位元") },
                                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = dataBitsExpanded) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .menuAnchor(),
                                colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors()
                            )

                            ExposedDropdownMenu(
                                expanded = dataBitsExpanded,
                                onDismissRequest = { dataBitsExpanded = false }
                            ) {
                                dataBitsList.forEach { bits ->
                                    DropdownMenuItem(
                                        text = { Text("$bits") },
                                        onClick = {
                                            onUpdateParams(serialParams.copy(dataBits = bits))
                                            dataBitsExpanded = false
                                        }
                                    )
                                }
                            }
                        }

                        ExposedDropdownMenuBox(
                            expanded = parityExpanded,
                            onExpandedChange = { parityExpanded = it },
                            modifier = Modifier.weight(1f)
                        ) {
                            OutlinedTextField(
                                value = parityList.entries.find { it.value == serialParams.parity }?.key ?: "None",
                                onValueChange = {},
                                readOnly = true,
                                label = { Text("校驗位") },
                                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = parityExpanded) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .menuAnchor(),
                                colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors()
                            )

                            ExposedDropdownMenu(
                                expanded = parityExpanded,
                                onDismissRequest = { parityExpanded = false }
                            ) {
                                parityList.forEach { (name, value) ->
                                    DropdownMenuItem(
                                        text = { Text(name) },
                                        onClick = {
                                            onUpdateParams(serialParams.copy(parity = value))
                                            parityExpanded = false
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // ===== UDP 直連設定區塊 =====
        if (connectionMode == ConnectionMode.UDP_DIRECT) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.tertiaryContainer
                )
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "UDP 連接設定",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Spacer(modifier = Modifier.height(12.dp))

                    // 遠端 IP 輸入
                    OutlinedTextField(
                        value = udpParams.remoteHost,
                        onValueChange = { onUpdateUdpParams(udpParams.copy(remoteHost = it)) },
                        label = { Text("遠端 IP 地址") },
                        placeholder = { Text("例如: 192.168.1.1") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        modifier = Modifier.fillMaxWidth()
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    // 遠端 Port 輸入
                    OutlinedTextField(
                        value = udpParams.remotePort.toString(),
                        onValueChange = { value ->
                            val port = value.toIntOrNull() ?: udpParams.remotePort
                            onUpdateUdpParams(udpParams.copy(remotePort = port))
                        },
                        label = { Text("遠端 Port") },
                        placeholder = { Text("例如: 14550") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth()
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    // 顯示組合後的地址
                    Text(
                        text = "MAVLink 地址: udp://${udpParams.remoteHost}:${udpParams.remotePort}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.7f)
                    )
                }
            }
        }

        // 連接狀態
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = when {
                    connectionStatus.contains("已連接") && mavsdkStatus.contains("已連接") ->
                        MaterialTheme.colorScheme.primaryContainer
                    connectionStatus.contains("已連接") || connectionStatus.contains("UDP 連接") ->
                        MaterialTheme.colorScheme.tertiaryContainer
                    else ->
                        MaterialTheme.colorScheme.errorContainer
                }
            )
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "🔌 USB: $connectionStatus",
                    style = MaterialTheme.typography.bodyLarge
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "📡 MAVSDK: $mavsdkStatus",
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }

        // 連接/斷開按鈕
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = onConnect,
                modifier = Modifier.weight(1f)
            ) {
                Text(if (connectionMode == ConnectionMode.UDP_DIRECT) "UDP 連接" else "連接設備")
            }

            Button(
                onClick = onDisconnect,
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error
                )
            ) {
                Text("斷開連接")
            }
        }

        // MAVLink 遙測資訊
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant
            )
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "📊 MAVLink 遙測",
                        style = MaterialTheme.typography.titleMedium
                    )
                    TextButton(onClick = onClearTelemetry) {
                        Text("清除")
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(200.dp)
                ) {
                    Text(
                        text = telemetryInfo,
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(12.dp),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }

        // 飛控控制按鈕
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer
            )
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "🎮 飛控控制",
                    style = MaterialTheme.typography.titleMedium
                )
                Spacer(modifier = Modifier.height(12.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = onArm,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary
                        )
                    ) {
                        Text("🔓 ARM")
                    }

                    Button(
                        onClick = onDisarm,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.secondary
                        )
                    ) {
                        Text("🔒 DISARM")
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = onTakeoff,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.tertiary
                        )
                    ) {
                        Text("🛫 起飛")
                    }

                    Button(
                        onClick = onLand,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error
                        )
                    ) {
                        Text("🛬 降落")
                    }
                }
            }
        }

        // 發送訊息區域 (僅 USB 模式顯示)
        if (connectionMode == ConnectionMode.USB_SERIAL) {
            OutlinedTextField(
                value = messageText,
                onValueChange = { messageText = it },
                label = { Text("輸入訊息 (Raw Data)") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )

            Button(
                onClick = {
                    if (messageText.isNotEmpty()) {
                        onSend(messageText)
                        messageText = ""
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("發送")
            }
        }

        // 日誌顯示區域
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "📋 日誌",
                style = MaterialTheme.typography.titleMedium
            )
            TextButton(onClick = onClear) {
                Text("清除")
            }
        }

        Card(
            modifier = Modifier
                .fillMaxWidth()
                .height(150.dp)
        ) {
            Text(
                text = receivedData.ifEmpty { "等待資料..." },
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(scrollState)
                    .padding(16.dp),
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}