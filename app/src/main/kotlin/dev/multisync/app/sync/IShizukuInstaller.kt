package dev.multisync.app.sync

import android.os.Binder
import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.RemoteException

/**
 * Hand-written Binder IPC interface for Shizuku UserService (equivalent to AIDL without relying on
 * `aidl.exe`, which fails on Windows non-ASCII project paths when AGP parses ANSI `.d` depfiles).
 */
interface IShizukuInstaller : IInterface {
    @Throws(RemoteException::class)
    fun createSession(totalBytes: Long, userId: Int): Int

    @Throws(RemoteException::class)
    fun writeSplit(sessionId: Int, splitName: String, sizeBytes: Long, fd: ParcelFileDescriptor?): String

    @Throws(RemoteException::class)
    fun commitSession(sessionId: Int): String

    @Throws(RemoteException::class)
    fun abandonSession(sessionId: Int)

    @Throws(RemoteException::class)
    fun destroy()

    abstract class Stub : Binder(), IShizukuInstaller {
        init {
            attachInterface(this, DESCRIPTOR)
        }

        override fun asBinder(): IBinder = this

        @Throws(RemoteException::class)
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == INTERFACE_TRANSACTION) {
                reply?.writeString(DESCRIPTOR)
                return true
            }
            when (code) {
                TRANSACTION_createSession -> {
                    data.enforceInterface(DESCRIPTOR)
                    val totalBytes = data.readLong()
                    val userId = data.readInt()
                    val result = createSession(totalBytes, userId)
                    reply?.writeNoException()
                    reply?.writeInt(result)
                    return true
                }
                TRANSACTION_writeSplit -> {
                    data.enforceInterface(DESCRIPTOR)
                    val sessionId = data.readInt()
                    val splitName = data.readString().orEmpty()
                    val sizeBytes = data.readLong()
                    val fd = if (data.readInt() != 0) ParcelFileDescriptor.CREATOR.createFromParcel(data) else null
                    val result = writeSplit(sessionId, splitName, sizeBytes, fd)
                    reply?.writeNoException()
                    reply?.writeString(result)
                    return true
                }
                TRANSACTION_commitSession -> {
                    data.enforceInterface(DESCRIPTOR)
                    val sessionId = data.readInt()
                    val result = commitSession(sessionId)
                    reply?.writeNoException()
                    reply?.writeString(result)
                    return true
                }
                TRANSACTION_abandonSession -> {
                    data.enforceInterface(DESCRIPTOR)
                    val sessionId = data.readInt()
                    abandonSession(sessionId)
                    reply?.writeNoException()
                    return true
                }
                TRANSACTION_destroy, SHIZUKU_TRANSACTION_destroy -> {
                    data.enforceInterface(DESCRIPTOR)
                    destroy()
                    reply?.writeNoException()
                    return true
                }
                else -> return super.onTransact(code, data, reply, flags)
            }
        }

        private class Proxy(private val remote: IBinder) : IShizukuInstaller {
            override fun asBinder(): IBinder = remote

            override fun createSession(totalBytes: Long, userId: Int): Int {
                val data = Parcel.obtain()
                val reply = Parcel.obtain()
                try {
                    data.writeInterfaceToken(DESCRIPTOR)
                    data.writeLong(totalBytes)
                    data.writeInt(userId)
                    remote.transact(TRANSACTION_createSession, data, reply, 0)
                    reply.readException()
                    return reply.readInt()
                } finally {
                    reply.recycle()
                    data.recycle()
                }
            }

            override fun writeSplit(sessionId: Int, splitName: String, sizeBytes: Long, fd: ParcelFileDescriptor?): String {
                val data = Parcel.obtain()
                val reply = Parcel.obtain()
                try {
                    data.writeInterfaceToken(DESCRIPTOR)
                    data.writeInt(sessionId)
                    data.writeString(splitName)
                    data.writeLong(sizeBytes)
                    if (fd != null) {
                        data.writeInt(1)
                        fd.writeToParcel(data, 0)
                    } else {
                        data.writeInt(0)
                    }
                    remote.transact(TRANSACTION_writeSplit, data, reply, 0)
                    reply.readException()
                    return reply.readString().orEmpty()
                } finally {
                    reply.recycle()
                    data.recycle()
                }
            }

            override fun commitSession(sessionId: Int): String {
                val data = Parcel.obtain()
                val reply = Parcel.obtain()
                try {
                    data.writeInterfaceToken(DESCRIPTOR)
                    data.writeInt(sessionId)
                    remote.transact(TRANSACTION_commitSession, data, reply, 0)
                    reply.readException()
                    return reply.readString().orEmpty()
                } finally {
                    reply.recycle()
                    data.recycle()
                }
            }

            override fun abandonSession(sessionId: Int) {
                val data = Parcel.obtain()
                val reply = Parcel.obtain()
                try {
                    data.writeInterfaceToken(DESCRIPTOR)
                    data.writeInt(sessionId)
                    remote.transact(TRANSACTION_abandonSession, data, reply, 0)
                    reply.readException()
                } finally {
                    reply.recycle()
                    data.recycle()
                }
            }

            override fun destroy() {
                val data = Parcel.obtain()
                val reply = Parcel.obtain()
                try {
                    data.writeInterfaceToken(DESCRIPTOR)
                    remote.transact(SHIZUKU_TRANSACTION_destroy, data, reply, 0)
                    reply.readException()
                } finally {
                    reply.recycle()
                    data.recycle()
                }
            }
        }

        companion object {
            const val DESCRIPTOR = "dev.multisync.app.sync.IShizukuInstaller"
            private const val TRANSACTION_createSession = IBinder.FIRST_CALL_TRANSACTION + 0
            private const val TRANSACTION_writeSplit = IBinder.FIRST_CALL_TRANSACTION + 1
            private const val TRANSACTION_commitSession = IBinder.FIRST_CALL_TRANSACTION + 2
            private const val TRANSACTION_abandonSession = IBinder.FIRST_CALL_TRANSACTION + 3
            private const val TRANSACTION_destroy = IBinder.FIRST_CALL_TRANSACTION + 4
            private const val SHIZUKU_TRANSACTION_destroy = 16777114

            fun asInterface(obj: IBinder?): IShizukuInstaller? {
                if (obj == null) return null
                val iin = obj.queryLocalInterface(DESCRIPTOR)
                return if (iin is IShizukuInstaller) iin else Proxy(obj)
            }
        }
    }
}
