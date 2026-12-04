package com.hai.helium.exec;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * 读取 Linux 内核 {@code /proc/sys/kernel/random/boot_id}，用于整机重启边界证明。
 */
public final class BootIdReader {

    private static final String BOOT_ID_PATH = "/proc/sys/kernel/random/boot_id";

    private BootIdReader() {
    }

    public static String read() {
        File f = new File(BOOT_ID_PATH);
        if (!f.isFile() || !f.canRead()) {
            return null;
        }
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
            String line = br.readLine();
            if (line == null) {
                return null;
            }
            String trimmed = line.trim();
            return trimmed.isEmpty() ? null : trimmed;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static boolean hasRebooted(String dispatchBootId, String currentBootId) {
        return dispatchBootId != null && !dispatchBootId.isEmpty()
                && currentBootId != null && !currentBootId.isEmpty()
                && !dispatchBootId.equals(currentBootId);
    }
}
