package com.srmcem.fam;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * Shared condition for tests that need a real Redis on localhost:6379.
 *
 * <p>Used with JUnit's {@code @EnabledIf} / {@code @DisabledIf} so the suite stays green on
 * a machine without Redis, while still failing loudly when Redis is present but broken.
 */
public final class RedisAvailable {

    private RedisAvailable() {}

    public static boolean isReachable() {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("localhost", 6379), 500);
            return true;
        } catch (IOException e) {
            return false;
        }
    }
}
