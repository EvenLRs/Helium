package com.hai.helium.exec;

import com.hai.helium.managed.ChannelId;
import com.hai.helium.managed.FreezeMethod;

import java.util.EnumSet;
import java.util.Objects;

/**
 * 通道能力（由 uid 推导，不做有副作用的"试探"）。
 */
public final class Capabilities {

    public final ChannelId channel;
    public final int uid;
    public final EnumSet<FreezeMethod> methods;
    public final boolean forceStop;

    public Capabilities(ChannelId channel, int uid, EnumSet<FreezeMethod> methods, boolean forceStop) {
        this.channel = Objects.requireNonNull(channel, "channel");
        this.uid = uid;
        this.methods = methods == null || methods.isEmpty()
                ? EnumSet.noneOf(FreezeMethod.class)
                : EnumSet.copyOf(methods);
        this.forceStop = forceStop;
    }

    /** 根据 uid 推导支持的能力：uid 0 支持全部三种方式；uid 2000 不支持 HIDE。 */
    public static Capabilities fromUid(ChannelId channel, int uid) {
        if (uid == 0) {
            return new Capabilities(channel, 0,
                    EnumSet.of(FreezeMethod.DISABLE, FreezeMethod.HIDE, FreezeMethod.SUSPEND), true);
        }
        if (uid == 2000) {
            return new Capabilities(channel, 2000,
                    EnumSet.of(FreezeMethod.DISABLE, FreezeMethod.SUSPEND), true);
        }
        return new Capabilities(channel, uid, EnumSet.noneOf(FreezeMethod.class), false);
    }

    public boolean supports(FreezeMethod method) {
        return method != null && methods.contains(method);
    }
}
