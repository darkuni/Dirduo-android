package com.monroeworld.dirduo

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import java.io.File

/** Internal storage plus every mounted SD card or USB drive, by the name the system gives it. */
fun storageRoots(context: Context): Map<String, File> {
    val out = LinkedHashMap<String, File>()
    val sm = context.getSystemService(StorageManager::class.java)
    for (v in sm.storageVolumes) {
        if (v.state != Environment.MEDIA_MOUNTED && v.state != Environment.MEDIA_MOUNTED_READ_ONLY) continue
        val dir = when {
            Build.VERSION.SDK_INT >= 30 -> v.directory
            v.isPrimary -> Environment.getExternalStorageDirectory()
            else -> v.uuid?.let { File("/storage/$it") }
        } ?: continue
        val base = v.getDescription(context).replace('/', '-').replace('\\', '-').trim().ifEmpty { "Storage" }
        var name = base
        var i = 2
        while (name in out) name = "$base ${i++}"
        out[name] = dir
    }
    if (out.isEmpty()) out["Internal storage"] = Environment.getExternalStorageDirectory()
    return out
}
