package com.html_reader

import android.content.Context
import core.settings.model.AppSettings
import java.io.File

/**
 * 应用维护任务的唯一参数源（供 HtmlReaderApp 与两个 App Worker 共用）。
 */
object AppMaintenancePolicy {
    const val HISTORY_MAX_ITEMS = AppSettings.DEFAULT_HISTORY_MAX_ITEMS
    const val HISTORY_MAX_DAYS = AppSettings.DEFAULT_HISTORY_MAX_DAYS
    const val ORPHAN_DAYS_UNUSED = 3
    const val TITLE_CACHE_MAX_DAYS = AppSettings.DEFAULT_TITLE_CACHE_MAX_DAYS

    const val HISTORY_RETENTION_WORK_NAME = "history_retention_daily"
    const val ORPHAN_CACHE_WORK_NAME = "orphan_cache_cleanup_daily"

    /** 缓存根目录唯一来源，避免各处硬编码 "app_cache"。 */
    fun cacheRoot(context: Context): File = File(context.cacheDir, "app_cache")
}
