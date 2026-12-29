package org.fcitx.fcitx5.android.plugin.quicksend.data

import android.content.Context
import androidx.room.Room
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.fcitx.fcitx5.android.plugin.quicksend.AppLog
import org.fcitx.fcitx5.android.plugin.quicksend.data.db.QuickSendDao
import org.fcitx.fcitx5.android.plugin.quicksend.data.db.QuickSendDatabase
import org.fcitx.fcitx5.android.plugin.quicksend.data.db.QuickSendEntry

private const val TAG = "QuickSendManager"

/**
 * 快捷发送数据管理器单例。
 *
 * 在 [PluginApplication.onCreate] 中调用 [init]，通过 Room Flow 自动同步全量列表，
 * 避免并发写后手动 reload 的乱序覆写问题。
 */
object QuickSendManager : CoroutineScope by CoroutineScope(
    SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e ->
        AppLog.e(TAG, "Uncaught coroutine error", e)
    }
) {

    const val MAX_ENTRIES = 500

    private val addMutex = Mutex()
    private var dao: QuickSendDao? = null

    private val _items = MutableStateFlow<List<QuickSendEntry>>(emptyList())
    val items: StateFlow<List<QuickSendEntry>> = _items.asStateFlow()

    fun init(context: Context) {
        if (dao != null) return
        val db = Room.databaseBuilder(
            context.applicationContext,
            QuickSendDatabase::class.java,
            QuickSendDatabase.NAME
        ).fallbackToDestructiveMigrationOnDowngrade(dropAllTables = true).build()
        val d = db.quickSendDao()
        dao = d
        launch {
            d.observeAllEntries()
                .catch { e -> AppLog.e(TAG, "observeAllEntries failed", e) }
                .collect { _items.value = it }
        }
    }

    suspend fun count(): Int = dao?.count() ?: 0

    suspend fun isFull(): Boolean = count() >= MAX_ENTRIES

    /** 新增条目。达到上限返回 false。 */
    suspend fun add(label: String, segments: List<ContentSegment>, sendMode: Int): Boolean {
        val d = dao ?: return false
        return addMutex.withLock {
            if (d.count() >= MAX_ENTRIES) return@withLock false
            val now = System.currentTimeMillis()
            d.insert(
                QuickSendEntry(
                    label = label,
                    segments = segments,
                    sendMode = sendMode,
                    createdAt = now,
                    updatedAt = now
                )
            )
            true
        }
    }

    /** 更新条目（保留 createdAt）。 */
    suspend fun update(
        id: Long,
        label: String,
        segments: List<ContentSegment>,
        sendMode: Int,
        useCount: Int
    ) {
        val d = dao ?: return
        val existing = d.get(id)
        d.update(
            QuickSendEntry(
                id = id,
                label = label,
                segments = segments,
                sendMode = sendMode,
                useCount = useCount,
                createdAt = existing?.createdAt ?: 0L,
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    suspend fun incrementUse(id: Long) {
        dao?.incrementUseCount(id, System.currentTimeMillis())
    }

    suspend fun delete(id: Long) {
        val d = dao ?: return
        d.get(id)?.let { d.delete(it) }
    }
}
