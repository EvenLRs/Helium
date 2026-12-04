package com.hai.helium.shortcut;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Objects;
import java.util.Set;

/**
 * 冻结前图标缓存（T4.9 / A-T17）：键为 {@code pkg@userId}，原子写入，启动清扫孤儿文件。
 */
public final class IconCache {

    public static final int ICON_SIZE_PX = 96;
    public static final String DIR_NAME = "icons";

    private final File dir;

    public IconCache(File iconsDir) {
        this.dir = Objects.requireNonNull(iconsDir, "iconsDir");
    }

    public static IconCache inFilesDir(File filesDir) {
        return new IconCache(new File(filesDir, DIR_NAME));
    }

    public static String keyFor(String pkg, int userId) {
        return pkg + "@" + userId;
    }

    public File fileFor(String pkg, int userId) {
        return new File(dir, keyFor(pkg, userId) + ".png");
    }

    /** 原子写入 PNG 字节；失败时不留半截文件。 */
    public boolean putBytes(String pkg, int userId, byte[] pngBytes) {
        if (pkg == null || pkg.isEmpty() || pngBytes == null || pngBytes.length == 0) {
            return false;
        }
        if (!dir.exists() && !dir.mkdirs()) {
            return false;
        }
        File target = fileFor(pkg, userId);
        File temp = new File(dir, target.getName() + ".tmp." + System.nanoTime());
        try {
            try (FileOutputStream fos = new FileOutputStream(temp)) {
                fos.write(pngBytes);
                fos.flush();
                fos.getFD().sync();
            }
            try {
                Files.move(temp.toPath(), target.toPath(),
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        } catch (IOException e) {
            return false;
        } finally {
            if (temp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                temp.delete();
            }
        }
    }

    public byte[] getBytes(String pkg, int userId) {
        File f = fileFor(pkg, userId);
        if (!f.exists()) {
            return null;
        }
        try {
            return Files.readAllBytes(f.toPath());
        } catch (IOException e) {
            return null;
        }
    }

    public void remove(String pkg, int userId) {
        if (pkg == null) {
            return;
        }
        File f = fileFor(pkg, userId);
        if (f.exists()) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }

    /** 清扫不再处于 {@code activeKeys}（{@code pkg@userId}）中的孤儿图标文件。 */
    public int sweepOrphans(Set<String> activeKeys) {
        File[] files = dir.listFiles();
        if (files == null) {
            return 0;
        }
        int removed = 0;
        for (File f : files) {
            String name = f.getName();
            if (!name.endsWith(".png")) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
                removed++;
                continue;
            }
            String key = name.substring(0, name.length() - 4);
            if (activeKeys == null || !activeKeys.contains(key)) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
                removed++;
            }
        }
        return removed;
    }
}
