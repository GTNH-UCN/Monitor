package dev.ruikoto.gtnhmonitor.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.Arrays;
import java.util.Random;

import org.junit.jupiter.api.Test;

class RecipeCodecTest {

    @Test
    void losslessForVariableIntervalsSameMillisecondsAndInterleavedSequences() throws IOException {
        Random random = new Random(41);
        RecipeCodec.Point[] input = new RecipeCodec.Point[RecipeCodec.MAX_ENTRIES];
        long at = 1797245376000L;
        long tick = 100000000;
        long sequence = 1L << 50;
        for (int i = 0; i < input.length; i++) {
            at += i % 2 == 0 ? 0 : random.nextInt(1000);
            tick += random.nextInt(20);
            sequence += random.nextInt(10000) + 1;
            input[i] = new RecipeCodec.Point(at, tick, sequence);
        }
        byte[] encoded = RecipeCodec.encode(input, input.length);
        RecipeCodec.Point[] decoded = RecipeCodec.decode(encoded, input.length);
        for (int i = 0; i < input.length; i++) {
            assertEquals(input[i].at, decoded[i].at);
            assertEquals(input[i].sequence, decoded[i].sequence);
            assertEquals(input[i].tick, decoded[i].tick);
        }
        assertThrows(IOException.class, () -> RecipeCodec.decode(encoded, input.length - 1));
        assertThrows(IOException.class, () -> RecipeCodec.decode(Arrays.copyOf(encoded, encoded.length - 1), input.length));
        encoded[encoded.length / 2] ^= 1;
        assertThrows(IOException.class, () -> RecipeCodec.decode(encoded, input.length));
    }

    @Test
    void incrementalAppendMatchesFullEncodingAcrossVarintBoundariesAndCacheMisses() throws IOException {
        RecipeCodec.Point[] points = new RecipeCodec.Point[RecipeCodec.MAX_ENTRIES];
        RecipeCodec.Tail tail = null;
        long time = 0, tick = 1, sequence = 0;
        for (int i = 0; i < points.length; i++) {
            time += i < 320 ? 100 : i % 5;
            tick += i < 320 ? 2 : i % 4;
            sequence += i < 320 ? 9 : 1 + i % 11;
            points[i] = new RecipeCodec.Point(time, tick, sequence);
        }
        int offset = 0;
        for (int end : new int[] {1, 2, 127, 128, 129, 258, 450, 451, 1024}) {
            byte[] old = tail == null ? null : tail.bytes.clone();
            RecipeCodec.Tail next = RecipeCodec.append(tail, Arrays.copyOfRange(points, offset, end), end - offset);
            if (tail != null) assertArrayEquals(old, tail.bytes);
            assertArrayEquals(RecipeCodec.encode(points, end), next.bytes);
            tail = end % 2 == 0 ? RecipeCodec.tail(next.bytes, end) : next;
            offset = end;
        }
        RecipeCodec.Buffer buffer = new RecipeCodec.Buffer();
        buffer.decode(tail.bytes, points.length);
        for (int i = 0; i < points.length; i++) {
            assertEquals(points[i].at, buffer.times[i]);
            assertEquals(points[i].sequence, buffer.sequences[i]);
        }
    }

    @Test
    void identicalIntervalsAreEncodedAsOneRun() throws IOException {
        RecipeCodec.Point[] input = new RecipeCodec.Point[1024];
        for (int i = 0; i < input.length; i++) input[i] = new RecipeCodec.Point(i * 100L, i * 2L, 9L * i + 1);
        byte[] data = RecipeCodec.encode(input, input.length);
        assertTrue(data.length < 32);
        assertEquals(102300, RecipeCodec.decode(data, 1024)[1023].at);
    }
}
