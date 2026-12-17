package com.termux.x11;

import android.os.Binder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.view.Surface;
import java.io.IOException;

@SuppressWarnings("unused")
public class LorieBinder extends Binder {
    private final String descriptor;

    public LorieBinder(String descriptor) {
        this.descriptor = descriptor;
        attachInterface(null, descriptor);
    }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        if (code < FIRST_CALL_TRANSACTION || code > LAST_CALL_TRANSACTION) {
            return super.onTransact(code, data, reply, flags);
        }
        data.enforceInterface(descriptor);
        return transactNative(code, data, reply);
    }

    private static native boolean transactNative(int code, Parcel data, Parcel reply);

    static Surface readSurface(Parcel parcel) {
        return parcel.readInt() != 0 ? Surface.CREATOR.createFromParcel(parcel) : null;
    }

    static void writeFileDescriptor(Parcel parcel, int fd) throws IOException {
        if (fd == -1) {
            parcel.writeInt(0);
            return;
        }
        try (ParcelFileDescriptor descriptor = ParcelFileDescriptor.fromFd(fd)) {
            parcel.writeInt(1);
            descriptor.writeToParcel(parcel, 0);
        }
    }
}
