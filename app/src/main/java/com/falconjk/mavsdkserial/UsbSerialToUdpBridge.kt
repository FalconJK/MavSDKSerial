package com.falconjk.mavsdkserial

import android.util.Log
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.util.SerialInputOutputManager
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.Executors

class UsbSerialToUdpBridge(
    private val usbSerialPort: UsbSerialPort,
    private val localUdpPort: Int = 14540,
    private val remoteUdpPort: Int = 14550,
    private val remoteHost: String = "127.0.0.1"
) : SerialInputOutputManager.Listener {

    private var udpSocket: DatagramSocket? = null
    private var serialIoManager: SerialInputOutputManager? = null
    private val executor = Executors.newSingleThreadExecutor()
    private var isRunning = false

    companion object {
        private const val TAG = "UsbSerialUdpBridge"
        private const val BUFFER_SIZE = 2048
    }

    // 啟動橋接
    fun start() {
        if (isRunning) {
            Log.w(TAG, "Bridge already running")
            return
        }

        try {
            // 創建 UDP Socket
            udpSocket = DatagramSocket(localUdpPort)
            isRunning = true

            // 啟動 USB Serial 監聽
            serialIoManager = SerialInputOutputManager(usbSerialPort, this)
            serialIoManager?.start()

            // 啟動 UDP 接收線程
            startUdpReceiver()

            Log.i(TAG, "Bridge started: USB Serial <-> UDP:$localUdpPort")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start bridge", e)
            stop()
        }
    }

    // 停止橋接
    fun stop() {
        isRunning = false

        serialIoManager?.stop()
        serialIoManager = null

        udpSocket?.close()
        udpSocket = null

        executor.shutdown()

        Log.i(TAG, "Bridge stopped")
    }

    // USB Serial 收到數據 -> 轉發到 UDP
    override fun onNewData(data: ByteArray) {
        if (!isRunning) return

        try {
            val packet = DatagramPacket(
                data,
                data.size,
                InetAddress.getByName(remoteHost),
                remoteUdpPort
            )
            udpSocket?.send(packet)
            Log.d(TAG, "USB->UDP: ${data.size} bytes")
        } catch (e: IOException) {
            Log.e(TAG, "Failed to send UDP packet", e)
        }
    }

    override fun onRunError(e: Exception) {
        Log.e(TAG, "Serial IO error", e)
    }

    // UDP 接收線程 -> 轉發到 USB Serial
    private fun startUdpReceiver() {
        executor.execute {
            val buffer = ByteArray(BUFFER_SIZE)

            while (isRunning) {
                try {
                    val packet = DatagramPacket(buffer, buffer.size)
                    udpSocket?.receive(packet)

                    val data = packet.data.copyOfRange(0, packet.length)
                    usbSerialPort.write(data, 1000)

                    Log.d(TAG, "UDP->USB: ${data.size} bytes")
                } catch (e: IOException) {
                    if (isRunning) {
                        Log.e(TAG, "UDP receive error", e)
                    }
                }
            }
        }
    }
}
