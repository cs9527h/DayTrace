package io.daytrace.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import kotlin.system.measureNanoTime

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StoreScaleTest {
    @Test fun multiYearSyntheticData() = runBlocking(Dispatchers.IO) {
        val store = Store(ApplicationProvider.getApplicationContext<Context>())
        var size = 0
        for (target in listOf(100, 1000, 10000)) {
            val batch = (size until target).map {
                Entry(text = "测试 $it 日记，今天天气很好。" + if (it == 0) "雪".repeat(100000) else "",
                    tags = "test", time = 1709164800000L - it * 43200000L)
            }
            val snapshot = Snapshot(batch, null, emptyMap())
            val before = snapshot.compare(store.snapshot(), "test")
            val insert = measureNanoTime { assertEquals(batch.size, store.merge(snapshot, emptyMap(), before)) }
            size = target
            lateinit var rows: List<Entry>
            val read = measureNanoTime { rows = store.entries.first() }
            assertEquals(target, rows.size)
            val scan = measureNanoTime {
                val today = LocalDate.of(2024, 2, 29)
                val results = indexEntries(rows, Section.Search, today, today, ReviewPeriod.Day,
                    "9 日记", "test", null, null)
                assertEquals(target / 10, results.count)
            }
            val save = measureNanoTime { store.save(rows.last().copy(favorite = true)) }
            println("StoreScale count=$target batchMs=${insert / 1e6} readMs=${read / 1e6} " +
                "scanMs=${scan / 1e6} saveMs=${save / 1e6}")
        }
    }
}
