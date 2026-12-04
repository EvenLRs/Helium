package com.hai.helium.exec;

import com.hai.helium.managed.ChannelId;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 可编程假执行器，供 P3–P10 单元测试使用。
 */
public final class FakeExecutor implements PrivilegedExecutor {

    public interface Handler {
        ExecResult handle(Operation op);
    }

    private final ChannelId channelId;
    private final Capabilities capabilities;
    private final List<Operation> recorded = Collections.synchronizedList(new ArrayList<>());
    private Handler handler = op -> ExecResult.ok();
    private volatile boolean confirmCommandsFinished = false;
    private final java.util.Set<String> confirmedOpIds =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    private volatile String bootId = null;

    public FakeExecutor(ChannelId channelId, Capabilities capabilities) {
        this.channelId = channelId;
        this.capabilities = capabilities;
    }

    public static FakeExecutor root() {
        return new FakeExecutor(ChannelId.ROOT, Capabilities.fromUid(ChannelId.ROOT, 0));
    }

    public static FakeExecutor shizukuAdb() {
        return new FakeExecutor(ChannelId.SHIZUKU_ADB, Capabilities.fromUid(ChannelId.SHIZUKU_ADB, 2000));
    }

    public void setHandler(Handler handler) {
        this.handler = handler;
    }

    public FakeExecutor setConfirmCommandsFinished(boolean confirmCommandsFinished) {
        this.confirmCommandsFinished = confirmCommandsFinished;
        return this;
    }

    public FakeExecutor confirmOpFinished(String opId) {
        if (opId != null) {
            confirmedOpIds.add(opId);
        }
        return this;
    }

    public FakeExecutor setBootId(String bootId) {
        this.bootId = bootId;
        return this;
    }

    @Override
    public String currentBootId() {
        return bootId;
    }

    @Override
    public boolean isCommandConfirmedFinished(String opId, ChannelId intentChannel, String dispatchBootId) {
        if (BootIdReader.hasRebooted(dispatchBootId, bootId)) {
            return true;
        }
        if (intentChannel != null && intentChannel != this.channelId) {
            return false;
        }
        return confirmCommandsFinished || (opId != null && confirmedOpIds.contains(opId));
    }

    public List<Operation> recorded() {
        return new ArrayList<>(recorded);
    }

    public void clearRecorded() {
        recorded.clear();
    }

    @Override
    public ChannelId channelId() {
        return channelId;
    }

    @Override
    public Capabilities capabilities() {
        return capabilities;
    }

    @Override
    public ExecResult run(Operation op) {
        recorded.add(op);
        return handler.handle(op);
    }
}
