package com.podlistener.data.backup

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.nio.file.Files

class WebDavClientTest {

    @Test
    fun appendsAppFolderToRoot() {
        assertEquals("https://dav.jianguoyun.com/dav/PodListener/", WebDavClient.appFolderUrl("https://dav.jianguoyun.com/dav/"))
        assertEquals("https://dav.jianguoyun.com/dav/PodListener/", WebDavClient.appFolderUrl(" https://dav.jianguoyun.com/dav "))
    }

    @Test
    fun keepsUrlThatAlreadyPointsAtAppFolder() {
        assertEquals("https://x.org/files/me/PodListener/", WebDavClient.appFolderUrl("https://x.org/files/me/PodListener"))
        assertEquals("https://x.org/files/me/podlistener/", WebDavClient.appFolderUrl("https://x.org/files/me/podlistener/"))
    }

    @Test
    fun parsesWebDavListingSkippingFolders() {
        val xml = """<?xml version="1.0"?>
            <d:multistatus xmlns:d="DAV:">
              <d:response><d:href>/dav/PodListener/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>
              <d:response><d:href>/dav/PodListener/PodListener-db-20261118-1600.plbackup</d:href><d:propstat><d:prop><d:resourcetype/>
                <d:getcontentlength>4096</d:getcontentlength><d:getlastmodified>Wed, 18 Nov 2026 21:00:00 GMT</d:getlastmodified></d:prop></d:propstat></d:response>
            </d:multistatus>"""
        val files = WebDavClient.parseMultistatus(xml)
        assertEquals(1, files.size)
        assertEquals("PodListener-db-20261118-1600.plbackup", files[0].name)
        assertEquals(4096L, files[0].sizeBytes)
        assertEquals(1795035600000L, files[0].modifiedEpochMs)
    }

    @Test
    fun ensureFolderCreatesMissingAppFolderViaMkcol() {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(207)) // root PROPFIND ok
            server.enqueue(MockResponse().setResponseCode(404)) // PodListener/ missing
            server.enqueue(MockResponse().setResponseCode(201)) // MKCOL PodListener/ ok

            val client = WebDavClient(OkHttpClient(), server.url("/dav/").toString(), "alice", "secret")
            client.ensureFolder()

            val r1 = server.takeRequest()
            assertEquals("PROPFIND", r1.method)
            assertEquals("/dav/", r1.path)
            assertEquals("0", r1.getHeader("Depth"))
            val r2 = server.takeRequest()
            assertEquals("PROPFIND", r2.method)
            assertEquals("/dav/PodListener/", r2.path)
            val r3 = server.takeRequest()
            assertEquals("MKCOL", r3.method)
            assertEquals("/dav/PodListener/", r3.path)
        } finally {
            server.shutdown()
        }
    }

    @Test(expected = WebDavException::class)
    fun ensureFolderRejectsUnauthorizedWithHelpfulError() {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(401))
            val client = WebDavClient(OkHttpClient(), server.url("/dav/").toString(), "alice", "bad")
            client.ensureFolder()
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun uploadListDownloadAndDeleteRoundTrip() {
        val server = MockWebServer()
        val dir = Files.createTempDirectory("webdav-client-test").toFile()
        server.start()
        try {
            val payload = "podlistener-payload-bytes".toByteArray()
            val src = File(dir, "src.zip").apply { writeBytes(payload) }
            val dst = File(dir, "dst.zip")

            server.enqueue(MockResponse().setResponseCode(201)) // PUT
            server.enqueue(
                MockResponse().setResponseCode(207).setBody(
                    """<?xml version="1.0"?>
                    <d:multistatus xmlns:d="DAV:">
                      <d:response><d:href>/dav/PodListener/PodListener-settings-20261118-2100.zip</d:href>
                        <d:propstat><d:prop><d:resourcetype/><d:getcontentlength>${payload.size}</d:getcontentlength>
                        <d:getlastmodified>Wed, 18 Nov 2026 21:00:00 GMT</d:getlastmodified></d:prop></d:propstat>
                      </d:response>
                    </d:multistatus>""",
                ),
            ) // PROPFIND list
            server.enqueue(MockResponse().setResponseCode(200).setBody(String(payload))) // GET
            server.enqueue(MockResponse().setResponseCode(204)) // DELETE

            val client = WebDavClient(OkHttpClient(), server.url("/dav/").toString(), "u", "p")
            client.upload("PodListener-settings-20261118-2100.zip", src)
            val list = client.list()
            assertEquals(1, list.size)
            assertEquals("PodListener-settings-20261118-2100.zip", list[0].name)

            client.download("PodListener-settings-20261118-2100.zip", dst)
            assertArrayEquals(payload, dst.readBytes())

            client.delete("PodListener-settings-20261118-2100.zip")

            assertEquals("PUT", server.takeRequest().method)
            assertEquals("PROPFIND", server.takeRequest().method)
            assertEquals("GET", server.takeRequest().method)
            assertEquals("DELETE", server.takeRequest().method)
        } finally {
            server.shutdown()
            dir.deleteRecursively()
        }
    }
}
