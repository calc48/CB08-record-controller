package com.cb08.recordcard;

/**
 * 流式帧解析器：把 BLE Notify 的分片字节还原为完整协议帧。
 * 一个通知可能含半帧，也可能含多帧，按 LEN 跨通知重组。
 * AE22 与 AE23 必须各自持有独立实例，避免两个通知特征的字节交织破坏半帧。
 */
public class FrameParser {

    public interface Sink {
        /** 收到一个 CRC 校验通过的帧，payload = DATA（含 TYPE/CMD） */
        void onFrame(byte[] payload);

        /** 收到一个 CRC 校验失败的帧（已丢弃） */
        void onBadFrame(byte[] raw, int crcGot, int crcCalc);
    }

    private byte[] buf = new byte[4096];
    private int len = 0;
    private int badCount = 0;

    public int getBadCount() {
        return badCount;
    }

    /**
     * 重置缓冲。必须与 {@link #feed} 互斥：connect() 在主线程 reset 的同时，
     * binder 线程可能正在 feed 在途通知，非同步会让半帧状态被撕开（FIX-7）。
     */
    public synchronized void reset() {
        len = 0;
        badCount = 0;
    }

    public synchronized void feed(byte[] data, int offset, int count, Sink sink) {
        if (data == null || count <= 0) {
            return;
        }
        ensure(len + count);
        System.arraycopy(data, offset, buf, len, count);
        len += count;
        parse(sink);
    }

    public void feed(byte[] data, Sink sink) {
        if (data == null) {
            return;
        }
        feed(data, 0, data.length, sink);
    }

    private void ensure(int cap) {
        if (cap <= buf.length) {
            return;
        }
        int newCap = buf.length;
        while (newCap < cap) {
            newCap <<= 1;
        }
        byte[] nb = new byte[newCap];
        System.arraycopy(buf, 0, nb, 0, len);
        buf = nb;
    }

    /** 丢弃最前面 1 字节并重新同步（用于错误帧 / 无效帧头） */
    private void dropOne() {
        if (len > 0) {
            System.arraycopy(buf, 1, buf, 0, len - 1);
            len--;
        }
    }

    private void parse(Sink sink) {
        while (true) {
            // 1. 同步 MAGIC
            int magic = -1;
            for (int i = 0; i < len; i++) {
                if ((buf[i] & 0xFF) == Protocol.MAGIC) {
                    magic = i;
                    break;
                }
            }
            if (magic < 0) {
                len = 0;
                return;
            }
            if (magic > 0) {
                System.arraycopy(buf, magic, buf, 0, len - magic);
                len -= magic;
            }

            // 2. 帧头是否完整
            if (len < Protocol.HEADER_LEN) {
                return;
            }

            int payloadLen = (buf[4] & 0xFF) | ((buf[5] & 0xFF) << 8);
            if (payloadLen <= 0 || payloadLen > Protocol.MAX_PAYLOAD) {
                // 长度非法，说明这是数据里的 0x5A，继续向后同步
                dropOne();
                continue;
            }

            int total = Protocol.HEADER_LEN + payloadLen;
            if (len < total) {
                return; // 等待后续分片
            }

            // 3. CRC 校验：LEN(2B) + DATA
            int crcGot = (buf[2] & 0xFF) | ((buf[3] & 0xFF) << 8);
            int crcCalc = Protocol.crc16(buf, 4, 2 + payloadLen);
            if (crcGot != crcCalc) {
                badCount++;
                if (sink != null) {
                    byte[] raw = new byte[total];
                    System.arraycopy(buf, 0, raw, 0, total);
                    sink.onBadFrame(raw, crcGot, crcCalc);
                }
                // 只丢 1 字节重新找 MAGIC，不要按（可能被噪声改大的）LEN 整段丢弃，
                // 否则会连带吞掉缓冲区里后续的好帧（M-13）
                dropOne();
                continue;
            }

            byte[] payload = new byte[payloadLen];
            System.arraycopy(buf, Protocol.HEADER_LEN, payload, 0, payloadLen);
            System.arraycopy(buf, total, buf, 0, len - total);
            len -= total;

            if (sink != null) {
                sink.onFrame(payload);
            }
        }
    }
}
