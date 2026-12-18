package dev.ruikoto.gtnhplatform.simulator.ae;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

/** 本机模拟器的消费日志。只在已新建的隔离目录运行。 */
final class LeaseJournal {

    enum Status {
        ABSENT, CONSUMED, RECEIPT, COMPLETED, STORED, CONFLICT
    }

    record Reconciliation(Status status, String craftingId) {}

    private static final int MAX_BYTES = 4096;
    private final Path directory;

    LeaseJournal(Path directory) throws IOException {
        this.directory = directory.toRealPath();
        if (!Files.isDirectory(this.directory)) {
            throw new IOException("需要已存在的模拟器日志目录");
        }
    }

    Reconciliation query(UUID order, String claim) throws IOException {
        String trueClaim = read(entry(order, ".claim"));
        if (trueClaim == null) {
            return new Reconciliation(Status.ABSENT, null);
        }
        if (!trueClaim.endsWith("\n")) {
            // 写入中断后仍视为曾消费，保留待核对状态。
            return new Reconciliation(Status.CONSUMED, null);
        }
        if (!trueClaim.equals(claim + "\n")) {
            return new Reconciliation(Status.CONFLICT, null);
        }
        String receipt = read(entry(order, ".receipt"));
        if (receipt != null && receipt.matches("sim-[0-9a-f-]{36}\\n")) {
            Status state = Status.RECEIPT;
            if (receipt.equals(read(entry(order, ".completed")))) {
                state = receipt.equals(read(entry(order, ".stored"))) ? Status.STORED : Status.COMPLETED;
            }
            return new Reconciliation(state, receipt.stripTrailing());
        }
        return new Reconciliation(Status.CONSUMED, null);
    }

    boolean consume(UUID order, String claim) throws IOException {
        try {
            writeNew(entry(order, ".claim"), claim + "\n");
            return true;
        } catch (FileAlreadyExistsException prior) {
            return false;
        }
    }

    void accept(UUID order, String craftingId) throws IOException {
        writeNew(entry(order, ".receipt"), craftingId + "\n");
    }

    void observe(UUID order, String craftingId, boolean stored) throws IOException {
        Path observation = entry(order, stored ? ".stored" : ".completed");
        try {
            writeNew(observation, craftingId + "\n");
        } catch (FileAlreadyExistsException previous) {
            if (!(craftingId + "\n").equals(read(observation))) {
                throw new IOException("模拟器作业记录冲突");
            }
        }
    }

    private Path entry(UUID order, String suffix) {
        return directory.resolve(order + suffix);
    }

    private static String read(Path path) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            ByteBuffer buffer = ByteBuffer.allocate(MAX_BYTES + 1);
            while (buffer.hasRemaining() && channel.read(buffer) != -1) {
                // 继续读取直到内容完整或达到上限。
            }
            if (buffer.position() > MAX_BYTES) {
                throw new IOException("模拟器日志记录超过上限");
            }
            return new String(buffer.array(), 0, buffer.position(), StandardCharsets.UTF_8);
        } catch (NoSuchFileException missing) {
            return null;
        }
    }

    private void writeNew(Path path, String text) throws IOException {
        ByteBuffer bytes = StandardCharsets.UTF_8.encode(text);
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW)) {
            while (bytes.hasRemaining()) {
                channel.write(bytes);
            }
            channel.force(true);
        }
        try (FileChannel parent = FileChannel.open(directory, StandardOpenOption.READ)) {
            parent.force(true);
        }
    }
}
