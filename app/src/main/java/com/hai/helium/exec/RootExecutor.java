package com.hai.helium.exec;

import com.hai.helium.managed.ChannelId;
import com.topjohnwu.superuser.Shell;

import java.io.File;
import java.io.IOException;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Root 执行器（libsu `Shell.cmd(singleString)`，8s 超时，R01）。
 */
public final class RootExecutor implements PrivilegedExecutor {

    public static final long DEFAULT_TIMEOUT_MS = 8_000L;

    public interface ShellRunner {
        ShellOutput runSingleCommand(String singleCommand);
    }

    public interface ShellSessionManager {
        void closeCachedIfNotRoot();
    }

    public static final class ShellOutput {
        public final boolean isSuccess;
        public final int code;
        public final String stdout;
        public final String stderr;

        public ShellOutput(boolean isSuccess, int code, String stdout, String stderr) {
            this.isSuccess = isSuccess;
            this.code = code;
            this.stdout = stdout == null ? "" : stdout;
            this.stderr = stderr == null ? "" : stderr;
        }
    }

    private static final ShellRunner LIBSU_RUNNER = singleCommand -> {
        Shell.Result result = Shell.cmd(singleCommand).exec();
        return new ShellOutput(
                result.isSuccess(),
                result.getCode(),
                String.join("\n", result.getOut()),
                String.join("\n", result.getErr()));
    };

    private static final ShellSessionManager LIBSU_SESSION_MANAGER = () -> {
        Shell cached = Shell.getCachedShell();
        if (cached != null && !cached.isRoot()) {
            try {
                cached.close();
            } catch (IOException ignored) {
            }
        }
    };

    private final ShellRunner runner;
    private final ShellSessionManager sessionManager;
    private final long timeoutMs;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "HeliumRootExec");
        t.setDaemon(true);
        return t;
    });
    private volatile Capabilities cachedCapabilities = Capabilities.fromUid(ChannelId.ROOT, 0);
    private final Set<String> inFlightOpIds = ConcurrentHashMap.newKeySet();
    private final Set<String> finishedOpIds = ConcurrentHashMap.newKeySet();
    private final File markerDir;

    public RootExecutor() {
        this(LIBSU_RUNNER, LIBSU_SESSION_MANAGER, DEFAULT_TIMEOUT_MS, null);
    }

    public RootExecutor(File markerDir) {
        this(LIBSU_RUNNER, LIBSU_SESSION_MANAGER, DEFAULT_TIMEOUT_MS, markerDir);
    }

    public RootExecutor(ShellRunner runner, long timeoutMs) {
        this(runner, LIBSU_SESSION_MANAGER, timeoutMs, null);
    }

    public RootExecutor(ShellRunner runner, ShellSessionManager sessionManager, long timeoutMs) {
        this(runner, sessionManager, timeoutMs, null);
    }

    public RootExecutor(ShellRunner runner, ShellSessionManager sessionManager, long timeoutMs, File markerDir) {
        this.runner = Objects.requireNonNull(runner, "runner");
        this.sessionManager = Objects.requireNonNull(sessionManager, "sessionManager");
        this.timeoutMs = timeoutMs;
        this.markerDir = markerDir;
    }

    @Override
    public ChannelId channelId() {
        return ChannelId.ROOT;
    }

    @Override
    public Capabilities capabilities() {
        return cachedCapabilities;
    }

    public void updateCapabilities(Capabilities capabilities) {
        if (capabilities != null) {
            this.cachedCapabilities = capabilities;
        }
    }

    /** 探测 Root 是否可用及 uid（只读 {@code id -u}）。 */
    public ExecResult probeId() {
        return probeId(false);
    }

    /** 探测 Root；当 {@code resetNonRootSession=true} 时，若缓存主 Shell 非 root 则先关闭重建。 */
    public ExecResult probeId(boolean resetNonRootSession) {
        return runInternal(Operation.probeId(), resetNonRootSession);
    }

    @Override
    public ExecResult run(Operation op) {
        return runInternal(op, false);
    }

    File markerDirForTest() {
        return markerDir;
    }

    @Override
    public boolean isCommandConfirmedFinished(String opId, ChannelId intentChannel, String dispatchBootId) {
        if (BootIdReader.hasRebooted(dispatchBootId, currentBootId())) {
            return true;
        }
        if (intentChannel != ChannelId.ROOT) {
            return false;
        }
        if (opId == null || opId.isEmpty() || inFlightOpIds.contains(opId)) {
            return false;
        }
        return markerDir != null ? markerExists(opId) : finishedOpIds.contains(opId);
    }

    private boolean markerExists(String opId) {
        if (markerDir == null || opId == null || opId.isEmpty()) {
            return false;
        }
        return new File(markerDir, sanitizeOpId(opId) + ".done").isFile();
    }

    private static String sanitizeOpId(String opId) {
        return opId.replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    private ExecResult runInternal(Operation op, boolean resetNonRootSession) {
        if (op == null) {
            return ExecResult.of(ExecResult.Status.REJECTED, "null operation");
        }
        OperationTable.OpCode opCode = op.toOpCode();
        OperationTable.ValidationResult validation = OperationTable.validate(
                opCode.code, op.pkg, op.userId, 0, null);
        if (!validation.ok) {
            return mapValidationFailure(validation);
        }
        final String opId = op.opId;
        final boolean isMutation = op.kind == Operation.Kind.APPLY || op.kind == Operation.Kind.UNDO;
        final boolean trackOp = opId != null && !opId.isEmpty();
        final String command;
        if (trackOp && isMutation && markerDir != null) {
            if (!markerDir.exists()) {
                markerDir.mkdirs();
            }
            String markerPath = new File(markerDir, sanitizeOpId(opId) + ".done").getAbsolutePath();
            command = RootCommandBuilder.buildSingleCommandWithMarker(opCode, op.pkg, op.userId, markerPath);
        } else {
            command = RootCommandBuilder.buildSingleCommand(opCode, op.pkg, op.userId);
        }
        if (trackOp) {
            inFlightOpIds.add(opId);
        }
        Future<ShellOutput> future = executor.submit((Callable<ShellOutput>) () -> {
            try {
                if (resetNonRootSession) {
                    sessionManager.closeCachedIfNotRoot();
                }
                ShellOutput res = runner.runSingleCommand(command);
                if (trackOp && markerDir == null && res != null && res.code >= 0) {
                    finishedOpIds.add(opId);
                }
                return res;
            } finally {
                if (trackOp) {
                    inFlightOpIds.remove(opId);
                }
            }
        });
        ShellOutput out;
        try {
            out = future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            return ExecResult.of(ExecResult.Status.TIMEOUT, "Root command timed out");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ExecResult.of(ExecResult.Status.CHANNEL_LOST, "Interrupted");
        } catch (ExecutionException e) {
            return ExecResult.of(ExecResult.Status.CHANNEL_LOST,
                    e.getCause() == null ? "Root execution failed" : e.getCause().getMessage());
        }

        if (opCode == OperationTable.OpCode.PROBE_ID) {
            if (!out.isSuccess) {
                return new ExecResult(ExecResult.Status.REJECTED, out.code, out.stdout, out.stderr,
                        -1, null, PackageStateData.FGS_UNKNOWN);
            }
            try {
                int uid = Integer.parseInt(out.stdout.trim());
                return ExecResult.okWithUid(uid);
            } catch (NumberFormatException e) {
                return new ExecResult(ExecResult.Status.REJECTED, out.code, out.stdout, out.stderr,
                        -1, null, PackageStateData.FGS_UNKNOWN);
            }
        }

        if (opCode == OperationTable.OpCode.READ_PACKAGE_STATE) {
            PackageStateData data = DumpsysParser.parsePackageState(out.stdout, out.code, op.pkg, op.userId);
            return new ExecResult(out.isSuccess ? ExecResult.Status.OK : ExecResult.Status.REJECTED,
                    out.code, out.stdout, out.stderr, -1, data, PackageStateData.FGS_UNKNOWN);
        }

        if (opCode == OperationTable.OpCode.READ_FGS_STATE) {
            int fgs = DumpsysParser.parseFgsState(out.stdout, out.code, op.pkg, op.userId);
            return new ExecResult(out.isSuccess ? ExecResult.Status.OK : ExecResult.Status.REJECTED,
                    out.code, out.stdout, out.stderr, -1, null, fgs);
        }

        if (out == null || out.code < 0) {
            return ExecResult.of(ExecResult.Status.CHANNEL_LOST,
                    out == null ? "Null shell output" : "Shell died (code=" + out.code + ")");
        }
        if (isMutation && trackOp && markerDir != null && !markerExists(opId)) {
            return ExecResult.of(ExecResult.Status.CHANNEL_LOST,
                    "Missing su completion marker for opId=" + opId);
        }
        ExecResult.Status status = out.isSuccess ? ExecResult.Status.OK : ExecResult.Status.REJECTED;
        return new ExecResult(status, out.code, out.stdout, out.stderr,
                -1, null, PackageStateData.FGS_UNKNOWN);
    }

    public void shutdown() {
        executor.shutdownNow();
    }

    private static ExecResult mapValidationFailure(OperationTable.ValidationResult v) {
        switch (v.rejectOutcome) {
            case PrivResult.OUTCOME_UNSUPPORTED:
                return ExecResult.of(ExecResult.Status.UNSUPPORTED, v.reason);
            case PrivResult.OUTCOME_PROTECTED:
                return ExecResult.of(ExecResult.Status.PROTECTED, v.reason);
            case PrivResult.OUTCOME_USER_MISMATCH:
                return ExecResult.of(ExecResult.Status.USER_MISMATCH, v.reason);
            default:
                return ExecResult.of(ExecResult.Status.REJECTED, v.reason);
        }
    }
}
