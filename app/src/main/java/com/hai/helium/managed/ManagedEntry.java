package com.hai.helium.managed;

import java.util.Objects;

/**
 * 受管列表中的单个应用条目（每个包名一条）。
 *
 * <p>不可变值对象；通过 {@link Builder} 或 {@link #toBuilder()} 构造新副本。
 */
public final class ManagedEntry {

    public static final int CURRENT_SCHEMA = 1;

    public final String packageName;
    /** 开关 1：收纳（权威真相源为框架 HiddenSet；此字段为镜像）。 */
    public final boolean iconHidden;
    /** 开关 2：冻结意图。 */
    public final boolean frozen;
    /** 实际正在按哪种方式冻结；未被冻结（含临时解冻、从未冻结）为 null。 */
    public final FreezeMethod frozenBy;
    /** 施加该冻结的通道；frozenBy == null 时可为 null。 */
    public final ChannelId appliedBy;
    /** 最后一次确认的实际状态。 */
    public final AppliedState applied;
    public final long appliedAtMs;
    public final long verifiedAtMs;
    /** 缓存的展示名称（冻结后系统可能无法直接读取）。 */
    public final String label;
    /** 临时解冻标记（仅当由氦自己解冻且尚未重新冻结时为 true）。 */
    public final boolean thawed;
    public final long thawedAtMs;
    /**
     * DISABLE 施加前读取到的原始 enabled setting 整数值（PackageManager.COMPONENT_ENABLED_STATE_*），
     * 用于撤销时区分 DEFAULT 与 ENABLED（R06）。null 表示未知或外部导入。
     */
    public final Integer origEnabledRaw;
    public final int schema;
    /** 派生标记：ManagedStore 记录 iconHidden=true 但 ConfigStore 中缺失，需用户核对。 */
    public final boolean needsVerification;

    private ManagedEntry(Builder b) {
        if (b.packageName == null || b.packageName.trim().isEmpty()) {
            throw new IllegalArgumentException("packageName must not be blank");
        }
        this.packageName = b.packageName.trim();
        this.iconHidden = b.iconHidden;
        this.frozen = b.frozen;
        this.frozenBy = b.frozenBy;
        this.appliedBy = b.appliedBy;
        this.applied = b.applied != null ? b.applied : AppliedState.NORMAL;
        this.appliedAtMs = b.appliedAtMs;
        this.verifiedAtMs = b.verifiedAtMs;
        this.label = b.label;
        this.thawed = b.thawed;
        this.thawedAtMs = b.thawedAtMs;
        this.origEnabledRaw = b.origEnabledRaw;
        this.schema = b.schema > 0 ? b.schema : CURRENT_SCHEMA;
        this.needsVerification = b.needsVerification;
    }

    /** 是否在受管列表中（两项都关则不在列表中）。 */
    public boolean inList() {
        return iconHidden || frozen;
    }

    /** 所属主页分区；不在列表中返回 null。 */
    public Zone zone() {
        if (frozen) {
            return Zone.FROZEN;
        }
        if (iconHidden) {
            return Zone.ICON_ONLY;
        }
        return null;
    }

    /**
     * 方式待统一：frozen 且 frozenBy 存在，且已设置全局方式并与之不同。
     */
    public boolean methodMismatch(FreezeMethod global) {
        return frozen && frozenBy != null && global != null && frozenBy != global;
    }

    public Builder toBuilder() {
        return new Builder(this);
    }

    public static Builder builder(String packageName) {
        return new Builder(packageName);
    }

    /** 为旧用户 HiddenSet 合成的隐式收纳条目（零迁移）。 */
    public static ManagedEntry implicitHidden(String packageName) {
        return builder(packageName)
                .iconHidden(true)
                .frozen(false)
                .applied(AppliedState.NORMAL)
                .build();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ManagedEntry)) return false;
        ManagedEntry that = (ManagedEntry) o;
        return iconHidden == that.iconHidden
                && frozen == that.frozen
                && appliedAtMs == that.appliedAtMs
                && verifiedAtMs == that.verifiedAtMs
                && thawed == that.thawed
                && thawedAtMs == that.thawedAtMs
                && schema == that.schema
                && needsVerification == that.needsVerification
                && packageName.equals(that.packageName)
                && frozenBy == that.frozenBy
                && appliedBy == that.appliedBy
                && applied == that.applied
                && Objects.equals(label, that.label)
                && Objects.equals(origEnabledRaw, that.origEnabledRaw);
    }

    @Override
    public int hashCode() {
        return Objects.hash(packageName, iconHidden, frozen, frozenBy, appliedBy, applied,
                appliedAtMs, verifiedAtMs, label, thawed, thawedAtMs, origEnabledRaw, schema,
                needsVerification);
    }

    public static final class Builder {
        private final String packageName;
        private boolean iconHidden;
        private boolean frozen;
        private FreezeMethod frozenBy;
        private ChannelId appliedBy;
        private AppliedState applied = AppliedState.NORMAL;
        private long appliedAtMs;
        private long verifiedAtMs;
        private String label;
        private boolean thawed;
        private long thawedAtMs;
        private Integer origEnabledRaw;
        private int schema = CURRENT_SCHEMA;
        private boolean needsVerification;

        private Builder(String packageName) {
            this.packageName = packageName;
        }

        private Builder(ManagedEntry src) {
            this.packageName = src.packageName;
            this.iconHidden = src.iconHidden;
            this.frozen = src.frozen;
            this.frozenBy = src.frozenBy;
            this.appliedBy = src.appliedBy;
            this.applied = src.applied;
            this.appliedAtMs = src.appliedAtMs;
            this.verifiedAtMs = src.verifiedAtMs;
            this.label = src.label;
            this.thawed = src.thawed;
            this.thawedAtMs = src.thawedAtMs;
            this.origEnabledRaw = src.origEnabledRaw;
            this.schema = src.schema;
            this.needsVerification = src.needsVerification;
        }

        public Builder iconHidden(boolean iconHidden) {
            this.iconHidden = iconHidden;
            return this;
        }

        public Builder frozen(boolean frozen) {
            this.frozen = frozen;
            return this;
        }

        public Builder frozenBy(FreezeMethod frozenBy) {
            this.frozenBy = frozenBy;
            return this;
        }

        public Builder appliedBy(ChannelId appliedBy) {
            this.appliedBy = appliedBy;
            return this;
        }

        public Builder applied(AppliedState applied) {
            this.applied = applied;
            return this;
        }

        public Builder appliedAtMs(long appliedAtMs) {
            this.appliedAtMs = appliedAtMs;
            return this;
        }

        public Builder verifiedAtMs(long verifiedAtMs) {
            this.verifiedAtMs = verifiedAtMs;
            return this;
        }

        public Builder label(String label) {
            this.label = label;
            return this;
        }

        public Builder thawed(boolean thawed) {
            this.thawed = thawed;
            return this;
        }

        public Builder thawedAtMs(long thawedAtMs) {
            this.thawedAtMs = thawedAtMs;
            return this;
        }

        public Builder origEnabledRaw(Integer origEnabledRaw) {
            this.origEnabledRaw = origEnabledRaw;
            return this;
        }

        public Builder schema(int schema) {
            this.schema = schema;
            return this;
        }

        public Builder needsVerification(boolean needsVerification) {
            this.needsVerification = needsVerification;
            return this;
        }

        public ManagedEntry build() {
            return new ManagedEntry(this);
        }
    }
}
