package com.hai.helium.exec;

import android.os.Parcel;
import android.os.Parcelable;

/**
 * 类型化特权请求（无自由字符串参数）。
 */
public final class PrivRequest implements Parcelable {

    public final int op;
    public final String pkg;
    public final int userId;
    public final String opId;

    public PrivRequest(int op, String pkg, int userId) {
        this(op, pkg, userId, null);
    }

    public PrivRequest(int op, String pkg, int userId, String opId) {
        this.op = op;
        this.pkg = pkg;
        this.userId = userId;
        this.opId = opId;
    }

    private PrivRequest(Parcel in) {
        this.op = in.readInt();
        this.pkg = in.readString();
        this.userId = in.readInt();
        this.opId = in.readString();
    }

    @Override
    public void writeToParcel(Parcel dest, int flags) {
        dest.writeInt(op);
        dest.writeString(pkg);
        dest.writeInt(userId);
        dest.writeString(opId);
    }

    @Override
    public int describeContents() {
        return 0;
    }

    public static final Creator<PrivRequest> CREATOR = new Creator<PrivRequest>() {
        @Override
        public PrivRequest createFromParcel(Parcel in) {
            return new PrivRequest(in);
        }

        @Override
        public PrivRequest[] newArray(int size) {
            return new PrivRequest[size];
        }
    };
}
