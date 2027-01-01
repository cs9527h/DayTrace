package io.daytrace.app

import android.graphics.Bitmap
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.daytrace.app.sync.EntryPayload
import io.daytrace.app.sync.SyncKeyLifecycle
import io.daytrace.app.sync.SyncCrypto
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
        fun adapter(): io.daytrace.app.sync.SyncAdapter {
            val id = config.spaceId!!
            val credentials = SyncCredentialStore(ctx).load(id, SyncChannel.S3)
            val remote = SyncChannels.buildAdapter(ctx, SyncChannel.S3,
                SyncChannelParams.fromConfig(config), credentials, id)
            SyncChannels.requireWritable(SyncChannels.probe(SyncChannel.S3, remote))
            return remote
        }
        when (phase) {
            "create", "join" -> {
                check(!config.enabled && SyncRunner.runOnce(ctx) == null)
                check(!store.syncStatus().joined)
                val input = handoff.readLines()
                check(handoff.delete())
                val id = if (phase == "create") {
                    val space = java.util.UUID.randomUUID().toString()
                    val recovery = keys.createSpaceFor(space)
                    handoff.writeText(space + "\n" + recovery)
                    space
                } else {
                    keys.joinWithRecoveryKey(input[2], input[3])
                    input[2]
                }
                store.joinSync(id, false, false)
                config.autoSync = false
                config.spaceId = id
                config.channelId = SyncChannel.S3.id
                config.putChannelParams(SyncChannelParams(s3Endpoint = endpoint, s3Bucket = "daytrace-ci",
                    s3PathStyle = true, allowInsecureLocalhost = true).toMap())
                SyncCredentialStore(ctx).save(id, SyncChannel.S3, mapOf(
                    SyncCredentialKeys.S3_ACCESS_KEY_ID to input[0],
                    SyncCredentialKeys.S3_SECRET to input[1]
                ))
                config.enabled = true
                if (phase == "create") {
                    val file = File(ctx.cacheDir, "camera/synthetic.png").also { it.parentFile!!.mkdirs() }
                    val picture = Bitmap.createBitmap(160, 100, Bitmap.Config.ARGB_8888)
                    picture.eraseColor(0xff32826a.toInt())
                    file.outputStream().use { check(picture.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                    picture.recycle()
                    val photo = store.importPhoto(FileProvider.getUriForFile(ctx, ctx.packageName + ".files", file), false)
                    store.save(Entry(text = "湖边", tags = "散步", photos = listOf(photo), favorite = true))
                    store.setStamp(day, "hope")
                }
                sync()
                check(single().text == "湖边")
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
                val id = config.spaceId!!
                val result = SyncDeviceOperations.rotate(adapter(), id, store.syncStatus().deviceId!!,
                    keys, store.openSyncReplica())
                check(result.newEpoch == 2L && result.reencryptError == null)
                sync()
            }
            "adopt" -> { sync(); check(keys.keyEpoch(config.spaceId!!) == 2L) }
            "revoke" -> {
                val id = config.spaceId!!
                val remote = adapter()
                val key = keys.loadDataKey(id)
                try {
                    val device = store.syncStatus().deviceId!!
                    val pub = SyncKeyLifecycle.encodePublicKey(keys.deviceKeyPair(id).public)
                    SyncKeyLifecycle.revokeDevice(remote, id, device, pub, key, keys.keyEpoch(id))
                    check(runCatching {
                        SyncDeviceOperations.ensureRegistered(remote, id, device, keys, key, keys.keyEpoch(id))
                    }.exceptionOrNull() is SyncException.Permanent)
                } finally { SyncCrypto.wipe(key) }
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
        val image = sha256Hex(store.file(entry.photos.single()).readBytes())
        val state = sha256Hex(entry.copy(photos = listOf(image)).toString().toByteArray())
        val identity = sha256Hex(store.syncStatus().deviceId!!.toByteArray())
        proof.writeText("$identity $state $image")
        Unit
    }
}
