package cn.liuguang.cinema

import cn.liuguang.cinema.data.TmdbService
import cn.liuguang.cinema.testutil.PropertyTest
import org.junit.Assert.*
import org.junit.Test

class TmdbPropertyTest {
    @Test fun sanitizeBaseRejectsInsecureAndPrivateMirrors() {
        val bad = PropertyTest.Gens.oneOf(
            "http://api.themoviedb.org/3",
            "https://127.0.0.1/3",
            "https://localhost/3",
            "https://192.168.1.10/3",
            "https://10.0.0.1/3",
            "https://172.16.0.5/3",
            "ftp://api.themoviedb.org/3",
            "javascript:alert(1)"
        )
        PropertyTest.forAll(bad, label = "tmdb-sanitize-base-rejects-unsafe") { raw ->
            assertEquals(TmdbService.DEFAULT_API_BASE, TmdbService.sanitizeBase(raw, TmdbService.DEFAULT_API_BASE, false))
            assertEquals(TmdbService.DEFAULT_IMAGE_BASE, TmdbService.sanitizeBase(raw, TmdbService.DEFAULT_IMAGE_BASE, true))
        }
    }

    @Test fun sanitizeBasePreservesHttpsPublicMirrorsWithCanonicalSlash() {
        val host = PropertyTest.Gens.oneOf(
            "https://api.themoviedb.org/3",
            "https://api.themoviedb.org/3/",
            "https://tmdb-mirror.example.org/v3",
            "https://img.example.org/t/p"
        )
        PropertyTest.forAll(host, label = "tmdb-sanitize-base-canonical") { raw ->
            val noSlash = TmdbService.sanitizeBase(raw, TmdbService.DEFAULT_API_BASE, false)
            val withSlash = TmdbService.sanitizeBase(raw, TmdbService.DEFAULT_IMAGE_BASE, true)
            assertTrue(noSlash.startsWith("https://"))
            assertFalse(noSlash.endsWith("/"))
            assertTrue(withSlash.startsWith("https://"))
            assertTrue(withSlash.endsWith("/"))
        }
    }

    @Test fun parseTitleStripsReleaseNoiseAndIsIdempotent() {
        val base = PropertyTest.Gens.oneOf("流浪地球", "三体", "Dune", "Dark", "庆余年")
        val noise = PropertyTest.Gens.oneOf("1080p", "4K", "BluRay", "HDR", "国语", "中字", "[高清]", "更新至12集", "已完结")
        val season = PropertyTest.Gens.oneOf("", " 第二季", " S02", " Season 3")
        PropertyTest.forAll(base, noise, season, label = "tmdb-parse-title-idempotent") { name, tag, s ->
            val raw = "$name$s $tag (2024)"
            val p1 = TmdbService.parseTitle(raw)
            val p2 = TmdbService.parseTitle(p1.title, p1.year)
            assertEquals(p1.title, p2.title)
            assertTrue(p1.title.isNotBlank())
            if (s.isNotBlank()) assertNotNull("season should be extracted for '$raw'", p1.season)
            assertEquals("2024", p1.year)
        }
    }
}
