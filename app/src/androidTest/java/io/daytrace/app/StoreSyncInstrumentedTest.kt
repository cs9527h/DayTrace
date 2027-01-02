package io.daytrace.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate

/**
 * 真实设备/模拟器上的事务存储验证（CI 运行）：DB v2 表结构、邮票与
 * 外观经事务表往返、日记保存/回收/永久删除。加入空间与迁移夹具由
 * Robolectric 的 StoreSyncTest 覆盖（仪器环境共享应用数据，不做
 * 破坏性夹具）。
 */
@RunWith(AndroidJUnit4::class)
class StoreSyncInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun transactionalStampAppearanceAndEntryRoundTrip() = runBlocking(Dispatchers.IO) {
        val store = Store.get(context)
        val day = LocalDate.of(2099, 1, 1)
        val originalAppearance = store.appearance()
        val entry = Entry(text = "仪器测试日记", tags = "测试")
        try {
            store.setStamp(day, "hope")
            assertEquals("hope", Store(context).snapshot().stamps[day.toString()])
            store.setStamp(day, null)
            assertTrue(day.toString() !in Store(context).snapshot().stamps)

            store.setAppearance(Appearance(2, 1.15f, true, false, "en"))
            assertEquals(Appearance(2, 1.15f, true, false, "en"), Store(context).appearance())

            store.save(entry)
            assertTrue(Store(context).entries.first().any { it.id == entry.id })
            store.trash(setOf(entry.id), true)
            assertTrue(Store(context).entries.first().single { it.id == entry.id }.deleted)
            store.purge(setOf(entry.id))
            assertTrue(Store(context).entries.first().none { it.id == entry.id })

            context.openOrCreateDatabase("daytrace.db", 0, null).use { db ->
                assertEquals(2, db.version)
                val tables = db.rawQuery(
                    "SELECT name FROM sqlite_master WHERE type='table'", null
                ).use { c -> buildSet { while (c.moveToNext()) add(c.getString(0)) } }
                // 与全新 v2 建库 / v1->v2 迁移后的期望全表集合一致
                // （StoreSyncTest 迁移夹具同断言），缺表即失败。
                assertTrue(tables.containsAll(
                    setOf("records", "media", "links", "stamps", "appearance_kv",
                        "sync_meta", "sync_entities", "sync_conflicts",
                        "sync_outbox", "sync_changes", "sync_acks",
                        "sync_collected", "sync_prepared",
                        "sync_pending_deletions", "sync_anchor_entries",
                        "sync_anchor_collected")
                ))
            }
        } finally {
            runCatching { store.setStamp(day, null) }
            runCatching { store.setAppearance(originalAppearance) }
            runCatching {
                store.trash(setOf(entry.id), true)
                store.purge(setOf(entry.id))
            }
        }
    }
}
