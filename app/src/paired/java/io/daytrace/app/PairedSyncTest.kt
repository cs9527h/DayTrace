package io.daytrace.app

import android.graphics.Bitmap
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.daytrace.app.sync.SyncEngine
import io.daytrace.app.sync.SyncReplica
import io.daytrace.app.sync.EntryPayload
import io.daytrace.app.sync.ServerSyncAdapter
import io.daytrace.app.sync.SyncException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.LocalDate

/** Built only with -Ppaired=true. Each command starts a fresh instrumentation process. */
@RunWith(AndroidJUnit4::class)
class PairedSyncTest {
    @Test fun phase() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.DEBUG && ctx.packageName.endsWith(".debug"))
        val phase = InstrumentationRegistry.getArguments().getString("stage")!!
        val store = Store.get(ctx)
        val config = SyncExperimentConfig(ctx)
        val keys = SyncSpaceKeys(ctx)
        val endpoint = "http://127.0.0.1:18787"
        val day = LocalDate.of(2026, 1, 2)
        val handoff = File(ctx.filesDir, "handoff")
        val proof = File(ctx.filesDir, "proof")
        suspend fun single() = store.entries.first().single()
        suspend fun sync() {
            val result = checkNotNull(SyncRunner.runOnce(ctx))
            check(result.succeeded) { "Sync did not converge: ${result.state}, failures=${result.failures}" }
        }
        val legacyId = File(ctx.filesDir, "legacy-fixture")
        fun adapter(id: String = config.spaceId!!): ServerSyncAdapter {
            val credentials = SyncCredentialStore(ctx).load(config.spaceId!!, SyncChannel.SERVER)
            return ServerSyncAdapter(endpoint, credentials.getValue(SyncCredentialKeys.SERVER_TOKEN), id,
                deviceId = credentials[SyncCredentialKeys.SERVER_DEVICE_ID])
        }
        // 同一对设备另建一个旧版测试空间。明文空间没有可轮换的密钥。
        // 两边都必须能读到轮换前后的合成记录和附件。
        suspend fun legacyReplica(id: String, seed: Boolean = false): SyncReplica {
            val device = store.syncStatus().deviceId!!
            val replica = SyncReplica.inMemory(device)
            val remote = adapter(id)
            val key = keys.loadDataKey(id)
            val photo = store.file(single().photos.single()).readBytes()
            try {
                SyncDeviceOperations.ensureRegistered(remote, id, device, keys, key, keys.keyEpoch(id))
                if (seed) replica.upsertEntry("old", EntryPayload(
                    text = "旧版测试", epochMilli = 123, zoneId = "UTC",
                    photoHashes = listOf(replica.putBlob(photo))
                ))
                val engine = SyncEngine(replica, expectedSpaceId = id, dataKey = key,
                    keyEpoch = keys.keyEpoch(id))
                check(engine.sync(remote).succeeded)
                check((replica.record("old")?.payload as EntryPayload).text == "旧版测试")
                check(photo.contentEquals(replica.getBlob(sha256Hex(photo))))
                return replica
            } finally {
                key.fill(0)
            }
        }
        when (phase) {
            "create", "join" -> {
                check(!config.enabled && SyncRunner.runOnce(ctx) == null)
                check(!store.syncStatus().joined)
                // The empty CI fixture contains only synthetic records. On API 26
                // hiding Recents sets FLAG_SECURE, which also prevents screencap.
                // Opt in on this disposable debug installation only.
                check(ctx.getSharedPreferences("privacy", 0).edit().putBoolean("hide", false).commit())
                val input = handoff.readLines()
                check(handoff.delete())
                val login = ServerSyncAdapter.login(endpoint, "pairadmin", input.first(), phase)
                val id = if (phase == "create") {
                    val space = ServerSyncAdapter.createSpace(endpoint, login.token, "Test space")
                    val old = ServerSyncAdapter.createSpace(endpoint, login.token, "Legacy test").spaceId
                    val recovery = keys.createSpaceFor(old)
                    legacyId.writeText(old)
                    handoff.writeText(listOf(space.spaceId, old, recovery).joinToString("\n"))
                    space.spaceId
                } else {
                    legacyId.writeText(input[2])
                    keys.joinWithRecoveryKey(input[2], input[3])
                    input[1]
                }
                store.joinSync(id, false, false)
                config.autoSync = false
                config.spaceId = id
                config.channelId = SyncChannel.SERVER.id
                config.putChannelParams(SyncChannelParams(serverBaseUrl = endpoint).toMap())
                SyncCredentialStore(ctx).save(id, SyncChannel.SERVER, mapOf(
                    SyncCredentialKeys.SERVER_TOKEN to login.token,
                    SyncCredentialKeys.SERVER_DEVICE_ID to login.deviceId
                ))
                config.enabled = true
                if (phase == "create") {
                    val file = File(File(ctx.cacheDir, "camera").apply { mkdirs() }, "synthetic.png")
                    val picture = Bitmap.createBitmap(160, 100, Bitmap.Config.ARGB_8888)
                    picture.eraseColor(0xff32826a.toInt())
                    file.outputStream().use { check(picture.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                    picture.recycle()
                    val photo = store.importPhoto(FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", file), false)
                    store.save(Entry(text = "湖边", tags = "散步", photos = listOf(photo), favorite = true))
                    store.setStamp(day, "hope")
                }
                sync()
                check(single().text == "湖边")
                check(SyncPlaintext.remoteMeta(adapter())?.encryptionConfig == "none-v1")
                legacyReplica(legacyId.readText(), seed = phase == "create")
            }
            "edit" -> { store.save(single().copy(text = "小雨")); sync() }
            "pull" -> { sync(); check(single().text == "小雨") }
            "left", "right" -> store.save(single().copy(text = phase))
            "push" -> sync()
            "resolve" -> {
                sync()
                val conflict = store.syncConflicts().single()
                val variants = conflict.versions.map { (it.payload as EntryPayload).text }
                check(variants.toSet() == setOf("left", "right"))
                store.resolveSyncConflict(conflict.entityId,
                    (conflict.local.payload as EntryPayload).copy(text = "合并"), conflict)
                sync()
            }
            "resolved" -> {
                sync()
                check(single().text == "合并" && store.syncConflicts().isEmpty())
            }
            "trash", "restore" -> { store.trash(setOf(single().id), phase == "trash"); sync() }
            "deleted", "restored" -> { sync(); check(single().deleted == (phase == "deleted")) }
            "rotate" -> {
                val id = legacyId.readText()
                val result = SyncDeviceOperations.rotate(adapter(id), id, store.syncStatus().deviceId!!,
                    keys, legacyReplica(id))
                check(result.newEpoch == 2L && result.reencryptError == null)
                check(result.reencryptedObjects > 0)
                legacyReplica(id)
                sync()
            }
            "adopt" -> {
                val id = legacyId.readText()
                checkNotNull(SyncDeviceOperations.adoptRotationIfNeeded(
                    adapter(id), id, store.syncStatus().deviceId!!, keys
                )).fill(0)
                check(keys.keyEpoch(id) == 2L)
                legacyReplica(id)
                sync()
            }
            "revoke" -> {
                adapter().revokeCurrentDevice()
                check(runCatching { adapter().verifySession() }.exceptionOrNull() is SyncException.Permanent)
            }
            "disable" -> {
                config.enabled = false
                store.setSyncEnabled(false)
                SyncScheduler.cancelAll(ctx)
                check(SyncRunner.runOnce(ctx) == null)
            }
            else -> error("Unknown stage")
        }
        val entry = single()
        check(entry.tags == "散步" && entry.favorite)
        check(store.snapshot().stamps[day.toString()] == "hope")
        check(store.verify().isEmpty())
        // 仅预览默认开启：原图可能只在云端，点开下载后校验原图哈希。
        if (!store.file(entry.photos.single()).isFile) {
            SyncRunner.fetchOriginal(ctx, entry.photos.single())
        }
        val image = sha256Hex(store.file(entry.photos.single()).readBytes())
        val state = sha256Hex(entry.copy(photos = listOf(image)).toString().toByteArray())
        val identity = sha256Hex(store.syncStatus().deviceId!!.toByteArray())
        proof.writeText("$identity $state $image")
        Unit
    }
}
