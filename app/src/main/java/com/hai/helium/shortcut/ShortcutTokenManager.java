package com.hai.helium.shortcut;

import android.content.Context;
import android.content.SharedPreferences;

import com.hai.helium.exec.UserResolver;
import com.hai.helium.managed.ManagedStore;
import com.hai.helium.managed.ManagedView;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 快捷方式 128 位本地随机令牌与撤销墓碑管理（T9.3 / T08 / R08）。
 */
public final class ShortcutTokenManager {

    public static final String ID_PREFIX = "restore-open:";
    public static final String PREFS_NAME = "helium_shortcut_tokens";

    public enum VerifyDecision {
        VALID_ACTIVE,
        RETIRED_DIRECT_LAUNCH,
        MISSING_APP,
        REJECTED
    }

    private static final SecureRandom RANDOM = new SecureRandom();
    private final ManagedStore store;
    private final SharedPreferences tokenPrefs;

    public ShortcutTokenManager(ManagedStore store, SharedPreferences tokenPrefs) {
        this.store = Objects.requireNonNull(store, "store");
        this.tokenPrefs = Objects.requireNonNull(tokenPrefs, "tokenPrefs");
    }

    public static ShortcutTokenManager from(Context context, ManagedStore store) {
        return new ShortcutTokenManager(
                store,
                context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE));
    }

    public static String shortcutId(String pkg) {
        return ID_PREFIX + (pkg == null ? "" : pkg);
    }

    /** 同一包重新请求固定快捷方式时复用当前未撤销 token；若待撤销、不存在或已落入墓碑则先完成撤销并轮换签发新 128 位 token。 */
    public synchronized String ensureToken(String pkg) {
        if (pkg == null || pkg.isEmpty()) {
            throw new IllegalArgumentException("pkg required");
        }
        if (hasPendingRetire(pkg, UserResolver.OWNER_USER_ID)) {
            try {
                retireToken(pkg, UserResolver.OWNER_USER_ID, System.currentTimeMillis());
            } catch (IOException e) {
                throw new IllegalStateException("Cannot issue token while pending retire fails", e);
            }
        }
        String existing = tokenPrefs.getString(pkg, null);
        if (existing != null && !existing.isEmpty()
                && !isTokenRetired(pkg, UserResolver.OWNER_USER_ID, existing)) {
            return existing;
        }
        return rotateToken(pkg);
    }

    /** 一律轮换签发新的 128 位活跃 token（不复用旧值）。 */
    public synchronized String rotateToken(String pkg) {
        if (pkg == null || pkg.isEmpty()) {
            throw new IllegalArgumentException("pkg required");
        }
        String created;
        do {
            created = generateToken();
        } while (isTokenRetired(pkg, UserResolver.OWNER_USER_ID, created));
        boolean committed = tokenPrefs.edit().putString(pkg, created).commit();
        if (!committed) {
            throw new IllegalStateException("Failed to commit rotated token for " + pkg);
        }
        return created;
    }

    private boolean hasPendingRetire(String pkg, int userId) {
        return hasPendingRetire(pkg, userId, store.load());
    }

    private static boolean hasPendingRetire(String pkg, int userId, ManagedStore.Snapshot snap) {
        if (snap == null || pkg == null) {
            return false;
        }
        for (ManagedStore.PendingRetireRecord pr : snap.pendingRetires) {
            if (pkg.equals(pr.pkg) && userId == pr.userId) {
                return true;
            }
        }
        for (ManagedStore.SaveIntentRecord sv : snap.saveIntents) {
            if (sv != null && sv.retirePackages.contains(pkg)) {
                return true;
            }
        }
        return false;
    }

    private boolean isTokenRetired(String pkg, int userId, String token) {
        if (token == null || token.isEmpty()) {
            return false;
        }
        ManagedStore.Snapshot snap = store.load();
        String hash = sha256(token);
        for (ManagedStore.RetiredShortcutRecord r : snap.retiredShortcuts) {
            if (pkg.equals(r.pkg) && userId == r.userId && constantTimeEquals(r.tokenHash, hash)) {
                return true;
            }
        }
        return false;
    }

    /** R08：撤销时先将旧 token 的 SHA-256 哈希写入墓碑落盘并清理 pendingRetires，再删除活跃 token。 */
    public synchronized void retireToken(String pkg, int userId, long nowMs) throws IOException {
        if (pkg == null || pkg.isEmpty()) {
            return;
        }
        String token = tokenPrefs.getString(pkg, null);
        ManagedStore.Snapshot snap = store.load();
        if (snap.isReadOnly()) {
            throw new IOException("Read-only store cannot persist shortcut tombstone");
        }

        List<ManagedStore.PendingRetireRecord> nextPending = new ArrayList<>();
        boolean pendingRemoved = false;
        for (ManagedStore.PendingRetireRecord pr : snap.pendingRetires) {
            if (pkg.equals(pr.pkg) && userId == pr.userId) {
                pendingRemoved = true;
            } else {
                nextPending.add(pr);
            }
        }

        if (token == null || token.isEmpty()) {
            if (pendingRemoved) {
                store.commit(snap.toBuilder().replacePendingRetires(nextPending).buildForCommit());
            }
            return;
        }

        List<ManagedStore.RetiredShortcutRecord> nextRetired = new ArrayList<>(snap.retiredShortcuts);
        String hash = sha256(token);
        boolean already = false;
        for (ManagedStore.RetiredShortcutRecord r : nextRetired) {
            if (pkg.equals(r.pkg) && userId == r.userId && hash.equals(r.tokenHash)) {
                already = true;
                break;
            }
        }
        if (!already || pendingRemoved) {
            if (!already) {
                nextRetired.add(new ManagedStore.RetiredShortcutRecord(hash, pkg, userId, nowMs));
            }
            store.commit(snap.toBuilder()
                    .replaceRetiredShortcuts(nextRetired)
                    .replacePendingRetires(nextPending)
                    .buildForCommit());
        }
        boolean committed = tokenPrefs.edit().remove(pkg).commit();
        if (!committed) {
            throw new IOException("Failed to remove active token from prefs for " + pkg);
        }
    }

    /** 启动/刷新恢复：先处理持久化的 pendingRetires，再补全已不在管理视图的残留活跃 token。 */
    public synchronized int reconcileUnregisteredTokens(ManagedView view, int userId, long nowMs) throws IOException {
        ManagedStore.Snapshot snap = store.load();
        if (snap.isReadOnly()) {
            return 0;
        }
        int retired = 0;
        for (ManagedStore.PendingRetireRecord pr : new ArrayList<>(snap.pendingRetires)) {
            retireToken(pr.pkg, pr.userId, nowMs);
            retired++;
        }
        if (view != null) {
            for (String pkg : new ArrayList<>(tokenPrefs.getAll().keySet())) {
                if (pkg != null && !pkg.isEmpty() && view.get(pkg) == null) {
                    retireToken(pkg, userId, nowMs);
                    retired++;
                }
            }
        }
        return retired;
    }

    /**
     * T08 + R08 联合校验（墓碑与待撤销记录优先于活跃值）：
     * <ul>
     *   <li>墓碑哈希匹配 → {@link VerifyDecision#RETIRED_DIRECT_LAUNCH}（永不解冻、仅无特权直开）</li>
     *   <li>存在待撤销记录且匹配当前 prefs 令牌 → {@link VerifyDecision#RETIRED_DIRECT_LAUNCH}（绝不重新获权）</li>
     *   <li>{@code ManagedView} 含合成条目 + 活跃 token 匹配 → {@link VerifyDecision#VALID_ACTIVE}</li>
     *   <li>目标已卸载 → {@link VerifyDecision#MISSING_APP}</li>
     *   <li>其余（缺失/错配/伪造）→ {@link VerifyDecision#REJECTED}</li>
     * </ul>
     */
    public VerifyDecision verify(ManagedView view,
                                 ManagedStore.Snapshot snap,
                                 String pkg,
                                 int userId,
                                 String token,
                                 boolean appInstalled) {
        if (pkg == null || pkg.isEmpty() || userId != UserResolver.OWNER_USER_ID
                || token == null || token.isEmpty() || snap == null) {
            return VerifyDecision.REJECTED;
        }
        String hash = sha256(token);
        for (ManagedStore.RetiredShortcutRecord r : snap.retiredShortcuts) {
            if (pkg.equals(r.pkg) && userId == r.userId && constantTimeEquals(r.tokenHash, hash)) {
                return appInstalled ? VerifyDecision.RETIRED_DIRECT_LAUNCH : VerifyDecision.MISSING_APP;
            }
        }
        String activeToken = tokenPrefs.getString(pkg, null);
        if (hasPendingRetire(pkg, userId, snap)) {
            if (activeToken != null && constantTimeEquals(activeToken, token)) {
                return appInstalled ? VerifyDecision.RETIRED_DIRECT_LAUNCH : VerifyDecision.MISSING_APP;
            }
            return VerifyDecision.REJECTED;
        }
        boolean inView = view != null && view.get(pkg) != null;
        if (activeToken != null && constantTimeEquals(activeToken, token) && inView) {
            return appInstalled ? VerifyDecision.VALID_ACTIVE : VerifyDecision.MISSING_APP;
        }
        return VerifyDecision.REJECTED;
    }

    static String generateToken() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return toHex(bytes);
    }

    static String sha256(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return toHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String toHex(byte[] bytes) {
        char[] hex = "0123456789abcdef".toCharArray();
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = hex[v >>> 4];
            out[i * 2 + 1] = hex[v & 0x0F];
        }
        return new String(out);
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null || a.length() != b.length()) {
            return false;
        }
        int diff = 0;
        for (int i = 0; i < a.length(); i++) {
            diff |= a.charAt(i) ^ b.charAt(i);
        }
        return diff == 0;
    }
}
