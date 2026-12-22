package com.snapswitch

import android.os.Parcel
import android.os.Parcelable

data class RecentTaskInfo(
    val taskId: Int,
    val packageName: String,
    val componentName: String,
    val lastActiveTime: Long = 0L
) : Parcelable {

    private constructor(parcel: Parcel) : this(
        taskId = parcel.readInt(),
        packageName = parcel.readString().orEmpty(),
        componentName = parcel.readString().orEmpty(),
        lastActiveTime = parcel.readLong()
    )

    override fun writeToParcel(parcel: Parcel, flags: Int) {
        parcel.writeInt(taskId)
        parcel.writeString(packageName)
        parcel.writeString(componentName)
        parcel.writeLong(lastActiveTime)
    }

    override fun describeContents(): Int = 0

    companion object {
        @JvmField
        val CREATOR: Parcelable.Creator<RecentTaskInfo> = object : Parcelable.Creator<RecentTaskInfo> {
            override fun createFromParcel(parcel: Parcel): RecentTaskInfo = RecentTaskInfo(parcel)
            override fun newArray(size: Int): Array<RecentTaskInfo?> = arrayOfNulls(size)
        }
    }
}
