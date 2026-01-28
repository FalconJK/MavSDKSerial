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
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.falconjk.mavsdkserial.ui.theme.MavSDKSerialTheme
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import com.hoho.android.usbserial.util.SerialInputOutputManager
import java.io.IOException

class MainActivity : ComponentActivity(), SerialInputOutputManager.Listener {

    private var usbSerialPort: UsbSerialPort? = null
    private var usbIoManager: SerialInputOutputManager? = null
    private lateinit var usbManager: UsbManager

    private var connectionStatus by mutableStateOf("未連接")
    private var receivedData by mutableStateOf("")
    private var deviceInfo by mutableStateOf("無設備")

    companion object {
        private const val WRITE_WAIT_MILLIS = 2000
        private const val ACTION_USB_PERMISSION = "com.falconjk.mavsdkserial.USB_PERMISSION"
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
                        device?.let { connectToDevice(it) }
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

        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager

        // 註冊 USB 權限廣播接收器
        val filter = IntentFilter(ACTION_USB_PERMISSION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbPermissionReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(usbPermissionReceiver, filter)
        }

        setContent {
            MavSDKSerialTheme {
                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    UsbSerialScreen(
                        modifier = Modifier.padding(innerPadding),
                        connectionStatus = connectionStatus,
                        deviceInfo = deviceInfo,
                        receivedData = receivedData,
                        onConnect = { findAndConnectDevice() },
                        onDisconnect = { disconnect() },
                        onSend = { message -> sendData(message) },
                        onClear = { receivedData = "" }
                    )
                }
            }
        }

        // 處理 USB 設備插入
        handleUsbIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleUsbIntent(intent)
    }

    private fun handleUsbIntent(intent: Intent) {
        if (UsbManager.ACTION_USB_DEVICE_ATTACHED == intent.action) {
            findAndConnectDevice()
        }
    }

    private fun findAndConnectDevice() {
        val availableDrivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)

        if (availableDrivers.isEmpty()) {
            connectionStatus = "未找到 USB 設備"
            deviceInfo = "無設備"
            return
        }

        val driver = availableDrivers[0]
        val device = driver.device

        deviceInfo = "設備: ${device.deviceName}\n" +
                "VID: ${String.format("0x%04X", device.vendorId)}\n" +
                "PID: ${String.format("0x%04X", device.productId)}"

        if (usbManager.hasPermission(device)) {
            connectToDevice(device)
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
            usbManager.requestPermission(device, permissionIntent)
            connectionStatus = "請求權限中..."
        }
    }

    private fun connectToDevice(device: UsbDevice) {
        val availableDrivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
        val driver = availableDrivers.find { it.device.deviceName == device.deviceName } ?: return

        val connection = usbManager.openDevice(driver.device)
        if (connection == null) {
            connectionStatus = "無法開啟設備連接"
            return
        }

        try {
            usbSerialPort = driver.ports[0]
            usbSerialPort?.open(connection)
            usbSerialPort?.setParameters(115200, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)

            // 啟動 IO 管理器
            usbIoManager = SerialInputOutputManager(usbSerialPort, this)
            usbIoManager?.start()

            connectionStatus = "已連接 (115200 8N1)"
        } catch (e: IOException) {
            connectionStatus = "連接失敗: ${e.message}"
            disconnect()
        }
    }

    private fun disconnect() {
        usbIoManager?.stop()
        usbIoManager = null

        try {
            usbSerialPort?.close()
        } catch (ignored: IOException) {
        }
        usbSerialPort = null

        connectionStatus = "已斷開連接"
    }

    private fun sendData(message: String) {
        if (usbSerialPort == null) {
            connectionStatus = "未連接設備"
            return
        }

        try {
            val data = message.toByteArray()
            usbSerialPort?.write(data, WRITE_WAIT_MILLIS)
            receivedData += "發送: $message\n"
        } catch (e: IOException) {
            connectionStatus = "發送失敗: ${e.message}"
        }
    }

    // SerialInputOutputManager.Listener 實現
    override fun onNewData(data: ByteArray) {
        runOnUiThread {
            receivedData += "接收: ${String(data)}\n"
        }
    }

    override fun onRunError(e: Exception) {
        runOnUiThread {
            connectionStatus = "錯誤: ${e.message}"
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        disconnect()
        unregisterReceiver(usbPermissionReceiver)
    }
}

@Composable
fun UsbSerialScreen(
    modifier: Modifier = Modifier,
    connectionStatus: String,
    deviceInfo: String,
    receivedData: String,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onSend: (String) -> Unit,
    onClear: () -> Unit
) {
    var messageText by remember { mutableStateOf("") }
    val scrollState = rememberScrollState()

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 標題
        Text(
            text = "USB Serial Terminal",
            style = MaterialTheme.typography.headlineMedium
        )

        // 設備資訊卡片
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.secondaryContainer
            )
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "設備資訊",
                    style = MaterialTheme.typography.titleMedium
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = deviceInfo,
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }

        // 連接狀態
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = if (connectionStatus.contains("已連接")) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.errorContainer
                }
            )
        ) {
            Text(
                text = "狀態: $connectionStatus",
                modifier = Modifier.padding(16.dp),
                style = MaterialTheme.typography.bodyLarge
            )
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
                Text("連接設備")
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

        // 發送訊息區域
        OutlinedTextField(
            value = messageText,
            onValueChange = { messageText = it },
            label = { Text("輸入訊息") },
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

        // 接收資料顯示區域
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "接收資料",
                style = MaterialTheme.typography.titleMedium
            )
            TextButton(onClick = onClear) {
                Text("清除")
            }
        }

        Card(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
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
