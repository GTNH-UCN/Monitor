package dev.ruikoto.gtnhmonitor.storage;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.zip.CRC32;

/** 编码每次提交的毫秒时间、游戏 tick 和运行序号。块内按提交序排列，跨块不共享解码状态。 */
final class RecipeCodec {

    static final int MAX_ENTRIES = 1024;
    static final int MAX_BYTES = 32768;
    private static final int VERSION = 1;
    private static final int HEADER = 5;
    private static final int CHECKSUM = 4;

    private RecipeCodec() {}

    static final class Point {

        final long at;
        final long tick;
        final long sequence;

        Point(long at, long tick, long sequence) {
            this.at = at;
            this.tick = tick;
            this.sequence = sequence;
        }
    }

    static byte[] encode(Point[] points, int count) {
        return append(null, points, count).bytes;
    }

    /** 原始字节和末游程的不可变状态。可在提交成功后复用，追加时不改动原块。 */
    static final class Tail {
        final byte[] bytes;
        final int count, offset, repeat;
        final Point last;
        final long dt, dg, ds;

        Tail(byte[] bytes, int count, int offset, int repeat, Point last, long dt, long dg, long ds) {
            this.bytes = bytes;
            this.count = count;
            this.offset = offset;
            this.repeat = repeat;
            this.last = last;
            this.dt = dt;
            this.dg = dg;
            this.ds = ds;
        }
    }

    static Tail append(Tail previous, Point[] points, int added) {
        int count = added + (previous == null ? 0 : previous.count);
        if (added < 1 || count > MAX_ENTRIES) throw new IllegalArgumentException("加工块长度无效");
        int prefix = previous == null ? 0 : previous.bytes.length - CHECKSUM;
        ByteArrayOutputStream out = new ByteArrayOutputStream(prefix + 32 + added * 4);
        long dt = 0, dg = 0, ds = 0;
        int start = 1, offset = 0, repeat = 0;
        if (previous == null) {
            out.write(VERSION);
            for (int i = 1; i < HEADER; i++) out.write(0);
            write(out, points[0].at);
            write(out, points[0].tick);
            write(out, points[0].sequence);
        } else {
            dt = previous.dt;
            dg = previous.dg;
            ds = previous.ds;
            start = 0;
            // 只有末游程长度会变化，包括重复次数跨越单字节上限的情况。
            if (previous.repeat > 0) {
                Point last = previous.last;
                while (start < added && points[start].at - last.at == dt && points[start].tick - last.tick == dg
                    && points[start].sequence - last.sequence == ds) last = points[start++];
            }
            if (start == 0) out.write(previous.bytes, 0, prefix);
            else {
                offset = previous.offset;
                repeat = previous.repeat + start;
                out.write(previous.bytes, 0, offset);
                write(out, repeat);
                int deltas = offset;
                while (previous.bytes[deltas++] < 0) {
                    // 跳过原重复次数的变长整数，余下三个差分原样复制。
                }
                out.write(previous.bytes, deltas, prefix - deltas);
            }
        }
        for (int i = start; i < added;) {
            Point last = i == 0 ? previous.last : points[i - 1];
            long time = points[i].at - last.at;
            long game = points[i].tick - last.tick;
            long seq = points[i].sequence - last.sequence;
            // 连续相同的三元间隔共用一份二阶差分，TPS 波动时仍逐次保留真实变化。
            int next = i + 1;
            while (next < added && points[next].at - points[next - 1].at == time
                && points[next].tick - points[next - 1].tick == game
                && points[next].sequence - points[next - 1].sequence == seq) next++;
            offset = out.size();
            repeat = next - i;
            write(out, repeat);
            write(out, zigzag(time - dt));
            write(out, zigzag(game - dg));
            write(out, zigzag(seq - ds));
            dt = time;
            dg = game;
            ds = seq;
            i = next;
        }
        for (int i = 0; i < CHECKSUM; i++) out.write(0);
        byte[] bytes = out.toByteArray();
        bytes[1] = (byte) (count >>> 8);
        bytes[2] = (byte) count;
        bytes[3] = (byte) (bytes.length >>> 8);
        bytes[4] = (byte) bytes.length;
        long sum = checksum(bytes);
        for (int i = 0; i < CHECKSUM; i++) bytes[bytes.length - 1 - i] = (byte) (sum >>> (8 * i));
        return new Tail(bytes, count, offset, repeat, points[added - 1], dt, dg, ds);
    }

    private static long zigzag(long n) {
        return (n << 1) ^ (n >> 63);
    }

    private static void write(ByteArrayOutputStream out, long n) {
        while ((n & ~127L) != 0) {
            out.write((int) (128 | (n & 127)));
            n >>>= 7;
        }
        out.write((int) n);
    }

    private static long checksum(byte[] bytes) {
        CRC32 crc = new CRC32();
        crc.update(bytes, 0, bytes.length - CHECKSUM);
        return crc.getValue();
    }

    static void verify(byte[] bytes, int count) throws IOException {
        if (bytes == null || bytes.length < HEADER + CHECKSUM + 3 || bytes.length > MAX_BYTES
            || bytes[0] != VERSION || count < 1 || count > MAX_ENTRIES
            || ((bytes[1] & 255) << 8 | (bytes[2] & 255)) != count
            || ((bytes[3] & 255) << 8 | (bytes[4] & 255)) != bytes.length) {
            throw new IOException("加工块版本或长度无效");
        }
        long sum = 0;
        for (int i = bytes.length - CHECKSUM; i < bytes.length; i++) sum = (sum << 8) | (bytes[i] & 255);
        if (checksum(bytes) != sum) throw new IOException("加工块校验失败");
    }

    static Point[] decode(byte[] bytes, int count) throws IOException {
        verify(bytes, count);
        Point[] points = new Point[count];
        scan(bytes, count, points, null);
        return points;
    }

    /** 逐次查询只用时间和序号。每次查询独享一个缓冲区，所有块复用。 */
    static final class Buffer {
        long[] times = new long[0];
        long[] sequences = new long[0];

        void decode(byte[] bytes, int count) throws IOException {
            verify(bytes, count);
            if (times.length < count) {
                int capacity = Math.min(MAX_ENTRIES, Math.max(count, times.length * 2));
                times = new long[capacity];
                sequences = new long[capacity];
            }
            scan(bytes, count, null, this);
        }
    }

    static Tail tail(byte[] bytes, int count) throws IOException {
        verify(bytes, count);
        return scan(bytes, count, null, null);
    }

    private static Tail scan(byte[] bytes, int count, Point[] points, Buffer buffer) throws IOException {
        Reader in = new Reader(bytes);
        long at = in.read(), tick = in.read(), sequence = in.read();
        if (at < 0 || tick < 0 || sequence < 0) throw new IOException("加工块起始值无效");
        if (points != null) points[0] = new Point(at, tick, sequence);
        if (buffer != null) {
            buffer.times[0] = at;
            buffer.sequences[0] = sequence;
        }
        long dt = 0, dg = 0, ds = 0;
        int offset = 0, length = 0;
        for (int i = 1; i < count;) {
            offset = in.index;
            long repeat = in.read();
            if (repeat <= 0 || repeat > count - i) throw new IOException("加工块重复次数无效");
            length = (int) repeat;
            dt += in.signed();
            dg += in.signed();
            ds += in.signed();
            for (int j = 0; j < repeat; j++) {
                if (dt < 0 || ds <= 0 || at + dt < 0 || tick + dg < 0 || sequence + ds < 0) {
                    throw new IOException("加工块时间或序号无效");
                }
                at += dt;
                tick += dg;
                sequence += ds;
                if (points != null) points[i] = new Point(at, tick, sequence);
                if (buffer != null) {
                    buffer.times[i] = at;
                    buffer.sequences[i] = sequence;
                }
                i++;
            }
        }
        if (in.index != bytes.length - CHECKSUM) throw new IOException("加工块含多余字节");
        return points == null && buffer == null
            ? new Tail(bytes, count, offset, length, new Point(at, tick, sequence), dt, dg, ds) : null;
    }

    private static final class Reader {

        final byte[] bytes;
        int index = HEADER;

        Reader(byte[] bytes) {
            this.bytes = bytes;
        }

        long signed() throws IOException {
            long n = read();
            return (n >>> 1) ^ -(n & 1);
        }

        long read() throws IOException {
            long value = 0;
            for (int shift = 0; shift <= 63; shift += 7) {
                if (index >= bytes.length - CHECKSUM) throw new IOException("加工块提前结束");
                int next = bytes[index++] & 255;
                if (shift == 63 && next > 1) throw new IOException("加工块整数溢出");
                value |= (long) (next & 127) << shift;
                if ((next & 128) == 0) return value;
            }
            throw new IOException("加工块整数无效");
        }
    }
}
