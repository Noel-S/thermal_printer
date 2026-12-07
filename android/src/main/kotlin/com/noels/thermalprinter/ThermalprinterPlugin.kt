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
import android.os.Handler
import android.os.Looper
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
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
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
      /** Data is written in chunks this size, pausing between them, so small printer buffers don't overflow. */
      private const val CHUNK_SIZE = 512
      private const val ESCPOS_CHUNK_PAUSE_MS = 5L
      /** Enough NULs to finish the widest ESC * image band a printer could be left waiting on. */
      private const val ESCPOS_RESYNC_NULS = 2048
      /**
       * Slowest rate a Bluetooth printer was measured to take bytes in (a one-way 80 mm printer took ~8 KB/s), halved.
       * Used to keep the connection open until the printer should have everything, since most printers can't say so.
       */
      private const val ASSUMED_BYTES_PER_SECOND = 4096L
      private const val IDLE_CLOSE_MS = 8000L
      private const val CLOSE_MARGIN_MS = 2000L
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
                printBluetooth(addr, bytes, protocol, result)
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
      bluetoothLinks.values.forEach { link -> link.executor.execute { closeBluetoothLink(link) }; link.executor.shutdown() }
      bluetoothLinks.clear()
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

    /**
     * Open connection to one Bluetooth printer. Jobs for it run one at a time on [executor], reusing [socket].
     *
     * The socket stays open after a job: write() returns as soon as Android has buffered the bytes (it buffers
     * hundreds of KB), and slow printers take several seconds to receive them, so closing right away dropped the
     * end of the job (no cut, last lines missing) and left the printer mid-image, eating the next job as image data.
     */
    private class BluetoothLink {
        val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
        var socket: BluetoothSocket? = null
        /** When the printer should have received everything written so far. */
        var drainedAt = 0L
        var closeTask: ScheduledFuture<*>? = null
    }

    private val bluetoothLinks = ConcurrentHashMap<String, BluetoothLink>()
    private val mainHandler = Handler(Looper.getMainLooper())

    private fun printBluetooth(address: String, data: ByteArray, protocol: String, result: Result) {
        val link = bluetoothLinks.getOrPut(address) { BluetoothLink() }
        link.executor.execute {
            val sent = runBluetoothJob(address, link, data, protocol.lowercase() == "tspl")
            mainHandler.post { result.success(sent) }
        }
    }

    /** Runs on [link]'s executor. Returns whether [data] was handed to the connection. */
    private fun runBluetoothJob(address: String, link: BluetoothLink, data: ByteArray, isTspl: Boolean): Boolean {
        val t0 = System.currentTimeMillis()
        Log.d("BT_PRINT", "addr=$address tspl=$isTspl bytes=${data.size}")
        link.closeTask?.cancel(false)

        // A stale socket (printer turned off, out of range) fails on write: reconnect once and resend.
        for (attempt in 1..2) {
            try {
                val reused = link.socket?.isConnected == true
                val socket = if (reused) link.socket!! else connectBluetoothLink(address, link)
                Log.d("BT_PRINT", "t=${System.currentTimeMillis() - t0} ${if (reused) "reusing connection" else "connected"}")

                val payload = when {
                    isTspl -> data
                    // A printer that lost a connection mid-image still waits for the rest of that image band: the NULs
                    // complete it (blank) and ESC @ resets it. Outside an image, ESC/POS ignores NUL.
                    !reused -> ByteArray(ESCPOS_RESYNC_NULS) + byteArrayOf(0x1B, 0x40) + data
                    else -> byteArrayOf(0x1B, 0x40) + data
                }
                writeInChunks(socket.outputStream, payload, CHUNK_SIZE, if (isTspl) 2L else ESCPOS_CHUNK_PAUSE_MS)
                Log.d("BT_PRINT", "t=${System.currentTimeMillis() - t0} queued ${payload.size} B")

                val now = System.currentTimeMillis()
                link.drainedAt = maxOf(now, link.drainedAt) + payload.size * 1000L / ASSUMED_BYTES_PER_SECOND
                scheduleBluetoothClose(address, link)
                return true
            } catch (e: Exception) {
                Log.e("BT_PRINT", "attempt $attempt failed: ${e.message}")
                closeBluetoothLink(link)
            }
        }
        return false
    }

    private fun connectBluetoothLink(address: String, link: BluetoothLink): BluetoothSocket {
        val adapter = bluetoothManager.adapter ?: throw IllegalStateException("Bluetooth not supported")
        val device: BluetoothDevice = adapter.getRemoteDevice(address)
        val socket = try { device.createInsecureRfcommSocketToServiceRecord(serialUUID) }
            catch (_: Exception) { device.createRfcommSocketToServiceRecord(serialUUID) }
        // A running discovery slows connecting down, but cancelling needs BLUETOOTH_SCAN, which printing doesn't
        try { adapter.cancelDiscovery() } catch (_: SecurityException) {}
        socket.connect()
        link.socket = socket
        link.drainedAt = 0L
        return socket
    }

    /** Closes [link]'s socket once it has been idle long enough for the printer to have received everything. */
    private fun scheduleBluetoothClose(address: String, link: BluetoothLink) {
        val now = System.currentTimeMillis()
        val delayMs = maxOf(IDLE_CLOSE_MS, link.drainedAt - now + CLOSE_MARGIN_MS)
        Log.d("BT_PRINT", "closing $address in ${delayMs}ms unless another job arrives")
        link.closeTask = link.executor.schedule({
            Log.d("BT_PRINT", "closing idle connection to $address")
            closeBluetoothLink(link)
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun closeBluetoothLink(link: BluetoothLink) {
        try { link.socket?.close() } catch (_: Exception) {}
        link.socket = null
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
