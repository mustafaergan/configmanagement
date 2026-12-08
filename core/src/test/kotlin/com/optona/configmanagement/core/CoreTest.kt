package com.optona.configmanagement.core

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.LocalDateTime

class CoreTest {
    @TempDir
    lateinit var tmp: Path
    private lateinit var root: Path
    private lateinit var target: Path
    private lateinit var layout: RepoLayout

    private val nasty = """p{a}s${'$'}1\2(x)@#*\\${'$'}{y}"""
    private val secrets = mapOf("WS_PASSWORD" to "ws-secret", "LDAP_PASSWORD" to nasty, "MAIL_PASSWORD" to "şifre")

    private val services = "A_URL=http://a\r\nA_PASSWORD={{WS_PASSWORD}}\r\n  B_PASSWORD={{WS_PASSWORD}}  \r\n" +
        "#C_PASSWORD={{ WS_PASSWORD }}\r\nD_KEY={{UNKNOWN_KEY}}\r\n"
    private val app01 = "URL=http://dev01\r\nLDAP_PASSWORD={{LDAP_PASSWORD}}\r\nDATASOURCE_IP=10.0.0.1:1521\r\n"
    private val app02 = "URL=http://dev02\r\nLDAP_PASSWORD={{LDAP_PASSWORD}}\r\n"
    private val mailer = "HOST=mail\nCLIENT_PASSWORD={{MAIL_PASSWORD}}\n"
    private val pool = "<pool-config>\r\n  <pool name=\"a\" x=\"{{NOT_TOUCHED_IF_ABSENT}}\"/>\r\n</pool-config>\r\n"
    private val db = "DB=repo\r\n"

    private fun put(p: Path, content: String) {
        Files.createDirectories(p.parent)
        Files.write(p, content.toByteArray(Charsets.ISO_8859_1))
    }

    @BeforeEach
    fun setUp() {
        root = tmp.resolve("repo")
        target = tmp.resolve("appdir").resolve("app").resolve("conf")
        put(root.resolve("dev/common/services.txt"), services)
        put(root.resolve("dev/common/mailer.cfg"), mailer)
        put(root.resolve("dev/common/pool.xml"), pool)
        put(root.resolve("dev/common/db.txt"), db)
        put(root.resolve("dev/dev01/app.txt"), app01)
        put(root.resolve("dev/dev02/app.txt"), app02)
        put(root.resolve("test/common/services.txt"), services)
        put(root.resolve("prod/common/services.txt"), services)
        put(root.resolve(".git/config"), "x")
        Files.createDirectories(root.resolve("emptyenv/common"))
        layout = RepoLayout(root, setOf("prod", ".git"), "common")
    }

    private fun req(
        instance: String? = "dev01", protect: List<String> = emptyList(), table: List<OverrideEntry> = emptyList(),
        local: Map<String, String> = emptyMap(), add: Boolean = false, usePam: Boolean = true,
    ) = ResolveRequest(layout, "dev", instance, target, protect, table, local, add, usePam)

    private fun read(name: String) = Files.readAllBytes(target.resolve(name)).toString(Charsets.ISO_8859_1)

    private fun treeHash(dir: Path): String {
        val md = MessageDigest.getInstance("SHA-256")
        Files.walk(dir).use { s ->
            s.sorted().forEach {
                md.update(dir.relativize(it).toString().toByteArray())
                if (Files.isRegularFile(it)) md.update(Files.readAllBytes(it))
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    @Test
    fun `N9 environment and instance list`() {
        assertEquals(listOf("dev", "test"), Discovery.environments(layout))
        assertEquals(listOf("dev01", "dev02"), Discovery.instances(layout, "dev"))
    }

    @Test
    fun `P1 P2 B1 B2 B3 B5 resolve and write - byte integrity`() {
        val before = treeHash(root)
        var calls = 0
        val res = ConfigResolver.resolve(req()) { calls++; secrets }
        val report = ConfigWriter.write(res, backup = true)
        assertEquals(1, calls)
        assertEquals(5, report.written.size)
        assertEquals(before, treeHash(root), "the repository must not change")

        // B1: only the {{}} ranges differ, CRLF and trailing whitespace are preserved
        assertEquals(
            "A_URL=http://a\r\nA_PASSWORD=ws-secret\r\n  B_PASSWORD=ws-secret  \r\n" +
                "#C_PASSWORD={{ WS_PASSWORD }}\r\nD_KEY={{UNKNOWN_KEY}}\r\n",
            read("services.txt"),
        )
        // B5: special characters are plain text
        assertEquals("URL=http://dev01\r\nLDAP_PASSWORD=$nasty\r\nDATASOURCE_IP=10.0.0.1:1521\r\n", read("app.txt"))
        // B2: LF is preserved, the non-ASCII value is UTF-8
        assertArrayEquals(
            "HOST=mail\nCLIENT_PASSWORD=şifre\n".toByteArray(Charsets.UTF_8),
            Files.readAllBytes(target.resolve("mailer.cfg")),
        )
        // B3: the XML is byte-for-byte identical (a key that is not in the vault is left as is)
        assertArrayEquals(pool.toByteArray(Charsets.ISO_8859_1), Files.readAllBytes(target.resolve("pool.xml")))
        // N5: missing-key warning, the run was not aborted
        assertTrue(res.missingKeys.containsAll(listOf("UNKNOWN_KEY", "NOT_TOUCHED_IF_ABSENT")))
        assertTrue(res.warnings.any { it.contains("are not in the vault") })
        assertEquals(Source.PAM, res.settings.first { it.key == "A_PASSWORD" }.source)
        assertEquals(Source.PAM_MISSING, res.settings.first { it.key == "D_KEY" }.source)
        assertEquals(Source.REPO, res.settings.first { it.key == "A_URL" }.source)
        assertEquals("şifre", res.settings.first { it.key == "CLIENT_PASSWORD" }.value)
        assertFalse(Files.list(target).use { s -> s.anyMatch { it.fileName.toString().endsWith(".tmp") } })
    }

    @Test
    fun `second run writes nothing`() {
        ConfigWriter.write(ConfigResolver.resolve(req()) { secrets }, true)
        val res = ConfigResolver.resolve(req()) { secrets }
        assertFalse(res.hasChanges)
        val report = ConfigWriter.write(res, true)
        assertTrue(report.written.isEmpty() && report.backups.isEmpty())
    }

    @Test
    fun `P3 instance selection and default instance`() {
        ConfigWriter.write(ConfigResolver.resolve(req(instance = "dev02")) { secrets }, false)
        assertTrue(read("app.txt").startsWith("URL=http://dev02"))
        assertEquals("dev01", ConfigResolver.resolve(req(instance = null)) { secrets }.instance)
    }

    @Test
    fun `no-pam does not contact the vault and placeholders stay`() {
        val res = ConfigResolver.resolve(req(usePam = false)) { throw AssertionError("the vault must not be contacted") }
        ConfigWriter.write(res, false)
        assertEquals(services, read("services.txt"))
        assertFalse(res.pamUsed)
    }

    @Test
    fun `vault error does not abort the run`() {
        val res = ConfigResolver.resolve(req()) { throw PamException("Token is invalid") }
        assertEquals("Token is invalid", res.pamError)
        ConfigWriter.write(res, false)
        assertEquals(services, read("services.txt"))
    }

    @Test
    fun `empty vault value is not written`() {
        val res = ConfigResolver.resolve(req()) { secrets + ("WS_PASSWORD" to "") }
        ConfigWriter.write(res, false)
        assertTrue(read("services.txt").contains("A_PASSWORD={{WS_PASSWORD}}"))
        assertTrue("WS_PASSWORD" in res.missingKeys)
    }

    @Test
    fun `K1 K3 K7 protected files and files not in the repository are not touched`() {
        val localDb = "DB=local\r\nEXTRA=mine\r\n"
        put(target.resolve("db.txt"), localDb)
        put(target.resolve("pool_mine.xml"), "keep")
        put(target.resolve("sub/keep.txt"), "keep")
        val stamp = Files.getLastModifiedTime(target.resolve("pool_mine.xml"))
        val res = ConfigResolver.resolve(req(protect = listOf("db.txt", "POOL*"))) { secrets }
        ConfigWriter.write(res, true)
        assertEquals(localDb, read("db.txt"))
        assertFalse(Files.exists(target.resolve("pool.xml")))
        assertEquals("keep", read("pool_mine.xml"))
        assertEquals(stamp, Files.getLastModifiedTime(target.resolve("pool_mine.xml")))
        assertEquals(2, res.count(FileStatus.PROTECTED))
        assertNull(res.files.first { it.name == "db.txt" }.output)
        assertFalse(Files.list(target).use { s -> s.anyMatch { it.fileName.toString().contains(".bak-") } })
    }

    @Test
    fun `K2 if everything is protected the vault is not contacted and nothing is written`() {
        val res = ConfigResolver.resolve(req(protect = listOf("*"))) { throw AssertionError("the vault must not be contacted") }
        ConfigWriter.write(res, true)
        assertFalse(Files.exists(target))
    }

    @Test
    fun `P4 P5 K4 override priority and typo warning`() {
        val res = ConfigResolver.resolve(
            req(
                table = listOf(
                    OverrideEntry("URL", "http://table"), OverrideEntry("DATASOURCE_IP", "localhost:1521"),
                    OverrideEntry("DATASOURE_IP", "x"), OverrideEntry("A_URL", "nope", "app.txt"),
                    OverrideEntry("LDAP_PASSWORD", "overridden"),
                ),
                local = mapOf("URL" to "http://local", "HOST" to "localhost"),
            )
        ) { secrets }
        ConfigWriter.write(res, false)
        assertEquals("URL=http://local\r\nLDAP_PASSWORD=overridden\r\nDATASOURCE_IP=localhost:1521\r\n", read("app.txt"))
        assertEquals("HOST=localhost\nCLIENT_PASSWORD=şifre\n", Files.readAllBytes(target.resolve("mailer.cfg")).toString(Charsets.UTF_8))
        assertTrue(read("services.txt").startsWith("A_URL=http://a\r\n"))
        assertEquals(setOf("URL", "DATASOURCE_IP", "LDAP_PASSWORD", "HOST"), res.overriddenKeys)
        assertEquals(2, res.warnings.count { it.contains("is not in any file (typo?)") })
        assertEquals(Source.LOCAL, res.settings.first { it.key == "URL" }.source)
        assertEquals(Source.TABLE, res.settings.first { it.key == "DATASOURCE_IP" }.source)
        assertEquals(Source.TABLE, res.settings.first { it.key == "LDAP_PASSWORD" }.source)
    }

    @Test
    fun `K5 add if missing`() {
        val res = ConfigResolver.resolve(
            req(table = listOf(OverrideEntry("NEW_ONE", "1"), OverrideEntry("NEW_TWO", "2", "mailer.cfg")), add = true)
        ) { secrets }
        ConfigWriter.write(res, false)
        assertTrue(read("app.txt").endsWith("DATASOURCE_IP=10.0.0.1:1521\r\nNEW_ONE=1\r\n"))
        assertTrue(read("mailer.cfg").endsWith("\nNEW_TWO=2\n"))
        assertFalse(read("mailer.cfg").contains("\r"))
    }

    @Test
    fun `K6 backup holds the previous content`() {
        put(target.resolve("app.txt"), "old content\r\n")
        val report = ConfigWriter.write(
            ConfigResolver.resolve(req()) { secrets }, true, LocalDateTime.of(2030, 1, 2, 3, 4),
        )
        val bak = target.resolve("app.txt.bak-20300102-0304")
        assertEquals(listOf(bak), report.backups)
        assertEquals("old content\r\n", Files.readAllBytes(bak).toString(Charsets.ISO_8859_1))
    }

    @Test
    fun `N6 N7 root and target checks`() {
        assertThrows(ConfigException::class.java) {
            ConfigResolver.resolve(ResolveRequest(layout, "dev", "dev01", root.resolve("dev/out"))) { secrets }
        }
        assertThrows(ConfigException::class.java) {
            ConfigResolver.resolve(ResolveRequest(layout, "dev", "dev01", root)) { secrets }
        }
        assertThrows(ConfigException::class.java) { Discovery.environments(RepoLayout(tmp.resolve("missing"))) }
        val e = assertThrows(ConfigException::class.java) {
            ConfigResolver.resolve(ResolveRequest(layout, "prod", null, target)) { secrets }
        }
        assertTrue(e.message!!.contains("Available: dev, test"))
    }

    @Test
    fun `placeholder regex matches only the form without spaces`() {
        assertEquals(listOf("A_1", "b"), Placeholders.keys("x={{A_1}} {{ C }} {{b}} {{d-e}} {A}"))
    }

    @Test
    fun `line diff counting`() {
        val (same, changed) = LineDiff.stats("a\nb\nc\nd".toByteArray(), "a\nX\nc\nd\ne".toByteArray())
        assertEquals(3, same)
        assertEquals(2, changed)
    }

    @Test
    fun `argument parsing`() {
        assertNull(ConfigArgParser.parse(listOf("--no-pam", "x")))
        val s = ConfigArgParser.parse(listOf("a", "--config", "dev:dev02", "--refresh", "b"))!!
        assertEquals("dev", s.env); assertEquals("dev02", s.instance)
        assertTrue(s.refresh); assertFalse(s.noPam)
        assertEquals(listOf("a", "b"), s.remaining)
        assertNull(ConfigArgParser.parse(listOf("--config=dev", "--no-pam"))!!.instance)
    }

    // ---- PAM HTTP ----

    private fun withServer(status: Int, body: String, block: (String, () -> Int) -> Unit) {
        var hits = 0
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/vault") { ex ->
            hits++
            val bytes = body.toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}/vault?token=TOPSECRET") { hits }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `B4 P6 P7 single request and cache`() {
        val body = """{"meta":1,"data":{"WS_PASSWORD":"ws-secret","LDAP_PASSWORD":"l","N":5,"O":{"x":1}}}"""
        withServer(200, body) { url, hits ->
            val provider = PamHttpProvider(PamSettings(url, "data"))
            val cache = SecretCache()
            val res = ConfigResolver.resolve(req()) { cache.get(url, 25, false) { provider.fetch() } }
            assertEquals(1, hits())
            assertEquals(setOf("WS_PASSWORD", "LDAP_PASSWORD"), res.resolvedKeys)
            ConfigResolver.resolve(req()) { cache.get(url, 25, false) { provider.fetch() } }
            assertEquals(1, hits(), "must come from the cache")
            ConfigResolver.resolve(req()) { cache.get(url, 25, true) { provider.fetch() } }
            assertEquals(2, hits(), "--refresh must fetch again")
            assertEquals("5", provider.fetch()["N"])
            assertNull(provider.fetch()["O"])
        }
    }

    @Test
    fun `N1 N2 N4 vault error messages`() {
        assertEquals("PAM URL is not set.", assertThrows(PamException::class.java) { PamHttpProvider(PamSettings("")).fetch() }.message)
        withServer(401, "raw body MUST NOT LEAK") { url, _ ->
            val e = assertThrows(PamException::class.java) { PamHttpProvider(PamSettings(url, "data")).fetch() }
            assertEquals("Token is invalid or has no access to this vault.", e.message)
        }
        withServer(404, "") { url, _ ->
            assertEquals("Vault address not found.", assertThrows(PamException::class.java) { PamHttpProvider(PamSettings(url)).fetch() }.message)
        }
        withServer(200, """{"a":{},"b":1}""") { url, _ ->
            val e = assertThrows(PamException::class.java) { PamHttpProvider(PamSettings(url, "data")).fetch() }
            assertEquals("The response has no 'data' field. Fields received: [a, b]", e.message)
            assertFalse(e.message!!.contains("TOPSECRET"))
        }
    }

    @Test
    fun `N3 unreachable vault`() {
        val e = assertThrows(PamException::class.java) {
            PamHttpProvider(PamSettings("http://127.0.0.1:1/x?token=TOPSECRET", connectTimeoutMs = 1000, readTimeoutMs = 1000)).fetch()
        }
        assertTrue(e.message!!.startsWith("Cannot reach the PAM server"))
        assertNotNull(e.message)
    }

    @Test
    fun `CLI end to end`() {
        val out = StringBuilder()
        val code = runCli(
            listOf(
                "--root", root.toString(), "--env", "dev", "--instance", "dev01", "--appdir", tmp.resolve("appdir").toString(),
                "--subpath", "app/conf", "--no-pam", "--exclude", "prod", "--protect", "db.txt", "--set", "app.txt:URL=http://x",
            ), out,
        )
        assertEquals(0, code)
        assertTrue(read("app.txt").startsWith("URL=http://x\r\nLDAP_PASSWORD={{LDAP_PASSWORD}}\r\n"))
        assertFalse(Files.exists(target.resolve("db.txt")))
        assertTrue(out.contains("Settings overridden: 1"))
    }

    // ---- manual JSON ----

    @Test
    fun `manual JSON is used as given and may also be a full vault response`() {
        assertEquals(mapOf("A" to "1", "B" to "x y"), ManualJsonProvider("\uFEFF{\n\"A\":\"1\",\n\"B\":\"x y\"\n}").fetch())
        assertEquals(mapOf("A" to "1"), ManualJsonProvider("""{"data":{"A":"1"},"meta":1}""", "data").fetch())
        // The data field is optional for manual values: a flat object still works.
        assertEquals(mapOf("A" to "1"), ManualJsonProvider("""{"A":"1"}""", "data").fetch())
    }

    @Test
    fun `manual JSON errors are reported`() {
        assertEquals("Manual values are empty.", assertThrows(PamException::class.java) { ManualJsonProvider("  ").fetch() }.message)
        assertEquals(
            "The manual input is not valid JSON.",
            assertThrows(PamException::class.java) { ManualJsonProvider("{oops").fetch() }.message,
        )
    }

    @Test
    fun `CLI fills placeholders from a values file`() {
        val values = tmp.resolve("values.json")
        Files.write(values, """{"LDAP_PASSWORD":"p@ss"}""".toByteArray())
        val out = StringBuilder()
        runCli(
            listOf(
                "--root", root.toString(), "--env", "dev", "--instance", "dev01", "--appdir", tmp.resolve("appdir").toString(),
                "--subpath", "app/conf", "--exclude", "prod", "--values", values.toString(),
            ), out,
        )
        assertTrue(read("app.txt").contains("LDAP_PASSWORD=p@ss\r\n"))
    }

    // ---- git ----

    private fun git(dir: java.nio.file.Path, vararg args: String) {
        val p = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@example.com") + args)
            .directory(dir.toFile()).redirectErrorStream(true).start()
        p.inputStream.readBytes()
        assertEquals(0, p.waitFor(), args.joinToString(" "))
    }

    @Test
    fun `fast-forward pulls new commits of the current branch and reports when there is nothing to pull`() {
        val origin = Files.createDirectories(tmp.resolve("origin.git"))
        git(origin, "init", "--bare", "-b", "main")
        val a = tmp.resolve("a")
        val b = tmp.resolve("b")
        git(tmp, "clone", origin.toString(), a.toString())
        Files.write(a.resolve("f.txt"), "1".toByteArray())
        git(a, "add", "."); git(a, "commit", "-m", "one"); git(a, "push", "-u", "origin", "HEAD:main")
        git(tmp, "clone", origin.toString(), b.toString())
        Files.write(a.resolve("f.txt"), "2".toByteArray())
        git(a, "commit", "-am", "two"); git(a, "push", "origin", "HEAD:main")

        val client = GitClient(b)
        assertFalse(client.fastForward())
        client.fetchPrune()
        assertTrue(client.fastForward())
        assertEquals("2", String(Files.readAllBytes(b.resolve("f.txt"))))
        assertFalse(client.fastForward())
    }

    @Test
    fun `byte 0x85 inside a UTF-8 letter is not treated as a line break`() {
        // "ą" is C4 85 in UTF-8; in the ISO-8859-1 view the second byte is U+0085.
        val raw = "TITLE=Za\u00C4\u0085 X=1\r\nX=2\r\n"
        assertEquals(listOf("TITLE" to "Za\u00C4\u0085 X=1", "X" to "2"), KeyValues.parse(raw))
        val (text, count) = Overrides.apply(raw, "X", "9")
        assertEquals("TITLE=Za\u00C4\u0085 X=1\r\nX=9\r\n", text)
        assertEquals(1, count)
    }

    @Test
    fun `a UTF-8 byte order mark does not hide the first key`() {
        val raw = "\u00EF\u00BB\u00BFA=1\r\nB=2\r\n"
        assertEquals(listOf("A" to "1", "B" to "2"), KeyValues.parse(raw))
        val (text, count) = Overrides.apply(raw, "A", "9")
        assertEquals("\u00EF\u00BB\u00BFA=9\r\nB=2\r\n", text)
        assertEquals(1, count)
    }

    @Test
    fun `CLI rejects an unknown flag and a missing value`() {
        val e1 = assertThrows(ConfigException::class.java) { runCli(listOf("--root", "x", "--dryrun"), StringBuilder()) }
        assertEquals("Unknown argument: --dryrun", e1.message)
        val e2 = assertThrows(ConfigException::class.java) { runCli(listOf("--root", "x", "--env"), StringBuilder()) }
        assertEquals("Missing value for --env", e2.message)
    }
}
