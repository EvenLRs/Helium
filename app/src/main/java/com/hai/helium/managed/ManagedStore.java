package com.hai.helium.managed;

import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.stream.JsonWriter;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 受管列表、待冻结台账、写前意图与切换作业的单文件原子持久化（{@code filesDir/managed_v1.json}）。
 *
 * <p>使用 Gson 流式 {@link JsonReader}/{@link JsonWriter}（Q-F），不依赖反射，免 R8 keep；
 * 进程内通过单锁串行化读写；通过临时文件写入 + 原子重命名保证崩溃不损坏原文件。
 */
public final class ManagedStore {

    public static final int CURRENT_SCHEMA = 1;
    public static final String DEFAULT_FILE_NAME = "managed_v1.json";

    public enum StoreState {
        /** 无文件且无 .bad 备份：全新空库。 */
        EMPTY,
        /** 正常读取并可写入。 */
        LOADED,
        /** 曾检测到损坏文件并已备份为 .bad，当前以空库恢复（非全新安装）。 */
        CORRUPT,
        /** 文件 schema 高于当前版本：只读模式，禁止任何写入覆盖。 */
        HIGHER_SCHEMA
    }

    /** 崩溃注入点（仅用于测试原子写与恢复窗口）。 */
    public interface CrashHook {
        void onBeforeRename(File tempFile, File targetFile) throws IOException;
    }

    /** 写前意图阶段（A-T04 / A-R04）。 */
    public enum IntentPhase {
        INTENT,
        ISSUED,
        PENDING_RECHECK,
        COMMITTED
    }

    /** 写前意图记录（单包特权操作）。 */
    public static final class IntentRecord {
        public final String id;
        public final String jobId;
        public final String itemId;
        public final String step;
        public final String pkg;
        public final int userId;
        public final String op;
        public final FreezeMethod fromMethod;
        public final FreezeMethod toMethod;
        public final String origState;
        public final ChannelId channel;
        public final Integer origEnabledRaw;
        public final long issuedAtMs;
        public final long settleUntilMs;
        public final IntentPhase phase;
        public final boolean commandFinished;
        public final String dispatchBootId;
        public final long generation;

        public IntentRecord(String id, String jobId, String itemId, String step,
                            String pkg, int userId, String op,
                            FreezeMethod fromMethod, FreezeMethod toMethod,
                            String origState, ChannelId channel, Integer origEnabledRaw,
                            long issuedAtMs, long settleUntilMs, IntentPhase phase) {
            this(id, jobId, itemId, step, pkg, userId, op, fromMethod, toMethod,
                    origState, channel, origEnabledRaw, issuedAtMs, settleUntilMs, phase, false, null, 0L);
        }

        public IntentRecord(String id, String jobId, String itemId, String step,
                            String pkg, int userId, String op,
                            FreezeMethod fromMethod, FreezeMethod toMethod,
                            String origState, ChannelId channel, Integer origEnabledRaw,
                            long issuedAtMs, long settleUntilMs, IntentPhase phase,
                            boolean commandFinished) {
            this(id, jobId, itemId, step, pkg, userId, op, fromMethod, toMethod,
                    origState, channel, origEnabledRaw, issuedAtMs, settleUntilMs, phase, commandFinished, null, 0L);
        }

        public IntentRecord(String id, String jobId, String itemId, String step,
                            String pkg, int userId, String op,
                            FreezeMethod fromMethod, FreezeMethod toMethod,
                            String origState, ChannelId channel, Integer origEnabledRaw,
                            long issuedAtMs, long settleUntilMs, IntentPhase phase,
                            boolean commandFinished, String dispatchBootId) {
            this(id, jobId, itemId, step, pkg, userId, op, fromMethod, toMethod,
                    origState, channel, origEnabledRaw, issuedAtMs, settleUntilMs, phase,
                    commandFinished, dispatchBootId, 0L);
        }

        public IntentRecord(String id, String jobId, String itemId, String step,
                            String pkg, int userId, String op,
                            FreezeMethod fromMethod, FreezeMethod toMethod,
                            String origState, ChannelId channel, Integer origEnabledRaw,
                            long issuedAtMs, long settleUntilMs, IntentPhase phase,
                            boolean commandFinished, String dispatchBootId, long generation) {
            this.id = id;
            this.jobId = jobId;
            this.itemId = itemId;
            this.step = step;
            this.pkg = pkg;
            this.userId = userId;
            this.op = op;
            this.fromMethod = fromMethod;
            this.toMethod = toMethod;
            this.origState = origState;
            this.channel = channel;
            this.origEnabledRaw = origEnabledRaw;
            this.issuedAtMs = issuedAtMs;
            this.settleUntilMs = settleUntilMs;
            this.phase = phase != null ? phase : IntentPhase.INTENT;
            this.commandFinished = commandFinished;
            this.dispatchBootId = dispatchBootId;
            this.generation = generation;
        }
    }

    /** 清除缺失条目意图（A-R02 / R04）。 */
    public static final class ClearIntentRecord {
        public final String id;
        public final List<String> packages;
        public final String phase; // PLANNED | HIDDENSET_DONE | COMMITTED
        public final long createdAtMs;
        public final List<String> baselineHidden;
        public final List<String> removeFromHidden;
        public final String saveIntentId;

        public ClearIntentRecord(String id, List<String> packages, String phase, long createdAtMs) {
            this(id, packages, phase, createdAtMs, Collections.emptyList(), Collections.emptyList(), null);
        }

        public ClearIntentRecord(String id, List<String> packages, String phase, long createdAtMs,
                                 List<String> baselineHidden, List<String> removeFromHidden,
                                 String saveIntentId) {
            this.id = id;
            this.packages = packages == null ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(packages));
            this.phase = phase;
            this.createdAtMs = createdAtMs;
            this.baselineHidden = baselineHidden == null ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(baselineHidden));
            this.removeFromHidden = removeFromHidden == null ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(removeFromHidden));
            this.saveIntentId = saveIntentId;
        }
    }

    /** 待撤销快捷方式令牌记录（R08：移出与撤销同提交）。 */
    public static final class PendingRetireRecord {
        public final String pkg;
        public final int userId;
        public final long createdAtMs;

        public PendingRetireRecord(String pkg, int userId, long createdAtMs) {
            this.pkg = pkg;
            this.userId = userId;
            this.createdAtMs = createdAtMs;
        }
    }

    /** HiddenSet 写入意图（A-R04）。 */
    public static final class SaveIntentRecord {
        public final String id;
        public final String step;
        public final List<String> addPackages;
        public final List<String> removePackages;
        public final List<String> baselinePackages;
        public final List<String> retirePackages;
        public final String phase; // PLANNED | ISSUED | COMMITTED
        public final long createdAtMs;

        public SaveIntentRecord(String id, String step, List<String> addPackages,
                                List<String> removePackages, List<String> baselinePackages,
                                String phase, long createdAtMs) {
            this(id, step, addPackages, removePackages, baselinePackages, null, phase, createdAtMs);
        }

        public SaveIntentRecord(String id, String step, List<String> addPackages,
                                List<String> removePackages, List<String> baselinePackages,
                                List<String> retirePackages,
                                String phase, long createdAtMs) {
            this.id = id;
            this.step = step;
            this.addPackages = addPackages == null ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(addPackages));
            this.removePackages = removePackages == null ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(removePackages));
            this.baselinePackages = baselinePackages == null ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(baselinePackages));
            this.retirePackages = retirePackages == null ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(retirePackages));
            this.phase = phase;
            this.createdAtMs = createdAtMs;
        }
    }

    /** 自动冻结待处理条目（P8 + R07）。 */
    public static final class PendingRecord {
        public final String pkg;
        public final long sinceMs;
        public final String trigger; // LEAVE | SCREEN_OFF | TIMER
        public final int attempts;
        public final String deferReason;
        public final long dueAtMs;
        public final long nextRetryAtMs;
        public final long epoch;
        public final String pendingId;

        public PendingRecord(String pkg, long sinceMs, String trigger, int attempts, String deferReason) {
            this(pkg, sinceMs, trigger, attempts, deferReason, 0L, 0L, 0L, null);
        }

        public PendingRecord(String pkg, long sinceMs, String trigger, int attempts, String deferReason,
                             long dueAtMs, long nextRetryAtMs, long epoch) {
            this(pkg, sinceMs, trigger, attempts, deferReason, dueAtMs, nextRetryAtMs, epoch, null);
        }

        public PendingRecord(String pkg, long sinceMs, String trigger, int attempts, String deferReason,
                             long dueAtMs, long nextRetryAtMs, long epoch, String pendingId) {
            this.pkg = pkg;
            this.sinceMs = sinceMs;
            this.trigger = trigger;
            this.attempts = attempts;
            this.deferReason = deferReason;
            this.dueAtMs = dueAtMs;
            this.nextRetryAtMs = nextRetryAtMs;
            this.epoch = epoch;
            this.pendingId = pendingId;
        }
    }

    /** 切换/回退作业中的单个应用项状态（A-T03 / A-R03）。 */
    public static final class SwitchItemRecord {
        public final String itemId;
        public final String pkg;
        public final String itemState;
        public final String failureReason;
        public final FreezeMethod beforeMethod;
        public final FreezeMethod afterMethod;

        public SwitchItemRecord(String itemId, String pkg, String itemState, String failureReason,
                                FreezeMethod beforeMethod, FreezeMethod afterMethod) {
            this.itemId = itemId;
            this.pkg = pkg;
            this.itemState = itemState;
            this.failureReason = failureReason;
            this.beforeMethod = beforeMethod;
            this.afterMethod = afterMethod;
        }
    }

    /** 全局切换/回退作业持久化（A-T03 / A-R03 / A-R04）。 */
    public static final class SwitchJobRecord {
        public final String jobId;
        public final FreezeMethod fromMethod;
        public final FreezeMethod toMethod;
        public final String phase; // STARTING | RUNNING | AWAITING_DECISION | ROLLBACK_STARTING | ROLLBACK_RUNNING | DONE
        public final String decisionId;
        public final String awaitingPkg;
        public final String awaitingReason;
        public final boolean noMoreAsking;
        public final long createdAtMs;
        public final List<SwitchItemRecord> items;

        public SwitchJobRecord(String jobId, FreezeMethod fromMethod, FreezeMethod toMethod,
                               String phase, String decisionId, String awaitingPkg,
                               String awaitingReason, boolean noMoreAsking, long createdAtMs,
                               List<SwitchItemRecord> items) {
            this.jobId = jobId;
            this.fromMethod = fromMethod;
            this.toMethod = toMethod;
            this.phase = phase;
            this.decisionId = decisionId;
            this.awaitingPkg = awaitingPkg;
            this.awaitingReason = awaitingReason;
            this.noMoreAsking = noMoreAsking;
            this.createdAtMs = createdAtMs;
            this.items = items == null ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(items));
        }
    }

    /** 已撤销的旧桌面快捷方式令牌墓碑（A-R08）。 */
    public static final class RetiredShortcutRecord {
        public final String tokenHash;
        public final String pkg;
        public final int userId;
        public final long retiredAtMs;

        public RetiredShortcutRecord(String tokenHash, String pkg, int userId, long retiredAtMs) {
            this.tokenHash = tokenHash;
            this.pkg = pkg;
            this.userId = userId;
            this.retiredAtMs = retiredAtMs;
        }
    }

    /** 一次完整读取的不可变快照。 */
    public static final class Snapshot {
        public final int schema;
        public final StoreState state;
        public final Map<String, ManagedEntry> entries;
        public final List<PendingRecord> pending;
        public final List<IntentRecord> intents;
        public final List<ClearIntentRecord> clearIntents;
        public final List<SaveIntentRecord> saveIntents;
        public final List<SwitchJobRecord> switchJobs;
        public final List<RetiredShortcutRecord> retiredShortcuts;
        public final List<PendingRetireRecord> pendingRetires;

        public Snapshot(int schema, StoreState state,
                        Map<String, ManagedEntry> entries,
                        List<PendingRecord> pending,
                        List<IntentRecord> intents,
                        List<ClearIntentRecord> clearIntents,
                        List<SaveIntentRecord> saveIntents,
                        List<SwitchJobRecord> switchJobs,
                        List<RetiredShortcutRecord> retiredShortcuts) {
            this(schema, state, entries, pending, intents, clearIntents,
                    saveIntents, switchJobs, retiredShortcuts, Collections.emptyList());
        }

        public Snapshot(int schema, StoreState state,
                        Map<String, ManagedEntry> entries,
                        List<PendingRecord> pending,
                        List<IntentRecord> intents,
                        List<ClearIntentRecord> clearIntents,
                        List<SaveIntentRecord> saveIntents,
                        List<SwitchJobRecord> switchJobs,
                        List<RetiredShortcutRecord> retiredShortcuts,
                        List<PendingRetireRecord> pendingRetires) {
            this.schema = schema;
            this.state = state;
            this.entries = entries == null ? Collections.emptyMap()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(entries));
            this.pending = pending == null ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(pending));
            this.intents = intents == null ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(intents));
            this.clearIntents = clearIntents == null ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(clearIntents));
            this.saveIntents = saveIntents == null ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(saveIntents));
            this.switchJobs = switchJobs == null ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(switchJobs));
            this.retiredShortcuts = retiredShortcuts == null ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(retiredShortcuts));
            this.pendingRetires = pendingRetires == null ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(pendingRetires));
        }

        public static Snapshot empty(StoreState state) {
            return new Snapshot(CURRENT_SCHEMA, state, Collections.emptyMap(),
                    Collections.emptyList(), Collections.emptyList(),
                    Collections.emptyList(), Collections.emptyList(),
                    Collections.emptyList(), Collections.emptyList());
        }

        public boolean isReadOnly() {
            return state == StoreState.HIGHER_SCHEMA;
        }

        public Builder toBuilder() {
            return new Builder(this);
        }

        public static final class Builder {
            private final Map<String, ManagedEntry> entries = new LinkedHashMap<>();
            private final List<PendingRecord> pending = new ArrayList<>();
            private final List<IntentRecord> intents = new ArrayList<>();
            private final List<ClearIntentRecord> clearIntents = new ArrayList<>();
            private final List<SaveIntentRecord> saveIntents = new ArrayList<>();
            private final List<SwitchJobRecord> switchJobs = new ArrayList<>();
            private final List<RetiredShortcutRecord> retiredShortcuts = new ArrayList<>();
            private final List<PendingRetireRecord> pendingRetires = new ArrayList<>();

            public Builder(Snapshot src) {
                entries.putAll(src.entries);
                pending.addAll(src.pending);
                intents.addAll(src.intents);
                clearIntents.addAll(src.clearIntents);
                saveIntents.addAll(src.saveIntents);
                switchJobs.addAll(src.switchJobs);
                retiredShortcuts.addAll(src.retiredShortcuts);
                pendingRetires.addAll(src.pendingRetires);
            }

            public Builder putEntry(ManagedEntry entry) {
                entries.put(entry.packageName, entry);
                return this;
            }

            public Builder removeEntry(String pkg) {
                entries.remove(pkg);
                return this;
            }

            public Builder replaceEntries(Map<String, ManagedEntry> next) {
                entries.clear();
                entries.putAll(next);
                return this;
            }

            public Builder replacePending(List<PendingRecord> next) {
                pending.clear();
                pending.addAll(next);
                return this;
            }

            public Builder replaceIntents(List<IntentRecord> next) {
                intents.clear();
                intents.addAll(next);
                return this;
            }

            public Builder replaceClearIntents(List<ClearIntentRecord> next) {
                clearIntents.clear();
                clearIntents.addAll(next);
                return this;
            }

            public Builder replaceSaveIntents(List<SaveIntentRecord> next) {
                saveIntents.clear();
                saveIntents.addAll(next);
                return this;
            }

            public Builder replaceSwitchJobs(List<SwitchJobRecord> next) {
                switchJobs.clear();
                switchJobs.addAll(next);
                return this;
            }

            public Builder replaceRetiredShortcuts(List<RetiredShortcutRecord> next) {
                retiredShortcuts.clear();
                retiredShortcuts.addAll(next);
                return this;
            }

            public Builder replacePendingRetires(List<PendingRetireRecord> next) {
                pendingRetires.clear();
                pendingRetires.addAll(next);
                return this;
            }

            public Snapshot buildForCommit() {
                return new Snapshot(CURRENT_SCHEMA, StoreState.LOADED, entries, pending,
                        intents, clearIntents, saveIntents, switchJobs, retiredShortcuts, pendingRetires);
            }
        }
    }

    public static final class ReadOnlyStoreException extends IllegalStateException {
        public ReadOnlyStoreException(int foundSchema) {
            super("ManagedStore is read-only: schema=" + foundSchema + " > " + CURRENT_SCHEMA);
        }
    }

    private final File file;
    private final File badFile;
    private final Object lock = new Object();
    private final Map<String, Object> packageLocks = new java.util.concurrent.ConcurrentHashMap<>();

    /** 同一台账的操作协调器共用包锁。 */
    public Object lockForPackage(String pkg) {
        return packageLocks.computeIfAbsent(pkg, key -> new Object());
    }
    private long writeVersion = 0L;
    private volatile CrashHook crashHook;

    public ManagedStore(File file) {
        this.file = Objects.requireNonNull(file, "file");
        this.badFile = new File(file.getParentFile(), file.getName() + ".bad");
    }

    public long currentVersion() {
        synchronized (lock) {
            return writeVersion;
        }
    }

    public static ManagedStore inFilesDir(File filesDir) {
        return new ManagedStore(new File(filesDir, DEFAULT_FILE_NAME));
    }

    public void setCrashHook(CrashHook hook) {
        this.crashHook = hook;
    }

    public Snapshot load() {
        synchronized (lock) {
            return loadLocked();
        }
    }

    /**
     * 原子写入完整快照。若磁盘当前为 {@link StoreState#HIGHER_SCHEMA}，拒绝覆盖并抛出
     * {@link ReadOnlyStoreException}。
     */
    public Snapshot commit(Snapshot next) throws IOException {
        synchronized (lock) {
            Snapshot current = loadLocked();
            if (current.isReadOnly()) {
                throw new ReadOnlyStoreException(current.schema);
            }
            Snapshot toWrite = new Snapshot(
                    CURRENT_SCHEMA,
                    StoreState.LOADED,
                    next.entries,
                    next.pending,
                    next.intents,
                    next.clearIntents,
                    next.saveIntents,
                    next.switchJobs,
                    next.retiredShortcuts,
                    next.pendingRetires);
            writeAtomically(toWrite);
            writeVersion++;
            return toWrite;
        }
    }

    /** 在锁内执行读-改-写原子事务。 */
    public Snapshot update(java.util.function.Function<Snapshot, Snapshot> mutator) throws IOException {
        synchronized (lock) {
            Snapshot current = loadLocked();
            if (current.isReadOnly()) {
                throw new ReadOnlyStoreException(current.schema);
            }
            Snapshot updated = mutator.apply(current);
            if (updated == null) {
                return current;
            }
            Snapshot toWrite = new Snapshot(
                    CURRENT_SCHEMA,
                    StoreState.LOADED,
                    updated.entries,
                    updated.pending,
                    updated.intents,
                    updated.clearIntents,
                    updated.saveIntents,
                    updated.switchJobs,
                    updated.retiredShortcuts,
                    updated.pendingRetires);
            writeAtomically(toWrite);
            writeVersion++;
            return toWrite;
        }
    }

    private Snapshot loadLocked() {
        if (!file.exists()) {
            return Snapshot.empty(badFile.exists() ? StoreState.CORRUPT : StoreState.EMPTY);
        }
        try (FileInputStream fis = new FileInputStream(file);
             JsonReader reader = new JsonReader(new InputStreamReader(fis, StandardCharsets.UTF_8))) {
            return parseRoot(reader);
        } catch (Throwable failure) {
            backupCorruptFile();
            return Snapshot.empty(StoreState.CORRUPT);
        }
    }

    private void backupCorruptFile() {
        if (!file.exists()) {
            return;
        }
        if (badFile.exists()) {
            //noinspection ResultOfMethodCallIgnored
            badFile.delete();
        }
        if (!file.renameTo(badFile)) {
            try {
                Files.move(file.toPath(), badFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException ignored) {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
            }
        }
    }

    private void writeAtomically(Snapshot snapshot) throws IOException {
        File parent = file.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("Cannot create parent directory: " + parent);
        }
        File temp = new File(parent, file.getName() + ".tmp." + System.nanoTime());
        try {
            try (FileOutputStream fos = new FileOutputStream(temp);
                 JsonWriter writer = new JsonWriter(new OutputStreamWriter(fos, StandardCharsets.UTF_8))) {
                writer.setIndent("  ");
                writeRoot(writer, snapshot);
                writer.flush();
                fos.getFD().sync();
            }
            CrashHook hook = this.crashHook;
            if (hook != null) {
                hook.onBeforeRename(temp, file);
            }
            try {
                Files.move(temp.toPath(), file.toPath(),
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            if (temp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                temp.delete();
            }
        }
    }

    private Snapshot parseRoot(JsonReader reader) throws IOException {
        int schema = 0;
        boolean hasSchema = false;
        Map<String, ManagedEntry> entries = new LinkedHashMap<>();
        List<PendingRecord> pending = new ArrayList<>();
        List<IntentRecord> intents = new ArrayList<>();
        List<ClearIntentRecord> clearIntents = new ArrayList<>();
        List<SaveIntentRecord> saveIntents = new ArrayList<>();
        List<SwitchJobRecord> switchJobs = new ArrayList<>();
        List<RetiredShortcutRecord> retiredShortcuts = new ArrayList<>();
        List<PendingRetireRecord> pendingRetires = new ArrayList<>();

        reader.beginObject();
        while (reader.hasNext()) {
            String name = reader.nextName();
            switch (name) {
                case "schema":
                    schema = reader.nextInt();
                    hasSchema = true;
                    break;
                case "entries":
                    readEntries(reader, entries);
                    break;
                case "pending":
                    readPending(reader, pending);
                    break;
                case "intents":
                    readIntents(reader, intents);
                    break;
                case "clearIntents":
                    readClearIntents(reader, clearIntents);
                    break;
                case "saveIntents":
                    readSaveIntents(reader, saveIntents);
                    break;
                case "switchJobs":
                    readSwitchJobs(reader, switchJobs);
                    break;
                case "retiredShortcuts":
                    readRetiredShortcuts(reader, retiredShortcuts);
                    break;
                case "pendingRetires":
                    readPendingRetires(reader, pendingRetires);
                    break;
                default:
                    reader.skipValue();
                    break;
            }
        }
        reader.endObject();

        if (!hasSchema || schema <= 0) {
            throw new IOException("Missing or invalid schema");
        }
        StoreState state = schema > CURRENT_SCHEMA ? StoreState.HIGHER_SCHEMA : StoreState.LOADED;
        return new Snapshot(schema, state, entries, pending, intents, clearIntents,
                saveIntents, switchJobs, retiredShortcuts, pendingRetires);
    }

    private void readEntries(JsonReader reader, Map<String, ManagedEntry> out) throws IOException {
        reader.beginArray();
        while (reader.hasNext()) {
            String pkg = null;
            boolean iconHidden = false;
            boolean frozen = false;
            FreezeMethod frozenBy = null;
            ChannelId appliedBy = null;
            AppliedState applied = AppliedState.NORMAL;
            long appliedAt = 0;
            long verifiedAt = 0;
            String label = null;
            boolean thawed = false;
            long thawedAt = 0;
            Integer origEnabledRaw = null;
            int schema = CURRENT_SCHEMA;

            reader.beginObject();
            while (reader.hasNext()) {
                String k = reader.nextName();
                if (reader.peek() == JsonToken.NULL) {
                    reader.nextNull();
                    continue;
                }
                switch (k) {
                    case "pkg": pkg = reader.nextString(); break;
                    case "iconHidden": iconHidden = reader.nextBoolean(); break;
                    case "frozen": frozen = reader.nextBoolean(); break;
                    case "frozenBy": frozenBy = parseEnum(FreezeMethod.class, reader.nextString()); break;
                    case "appliedBy": appliedBy = parseEnum(ChannelId.class, reader.nextString()); break;
                    case "applied": applied = parseEnumOrDefault(AppliedState.class, reader.nextString(), AppliedState.UNKNOWN); break;
                    case "appliedAt": appliedAt = reader.nextLong(); break;
                    case "verifiedAt": verifiedAt = reader.nextLong(); break;
                    case "label": label = reader.nextString(); break;
                    case "thawed": thawed = reader.nextBoolean(); break;
                    case "thawedAt": thawedAt = reader.nextLong(); break;
                    case "origEnabledRaw": origEnabledRaw = reader.nextInt(); break;
                    case "schema": schema = reader.nextInt(); break;
                    default: reader.skipValue(); break;
                }
            }
            reader.endObject();
            if (pkg != null && !pkg.trim().isEmpty()) {
                ManagedEntry entry = ManagedEntry.builder(pkg)
                        .iconHidden(iconHidden)
                        .frozen(frozen)
                        .frozenBy(frozenBy)
                        .appliedBy(appliedBy)
                        .applied(applied)
                        .appliedAtMs(appliedAt)
                        .verifiedAtMs(verifiedAt)
                        .label(label)
                        .thawed(thawed)
                        .thawedAtMs(thawedAt)
                        .origEnabledRaw(origEnabledRaw)
                        .schema(schema)
                        .build();
                out.put(entry.packageName, entry);
            }
        }
        reader.endArray();
    }

    private void readPending(JsonReader reader, List<PendingRecord> out) throws IOException {
        reader.beginArray();
        while (reader.hasNext()) {
            String pkg = null;
            long since = 0;
            String trigger = "LEAVE";
            int attempts = 0;
            String deferReason = null;
            long dueAtMs = 0L;
            long nextRetryAtMs = 0L;
            long epoch = 0L;
            String pendingId = null;
            reader.beginObject();
            while (reader.hasNext()) {
                String k = reader.nextName();
                if (reader.peek() == JsonToken.NULL) {
                    reader.nextNull();
                    continue;
                }
                switch (k) {
                    case "pkg": pkg = reader.nextString(); break;
                    case "since": since = reader.nextLong(); break;
                    case "trigger": trigger = reader.nextString(); break;
                    case "attempts": attempts = reader.nextInt(); break;
                    case "deferReason": deferReason = reader.nextString(); break;
                    case "dueAtMs": dueAtMs = reader.nextLong(); break;
                    case "nextRetryAtMs": nextRetryAtMs = reader.nextLong(); break;
                    case "epoch": epoch = reader.nextLong(); break;
                    case "pendingId": pendingId = reader.nextString(); break;
                    default: reader.skipValue(); break;
                }
            }
            reader.endObject();
            if (pkg != null) {
                String effectivePendingId = (pendingId != null && !pendingId.isEmpty())
                        ? pendingId
                        : ("legacy:" + pkg + ":" + since + ":" + epoch);
                out.add(new PendingRecord(pkg, since, trigger, attempts, deferReason,
                        dueAtMs, nextRetryAtMs, epoch, effectivePendingId));
            }
        }
        reader.endArray();
    }

    private void readIntents(JsonReader reader, List<IntentRecord> out) throws IOException {
        reader.beginArray();
        while (reader.hasNext()) {
            String id = null, jobId = null, itemId = null, step = null, pkg = null, op = null, origState = null;
            int userId = 0;
            FreezeMethod fromMethod = null, toMethod = null;
            ChannelId channel = null;
            Integer origEnabledRaw = null;
            long issuedAtMs = 0, settleUntilMs = 0;
            IntentPhase phase = IntentPhase.INTENT;
            boolean commandFinished = false;
            String dispatchBootId = null;
            long generation = 0L;
            reader.beginObject();
            while (reader.hasNext()) {
                String k = reader.nextName();
                if (reader.peek() == JsonToken.NULL) {
                    reader.nextNull();
                    continue;
                }
                switch (k) {
                    case "id": id = reader.nextString(); break;
                    case "jobId": jobId = reader.nextString(); break;
                    case "itemId": itemId = reader.nextString(); break;
                    case "step": step = reader.nextString(); break;
                    case "pkg": pkg = reader.nextString(); break;
                    case "userId": userId = reader.nextInt(); break;
                    case "op": op = reader.nextString(); break;
                    case "fromMethod": fromMethod = parseEnum(FreezeMethod.class, reader.nextString()); break;
                    case "toMethod": toMethod = parseEnum(FreezeMethod.class, reader.nextString()); break;
                    case "origState": origState = reader.nextString(); break;
                    case "channel": channel = parseEnum(ChannelId.class, reader.nextString()); break;
                    case "origEnabledRaw": origEnabledRaw = reader.nextInt(); break;
                    case "issuedAtMs": issuedAtMs = reader.nextLong(); break;
                    case "settleUntilMs": settleUntilMs = reader.nextLong(); break;
                    case "phase": phase = parseEnumOrDefault(IntentPhase.class, reader.nextString(), IntentPhase.INTENT); break;
                    case "commandFinished": commandFinished = reader.nextBoolean(); break;
                    case "dispatchBootId": dispatchBootId = reader.nextString(); break;
                    case "generation": generation = reader.nextLong(); break;
                    default: reader.skipValue(); break;
                }
            }
            reader.endObject();
            if (id != null && pkg != null) {
                out.add(new IntentRecord(id, jobId, itemId, step, pkg, userId, op,
                        fromMethod, toMethod, origState, channel, origEnabledRaw,
                        issuedAtMs, settleUntilMs, phase, commandFinished, dispatchBootId, generation));
            }
        }
        reader.endArray();
    }

    private void readClearIntents(JsonReader reader, List<ClearIntentRecord> out) throws IOException {
        reader.beginArray();
        while (reader.hasNext()) {
            String id = null, phase = null, saveIntentId = null;
            long createdAtMs = 0;
            List<String> packages = new ArrayList<>();
            List<String> baselineHidden = new ArrayList<>();
            List<String> removeFromHidden = new ArrayList<>();
            reader.beginObject();
            while (reader.hasNext()) {
                String k = reader.nextName();
                if (reader.peek() == JsonToken.NULL) {
                    reader.nextNull();
                    continue;
                }
                switch (k) {
                    case "id": id = reader.nextString(); break;
                    case "phase": phase = reader.nextString(); break;
                    case "createdAtMs": createdAtMs = reader.nextLong(); break;
                    case "packages": readStringArray(reader, packages); break;
                    case "baselineHidden": readStringArray(reader, baselineHidden); break;
                    case "removeFromHidden": readStringArray(reader, removeFromHidden); break;
                    case "saveIntentId": saveIntentId = reader.nextString(); break;
                    default: reader.skipValue(); break;
                }
            }
            reader.endObject();
            if (id != null) {
                out.add(new ClearIntentRecord(id, packages, phase, createdAtMs,
                        baselineHidden, removeFromHidden, saveIntentId));
            }
        }
        reader.endArray();
    }

    private void readPendingRetires(JsonReader reader, List<PendingRetireRecord> out) throws IOException {
        reader.beginArray();
        while (reader.hasNext()) {
            String pkg = null;
            int userId = 0;
            long createdAtMs = 0L;
            reader.beginObject();
            while (reader.hasNext()) {
                String k = reader.nextName();
                if (reader.peek() == JsonToken.NULL) {
                    reader.nextNull();
                    continue;
                }
                switch (k) {
                    case "pkg": pkg = reader.nextString(); break;
                    case "userId": userId = reader.nextInt(); break;
                    case "createdAtMs": createdAtMs = reader.nextLong(); break;
                    default: reader.skipValue(); break;
                }
            }
            reader.endObject();
            if (pkg != null) {
                out.add(new PendingRetireRecord(pkg, userId, createdAtMs));
            }
        }
        reader.endArray();
    }

    private void readSaveIntents(JsonReader reader, List<SaveIntentRecord> out) throws IOException {
        reader.beginArray();
        while (reader.hasNext()) {
            String id = null, step = null, phase = null;
            long createdAtMs = 0;
            List<String> add = new ArrayList<>(), remove = new ArrayList<>(),
                    baseline = new ArrayList<>(), retire = new ArrayList<>();
            reader.beginObject();
            while (reader.hasNext()) {
                String k = reader.nextName();
                if (reader.peek() == JsonToken.NULL) {
                    reader.nextNull();
                    continue;
                }
                switch (k) {
                    case "id": id = reader.nextString(); break;
                    case "step": step = reader.nextString(); break;
                    case "phase": phase = reader.nextString(); break;
                    case "createdAtMs": createdAtMs = reader.nextLong(); break;
                    case "addPackages": readStringArray(reader, add); break;
                    case "removePackages": readStringArray(reader, remove); break;
                    case "baselinePackages": readStringArray(reader, baseline); break;
                    case "retirePackages": readStringArray(reader, retire); break;
                    default: reader.skipValue(); break;
                }
            }
            reader.endObject();
            if (id != null) {
                out.add(new SaveIntentRecord(id, step, add, remove, baseline, retire, phase, createdAtMs));
            }
        }
        reader.endArray();
    }

    private void readSwitchJobs(JsonReader reader, List<SwitchJobRecord> out) throws IOException {
        reader.beginArray();
        while (reader.hasNext()) {
            String jobId = null, phase = null, decisionId = null, awaitingPkg = null, awaitingReason = null;
            FreezeMethod fromMethod = null, toMethod = null;
            boolean noMoreAsking = false;
            long createdAtMs = 0;
            List<SwitchItemRecord> items = new ArrayList<>();
            reader.beginObject();
            while (reader.hasNext()) {
                String k = reader.nextName();
                if (reader.peek() == JsonToken.NULL) {
                    reader.nextNull();
                    continue;
                }
                switch (k) {
                    case "jobId": jobId = reader.nextString(); break;
                    case "fromMethod": fromMethod = parseEnum(FreezeMethod.class, reader.nextString()); break;
                    case "toMethod": toMethod = parseEnum(FreezeMethod.class, reader.nextString()); break;
                    case "phase": phase = reader.nextString(); break;
                    case "decisionId": decisionId = reader.nextString(); break;
                    case "awaitingPkg": awaitingPkg = reader.nextString(); break;
                    case "awaitingReason": awaitingReason = reader.nextString(); break;
                    case "noMoreAsking": noMoreAsking = reader.nextBoolean(); break;
                    case "createdAtMs": createdAtMs = reader.nextLong(); break;
                    case "items": readSwitchItems(reader, items); break;
                    default: reader.skipValue(); break;
                }
            }
            reader.endObject();
            if (jobId != null) {
                out.add(new SwitchJobRecord(jobId, fromMethod, toMethod, phase, decisionId,
                        awaitingPkg, awaitingReason, noMoreAsking, createdAtMs, items));
            }
        }
        reader.endArray();
    }

    private void readSwitchItems(JsonReader reader, List<SwitchItemRecord> out) throws IOException {
        reader.beginArray();
        while (reader.hasNext()) {
            String itemId = null, pkg = null, itemState = null, failureReason = null;
            FreezeMethod beforeMethod = null, afterMethod = null;
            reader.beginObject();
            while (reader.hasNext()) {
                String k = reader.nextName();
                if (reader.peek() == JsonToken.NULL) {
                    reader.nextNull();
                    continue;
                }
                switch (k) {
                    case "itemId": itemId = reader.nextString(); break;
                    case "pkg": pkg = reader.nextString(); break;
                    case "itemState": itemState = reader.nextString(); break;
                    case "failureReason": failureReason = reader.nextString(); break;
                    case "beforeMethod": beforeMethod = parseEnum(FreezeMethod.class, reader.nextString()); break;
                    case "afterMethod": afterMethod = parseEnum(FreezeMethod.class, reader.nextString()); break;
                    default: reader.skipValue(); break;
                }
            }
            reader.endObject();
            if (pkg != null) {
                out.add(new SwitchItemRecord(itemId, pkg, itemState, failureReason, beforeMethod, afterMethod));
            }
        }
        reader.endArray();
    }

    private void readRetiredShortcuts(JsonReader reader, List<RetiredShortcutRecord> out) throws IOException {
        reader.beginArray();
        while (reader.hasNext()) {
            String tokenHash = null, pkg = null;
            int userId = 0;
            long retiredAtMs = 0;
            reader.beginObject();
            while (reader.hasNext()) {
                String k = reader.nextName();
                if (reader.peek() == JsonToken.NULL) {
                    reader.nextNull();
                    continue;
                }
                switch (k) {
                    case "tokenHash": tokenHash = reader.nextString(); break;
                    case "pkg": pkg = reader.nextString(); break;
                    case "userId": userId = reader.nextInt(); break;
                    case "retiredAtMs": retiredAtMs = reader.nextLong(); break;
                    default: reader.skipValue(); break;
                }
            }
            reader.endObject();
            if (tokenHash != null && pkg != null) {
                out.add(new RetiredShortcutRecord(tokenHash, pkg, userId, retiredAtMs));
            }
        }
        reader.endArray();
    }

    private static void readStringArray(JsonReader reader, List<String> out) throws IOException {
        reader.beginArray();
        while (reader.hasNext()) {
            out.add(reader.nextString());
        }
        reader.endArray();
    }

    private void writeRoot(JsonWriter writer, Snapshot s) throws IOException {
        writer.beginObject();
        writer.name("schema").value(CURRENT_SCHEMA);

        writer.name("entries").beginArray();
        for (ManagedEntry e : s.entries.values()) {
            writer.beginObject();
            writer.name("pkg").value(e.packageName);
            writer.name("iconHidden").value(e.iconHidden);
            writer.name("frozen").value(e.frozen);
            writeNullableString(writer, "frozenBy", e.frozenBy == null ? null : e.frozenBy.name());
            writeNullableString(writer, "appliedBy", e.appliedBy == null ? null : e.appliedBy.name());
            writer.name("applied").value(e.applied.name());
            writer.name("appliedAt").value(e.appliedAtMs);
            writer.name("verifiedAt").value(e.verifiedAtMs);
            writeNullableString(writer, "label", e.label);
            writer.name("thawed").value(e.thawed);
            writer.name("thawedAt").value(e.thawedAtMs);
            if (e.origEnabledRaw != null) {
                writer.name("origEnabledRaw").value(e.origEnabledRaw);
            }
            writer.name("schema").value(e.schema);
            writer.endObject();
        }
        writer.endArray();

        writer.name("pending").beginArray();
        for (PendingRecord p : s.pending) {
            writer.beginObject();
            writer.name("pkg").value(p.pkg);
            writer.name("since").value(p.sinceMs);
            writer.name("trigger").value(p.trigger);
            writer.name("attempts").value(p.attempts);
            writeNullableString(writer, "deferReason", p.deferReason);
            writer.name("dueAtMs").value(p.dueAtMs);
            writer.name("nextRetryAtMs").value(p.nextRetryAtMs);
            writer.name("epoch").value(p.epoch);
            writeNullableString(writer, "pendingId", p.pendingId);
            writer.endObject();
        }
        writer.endArray();

        if (!s.intents.isEmpty()) {
            writer.name("intents").beginArray();
            for (IntentRecord i : s.intents) {
                writer.beginObject();
                writer.name("id").value(i.id);
                writeNullableString(writer, "jobId", i.jobId);
                writeNullableString(writer, "itemId", i.itemId);
                writeNullableString(writer, "step", i.step);
                writer.name("pkg").value(i.pkg);
                writer.name("userId").value(i.userId);
                writeNullableString(writer, "op", i.op);
                writeNullableString(writer, "fromMethod", i.fromMethod == null ? null : i.fromMethod.name());
                writeNullableString(writer, "toMethod", i.toMethod == null ? null : i.toMethod.name());
                writeNullableString(writer, "origState", i.origState);
                writeNullableString(writer, "channel", i.channel == null ? null : i.channel.name());
                if (i.origEnabledRaw != null) {
                    writer.name("origEnabledRaw").value(i.origEnabledRaw);
                }
                writer.name("issuedAtMs").value(i.issuedAtMs);
                writer.name("settleUntilMs").value(i.settleUntilMs);
                writer.name("phase").value(i.phase.name());
                writer.name("commandFinished").value(i.commandFinished);
                writeNullableString(writer, "dispatchBootId", i.dispatchBootId);
                if (i.generation > 0L) {
                    writer.name("generation").value(i.generation);
                }
                writer.endObject();
            }
            writer.endArray();
        }

        if (!s.clearIntents.isEmpty()) {
            writer.name("clearIntents").beginArray();
            for (ClearIntentRecord c : s.clearIntents) {
                writer.beginObject();
                writer.name("id").value(c.id);
                writeNullableString(writer, "phase", c.phase);
                writer.name("createdAtMs").value(c.createdAtMs);
                writeStringArray(writer, "packages", c.packages);
                writeStringArray(writer, "baselineHidden", c.baselineHidden);
                writeStringArray(writer, "removeFromHidden", c.removeFromHidden);
                writeNullableString(writer, "saveIntentId", c.saveIntentId);
                writer.endObject();
            }
            writer.endArray();
        }

        if (!s.pendingRetires.isEmpty()) {
            writer.name("pendingRetires").beginArray();
            for (PendingRetireRecord pr : s.pendingRetires) {
                writer.beginObject();
                writer.name("pkg").value(pr.pkg);
                writer.name("userId").value(pr.userId);
                writer.name("createdAtMs").value(pr.createdAtMs);
                writer.endObject();
            }
            writer.endArray();
        }

        if (!s.saveIntents.isEmpty()) {
            writer.name("saveIntents").beginArray();
            for (SaveIntentRecord sv : s.saveIntents) {
                writer.beginObject();
                writer.name("id").value(sv.id);
                writeNullableString(writer, "step", sv.step);
                writeNullableString(writer, "phase", sv.phase);
                writer.name("createdAtMs").value(sv.createdAtMs);
                writeStringArray(writer, "addPackages", sv.addPackages);
                writeStringArray(writer, "removePackages", sv.removePackages);
                writeStringArray(writer, "baselinePackages", sv.baselinePackages);
                if (!sv.retirePackages.isEmpty()) {
                    writeStringArray(writer, "retirePackages", sv.retirePackages);
                }
                writer.endObject();
            }
            writer.endArray();
        }

        if (!s.switchJobs.isEmpty()) {
            writer.name("switchJobs").beginArray();
            for (SwitchJobRecord j : s.switchJobs) {
                writer.beginObject();
                writer.name("jobId").value(j.jobId);
                writeNullableString(writer, "fromMethod", j.fromMethod == null ? null : j.fromMethod.name());
                writeNullableString(writer, "toMethod", j.toMethod == null ? null : j.toMethod.name());
                writeNullableString(writer, "phase", j.phase);
                writeNullableString(writer, "decisionId", j.decisionId);
                writeNullableString(writer, "awaitingPkg", j.awaitingPkg);
                writeNullableString(writer, "awaitingReason", j.awaitingReason);
                writer.name("noMoreAsking").value(j.noMoreAsking);
                writer.name("createdAtMs").value(j.createdAtMs);
                writer.name("items").beginArray();
                for (SwitchItemRecord item : j.items) {
                    writer.beginObject();
                    writeNullableString(writer, "itemId", item.itemId);
                    writer.name("pkg").value(item.pkg);
                    writeNullableString(writer, "itemState", item.itemState);
                    writeNullableString(writer, "failureReason", item.failureReason);
                    writeNullableString(writer, "beforeMethod", item.beforeMethod == null ? null : item.beforeMethod.name());
                    writeNullableString(writer, "afterMethod", item.afterMethod == null ? null : item.afterMethod.name());
                    writer.endObject();
                }
                writer.endArray();
                writer.endObject();
            }
            writer.endArray();
        }

        if (!s.retiredShortcuts.isEmpty()) {
            writer.name("retiredShortcuts").beginArray();
            for (RetiredShortcutRecord r : s.retiredShortcuts) {
                writer.beginObject();
                writer.name("tokenHash").value(r.tokenHash);
                writer.name("pkg").value(r.pkg);
                writer.name("userId").value(r.userId);
                writer.name("retiredAtMs").value(r.retiredAtMs);
                writer.endObject();
            }
            writer.endArray();
        }

        writer.endObject();
    }

    private static void writeNullableString(JsonWriter writer, String name, String val) throws IOException {
        if (val != null) {
            writer.name(name).value(val);
        }
    }

    private static void writeStringArray(JsonWriter writer, String name, List<String> list) throws IOException {
        writer.name(name).beginArray();
        for (String item : list) {
            writer.value(item);
        }
        writer.endArray();
    }

    private static <E extends Enum<E>> E parseEnum(Class<E> cls, String raw) {
        return parseEnumOrDefault(cls, raw, null);
    }

    private static <E extends Enum<E>> E parseEnumOrDefault(Class<E> cls, String raw, E fallback) {
        if (raw == null) {
            return fallback;
        }
        try {
            return Enum.valueOf(cls, raw);
        } catch (IllegalArgumentException ignored) {
            return fallback;
        }
    }
}
