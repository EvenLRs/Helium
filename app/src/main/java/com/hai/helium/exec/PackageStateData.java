package com.hai.helium.exec;

import android.os.Parcel;
import android.os.Parcelable;

/**
 * 服务端读取到的结构化包状态（A-R01 / T02）。
 */
public final class PackageStateData implements Parcelable {

    public static final int FGS_UNKNOWN = 0;
    public static final int FGS_NONE = 1;
    public static final int FGS_ACTIVE = 2;

    public final boolean found;
    public final boolean installedFlag;
    public final boolean hidden;
    public final int enabledSetting;
    public final boolean suspended;
    public final String suspendOwner;
    public final String rawStatus;
    public final boolean enabledPresent;
    public final boolean hiddenPresent;
    public final boolean suspendedPresent;

    public PackageStateData(boolean found, boolean installedFlag, boolean hidden,
                            int enabledSetting, boolean suspended, String suspendOwner,
                            String rawStatus) {
        this(found, installedFlag, hidden, enabledSetting, suspended, suspendOwner, rawStatus,
                true, true, true);
    }

    public PackageStateData(boolean found, boolean installedFlag, boolean hidden,
                            int enabledSetting, boolean suspended, String suspendOwner,
                            String rawStatus,
                            boolean enabledPresent, boolean hiddenPresent, boolean suspendedPresent) {
        this.found = found;
        this.installedFlag = installedFlag;
        this.hidden = hidden;
        this.enabledSetting = enabledSetting;
        this.suspended = suspended;
        this.suspendOwner = suspendOwner;
        this.rawStatus = rawStatus;
        this.enabledPresent = enabledPresent;
        this.hiddenPresent = hiddenPresent;
        this.suspendedPresent = suspendedPresent;
    }

    private PackageStateData(Parcel in) {
        this.found = in.readByte() != 0;
        this.installedFlag = in.readByte() != 0;
        this.hidden = in.readByte() != 0;
        this.enabledSetting = in.readInt();
        this.suspended = in.readByte() != 0;
        this.suspendOwner = in.readString();
        this.rawStatus = in.readString();
        this.enabledPresent = in.readByte() != 0;
        this.hiddenPresent = in.readByte() != 0;
        this.suspendedPresent = in.readByte() != 0;
    }

    @Override
    public void writeToParcel(Parcel dest, int flags) {
        dest.writeByte((byte) (found ? 1 : 0));
        dest.writeByte((byte) (installedFlag ? 1 : 0));
        dest.writeByte((byte) (hidden ? 1 : 0));
        dest.writeInt(enabledSetting);
        dest.writeByte((byte) (suspended ? 1 : 0));
        dest.writeString(suspendOwner);
        dest.writeString(rawStatus);
        dest.writeByte((byte) (enabledPresent ? 1 : 0));
        dest.writeByte((byte) (hiddenPresent ? 1 : 0));
        dest.writeByte((byte) (suspendedPresent ? 1 : 0));
    }

    @Override
    public int describeContents() {
        return 0;
    }

    public static final Creator<PackageStateData> CREATOR = new Creator<PackageStateData>() {
        @Override
        public PackageStateData createFromParcel(Parcel in) {
            return new PackageStateData(in);
        }

        @Override
        public PackageStateData[] newArray(int size) {
            return new PackageStateData[size];
        }
    };
}
