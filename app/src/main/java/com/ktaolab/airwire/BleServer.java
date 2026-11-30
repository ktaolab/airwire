package com.ktaolab.airwire;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.content.Context;
import android.os.ParcelUuid;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.BitSet;
import java.util.zip.CRC32;

/** Peripheral side: advertises the Airwire service and receives frames written by the Mac. */
@SuppressLint("MissingPermission") // MainActivity requests BLUETOOTH_CONNECT/ADVERTISE before start()
final class BleServer {

    interface Listener {
        void onLog(String line);
    }

    /** Counters the UI polls. Written on the binder thread, read on the UI thread. */
    static final class Stats {
        volatile boolean advertising;
        volatile String peer;
        volatile int mtu = 23;
        volatile boolean subscribed;
        volatile long frames;
        volatile long bytes;
        volatile int texts;
        volatile int pings;
        volatile String lastText;
        volatile String lastBurst;
        // live burst progress
        volatile boolean bursting;
        volatile int burstReceived;
        volatile int burstExpected;
    }

    final Stats stats = new Stats();

    private final Context ctx;
    private final Listener listener;
    private final BluetoothManager manager;
    private BluetoothGattServer server;
    private BluetoothGattCharacteristic tx;
    private BluetoothLeAdvertiser advertiser;
    private boolean includeName = true;

    private BluetoothDevice peer;
    private final ArrayDeque<Object[]> outbox = new ArrayDeque<>(); // {BluetoothDevice, byte[]}
    private boolean sending;
    private String inFlight;      // label of the reply the stack is sending, or null
    private long inFlightSeq;
    private final android.os.Handler watchdog = new android.os.Handler(android.os.Looper.getMainLooper());

    private final ByteArrayOutputStream textBuf = new ByteArrayOutputStream();
    private final ByteArrayOutputStream prepBuf = new ByteArrayOutputStream();

    // burst state
    private int burstExpected, burstSize, burstCorrupt, burstOoo, burstDup, burstLastSeq;
    private long burstBytes, burstFirstNs, burstLastNs;
    private BitSet burstSeen = new BitSet();

    BleServer(Context ctx, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.listener = listener;
        this.manager = ctx.getSystemService(BluetoothManager.class);
    }

    boolean isRunning() {
        return server != null;
    }

    void start() {
        if (server != null) return;
        server = manager.openGattServer(ctx, callback);
        if (server == null) {
            log("Could not open GATT server (is Bluetooth on?)");
            return;
        }
        BluetoothGattService svc = new BluetoothGattService(Proto.SERVICE,
                BluetoothGattService.SERVICE_TYPE_PRIMARY);
        BluetoothGattCharacteristic rx = new BluetoothGattCharacteristic(Proto.RX,
                BluetoothGattCharacteristic.PROPERTY_WRITE
                        | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE);
        tx = new BluetoothGattCharacteristic(Proto.TX,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_READ);
        tx.addDescriptor(new BluetoothGattDescriptor(Proto.CCCD,
                BluetoothGattDescriptor.PERMISSION_READ | BluetoothGattDescriptor.PERMISSION_WRITE));
        svc.addCharacteristic(rx);
        svc.addCharacteristic(tx);
        server.addService(svc); // advertising starts in onServiceAdded
        log("GATT server opened");
    }

    void stop() {
        stopAdvertising();
        if (server != null) {
            if (peer != null) server.cancelConnection(peer);
            server.close();
            server = null;
            log("GATT server closed");
        }
        peer = null;
        stats.peer = null;
        stats.subscribed = false;
        synchronized (this) {
            outbox.clear();
            sending = false;
        }
    }

    // ---------------------------------------------------------------- advertising

    private void startAdvertising() {
        advertiser = manager.getAdapter().getBluetoothLeAdvertiser();
        if (advertiser == null) {
            log("This phone can't advertise BLE (or Bluetooth is off)");
            return;
        }
        AdvertiseSettings settings = new AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .setConnectable(true)
                .build();
        AdvertiseData data = new AdvertiseData.Builder()
                .addServiceUuid(new ParcelUuid(Proto.SERVICE))
                .build();
        AdvertiseData scanResponse = new AdvertiseData.Builder()
                .setIncludeDeviceName(includeName)
                .build();
        advertiser.startAdvertising(settings, data, scanResponse, advCallback);
    }

    private void stopAdvertising() {
        if (advertiser != null && stats.advertising) {
            try {
                advertiser.stopAdvertising(advCallback);
            } catch (IllegalStateException ignored) {
                // adapter already off
            }
        }
        stats.advertising = false;
    }

    private final AdvertiseCallback advCallback = new AdvertiseCallback() {
        @Override
        public void onStartSuccess(AdvertiseSettings settingsInEffect) {
            stats.advertising = true;
            log("Advertising as \"" + manager.getAdapter().getName() + "\"" + (includeName ? "" : " (name omitted)"));
        }

        @Override
        public void onStartFailure(int errorCode) {
            stats.advertising = false;
            if (errorCode == ADVERTISE_FAILED_DATA_TOO_LARGE && includeName) {
                includeName = false; // long device name; the service UUID is what the Mac scans for
                startAdvertising();
                return;
            }
            if (errorCode == ADVERTISE_FAILED_ALREADY_STARTED) {
                stats.advertising = true;
                return;
            }
            log("Advertising failed, error " + errorCode);
        }
    };

    // ---------------------------------------------------------------- GATT callbacks

    private final BluetoothGattServerCallback callback = new BluetoothGattServerCallback() {
        @Override
        public void onServiceAdded(int status, BluetoothGattService service) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                startAdvertising();
            } else {
                log("addService failed, status " + status);
            }
        }

        @Override
        public void onConnectionStateChange(BluetoothDevice device, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                peer = device;
                stats.peer = device.getAddress();
                stats.mtu = 23;
                log("Connected: " + device.getAddress() + " (bond state " + device.getBondState() + ")");
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                log("Disconnected: " + device.getAddress() + (status != 0 ? " (status " + status + ")" : ""));
                if (device.equals(peer)) {
                    peer = null;
                    stats.peer = null;
                    stats.subscribed = false;
                    stats.bursting = false;
                    synchronized (BleServer.this) {
                        outbox.clear();
                        sending = false;
                    }
                }
            }
        }

        @Override
        public void onMtuChanged(BluetoothDevice device, int mtu) {
            stats.mtu = mtu;
            log("MTU " + mtu + " (" + (mtu - 3) + " bytes per packet)");
        }

        @Override
        public void onCharacteristicWriteRequest(BluetoothDevice device, int requestId,
                BluetoothGattCharacteristic characteristic, boolean preparedWrite,
                boolean responseNeeded, int offset, byte[] value) {
            if (!Proto.RX.equals(characteristic.getUuid())) {
                if (responseNeeded) {
                    server.sendResponse(device, requestId, BluetoothGatt.GATT_WRITE_NOT_PERMITTED, offset, null);
                }
                return;
            }
            if (preparedWrite) { // long write: buffer until onExecuteWrite
                synchronized (prepBuf) {
                    prepBuf.write(value, 0, value.length);
                }
                if (responseNeeded) server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value);
                return;
            }
            if (responseNeeded) server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null);
            handleFrame(device, value);
        }

        @Override
        public void onExecuteWrite(BluetoothDevice device, int requestId, boolean execute) {
            byte[] frame;
            synchronized (prepBuf) {
                frame = prepBuf.toByteArray();
                prepBuf.reset();
            }
            server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null);
            if (execute && frame.length > 0) handleFrame(device, frame);
        }

        @Override
        public void onDescriptorWriteRequest(BluetoothDevice device, int requestId,
                BluetoothGattDescriptor descriptor, boolean preparedWrite, boolean responseNeeded,
                int offset, byte[] value) {
            log("Descriptor write " + descriptor.getUuid().toString().substring(4, 8) + " = "
                    + (value == null ? "null" : hex(value)));
            if (Proto.CCCD.equals(descriptor.getUuid())) {
                boolean on = value != null && value.length > 0 && (value[0] & 0x03) != 0;
                stats.subscribed = on;
                log(on ? "Mac subscribed to replies" : "Mac unsubscribed");
            }
            if (responseNeeded) server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null);
        }

        @Override
        public void onDescriptorReadRequest(BluetoothDevice device, int requestId, int offset,
                BluetoothGattDescriptor descriptor) {
            byte[] v = stats.subscribed
                    ? BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    : BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE;
            server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, v);
        }

        @Override
        public void onNotificationSent(BluetoothDevice device, int status) {
            String what;
            synchronized (BleServer.this) {
                sending = false;
                what = inFlight;
                inFlight = null;
            }
            if (status != BluetoothGatt.GATT_SUCCESS) {
                log("Reply " + (what == null ? "PONG" : what) + " NOT sent, status " + status);
            } else if (what != null) {
                log("✓ " + what + " went out over the air to " + device.getAddress());
            }
            pump();
        }
    };

    // ---------------------------------------------------------------- protocol

    private synchronized void handleFrame(BluetoothDevice device, byte[] v) {
        stats.frames++;
        stats.bytes += v.length;
        if (v.length == 0) return;
        ByteBuffer b = ByteBuffer.wrap(v).order(ByteOrder.LITTLE_ENDIAN);
        int op = b.get() & 0xff;
        switch (op) {
            case Proto.OP_TEXT:
                textBuf.write(v, 1, v.length - 1);
                break;
            case Proto.OP_TEXT_END: {
                textBuf.write(v, 1, v.length - 1);
                byte[] t = textBuf.toByteArray();
                textBuf.reset();
                CRC32 crc = new CRC32();
                crc.update(t);
                String s = new String(t, StandardCharsets.UTF_8);
                stats.texts++;
                stats.lastText = s;
                log("TEXT " + t.length + " B: " + (s.length() > 300 ? s.substring(0, 300) + "…" : s));
                send(device, "TEXT_ACK", ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN)
                        .put((byte) Proto.OP_TEXT_ACK).putInt(t.length).putInt((int) crc.getValue()).array());
                break;
            }
            case Proto.OP_PING: {
                stats.pings++;
                byte[] pong = v.clone();
                pong[0] = (byte) Proto.OP_PONG;
                send(device, null, pong);
                break;
            }
            case Proto.OP_BURST_START:
                if (v.length < 7) break;
                burstExpected = b.getInt();
                burstSize = b.getShort() & 0xffff;
                burstCorrupt = burstOoo = burstDup = 0;
                burstLastSeq = -1;
                burstBytes = 0;
                burstFirstNs = burstLastNs = 0;
                burstSeen = new BitSet(burstExpected);
                stats.bursting = true;
                stats.burstReceived = 0;
                stats.burstExpected = burstExpected;
                log("BURST start: " + burstExpected + " × " + burstSize + " B");
                break;
            case Proto.OP_BURST_PKT: {
                if (v.length < 5) {
                    burstCorrupt++;
                    break;
                }
                long now = System.nanoTime();
                if (burstFirstNs == 0) burstFirstNs = now;
                burstLastNs = now;
                int seq = b.getInt();
                burstBytes += v.length;
                if (seq < 0 || seq >= Math.max(burstExpected, 1) * 4) {
                    burstCorrupt++;
                    break;
                }
                if (burstSeen.get(seq)) {
                    burstDup++;
                    break;
                }
                burstSeen.set(seq);
                if (seq != burstLastSeq + 1) burstOoo++;
                burstLastSeq = seq;
                for (int i = 5; i < v.length; i++) {
                    if (v[i] != (byte) (seq + i)) {
                        burstCorrupt++;
                        break;
                    }
                }
                stats.burstReceived = burstSeen.cardinality();
                break;
            }
            case Proto.OP_BURST_END: {
                int received = burstSeen.cardinality();
                long elapsedMs = burstFirstNs == 0 ? 0 : (burstLastNs - burstFirstNs) / 1_000_000L;
                double kbps = elapsedMs > 0 ? burstBytes / 1024.0 / (elapsedMs / 1000.0) : 0;
                String summary = String.format(java.util.Locale.US,
                        "%d/%d received, %d lost, %d corrupt, %d out-of-order, %d dup · %.1f KB/s",
                        received, burstExpected, Math.max(0, burstExpected - received), burstCorrupt,
                        burstOoo, burstDup, kbps);
                stats.bursting = false;
                stats.lastBurst = summary;
                log("BURST end: " + summary);
                send(device, "BURST_REPORT", ByteBuffer.allocate(29).order(ByteOrder.LITTLE_ENDIAN)
                        .put((byte) Proto.OP_BURST_REPORT)
                        .putInt(received).putInt(burstExpected).putInt(burstCorrupt)
                        .putInt(burstOoo).putInt(burstDup).putInt((int) burstBytes).putInt((int) elapsedMs)
                        .array());
                break;
            }
            default:
                log("Unknown frame 0x" + Integer.toHexString(op) + " (" + v.length + " B)");
        }
    }

    // ---------------------------------------------------------------- notifications

    /**
     * Replies always go out, to the device that sent the frame. We don't wait for a CCCD write:
     * macOS skips it when the link is bonded or another app on the Mac already subscribed,
     * and the old "subscribed" gate silently dropped every reply in that case.
     */
    private void send(BluetoothDevice to, String what, byte[] frame) {
        int max = stats.mtu - 3;
        if (frame.length > max) {
            log("Reply truncated to " + max + " B (MTU " + stats.mtu + ")");
            frame = java.util.Arrays.copyOf(frame, max);
        }
        if (what != null) {
            log("→ " + what + " sent" + (stats.subscribed ? "" : " (Mac hasn't subscribed; sending anyway)"));
        }
        synchronized (this) {
            outbox.add(new Object[]{to, frame, what});
        }
        pump();
    }

    private void pump() {
        BluetoothDevice dev;
        byte[] next;
        synchronized (this) {
            if (sending || outbox.isEmpty() || server == null) return;
            Object[] item = outbox.poll();
            dev = (BluetoothDevice) item[0];
            next = (byte[]) item[1];
            inFlight = (String) item[2];
            final long seq = ++inFlightSeq;
            sending = true;
            watchdog.postDelayed(() -> {
                synchronized (BleServer.this) {
                    if (!sending || inFlightSeq != seq) return;
                    sending = false;
                }
                log("Reply STUCK: Bluetooth stack never confirmed it was sent (2 s)");
                pump();
            }, 2000);
        }
        int rc = server.notifyCharacteristicChanged(dev, tx, false, next);
        if (rc != BluetoothStatusCodes.SUCCESS) {
            synchronized (this) {
                sending = false;
            }
            log("Reply FAILED to send (notify error " + rc + ", to " + dev.getAddress() + ")");
            pump();
        }
    }

    private static String hex(byte[] v) {
        StringBuilder sb = new StringBuilder();
        for (byte x : v) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    private void log(String s) {
        listener.onLog(s);
    }
}
