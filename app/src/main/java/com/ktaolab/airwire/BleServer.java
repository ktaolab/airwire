package com.ktaolab.airwire;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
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
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.zip.CRC32;

/**
 * Peripheral side: advertises the Airwire service and receives frames written by the Mac.
 * Every Bluetooth event, every frame in and out, and every return code goes to the trace.
 */
@SuppressLint("MissingPermission") // MainActivity requests BLUETOOTH_CONNECT/ADVERTISE before start()
final class BleServer {

    interface Listener {
        /** A trace line already formatted with timestamps. */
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
        volatile int repliesQueued;
        volatile int repliesConfirmed;
        volatile int repliesFailed;
        volatile String lastText;
        volatile String lastBurst;
        volatile boolean bursting;
        volatile int burstReceived;
        volatile int burstExpected;
    }

    final Stats stats = new Stats();
    final TraceLog trace;

    private final Context ctx;
    private final Listener listener;
    private final BluetoothManager manager;
    private final Handler main = new Handler(Looper.getMainLooper());
    private BluetoothGattServer server;
    private BluetoothGattCharacteristic tx;
    private BluetoothLeAdvertiser advertiser;
    private boolean includeName = true;

    private BluetoothDevice peer;
    private final Map<String, Boolean> subscribedBy = new HashMap<>();
    private final Map<String, Integer> mtuBy = new HashMap<>();

    private static final class Out {
        final BluetoothDevice to;
        final byte[] frame;
        final String what;
        long sentNs;

        Out(BluetoothDevice to, byte[] frame, String what) {
            this.to = to;
            this.frame = frame;
            this.what = what;
        }
    }

    private final ArrayDeque<Out> outbox = new ArrayDeque<>();
    private Out inFlight;
    private long inFlightSeq;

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
        this.trace = new TraceLog(this.ctx);
    }

    boolean isRunning() {
        return server != null;
    }

    void start() {
        if (server != null) return;
        logEnvironment();
        server = manager.openGattServer(ctx, callback);
        if (server == null) {
            log("openGattServer returned null (is Bluetooth on?)");
            return;
        }
        log("openGattServer OK");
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
        boolean ok = server.addService(svc); // advertising starts in onServiceAdded
        log("addService(" + Proto.SERVICE + ") -> " + ok);
    }

    void stop() {
        log("stop()");
        stopAdvertising();
        if (server != null) {
            for (BluetoothDevice d : manager.getConnectedDevices(BluetoothProfile.GATT_SERVER)) {
                log("cancelConnection " + dev(d));
                server.cancelConnection(d);
            }
            server.close();
            server = null;
            log("GATT server closed");
        }
        peer = null;
        stats.peer = null;
        stats.subscribed = false;
        synchronized (this) {
            outbox.clear();
            inFlight = null;
            subscribedBy.clear();
        }
    }

    void close() {
        stop();
        trace.close();
    }

    // ---------------------------------------------------------------- environment

    private void logEnvironment() {
        BluetoothAdapter a = manager.getAdapter();
        log("==== Airwire " + BuildConfigInfo.version(ctx) + " on " + Build.MANUFACTURER + " " + Build.MODEL
                + ", Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")");
        log("adapter name=\"" + a.getName() + "\" enabled=" + a.isEnabled()
                + " multiAdv=" + a.isMultipleAdvertisementSupported()
                + " extAdv=" + a.isLeExtendedAdvertisingSupported()
                + " 2M=" + a.isLe2MPhySupported()
                + " maxAdvData=" + a.getLeMaximumAdvertisingDataLength());
        Set<BluetoothDevice> bonded = a.getBondedDevices();
        log("bonded devices: " + (bonded == null ? 0 : bonded.size()));
        if (bonded != null) for (BluetoothDevice d : bonded) log("  bonded " + dev(d));
        for (int profile : new int[]{BluetoothProfile.GATT, BluetoothProfile.GATT_SERVER}) {
            List<BluetoothDevice> conn = manager.getConnectedDevices(profile);
            log("already connected (" + (profile == BluetoothProfile.GATT ? "GATT" : "GATT_SERVER") + "): " + conn.size());
            for (BluetoothDevice d : conn) log("  connected " + dev(d));
        }
    }

    // ---------------------------------------------------------------- advertising

    private void startAdvertising() {
        advertiser = manager.getAdapter().getBluetoothLeAdvertiser();
        if (advertiser == null) {
            log("getBluetoothLeAdvertiser() = null: can't advertise (Bluetooth off?)");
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
        log("startAdvertising mode=LOW_LATENCY tx=HIGH connectable service=" + Proto.SERVICE
                + " nameInScanResponse=" + includeName);
        advertiser.startAdvertising(settings, data, scanResponse, advCallback);
    }

    private void stopAdvertising() {
        if (advertiser != null && stats.advertising) {
            try {
                advertiser.stopAdvertising(advCallback);
                log("stopAdvertising");
            } catch (IllegalStateException e) {
                log("stopAdvertising: " + e.getMessage());
            }
        }
        stats.advertising = false;
    }

    private final AdvertiseCallback advCallback = new AdvertiseCallback() {
        @Override
        public void onStartSuccess(AdvertiseSettings s) {
            stats.advertising = true;
            log("ADV started: \"" + manager.getAdapter().getName() + "\" mode=" + s.getMode()
                    + " tx=" + s.getTxPowerLevel() + " connectable=" + s.isConnectable());
        }

        @Override
        public void onStartFailure(int errorCode) {
            stats.advertising = false;
            log("ADV failed: " + advError(errorCode));
            if (errorCode == ADVERTISE_FAILED_DATA_TOO_LARGE && includeName) {
                includeName = false; // long device name; the service UUID is what the Mac scans for
                startAdvertising();
            } else if (errorCode == ADVERTISE_FAILED_ALREADY_STARTED) {
                stats.advertising = true;
            }
        }
    };

    // ---------------------------------------------------------------- GATT callbacks

    private final BluetoothGattServerCallback callback = new BluetoothGattServerCallback() {
        @Override
        public void onServiceAdded(int status, BluetoothGattService service) {
            log("onServiceAdded status=" + gattStatus(status) + " " + service.getUuid()
                    + " handle=" + service.getInstanceId());
            for (BluetoothGattCharacteristic c : service.getCharacteristics()) {
                log("  char " + shortUuid(c.getUuid()) + " handle=" + c.getInstanceId()
                        + " props=" + props(c.getProperties()));
                for (BluetoothGattDescriptor d : c.getDescriptors()) {
                    log("    desc " + shortUuid(d.getUuid()));
                }
            }
            if (status == BluetoothGatt.GATT_SUCCESS) startAdvertising();
        }

        @Override
        public void onConnectionStateChange(BluetoothDevice device, int status, int newState) {
            log("onConnectionStateChange " + dev(device) + " status=" + gattStatus(status)
                    + " newState=" + connState(newState));
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                peer = device;
                stats.peer = device.getAddress();
                stats.mtu = mtuBy.getOrDefault(device.getAddress(), 23);
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                synchronized (BleServer.this) {
                    subscribedBy.remove(device.getAddress());
                    mtuBy.remove(device.getAddress());
                    if (inFlight != null && inFlight.to.equals(device)) {
                        log("  reply " + inFlight.what + " was still in flight at disconnect");
                        inFlight = null;
                    }
                    outbox.removeIf(o -> o.to.equals(device));
                }
                if (device.equals(peer)) {
                    peer = null;
                    stats.peer = null;
                    stats.subscribed = false;
                    stats.bursting = false;
                }
            }
        }

        @Override
        public void onMtuChanged(BluetoothDevice device, int mtu) {
            mtuBy.put(device.getAddress(), mtu);
            if (device.equals(peer)) stats.mtu = mtu;
            log("onMtuChanged " + dev(device) + " mtu=" + mtu + " (" + (mtu - 3) + " B per packet)");
        }

        @Override
        public void onPhyUpdate(BluetoothDevice device, int txPhy, int rxPhy, int status) {
            log("onPhyUpdate " + dev(device) + " tx=" + phy(txPhy) + " rx=" + phy(rxPhy)
                    + " status=" + gattStatus(status));
        }

        @Override
        public void onPhyRead(BluetoothDevice device, int txPhy, int rxPhy, int status) {
            log("onPhyRead " + dev(device) + " tx=" + phy(txPhy) + " rx=" + phy(rxPhy)
                    + " status=" + gattStatus(status));
        }

        @Override
        public void onCharacteristicReadRequest(BluetoothDevice device, int requestId, int offset,
                BluetoothGattCharacteristic characteristic) {
            boolean ok = server.sendResponse(device, requestId, BluetoothGatt.GATT_READ_NOT_PERMITTED, offset, null);
            log("onCharacteristicReadRequest " + dev(device) + " char=" + shortUuid(characteristic.getUuid())
                    + " req=" + requestId + " offset=" + offset + " -> READ_NOT_PERMITTED sendResponse=" + ok);
        }

        @Override
        public void onCharacteristicWriteRequest(BluetoothDevice device, int requestId,
                BluetoothGattCharacteristic characteristic, boolean preparedWrite,
                boolean responseNeeded, int offset, byte[] value) {
            boolean noisy = isNoisyBurstPacket(value);
            String head = "⇐ WRITE " + dev(device) + " char=" + shortUuid(characteristic.getUuid())
                    + " req=" + requestId + (responseNeeded ? " with-response" : " no-response")
                    + (preparedWrite ? " PREPARED offset=" + offset : "")
                    + " len=" + len(value) + " " + describe(value) + " hex=" + hex(value, 48);
            if (!Proto.RX.equals(characteristic.getUuid())) {
                log(head);
                if (responseNeeded) {
                    boolean ok = server.sendResponse(device, requestId, BluetoothGatt.GATT_WRITE_NOT_PERMITTED, offset, null);
                    log("  -> WRITE_NOT_PERMITTED (not the RX characteristic) sendResponse=" + ok);
                }
                return;
            }
            if (noisy) traceOnly(head); else log(head);
            if (preparedWrite) { // long write: buffer until onExecuteWrite
                synchronized (prepBuf) {
                    prepBuf.write(value, 0, value.length);
                }
                if (responseNeeded) {
                    boolean ok = server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value);
                    log("  -> prepared, buffered; sendResponse=" + ok);
                }
                return;
            }
            if (responseNeeded) {
                boolean ok = server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null);
                if (noisy) traceOnly("  -> sendResponse=" + ok); else log("  -> sendResponse(SUCCESS)=" + ok);
            }
            handleFrame(device, value);
        }

        @Override
        public void onExecuteWrite(BluetoothDevice device, int requestId, boolean execute) {
            byte[] frame;
            synchronized (prepBuf) {
                frame = prepBuf.toByteArray();
                prepBuf.reset();
            }
            boolean ok = server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null);
            log("onExecuteWrite " + dev(device) + " req=" + requestId + " execute=" + execute
                    + " buffered=" + frame.length + " B sendResponse=" + ok);
            if (execute && frame.length > 0) handleFrame(device, frame);
        }

        @Override
        public void onDescriptorWriteRequest(BluetoothDevice device, int requestId,
                BluetoothGattDescriptor descriptor, boolean preparedWrite, boolean responseNeeded,
                int offset, byte[] value) {
            log("⇐ DESC WRITE " + dev(device) + " desc=" + shortUuid(descriptor.getUuid())
                    + " of char=" + shortUuid(descriptor.getCharacteristic().getUuid())
                    + " req=" + requestId + " responseNeeded=" + responseNeeded
                    + " prepared=" + preparedWrite + " value=" + hex(value, 8));
            if (Proto.CCCD.equals(descriptor.getUuid())) {
                boolean on = value != null && value.length > 0 && (value[0] & 0x03) != 0;
                synchronized (BleServer.this) {
                    subscribedBy.put(device.getAddress(), on);
                }
                if (device.equals(peer)) stats.subscribed = on;
                String kind = value != null && value.length > 0
                        ? ((value[0] & 1) != 0 ? "NOTIFY" : (value[0] & 2) != 0 ? "INDICATE" : "OFF") : "?";
                log("  CCCD -> " + kind + " for " + device.getAddress());
            }
            if (responseNeeded) {
                boolean ok = server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null);
                log("  -> sendResponse(SUCCESS)=" + ok);
            }
        }

        @Override
        public void onDescriptorReadRequest(BluetoothDevice device, int requestId, int offset,
                BluetoothGattDescriptor descriptor) {
            boolean sub;
            synchronized (BleServer.this) {
                sub = Boolean.TRUE.equals(subscribedBy.get(device.getAddress()));
            }
            byte[] v = sub ? BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    : BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE;
            boolean ok = server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, v);
            log("⇐ DESC READ " + dev(device) + " desc=" + shortUuid(descriptor.getUuid())
                    + " -> " + hex(v, 8) + " sendResponse=" + ok);
        }

        @Override
        public void onNotificationSent(BluetoothDevice device, int status) {
            Out done;
            synchronized (BleServer.this) {
                done = inFlight;
                inFlight = null;
            }
            String ms = done == null ? "?" : String.valueOf((System.nanoTime() - done.sentNs) / 1_000_000L);
            String what = done == null ? "(nothing in flight)" : done.what;
            if (status == BluetoothGatt.GATT_SUCCESS) {
                stats.repliesConfirmed++;
                log("⇒ onNotificationSent " + dev(device) + " " + what + " status=SUCCESS after " + ms
                        + " ms: handed to the radio");
            } else {
                stats.repliesFailed++;
                log("⇒ onNotificationSent " + dev(device) + " " + what + " status=" + gattStatus(status)
                        + " after " + ms + " ms: NOT sent");
            }
            pump();
        }
    };

    // ---------------------------------------------------------------- protocol

    private synchronized void handleFrame(BluetoothDevice device, byte[] v) {
        stats.frames++;
        stats.bytes += v.length;
        if (v.length == 0) {
            log("  empty frame ignored");
            return;
        }
        ByteBuffer b = ByteBuffer.wrap(v).order(ByteOrder.LITTLE_ENDIAN);
        int op = b.get() & 0xff;
        switch (op) {
            case Proto.OP_TEXT:
                textBuf.write(v, 1, v.length - 1);
                log("  TEXT chunk " + (v.length - 1) + " B, buffered " + textBuf.size() + " B so far");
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
                log("  TEXT complete " + t.length + " B crc32=" + String.format("%08x", crc.getValue()) + ": "
                        + (s.length() > 300 ? s.substring(0, 300) + "…" : s));
                send(device, "TEXT_ACK", ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN)
                        .put((byte) Proto.OP_TEXT_ACK).putInt(t.length).putInt((int) crc.getValue()).array());
                break;
            }
            case Proto.OP_PING: {
                stats.pings++;
                byte[] pong = v.clone();
                pong[0] = (byte) Proto.OP_PONG;
                log("  PING payload=" + hex(java.util.Arrays.copyOfRange(v, 1, v.length), 16));
                send(device, "PONG", pong);
                break;
            }
            case Proto.OP_BURST_START:
                if (v.length < 7) {
                    log("  BURST_START too short (" + v.length + " B), ignored");
                    break;
                }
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
                log("  BURST start: " + burstExpected + " × " + burstSize + " B");
                break;
            case Proto.OP_BURST_PKT: {
                if (v.length < 5) {
                    burstCorrupt++;
                    log("  BURST packet too short (" + v.length + " B)");
                    break;
                }
                long now = System.nanoTime();
                if (burstFirstNs == 0) burstFirstNs = now;
                burstLastNs = now;
                int seq = b.getInt();
                burstBytes += v.length;
                if (seq < 0 || seq >= Math.max(burstExpected, 1) * 4) {
                    burstCorrupt++;
                    log("  BURST seq " + seq + " out of range");
                    break;
                }
                if (burstSeen.get(seq)) {
                    burstDup++;
                    log("  BURST seq " + seq + " duplicate");
                    break;
                }
                burstSeen.set(seq);
                if (seq != burstLastSeq + 1) {
                    burstOoo++;
                    log("  BURST seq " + seq + " out of order (previous " + burstLastSeq + ")");
                }
                burstLastSeq = seq;
                for (int i = 5; i < v.length; i++) {
                    if (v[i] != (byte) (seq + i)) {
                        burstCorrupt++;
                        log("  BURST seq " + seq + " corrupt at byte " + i);
                        break;
                    }
                }
                int got = burstSeen.cardinality();
                stats.burstReceived = got;
                if (got % 100 == 0) log("  BURST progress " + got + "/" + burstExpected);
                break;
            }
            case Proto.OP_BURST_END: {
                int received = burstSeen.cardinality();
                long elapsedMs = burstFirstNs == 0 ? 0 : (burstLastNs - burstFirstNs) / 1_000_000L;
                double kbps = elapsedMs > 0 ? burstBytes / 1024.0 / (elapsedMs / 1000.0) : 0;
                String summary = String.format(Locale.US,
                        "%d/%d received, %d lost, %d corrupt, %d out-of-order, %d dup · %.1f KB/s",
                        received, burstExpected, Math.max(0, burstExpected - received), burstCorrupt,
                        burstOoo, burstDup, kbps);
                if (received < burstExpected) {
                    StringBuilder missing = new StringBuilder();
                    int shown = 0;
                    for (int i = burstSeen.nextClearBit(0); i < burstExpected && shown < 20;
                            i = burstSeen.nextClearBit(i + 1), shown++) {
                        missing.append(i).append(' ');
                    }
                    log("  BURST missing seq (first 20): " + missing);
                }
                stats.bursting = false;
                stats.lastBurst = summary;
                log("  BURST end: " + summary);
                send(device, "BURST_REPORT", ByteBuffer.allocate(29).order(ByteOrder.LITTLE_ENDIAN)
                        .put((byte) Proto.OP_BURST_REPORT)
                        .putInt(received).putInt(burstExpected).putInt(burstCorrupt)
                        .putInt(burstOoo).putInt(burstDup).putInt((int) burstBytes).putInt((int) elapsedMs)
                        .array());
                break;
            }
            default:
                log("  unknown opcode 0x" + Integer.toHexString(op));
        }
    }

    // ---------------------------------------------------------------- notifications

    /**
     * Replies always go out, to the device that sent the frame, even without a CCCD write:
     * macOS skips that write on bonded links or when another app on the Mac already subscribed.
     */
    private void send(BluetoothDevice to, String what, byte[] frame) {
        int mtu = mtuBy.getOrDefault(to.getAddress(), 23);
        if (frame.length > mtu - 3) {
            log("  reply " + what + " is " + frame.length + " B but MTU " + mtu + " allows " + (mtu - 3)
                    + " B: truncating");
            frame = java.util.Arrays.copyOf(frame, mtu - 3);
        }
        boolean sub;
        int queued;
        synchronized (this) {
            sub = Boolean.TRUE.equals(subscribedBy.get(to.getAddress()));
            outbox.add(new Out(to, frame, what));
            queued = outbox.size();
        }
        stats.repliesQueued++;
        log("  queue reply " + what + " -> " + to.getAddress() + " len=" + frame.length + " hex=" + hex(frame, 32)
                + " subscribed=" + sub + " queue=" + queued);
        pump();
    }

    private void pump() {
        Out next;
        long seq;
        synchronized (this) {
            if (inFlight != null || outbox.isEmpty() || server == null) return;
            next = outbox.poll();
            next.sentNs = System.nanoTime();
            inFlight = next;
            seq = ++inFlightSeq;
        }
        int rc = server.notifyCharacteristicChanged(next.to, tx, false, next.frame);
        log("⇒ NOTIFY " + dev(next.to) + " char=" + shortUuid(tx.getUuid()) + " " + next.what
                + " len=" + next.frame.length + " -> " + notifyRc(rc));
        if (rc != BluetoothStatusCodes.SUCCESS) {
            synchronized (this) {
                if (inFlight == next) inFlight = null;
            }
            stats.repliesFailed++;
            pump();
            return;
        }
        main.postDelayed(() -> {
            synchronized (BleServer.this) {
                if (inFlight != next || inFlightSeq != seq) return;
                inFlight = null;
            }
            stats.repliesFailed++;
            log("⇒ " + next.what + " STUCK: no onNotificationSent within 2 s; giving up on it");
            pump();
        }, 2000);
    }

    // ---------------------------------------------------------------- logging helpers

    private void log(String s) {
        listener.onLog(trace.line(s));
    }

    /** File only; keeps the screen readable during bursts. */
    private void traceOnly(String s) {
        trace.line(s);
    }

    private boolean isNoisyBurstPacket(byte[] v) {
        return v != null && v.length > 0 && (v[0] & 0xff) == Proto.OP_BURST_PKT;
    }

    private static int len(byte[] v) {
        return v == null ? 0 : v.length;
    }

    private static String describe(byte[] v) {
        if (v == null || v.length == 0) return "op=(empty)";
        switch (v[0] & 0xff) {
            case Proto.OP_TEXT: return "op=TEXT";
            case Proto.OP_TEXT_END: return "op=TEXT_END";
            case Proto.OP_PING: return "op=PING";
            case Proto.OP_BURST_START: return "op=BURST_START";
            case Proto.OP_BURST_PKT: return "op=BURST_PKT";
            case Proto.OP_BURST_END: return "op=BURST_END";
            default: return String.format("op=0x%02x?", v[0] & 0xff);
        }
    }

    static String hex(byte[] v, int max) {
        if (v == null) return "null";
        StringBuilder sb = new StringBuilder();
        int n = Math.min(v.length, max);
        for (int i = 0; i < n; i++) sb.append(String.format("%02x", v[i]));
        if (v.length > max) sb.append("…");
        return sb.toString();
    }

    private static String dev(BluetoothDevice d) {
        String name;
        try {
            name = d.getName();
        } catch (SecurityException e) {
            name = null;
        }
        String type;
        switch (d.getType()) {
            case BluetoothDevice.DEVICE_TYPE_CLASSIC: type = "classic"; break;
            case BluetoothDevice.DEVICE_TYPE_LE: type = "LE"; break;
            case BluetoothDevice.DEVICE_TYPE_DUAL: type = "dual"; break;
            default: type = "unknown";
        }
        String bond;
        switch (d.getBondState()) {
            case BluetoothDevice.BOND_BONDED: bond = "BONDED"; break;
            case BluetoothDevice.BOND_BONDING: bond = "bonding"; break;
            default: bond = "not-bonded";
        }
        return d.getAddress() + (name != null ? " \"" + name + "\"" : "") + " [" + type + ", " + bond + "]";
    }

    private static String shortUuid(UUID u) {
        String s = u.toString();
        if (s.endsWith("-0000-1000-8000-00805f9b34fb")) return s.substring(4, 8);
        if (u.equals(Proto.RX)) return "RX(…0002)";
        if (u.equals(Proto.TX)) return "TX(…0003)";
        if (u.equals(Proto.SERVICE)) return "SERVICE(…0001)";
        return s;
    }

    private static String props(int p) {
        StringBuilder sb = new StringBuilder();
        if ((p & BluetoothGattCharacteristic.PROPERTY_READ) != 0) sb.append("read ");
        if ((p & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) sb.append("write ");
        if ((p & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) sb.append("write-no-resp ");
        if ((p & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) sb.append("notify ");
        if ((p & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) sb.append("indicate ");
        return sb.toString().trim();
    }

    private static String connState(int s) {
        switch (s) {
            case BluetoothProfile.STATE_CONNECTED: return "CONNECTED";
            case BluetoothProfile.STATE_CONNECTING: return "CONNECTING";
            case BluetoothProfile.STATE_DISCONNECTING: return "DISCONNECTING";
            case BluetoothProfile.STATE_DISCONNECTED: return "DISCONNECTED";
            default: return String.valueOf(s);
        }
    }

    private static String gattStatus(int s) {
        switch (s) {
            case 0: return "0(SUCCESS)";
            case 8: return "8(CONN_TIMEOUT)";
            case 19: return "19(REMOTE_USER_TERMINATED)";
            case 22: return "22(LOCAL_HOST_TERMINATED)";
            case 34: return "34(LMP_RESPONSE_TIMEOUT)";
            case 62: return "62(FAILED_TO_ESTABLISH)";
            case 133: return "133(GATT_ERROR)";
            case 257: return "257(FAILURE)";
            default: return String.valueOf(s);
        }
    }

    private static String notifyRc(int rc) {
        switch (rc) {
            case BluetoothStatusCodes.SUCCESS: return "rc=SUCCESS (queued in stack)";
            case BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY: return "rc=" + rc + " (BUSY)";
            case BluetoothStatusCodes.ERROR_GATT_WRITE_NOT_ALLOWED: return "rc=" + rc + " (NOT_ALLOWED)";
            case BluetoothStatusCodes.ERROR_MISSING_BLUETOOTH_CONNECT_PERMISSION: return "rc=" + rc + " (NO_PERMISSION)";
            case BluetoothStatusCodes.ERROR_PROFILE_SERVICE_NOT_BOUND: return "rc=" + rc + " (SERVICE_NOT_BOUND)";
            default: return "rc=" + rc + " (FAILED)";
        }
    }

    private static String phy(int p) {
        switch (p) {
            case BluetoothDevice.PHY_LE_1M: return "1M";
            case BluetoothDevice.PHY_LE_2M: return "2M";
            case BluetoothDevice.PHY_LE_CODED: return "coded";
            default: return String.valueOf(p);
        }
    }

    private static String advError(int e) {
        switch (e) {
            case AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE: return e + " (DATA_TOO_LARGE)";
            case AdvertiseCallback.ADVERTISE_FAILED_TOO_MANY_ADVERTISERS: return e + " (TOO_MANY_ADVERTISERS)";
            case AdvertiseCallback.ADVERTISE_FAILED_ALREADY_STARTED: return e + " (ALREADY_STARTED)";
            case AdvertiseCallback.ADVERTISE_FAILED_INTERNAL_ERROR: return e + " (INTERNAL_ERROR)";
            case AdvertiseCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED: return e + " (FEATURE_UNSUPPORTED)";
            default: return String.valueOf(e);
        }
    }

    /** versionName without needing BuildConfig generation. */
    static final class BuildConfigInfo {
        static String version(Context c) {
            try {
                return "v" + c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
            } catch (Exception e) {
                return "v?";
            }
        }
    }
}
