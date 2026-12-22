package com.example.ecgmonitor

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import java.io.InputStream
import java.util.UUID

/**
 * Connects to the JDY-31 SPP module over classic Bluetooth (RFCOMM) and feeds
 * every received line to EcgView:
 *   "2048\r\n" -> ADC sample (0..4095)
 *   "!\r\n"    -> lead off
 */
class MainActivity : Activity() {

    private val sppUuid: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

    private lateinit var statusText: TextView
    private lateinit var deviceList: ListView
    private lateinit var ecgView: EcgView

    private var btAdapter: BluetoothAdapter? = null
    private val devices = mutableListOf<BluetoothDevice>()
    private val deviceNames = mutableListOf<String>()
    private lateinit var listAdapter: ArrayAdapter<String>

    @Volatile
    private var running = false

    @Volatile
    private var connected = false
    private var socket: BluetoothSocket? = null
    private var readerThread: Thread? = null
    private val ui = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        deviceList = findViewById(R.id.deviceList)
        ecgView = findViewById(R.id.ecgView)

        listAdapter = object : ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, deviceNames) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = super.getView(position, convertView, parent) as TextView
                view.setTextColor(Color.WHITE)
                view.textSize = 15f
                return view
            }
        }
        deviceList.adapter = listAdapter
        deviceList.setOnItemClickListener { _, _, position, _ ->
            if (position in devices.indices) {
                connect(devices[position])
            }
        }

        findViewById<Button>(R.id.refreshButton).setOnClickListener { refreshDevices() }
        findViewById<Button>(R.id.disconnectButton).setOnClickListener {
            disconnect()
            statusText.text = "已断开"
        }

        btAdapter = (getSystemService(BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (btAdapter == null) {
            statusText.text = "本机不支持蓝牙"
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !hasConnectPermission()) {
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 1)
        } else {
            refreshDevices()
        }
    }

    private fun hasConnectPermission(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1) {
            if (hasConnectPermission()) {
                refreshDevices()
            } else {
                statusText.text = "未授予蓝牙权限，无法读取已配对设备"
            }
        }
    }

    private fun refreshDevices() {
        val adapter = btAdapter ?: return
        if (!hasConnectPermission()) {
            statusText.text = "缺少蓝牙权限"
            return
        }
        devices.clear()
        deviceNames.clear()
        val bonded = try {
            adapter.bondedDevices
        } catch (e: SecurityException) {
            null
        }
        if (bonded != null) {
            for (d in bonded.sortedBy { it.address }) {
                val name = try {
                    d.name
                } catch (e: SecurityException) {
                    null
                }
                devices.add(d)
                deviceNames.add("${name ?: "未知设备"}    ${d.address}")
            }
        }
        listAdapter.notifyDataSetChanged()
        statusText.text = if (devices.isEmpty()) {
            "没有已配对设备：请先在系统蓝牙里配对 JDY-31-SPP（PIN 1234）"
        } else {
            "选择要连接的设备（已配对 ${devices.size} 个）"
        }
    }

    private fun connect(device: BluetoothDevice) {
        if (!hasConnectPermission()) return
        disconnect()
        ecgView.reset()
        statusText.text = "正在连接 ${device.address} ..."

        readerThread = Thread {
            var sock: BluetoothSocket? = null
            try {
                val adapter = btAdapter
                if (adapter != null && adapter.isDiscovering) {
                    adapter.cancelDiscovery()
                }
                sock = device.createRfcommSocketToServiceRecord(sppUuid)
                try {
                    sock.connect()
                } catch (first: Exception) {
                    try {
                        sock.close()
                    } catch (_: Exception) {
                    }
                    // Some SPP modules only answer on RFCOMM channel 1.
                    sock = device.javaClass
                        .getMethod("createRfcommSocket", Integer.TYPE)
                        .invoke(device, 1) as BluetoothSocket
                    sock.connect()
                }
                socket = sock
                connected = true
                running = true
                val name = try {
                    device.name ?: device.address
                } catch (e: SecurityException) {
                    device.address
                }
                ui.post { statusText.text = "已连接：$name" }
                readLoop(sock.inputStream)
            } catch (e: Exception) {
                if (!connected) {
                    ui.post { statusText.text = "连接失败：${e.message}" }
                } else if (running) {
                    ui.post { statusText.text = "连接已断开：${e.message}" }
                }
            } finally {
                running = false
                connected = false
                try {
                    sock?.close()
                } catch (_: Exception) {
                }
                if (socket === sock) {
                    socket = null
                }
            }
        }.also { it.start() }
    }

    private fun disconnect() {
        running = false
        connected = false
        val s = socket
        socket = null
        try {
            s?.close()
        } catch (_: Exception) {
        }
        readerThread?.interrupt()
        readerThread = null
    }

    private fun readLoop(input: InputStream) {
        val buf = ByteArray(256)
        val line = StringBuilder()
        while (running) {
            val n = input.read(buf)
            if (n < 0) break
            for (i in 0 until n) {
                val c = (buf[i].toInt() and 0xFF).toChar()
                if (c == '\n') {
                    handleLine(line.toString().trim())
                    line.setLength(0)
                } else if (c != '\r' && line.length < 16) {
                    line.append(c)
                }
            }
        }
    }

    private fun handleLine(text: String) {
        if (text.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        if (text == "!") {
            ecgView.addLeadOff(now)
        } else {
            val value = text.toIntOrNull() ?: return
            ecgView.addSample(value, now)
        }
    }

    override fun onDestroy() {
        disconnect()
        super.onDestroy()
    }
}
