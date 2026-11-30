package com.ktaolab.airwire;

import java.util.UUID;

/**
 * Wire protocol shared with mac/airwire.py. Every GATT write / notification is
 * one frame: [1-byte opcode][payload], integers little-endian.
 */
final class Proto {
    private Proto() {}

    static final UUID SERVICE = UUID.fromString("25d40001-dd51-4817-bfa7-f1e37516228a");
    /** Mac -> phone. Write and write-without-response. */
    static final UUID RX = UUID.fromString("25d40002-dd51-4817-bfa7-f1e37516228a");
    /** Phone -> Mac. Notify. */
    static final UUID TX = UUID.fromString("25d40003-dd51-4817-bfa7-f1e37516228a");
    static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    // Mac -> phone
    static final int OP_TEXT = 0x01;        // utf-8 chunk, more follows
    static final int OP_TEXT_END = 0x11;    // last utf-8 chunk (may be empty)
    static final int OP_PING = 0x02;        // opaque payload, echoed back
    static final int OP_BURST_START = 0x03; // u32 count, u16 packet size
    static final int OP_BURST_PKT = 0x04;   // u32 seq, then byte[i] = (seq + i) & 0xff
    static final int OP_BURST_END = 0x05;

    // Phone -> Mac
    static final int OP_TEXT_ACK = 0x81;     // u32 length, u32 crc32
    static final int OP_PONG = 0x82;         // echoed ping payload
    static final int OP_BURST_REPORT = 0x85; // u32 received, expected, corrupt, out_of_order, duplicates, bytes, elapsed_ms
}
