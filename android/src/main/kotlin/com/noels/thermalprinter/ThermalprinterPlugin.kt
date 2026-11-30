package com.noels.thermalprinter

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.CountDownTimer
import android.util.Log
import androidx.core.content.ContextCompat
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.EventChannel.StreamHandler
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.MethodChannel.MethodCallHandler
import io.flutter.plugin.common.MethodChannel.Result
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.CoroutineContext

/** ThermalprinterPlugin */
class ThermalprinterPlugin: FlutterPlugin, MethodCallHandler, StreamHandler, CoroutineScope {

    private val tspl80 = """
        SIZE 80 mm,10 mm
        GAP 0 mm,0 mm
        DIRECTION 0
        REFERENCE 0,0
        CLS
        TEXT 10,10,"0",0,1,1,"TSPL OK"
        PRINT 1,1
    """.trimIndent().replace("\n", "\r\n").toByteArray(Charsets.US_ASCII)

    private lateinit var context: Context
    private lateinit var job: Job
  private val serialUUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb")

  companion object {
      /** ESC/POS is written in chunks this size, pausing between them, so small printer buffers don't overflow. */
      private const val ESCPOS_CHUNK_SIZE = 512
      private const val ESCPOS_CHUNK_PAUSE_MS = 5L
      /** Wait after the printer confirms it has every byte, before closing the socket. */
      private const val ESCPOS_CLOSE_GRACE_MS = 300L
  }

  private lateinit var channel : MethodChannel
  private lateinit var eventChannel: EventChannel
  private lateinit var bluetoothManager: BluetoothManager

  var bluetoothScanSink: EventChannel.EventSink? = null
//  var usbScanSink: EventChannel.EventSink? = null
  private var bluetoothDevicesHash : ConcurrentHashMap<String, BluetoothSocket> = ConcurrentHashMap()

  override val coroutineContext: CoroutineContext
    get() = Dispatchers.Main + job


  override fun onAttachedToEngine(flutterPluginBinding: FlutterPlugin.FlutterPluginBinding) {
      job = Job()
      context = flutterPluginBinding.applicationContext
    bluetoothManager = flutterPluginBinding.applicationContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    channel = MethodChannel(flutterPluginBinding.binaryMessenger, "thermalprinter_channel")
    channel.setMethodCallHandler(this)
    eventChannel = EventChannel(flutterPluginBinding.binaryMessenger, "thermalprinter")
    eventChannel.setStreamHandler(this)
  }

  override fun onMethodCall(call: MethodCall, result: Result) {
    when (call.method) {
        "status" -> isEnabled(result)
        "printBluetooth" -> call.argument<String>("identifier")?.let { addr ->
            val bytes = call.argument<ByteArray>("bytes")
            val protocol = call.argument<String>("protocol") ?: "escpos"
            if (bytes != null) {
                Thread {
                    printBluetooth(addr, bytes, protocol, result)
                }.start()
            } else {
                result.success(false)
            }
        }
        "connectBluetooth" -> call.argument<String>("identifier")?.let {
            Log.d("ENTER", "onMethodCall: ENTER")

            connectBluetooth(it, result)
        }
        "disconnectBluetooth" -> call.argument<String>("identifier")?.let {
            disconnectBluetooth(it, result)
        }
        else -> {
            result.notImplemented()
        }
    }
  }

  override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
      job.cancel()
      channel.setMethodCallHandler(null)
      eventChannel.setStreamHandler(null)
  }

  private fun isEnabled(result: Result) {
    if (bluetoothManager.adapter == null) {
            result.error(
                "BLUETOOTH_NOT_SUPPORTED",
                "The current device doesn't support bluetooth connectivity.",
                "Tried to get adapter from bluetooth manager."
            )
            return
        }
        result.success(bluetoothManager.adapter?.isEnabled)
  }

    @Synchronized
    private fun getOrCreateSocket(address: String): BluetoothSocket {
        return bluetoothDevicesHash.getOrPut(address) {
            val device: BluetoothDevice = bluetoothManager.adapter.getRemoteDevice(address)
            device.createRfcommSocketToServiceRecord(serialUUID)
        }
    }

    private fun printBluetooth(
        address: String,
        data: ByteArray,
        protocol: String,
        result: Result
    ) = launch(Dispatchers.IO) {

        val adapter = bluetoothManager.adapter ?: run {
            withContext(Dispatchers.Main) { result.success(false) }
            return@launch
        }

        // ---- LOGS: payload + tail preview (verifica que venga PRINT) ----
        Log.d("BT_PRINT", "addr=$address protocol=$protocol bytes=${data.size}")
        run {
            val tailLen = minOf(160, data.size)
            val tail = data.copyOfRange(data.size - tailLen, data.size)
            val tailAscii = String(tail, Charsets.US_ASCII)
                .replace("\r", "\\r")
                .replace("\n", "\\n")
            Log.d("BT_PRINT", "tailAscii=$tailAscii")
        }

        val t0 = System.currentTimeMillis()

        try {
            val device: BluetoothDevice = adapter.getRemoteDevice(address)
            val socket =
                try { device.createInsecureRfcommSocketToServiceRecord(serialUUID) }
                catch (_: Exception) { device.createRfcommSocketToServiceRecord(serialUUID) }

            Log.d("BT_PRINT", "t=0 connect start")
            adapter.cancelDiscovery()
            socket.connect()
            Log.d("BT_PRINT", "t=${System.currentTimeMillis() - t0} connected")

            val os = socket.outputStream
            val kb = (data.size / 1024.0)
            val isTspl = protocol.lowercase() == "tspl"

            Log.d("BT_PRINT", "t=${System.currentTimeMillis() - t0} writing start")
            if (isTspl) {
                writeInChunks(os, data, 512)
            } else {
                // One big write overflows printers with small buffers and no flow control: bytes get dropped
                // mid-image and the rest of the image prints as garbage text.
                writeInChunks(os, byteArrayOf(0x1B, 0x40) + data, ESCPOS_CHUNK_SIZE, ESCPOS_CHUNK_PAUSE_MS)
            }
            Log.d("BT_PRINT", "t=${System.currentTimeMillis() - t0} writing done")

            try { os.flush() } catch (_: Exception) {}
            Log.d("BT_PRINT", "t=${System.currentTimeMillis() - t0} flush() done")

            // write() returning doesn't mean the printer has the bytes: closing the socket while they're still
            // queued drops the end of the job (no cut, last lines missing), and the next job is then read as the
            // rest of the unfinished image (garbage text before it).
            if (isTspl) {
                val waitMs = (kb * 10).toLong().coerceIn(300, 2500)
                Log.d("BT_PRINT", "t=${System.currentTimeMillis() - t0} sleeping waitMs=$waitMs (kb=%.2f)".format(kb))
                try { Thread.sleep(waitMs) } catch (_: Exception) {}
            } else {
                waitForEscPosDrain(socket, kb, t0)
            }

            Log.d("BT_PRINT", "t=${System.currentTimeMillis() - t0} closing socket")
            try { socket.close() } catch (_: Exception) {}
            Log.d("BT_PRINT", "t=${System.currentTimeMillis() - t0} done")

            withContext(Dispatchers.Main) { result.success(true) }
        } catch (e: Exception) {
            Log.e("BLUETOOTH_PRINTER", "Print failed: ${e.message}", e)
            withContext(Dispatchers.Main) { result.success(false) }
        }
    }

    /**
     * Waits until the printer has received everything written to [socket], so closing it doesn't drop the end of the job.
     *
     * Sends DLE EOT 1 (real-time status). The printer answers it when it arrives, and RFCOMM delivers in order, so
     * the answer means every byte before it is in the printer. Printers that don't answer (one-way modules or no
     * status support) get a wait sized to the job instead: slow printers take ~40 ms per KB of raster.
     */
    private fun waitForEscPosDrain(socket: BluetoothSocket, kb: Double, t0: Long) {
        val fallbackMs = (kb * 40).toLong().coerceIn(1500, 10000)
        val answered = try {
            val input = socket.inputStream
            // Discard anything the printer sent earlier so an old byte isn't taken as the answer
            while (input.available() > 0) input.read(ByteArray(input.available()))

            socket.outputStream.apply {
                write(byteArrayOf(0x10, 0x04, 0x01))
                flush()
            }
            val deadline = System.currentTimeMillis() + fallbackMs
            var got = false
            while (!got && System.currentTimeMillis() < deadline) {
                if (input.available() > 0) {
                    input.read(ByteArray(input.available()))
                    got = true
                } else {
                    Thread.sleep(20)
                }
            }
            got
        } catch (e: Exception) {
            Log.d("BT_PRINT", "status query failed: ${e.message}")
            false
        }

        if (answered) {
            Log.d("BT_PRINT", "t=${System.currentTimeMillis() - t0} printer answered status, all bytes received")
            // Small grace so the printer isn't mid-command when the link drops
            try { Thread.sleep(ESCPOS_CLOSE_GRACE_MS) } catch (_: Exception) {}
        } else {
            // The loop above already waited up to fallbackMs (unless reading threw right away)
            Log.d("BT_PRINT", "t=${System.currentTimeMillis() - t0} no status answer, waited up to ${fallbackMs}ms (kb=%.2f)".format(kb))
        }
    }

    private fun writeInChunks(
        os: java.io.OutputStream,
        data: ByteArray,
        chunkSize: Int = 512,
        pauseMs: Long = 2
    ) {
        val total = data.size
        var offset = 0
        var lastLogOffset = 0
        val t0 = System.currentTimeMillis()

        Log.d("BT_CHUNK", "start total=$total chunkSize=$chunkSize")

        while (offset < total) {
            val end = minOf(offset + chunkSize, total)
            os.write(data, offset, end - offset)
            offset = end

            // ---- LOGS: progreso cada ~4KB (o al final) ----
            if (offset - lastLogOffset >= 4096 || offset == total) {
                Log.d("BT_CHUNK", "sent=$offset/$total t=${System.currentTimeMillis() - t0}ms")
                lastLogOffset = offset
            }

            try { Thread.sleep(pauseMs) } catch (_: Exception) {}
        }

        os.flush()
        Log.d("BT_CHUNK", "flush done total=$total t=${System.currentTimeMillis() - t0}ms")
    }

    private suspend fun readAcknowledgment(inputStream: InputStream):Boolean {
        val buffer = ByteArray(1024) // Buffer for storing incoming bytes
        var attempts = 0
        val maxAttempts = 10 // For example, wait for up to 10 iterations

        var done = false
        while (!done && attempts < maxAttempts) {
            if (withContext(Dispatchers.IO) {
                    inputStream.available()
                } > 0) {
                val numBytes = withContext(Dispatchers.IO) {
                    inputStream.read(buffer)
                }
                val readMessage = String(buffer, 0, numBytes)
                // Log or process the readMessage here. For now, just log it.
                withContext(Dispatchers.Main) {
                    Log.d("BLUETOOTH_PRINTER", "Received: $readMessage")
                }
                done = true // Adjust this based on your criteria
            } else {
                delay(300)
                attempts++
            }
        }

        if (attempts >= maxAttempts) {
            withContext(Dispatchers.Main) {
                Log.e("BLUETOOTH_PRINTER", "No response received within the expected timeframe.")
            }
            return false // Placeholder
        }
        return true // Placeholder
    }

    private fun connectBluetooth(address: String, result: Result) {
        try {
            if (bluetoothManager.adapter == null) {
                Log.e("BLUETOOTH", "The current device doesn't support bluetooth connectivity.")
                result.success(false)
                throw Exception("The current device doesn't support bluetooth connectivity.")
            }
//            var socket: BluetoothSocket? = bluetoothDevicesHash[address]
//            if (socket == null) {
//                val device: BluetoothDevice = bluetoothManager.adapter.getRemoteDevice(address)
//                socket = device.createRfcommSocketToServiceRecord(serialUUID)
//                bluetoothDevicesHash[address] = socket
//            }
            val socket = getOrCreateSocket(address);

            if (!socket.isConnected) {
                socket.connect()
            }
            result.success(true)
        } catch (e: Exception) {
            Log.e("BLUETOOTH", e.localizedMessage.orEmpty(), e)
            result.success(false)
//            result.error("EXCEPTION", e.message, e.localizedMessage)
        }
    }

    @Synchronized
    private fun disconnectBluetooth(address: String, result: Result) {
        try {
            if (bluetoothManager.adapter == null) {
                Log.e("BLUETOOTH", "The current device doesn't support bluetooth connectivity.")
                result.success(false)
                throw Exception("The current device doesn't support bluetooth connectivity.")
            }
            val socket: BluetoothSocket? = bluetoothDevicesHash[address]
            if (socket == null) {
                result.success(true)
                return
            }
            if (!socket.isConnected) {
                result.success(true)
                return
            }
            socket.outputStream.flush()
            socket.outputStream.close()
            socket.close()

            bluetoothDevicesHash.remove(address)
            result.success(true)
        } catch (e: Exception) {
            Log.e("BLUETOOTH", e.localizedMessage.orEmpty(), e)
            result.success(false)
//            result.error("EXCEPTION", e.message, e.localizedMessage)
        }
    }

  override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
        val args: Map<*, *> = arguments as Map<*, *> // {'method': 'scan', 'timeout': timeout, 'type': type.name}
//        print(arguments)
//        events?.success(arguments)
        val timeout: Long = (args["timeout"] as Number).toLong()
        if (args["method"] == "scan") {
            bluetoothScanSink?.endOfStream()
            bluetoothScanSink = events
            scanBluetooth(timeout)
        }
    }

  override fun onCancel(arguments: Any?) {
      bluetoothScanSink?.success(arguments)
      bluetoothScanSink?.endOfStream()
      print(arguments)
  }

    private fun closeSocketConnection(socket: BluetoothSocket) {
        try {
            if (socket.isConnected) {
                socket.outputStream.flush()
                socket.outputStream.close()
                socket.close()
            }
        } catch (_: Exception) {}
    }

    private val scanCallback: ScanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (result.device.name != null) {
                val device: MutableMap<String, Any> = HashMap()
                device["identifier"] = result.device.address
                device["name"] = result.device.name
                device["type"] = result.device.type
                bluetoothScanSink?.success(device)
            }
        }
    }

    // BroadcastReceiver for Bluetooth Classic devices
    private val receiver: BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val action = intent.action
            if (BluetoothDevice.ACTION_FOUND == action) {
                // Get Bluetooth Classic device details
                val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                if (device != null) {
                    if (device.name != null) {
                        val deviceMap: MutableMap<String, Any> = HashMap()
                        deviceMap["identifier"] = device.address
                        deviceMap["name"] = device.name
                        deviceMap["type"] = device.type
                        bluetoothScanSink?.success(deviceMap)
                    }
                }
            }
        }
    }

  private fun scanBluetooth(time: Long) {
        // 0:lowPower 1:balanced 2:lowLatency -1:opportunistic
        val settings: ScanSettings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        bluetoothManager.adapter.startDiscovery()

        // Register BroadcastReceiver for Bluetooth Classic devices
        val filter = IntentFilter(BluetoothDevice.ACTION_FOUND)
        context.registerReceiver(receiver, filter)
        bluetoothManager.adapter.bluetoothLeScanner.startScan(null, settings, scanCallback)
        val timer = object: CountDownTimer(time, 1000) {
            override fun onTick(millisUntilFinished: Long) {}

            override fun onFinish() {
                bluetoothManager.adapter.bluetoothLeScanner.stopScan(scanCallback)
                bluetoothScanSink?.endOfStream()
                context.unregisterReceiver(receiver)
            }
        }
        timer.start()
    }
}
