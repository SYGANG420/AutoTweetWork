package com.autotweet;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class SingleInstanceLockTest {

    @TempDir
    Path tempDir;

    @Test
    void secondAcquireFailsWhileFirstLockIsHeld() throws Exception {
        Path lockPath = tempDir.resolve("autotweet.lock");

        try (SingleInstanceLock first = SingleInstanceLock.tryAcquire(lockPath).orElseThrow()) {
            Optional<SingleInstanceLock> second = SingleInstanceLock.tryAcquire(lockPath);

            assertTrue(second.isEmpty());
        }
    }

    @Test
    void lockCanBeAcquiredAgainAfterRelease() throws Exception {
        Path lockPath = tempDir.resolve("autotweet.lock");

        try (SingleInstanceLock first = SingleInstanceLock.tryAcquire(lockPath).orElseThrow()) {
            assertNotNull(first.path());
        }

        try (SingleInstanceLock second = SingleInstanceLock.tryAcquire(lockPath).orElseThrow()) {
            assertEquals(lockPath, second.path());
        }
    }
}
