package io.daytrace.app

import io.daytrace.app.sync.*
import org.junit.Assert.*
import org.junit.Test

class BitifulRouteTest {
    @Test fun bothAddressStylesAreSignedAndUnsafeRouteCannotWin() {
        for (path in listOf(false, true)) {
            val client = S3SyncAdapter(S3Config("s3.bitiful.net", "us-east-1", "demo-bucket",
                "fake-access", "test-only", pathStyle = path, maxAttempts = 1))
            val routes = mutableSetOf<Boolean>()
            var bytes: ByteArray? = null
            var key = ""
            var version = 0
            client.transport = { _, method, url, headers, body ->
                val pathStyle = url.host == "s3.bitiful.net"
                routes += pathStyle
                assertEquals(if (pathStyle) "s3.bitiful.net" else "demo-bucket.s3.bitiful.net", url.host)
                assertTrue(headers.getValue("Authorization").contains("/cn-east-1/s3/aws4_request"))
                val bucket = if (pathStyle) "/demo-bucket" else ""
                val target = url.path.removePrefix(bucket).trimStart('/')
                val etag = "\"v$version\""
                fun reply(code: Int, data: ByteArray = byteArrayOf()) =
                    HttpSyncResult(code, mapOf("etag" to listOf(etag)), data)
                when {
                    method == "HEAD" && target.isEmpty() -> reply(403)
                    method == "HEAD" -> reply(if (bytes != null) 200 else 404)
                    method == "PUT" -> {
                        // First route is reachable but silently ignores conditions.
                        val clash = (headers["if-none-match"] == "*" && bytes != null) ||
                            (headers["if-match"] != null && headers["if-match"] != etag)
                        if (pathStyle != path && clash) reply(409)
                        else {
                            key = target
                            bytes = requireNotNull(body)
                            version++
                            reply(200)
                        }
                    }
                    method == "DELETE" -> { bytes = null; reply(204) }
                    url.query != null -> reply(200,
                        "<ListBucketResult><Contents><Key>$key</Key></Contents></ListBucketResult>".toByteArray())
                    "range" in headers -> reply(206, requireNotNull(bytes).copyOf(1))
                    else -> reply(200, requireNotNull(bytes))
                }
            }
            assertTrue(client.probeCapabilities().supportsMultiDeviceWrite())
            assertEquals(setOf(false, true), routes)
            assertEquals(!path, client.effectivePathStyle)
            assertNull(bytes)
        }
    }
}
