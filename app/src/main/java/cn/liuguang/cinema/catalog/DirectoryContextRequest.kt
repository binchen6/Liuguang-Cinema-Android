package cn.liuguang.cinema.catalog

import android.content.Context

/** Public bridge so com.github.catvod.Init can signal the package-private DirectoryContext. */
object DirectoryContextRequest {
    @JvmStatic fun notifyStoragePermissionNeeded(context: Context?) {
        if (context is DirectoryContext) context.requestStoragePermission()
    }
}
