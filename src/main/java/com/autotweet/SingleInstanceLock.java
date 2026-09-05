package com.autotweet;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Optional;

final class SingleInstanceLock implements AutoCloseable {

    private static final String LOCK_FILE_NAME = "AutoTweetWork.lock";

    private final Path path;
    private final FileChannel channel;
    private final FileLock lock;

    private SingleInstanceLock(Path path, FileChannel channel, FileLock lock) {
        this.path = path;
        this.channel = channel;
        this.lock = lock;
    }

    static SingleInstanceLock acquireGlobal() throws IOException, AlreadyRunningException {
        Path lockPath = Path.of(System.getProperty("java.io.tmpdir"), LOCK_FILE_NAME);
        Optional<SingleInstanceLock> acquired = tryAcquire(lockPath);
        if (acquired.isEmpty()) {
            throw new AlreadyRunningException("[Startup] AutoTweetWork is already running. lock=" + lockPath);
        }
        return acquired.get();
    }

    static Optional<SingleInstanceLock> tryAcquire(Path lockPath) throws IOException {
        Path parent = lockPath.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        FileChannel channel = FileChannel.open(lockPath,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE);
        try {
            FileLock lock = channel.tryLock();
            if (lock == null) {
                channel.close();
                return Optional.empty();
            }

            writeOwnerInfo(channel);
            return Optional.of(new SingleInstanceLock(lockPath, channel, lock));
        } catch (OverlappingFileLockException e) {
            channel.close();
            return Optional.empty();
        } catch (IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
    }

    Path path() {
        return path;
    }

    @Override
    public void close() throws IOException {
        try {
            lock.release();
        } finally {
            channel.close();
        }
    }

    private static void writeOwnerInfo(FileChannel channel) throws IOException {
        String content = "pid=" + ProcessHandle.current().pid()
                + System.lineSeparator()
                + "startedAt=" + Instant.now()
                + System.lineSeparator();
        channel.truncate(0);
        channel.write(ByteBuffer.wrap(content.getBytes(StandardCharsets.UTF_8)));
        channel.force(true);
    }

    static final class AlreadyRunningException extends Exception {
        AlreadyRunningException(String message) {
            super(message);
        }
    }
}
