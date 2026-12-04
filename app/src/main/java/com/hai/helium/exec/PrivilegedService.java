package com.hai.helium.exec;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Process;
import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Shizuku UserService 实现（A-T01 / A-R01 / A-R10）。
 *
 * <p>安全边界：
 * <ol>
 *   <li>期望调用者 UID 由服务端自身通过系统 {@link PackageManager} 查询 {@code com.hai.helium}，
 *       不信任客户端传入参数；无法取得期望 UID 时拒绝一切请求（含 {@link #getVersion()}）；</li>
 *   <li>{@link #getVersion()} 与 {@link #execute(PrivRequest)} 均在 Binder 入口线程先读取并校验
 *       {@code callingUid}，再将已校验请求投递至工作线程；</li>
 *   <li>使用 {@link OperationTable#buildArgv} 固定参数数组经 {@link ProcessBuilder} 直接执行，不经 shell。</li>
 * </ol>
 */
public final class PrivilegedService extends IPrivilegedService.Stub {

    private static final String TAG = "HeliumPrivSvc";
    public static final int SERVICE_VERSION = 2;
    public static final int OP_UNKNOWN = 0;
    public static final int OP_IN_FLIGHT = 1;
    public static final int OP_FINISHED = 2;
    private static final long COMMAND_TIMEOUT_MS = 8_000L;

    public interface CallingUidSupplier {
        int getCallingUid();
    }

    public interface ExpectedUidResolver {
        /** 返回期望的 com.hai.helium UID；不可得时返回 -1。 */
        int resolveExpectedUid();
    }

    public interface ProcessRunner {
        ProcessOutput run(List<String> argv, long timeoutMs) throws Exception;
    }

    public static final class ProcessOutput {
        public final int exitCode;
        public final String stdout;
        public final String stderr;
        public final boolean timedOut;
        public final boolean processExited;

        public ProcessOutput(int exitCode, String stdout, String stderr, boolean timedOut) {
            this(exitCode, stdout, stderr, timedOut, !timedOut);
        }

        public ProcessOutput(int exitCode, String stdout, String stderr, boolean timedOut, boolean processExited) {
            this.exitCode = exitCode;
            this.stdout = stdout == null ? "" : stdout;
            this.stderr = stderr == null ? "" : stderr;
            this.timedOut = timedOut;
            this.processExited = processExited;
        }
    }

    private final CallingUidSupplier callingUidSupplier;
    private final ExpectedUidResolver expectedUidResolver;
    private final int serviceUid;
    private final ProcessRunner processRunner;
    private final ConcurrentHashMap<String, Integer> opStates = new ConcurrentHashMap<>();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "HeliumShizukuSvc");
        t.setDaemon(true);
        return t;
    });

    /** Shizuku UserService 反射构造器（带 Context）。 */
    public PrivilegedService(Context context) {
        this(Binder::getCallingUid,
                () -> resolveUidFromContext(context),
                Process.myUid(),
                PrivilegedService::execArgv);
    }

    /** 备用无参构造器（供反射兼容；无 Context 时 expectedUid 不可得将拒绝全部请求）。 */
    public PrivilegedService() {
        this(Binder::getCallingUid, () -> -1, Process.myUid(), PrivilegedService::execArgv);
    }

    /** 测试用构造器。 */
    PrivilegedService(CallingUidSupplier callingUidSupplier,
                      ExpectedUidResolver expectedUidResolver,
                      int serviceUid,
                      ProcessRunner processRunner) {
        this.callingUidSupplier = callingUidSupplier;
        this.expectedUidResolver = expectedUidResolver;
        this.serviceUid = serviceUid;
        this.processRunner = processRunner;
    }

    @Override
    public int getVersion() {
        // R01: 必须在 Binder 入口线程校验调用者 UID
        if (!isCallerAuthorizedOnEntryThread()) {
            throw new SecurityException("Unauthorized caller for getVersion");
        }
        return SERVICE_VERSION;
    }

    @Override
    public PrivResult execute(PrivRequest req) {
        // R01: 在 Binder 入口线程、移交工作线程之前读取并校验 callingUid
        if (!isCallerAuthorizedOnEntryThread()) {
            return PrivResult.rejected("Unauthorized caller");
        }
        if (req == null) {
            return PrivResult.rejected("Null request");
        }
        OperationTable.ValidationResult validation = OperationTable.validate(
                req.op, req.pkg, req.userId, serviceUid, null);
        if (!validation.ok) {
            return new PrivResult(validation.rejectOutcome, -1, validation.reason,
                    -1, null, PackageStateData.FGS_UNKNOWN);
        }

        final OperationTable.OpCode opCode = validation.opCode;
        final List<String> argv = OperationTable.buildArgv(opCode, req.pkg, req.userId);
        final String opId = req.opId;
        if (opId != null && !opId.isEmpty()) {
            opStates.put(opId, OP_IN_FLIGHT);
        }

        Future<PrivResult> future = worker.submit((Callable<PrivResult>) () -> {
            PrivResult res = executeValidatedOnWorker(opCode, req.pkg, req.userId, argv, opId);
            if (opId != null && !opId.isEmpty()
                    && res.outcome != PrivResult.OUTCOME_TIMEOUT
                    && res.outcome != PrivResult.OUTCOME_CHANNEL_LOST) {
                opStates.put(opId, OP_FINISHED);
            }
            return res;
        });
        try {
            return future.get(COMMAND_TIMEOUT_MS + 1_000L, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            return PrivResult.timeout("Worker timed out");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return PrivResult.timeout("Binder wait interrupted");
        } catch (ExecutionException e) {
            return new PrivResult(PrivResult.OUTCOME_CHANNEL_LOST, -1,
                    e.getCause() == null ? "Execution error" : e.getCause().getMessage(),
                    -1, null, PackageStateData.FGS_UNKNOWN);
        }
    }

    @Override
    public int queryOpStatus(PrivRequest req) {
        if (!isCallerAuthorizedOnEntryThread()) {
            throw new SecurityException("Unauthorized caller for queryOpStatus");
        }
        String opId = req != null ? req.opId : null;
        if (opId == null || opId.isEmpty()) {
            return OP_UNKNOWN;
        }
        return opStates.getOrDefault(opId, OP_UNKNOWN);
    }

    /** 仅在 Binder 入口线程调用。 */
    private boolean isCallerAuthorizedOnEntryThread() {
        int callerUid = callingUidSupplier.getCallingUid();
        int expectedUid = expectedUidResolver.resolveExpectedUid();
        if (expectedUid <= 0 || callerUid <= 0) {
            return false;
        }
        return callerUid == expectedUid;
    }

    private PrivResult executeValidatedOnWorker(OperationTable.OpCode opCode,
                                                String pkg,
                                                int userId,
                                                List<String> argv,
                                                String opId) {
        ProcessOutput out;
        try {
            out = processRunner.run(argv, COMMAND_TIMEOUT_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return PrivResult.timeout("Process wait interrupted");
        } catch (Throwable t) {
            return new PrivResult(PrivResult.OUTCOME_CHANNEL_LOST, -1,
                    t.getMessage(), -1, null, PackageStateData.FGS_UNKNOWN);
        }
        if (out.timedOut) {
            if (out.processExited && opId != null && !opId.isEmpty()) {
                opStates.put(opId, OP_FINISHED);
            }
            return PrivResult.timeout("Command timed out");
        }

        if (opCode == OperationTable.OpCode.PROBE_ID) {
            if (out.exitCode != 0) {
                return new PrivResult(PrivResult.OUTCOME_REJECTED, out.exitCode, out.stderr,
                        -1, null, PackageStateData.FGS_UNKNOWN);
            }
            try {
                int uid = Integer.parseInt(out.stdout.trim());
                return new PrivResult(PrivResult.OUTCOME_OK, 0, out.stderr,
                        uid, null, PackageStateData.FGS_UNKNOWN);
            } catch (NumberFormatException e) {
                return new PrivResult(PrivResult.OUTCOME_REJECTED, out.exitCode, out.stderr,
                        -1, null, PackageStateData.FGS_UNKNOWN);
            }
        }

        if (opCode == OperationTable.OpCode.READ_PACKAGE_STATE) {
            PackageStateData data = DumpsysParser.parsePackageState(out.stdout, out.exitCode, pkg, userId);
            int outcome = out.exitCode == 0 ? PrivResult.OUTCOME_OK : PrivResult.OUTCOME_REJECTED;
            return new PrivResult(outcome, out.exitCode, out.stderr,
                    -1, data, PackageStateData.FGS_UNKNOWN);
        }

        if (opCode == OperationTable.OpCode.READ_FGS_STATE) {
            int fgs = DumpsysParser.parseFgsState(out.stdout, out.exitCode, pkg, userId);
            int outcome = out.exitCode == 0 ? PrivResult.OUTCOME_OK : PrivResult.OUTCOME_REJECTED;
            return new PrivResult(outcome, out.exitCode, out.stderr,
                    -1, null, fgs);
        }

        int outcome = out.exitCode == 0 ? PrivResult.OUTCOME_OK : PrivResult.OUTCOME_REJECTED;
        return new PrivResult(outcome, out.exitCode, out.stderr,
                -1, null, PackageStateData.FGS_UNKNOWN);
    }

    private static int resolveUidFromContext(Context context) {
        if (context == null) {
            return -1;
        }
        try {
            PackageManager pm = context.getPackageManager();
            if (pm == null) {
                return -1;
            }
            return pm.getApplicationInfo(OperationTable.HELIUM_PACKAGE, 0).uid;
        } catch (Throwable t) {
            Log.w(TAG, "Failed to resolve expected UID: " + t.getClass().getSimpleName());
            return -1;
        }
    }

    private static ProcessOutput execArgv(List<String> argv, long timeoutMs) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(argv);
        java.lang.Process proc = pb.start();
        StringBuilder stdout = new StringBuilder();
        StringBuilder stderr = new StringBuilder();
        Thread outThread = new Thread(() -> readStream(proc.getInputStream(), stdout));
        Thread errThread = new Thread(() -> readStream(proc.getErrorStream(), stderr));
        outThread.start();
        errThread.start();
        boolean finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
        if (!finished) {
            proc.destroyForcibly();
            boolean exitedAfterKill = proc.waitFor(1_000L, TimeUnit.MILLISECONDS);
            outThread.join(500);
            errThread.join(500);
            return new ProcessOutput(-1, stdout.toString(), stderr.toString(), true, exitedAfterKill);
        }
        outThread.join(1000);
        errThread.join(1000);
        return new ProcessOutput(proc.exitValue(), stdout.toString(), stderr.toString(), false, true);
    }

    private static void readStream(java.io.InputStream is, StringBuilder sb) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(line);
            }
        } catch (Throwable ignored) {
        }
    }

    public void shutdown() {
        worker.shutdownNow();
    }
}
