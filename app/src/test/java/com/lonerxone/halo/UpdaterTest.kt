package com.lonerxone.halo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UpdaterTest {

    @Test
    fun extractTagFromRedirectLocation() {
        assertEquals(
            "v0.1.160",
            Updater.extractTagFromLocation("https://github.com/LONERXONE-ops/halo/releases/tag/v0.1.160"),
        )
        assertEquals(
            "v0.1.72",
            Updater.extractTagFromLocation("https://github.com/LONERXONE-ops/halo-launcher/releases/tag/v0.1.72?ref=latest"),
        )
        assertNull(Updater.extractTagFromLocation("https://github.com/LONERXONE-ops/halo/releases"))
        assertNull(Updater.extractTagFromLocation(null))
    }

    @Test
    fun extractApkUrlFromExpandedAssetsHtml() {
        val haloHtml = """
            <ul>
              <li><a href="/LONERXONE-ops/halo/releases/download/v0.1.160/Halo-0.1.160.apk">Halo-0.1.160.apk</a></li>
              <li><a href="/LONERXONE-ops/halo/archive/refs/tags/v0.1.160.zip">Source code</a></li>
            </ul>
        """.trimIndent()
        assertEquals(
            "https://github.com/LONERXONE-ops/halo/releases/download/v0.1.160/Halo-0.1.160.apk",
            Updater.extractApkUrlFromAssetsHtml(haloHtml),
        )

        val launcherHtml = """
            <a href="https://github.com/LONERXONE-ops/halo-launcher/releases/download/v0.1.73/HaloLauncher-0.1.73.apk">APK</a>
        """.trimIndent()
        assertEquals(
            "https://github.com/LONERXONE-ops/halo-launcher/releases/download/v0.1.73/HaloLauncher-0.1.73.apk",
            Updater.extractApkUrlFromAssetsHtml(launcherHtml),
        )
        assertNull(Updater.extractApkUrlFromAssetsHtml("<a href=\"/a/b/source.zip\">zip</a>"))
    }

    @Test
    fun extractNotesFromReleasesAtom() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom">
              <entry>
                <id>tag:github.com,2008:Repository/1437086270/v0.1.160</id>
                <link rel="alternate" type="text/html" href="https://github.com/LONERXONE-ops/halo/releases/tag/v0.1.160"/>
                <content type="html">&lt;p&gt;Keep live wallpaper playing &amp;amp; smooth&lt;/p&gt;&lt;ul&gt;&lt;li&gt;Fixed bell&lt;/li&gt;&lt;li&gt;Fixed video&lt;/li&gt;&lt;/ul&gt;</content>
              </entry>
            </feed>
        """.trimIndent()
        val notes = Updater.extractNotesFromAtom(xml, "v0.1.160")
        assertEquals(
            "Keep live wallpaper playing & smooth\n• Fixed bell\n• Fixed video",
            notes,
        )
    }

    @Test
    fun buildNumberParsing() {
        assertEquals(160, Updater.buildOf("v0.1.160"))
        assertEquals(72, Updater.buildOf("0.1.72"))
        assertEquals(0, Updater.buildOf("invalid"))
    }
}
