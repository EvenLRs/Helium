package com.hai.helium.exec;

import android.os.Parcel;
import android.os.Parcelable;

/**
 * 类型化特权执行结果（A-R01）。
 */
public final class PrivResult implements Parcelable {

    public static final int OUTCOME_OK = 0;
    public static final int OUTCOME_REJECTED = 1;
    public static final int OUTCOME_UNSUPPORTED = 2;
    public static final int OUTCOME_TIMEOUT = 3;
    public static final int OUTCOME_CHANNEL_LOST = 4;
    public static final int OUTCOME_PROTECTED = 5;
    public static final int OUTCOME_USER_MISMATCH = 6;

    public static final int MAX_STDERR_TAIL = 512;

    public final int outcome;
    public final int exitCode;
    public final String stderrTail;
    public final int uid;
    public final PackageStateData state;
    public final int fgsState;

    public PrivResult(int outcome, int exitCode, String stderrTail,
                      int uid, PackageStateData state, int fgsState) {
        this.outcome = outcome;
        this.exitCode = exitCode;
        this.stderrTail = truncate(stderrTail, MAX_STDERR_TAIL);
        this.uid = uid;
        this.state = state;
        this.fgsState = fgsState;
    }

    public static PrivResult rejected(String reason) {
        return new PrivResult(OUTCOME_REJECTED, -1, reason, -1, null, PackageStateData.FGS_UNKNOWN);
    }

    public static PrivResult unsupported(String reason) {
        return new PrivResult(OUTCOME_UNSUPPORTED, -1, reason, -1, null, PackageStateData.FGS_UNKNOWN);
    }

    public static PrivResult protectedPkg(String reason) {
        return new PrivResult(OUTCOME_PROTECTED, -1, reason, -1, null, PackageStateData.FGS_UNKNOWN);
    }

    public static PrivResult userMismatch(String reason) {
        return new PrivResult(OUTCOME_USER_MISMATCH, -1, reason, -1, null, PackageStateData.FGS_UNKNOWN);
    }

    public static PrivResult timeout(String reason) {
        return new PrivResult(OUTCOME_TIMEOUT, -1, reason, -1, null, PackageStateData.FGS_UNKNOWN);
    }

    private PrivResult(Parcel in) {
        this.outcome = in.readInt();
        this.exitCode = in.readInt();
        this.stderrTail = in.readString();
        this.uid = in.readInt();
        this.state = in.readParcelable(PackageStateData.class.getClassLoader());
        this.fgsState = in.readInt();
    }

    @Override
    public void writeToParcel(Parcel dest, int flags) {
        dest.writeInt(outcome);
        dest.writeInt(exitCode);
        dest.writeString(stderrTail);
        dest.writeInt(uid);
        dest.writeParcelable(state, flags);
        dest.writeInt(fgsState);
    }

    @Override
    public int describeContents() {
        return 0;
    }

    private static String truncate(String s, int max) {
        if (s == null || s.length() <= max) {
            return s;
        }
        return s.substring(s.length() - max);
    }

    public static final Creator<PrivResult> CREATOR = new Creator<PrivResult>() {
        @Override
        public PrivResult createFromParcel(Parcel in) {
            return new PrivResult(in);
        }

        @Override
        public PrivResult[] newArray(int size) {
            return new PrivResult[size];
        }
    };
}
