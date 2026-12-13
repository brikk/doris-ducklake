package dev.brikk.ducklake.doris.corpus

import dev.brikk.ducklake.catalog.TestingDucklakePostgreSqlCatalogServer
import dev.brikk.ducklake.corpus.OracleAttachment
import java.lang.reflect.Proxy
import java.nio.file.Path
import java.sql.Connection
import java.sql.Driver
import java.sql.DriverManager
import java.sql.DriverPropertyInfo
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Statement
import java.util.Properties
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Logger
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources

/**
 * Guards that a replay engine only ever drops PostgreSQL databases and FE catalogs it
 * created itself, against a real embedded PostgreSQL and a recording stand-in FE.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ResourceLock(Resources.SYSTEM_PROPERTIES)
internal class DorisCorpusIsolationTest {
    private lateinit var server: TestingDucklakePostgreSqlCatalogServer
    private val fe = RecordingCorpusFeDriver()

    @TempDir
    lateinit var directory: Path

    @BeforeAll
    fun start() {
        server = TestingDucklakePostgreSqlCatalogServer()
        DriverManager.registerDriver(fe)
    }

    @AfterAll
    fun stop() {
        DriverManager.deregisterDriver(fe)
        server.close()
    }

    @Test
    fun startupPreservesActiveAbandonedAndWildcardLookalikeDatabases() {
        val names = listOf("corpus_doris_active", "corpus_doris_abandoned", "corpusxdorisyforeign", "unrelated_catalog")
        names.forEach(server::createDatabase)
        connection(names.first()).use { active ->
            active.createStatement().use { it.execute("CREATE TABLE marker AS SELECT 42 AS value") }
            withStartupProperties {
                // Runs the real @BeforeAll; a failed prerequisite must fail here rather
                // than turn into an assumption-skip that hides a database sweep.
                assertThatCode { DorisCorpusReplayTest().setUp() }.doesNotThrowAnyException()
            }
            assertThat(databases()).containsAll(names)
            active.createStatement().use { statement ->
                statement.executeQuery("SELECT value FROM marker").use {
                    assertThat(it.next()).isTrue()
                    assertThat(it.getInt(1)).isEqualTo(42)
                }
            }
        }
    }

    @Test
    fun closingOneRunDropsOnlyItsAcknowledgedResourcesWhileAnotherRunIsConnected() {
        val first = engine()
        val second = engine()
        val executor = Executors.newSingleThreadExecutor()
        var firstClosed = false
        try {
            val firstTarget = first.metadataRewriter("first")
            val firstDb = databaseName(firstTarget)
            val firstOtherDb = databaseName(first.metadataRewriter("first-other"))
            val secondDb = databaseName(second.metadataRewriter("second"))
            val before = fe.commands.size
            first.connect(OracleAttachment(firstTarget, directory.toUri().toString(), "lake"))
            assertThat(fe.commands.drop(before)).allMatch { it.startsWith("CREATE CATALOG ") }
            connection(secondDb).use { active ->
                active.createStatement().use { it.execute("CREATE TABLE marker AS SELECT 73 AS value") }
                executor.submit { first.close() }.get(10, TimeUnit.SECONDS)
                firstClosed = true
                assertThat(databases()).contains(secondDb).doesNotContain(firstDb, firstOtherDb)
                active.createStatement().use { statement ->
                    statement.executeQuery("SELECT value FROM marker").use {
                        assertThat(it.next()).isTrue()
                        assertThat(it.getInt(1)).isEqualTo(73)
                    }
                }
            }
            assertThat(fe.commands.last()).startsWith("DROP CATALOG IF EXISTS ")
        } finally {
            if (!firstClosed) first.close()
            second.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun failedCatalogCreationDoesNotAuthorizeDroppingThatCatalog() {
        val engine = engine()
        val target = engine.metadataRewriter("failed-catalog")
        val db = databaseName(target)
        val before = fe.commands.size
        fe.rejectCreate.set(true)
        try {
            assertThatThrownBy {
                engine.connect(OracleAttachment(target, directory.toUri().toString(), "lake"))
            }.isInstanceOf(SQLException::class.java).hasMessageContaining("injected CREATE refusal")
        } finally {
            fe.rejectCreate.set(false)
            engine.close()
        }
        assertThat(fe.commands.drop(before)).allMatch { it.startsWith("CREATE CATALOG ") }
        assertThat(databases()).doesNotContain(db)
    }

    @Test
    fun reconnectReplacesOnlyTheAlreadyOwnedCatalogAndCleansItOnce() {
        val before = fe.commands.size
        engine().use { engine ->
            val target = engine.metadataRewriter("reattach")
            val attachment = OracleAttachment(target, directory.toUri().toString(), "lake")
            engine.connect(attachment)
            engine.connect(attachment)
        }
        val commands = fe.commands.drop(before)
        assertThat(commands.map { it.substringBefore(" CATALOG") }).containsExactly("CREATE", "DROP", "CREATE", "DROP")
        val name = commands.first().substringAfter("CREATE CATALOG ").substringBefore(" PROPERTIES")
        assertThat(commands.filter { it.startsWith("DROP ") }).containsExactly(
            "DROP CATALOG IF EXISTS $name", "DROP CATALOG IF EXISTS $name",
        )
    }

    @Test
    fun failedRecreationDoesNotRetainOwnershipOfTheDroppedCatalog() {
        val before = fe.commands.size
        engine().use { engine ->
            val target = engine.metadataRewriter("failed-reattach")
            val attachment = OracleAttachment(target, directory.toUri().toString(), "lake")
            engine.connect(attachment)
            fe.rejectCreate.set(true)
            try {
                assertThatThrownBy { engine.connect(attachment) }.isInstanceOf(SQLException::class.java)
            } finally {
                fe.rejectCreate.set(false)
            }
        }
        assertThat(fe.commands.drop(before).map { it.substringBefore(" CATALOG") })
            .containsExactly("CREATE", "DROP", "CREATE")
    }

    @Test
    fun returningToAnOlderLakeUsesItsTargetNotTheLastAllocatedDatabase() {
        val before = fe.commands.size
        engine().use { engine ->
            val first = engine.metadataRewriter("first-lake")
            val second = engine.metadataRewriter("second-lake")
            engine.connect(OracleAttachment(first, directory.toUri().toString(), "lake"))
            engine.connect(OracleAttachment(second, directory.toUri().toString(), "lake"))
            engine.connect(OracleAttachment(first, directory.toUri().toString(), "lake"))
            val creates = fe.commands.drop(before).filter { it.startsWith("CREATE CATALOG ") }
            assertThat(creates).hasSize(3)
            assertThat(creates[0]).contains("/${databaseName(first)}'")
            assertThat(creates[1]).contains("/${databaseName(second)}'")
            assertThat(creates[2]).isEqualTo(creates[0])
        }
    }

    @Test
    fun unknownMetadataTargetsCannotSelectOrDropForeignCatalogs() {
        val before = fe.commands.size
        engine().use { engine ->
            engine.metadataRewriter("owned-lake")
            assertThatThrownBy {
                engine.connect(OracleAttachment("postgres:dbname=foreign", directory.toUri().toString(), "lake"))
            }.hasMessageContaining("acknowledged metadata target owned by this replay engine")
        }
        assertThat(fe.commands.drop(before)).isEmpty()
    }

    private fun engine(): DorisReplayEngine = DorisReplayEngine(
        feJdbcUrl = RecordingCorpusFeDriver.URL,
        pgHostUrl = server.getJdbcUrl(),
        pgUser = server.getUser(),
        pgPassword = server.getPassword(),
    )

    private fun connection(database: String = "ducklake"): Connection =
        DriverManager.getConnection(server.getJdbcUrl(database), server.getUser(), server.getPassword())

    private fun databases(): List<String> = connection().use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT datname FROM pg_database").use { rows ->
                buildList { while (rows.next()) add(rows.getString(1)) }
            }
        }
    }

    private fun databaseName(rewritten: String): String = rewritten.substringAfter("dbname=").substringBefore(' ')

    @Test
    fun missingCorpusPrerequisitesFailLoudlyInsteadOfAssumptionSkipping() {
        withStartupProperties(overrides = mapOf("ducklake.corpus.root" to directory.resolve("missing-corpus").toString())) {
            assertThatThrownBy { DorisCorpusReplayTest().setUp() }
                .isInstanceOf(AssertionError::class.java)
                .hasMessageContaining("corpus submodule not initialized")
        }
        withStartupProperties(overrides = mapOf("doris.corpus.fe.url" to "jdbc:unregistered-fe://127.0.0.1:1/none")) {
            assertThatThrownBy { DorisCorpusReplayTest().setUp() }
                .isInstanceOf(AssertionError::class.java)
                .hasMessageContaining("no live Doris FE")
        }
        withStartupProperties(overrides = mapOf("doris.corpus.pg.host.url" to "jdbc:postgresql://127.0.0.1:1/missing")) {
            assertThatThrownBy { DorisCorpusReplayTest().setUp() }
                .isInstanceOf(AssertionError::class.java)
                .hasMessageContaining("substrate PostgreSQL not reachable")
        }
    }

    private fun withStartupProperties(overrides: Map<String, String> = emptyMap(), block: () -> Unit) {
        val properties = mapOf(
            "ducklake.corpus.root" to directory.toString(),
            "doris.corpus.fe.url" to RecordingCorpusFeDriver.URL,
            "doris.corpus.pg.host.url" to server.getJdbcUrl(),
            "doris.corpus.pg.user" to server.getUser(),
            "doris.corpus.pg.password" to server.getPassword(),
        ) + overrides
        val previous = properties.keys.associateWith(System::getProperty)
        try {
            properties.forEach(System::setProperty)
            block()
        } finally {
            previous.forEach { (key, value) ->
                if (value == null) System.clearProperty(key) else System.setProperty(key, value)
            }
        }
    }
}

/** Records the SQL the engine sends to the FE; any JDBC call it doesn't model fails. */
private class RecordingCorpusFeDriver : Driver {
    val commands = CopyOnWriteArrayList<String>()
    val rejectCreate = AtomicBoolean()

    override fun acceptsURL(url: String?): Boolean = url == URL
    override fun connect(url: String?, properties: Properties?): Connection? {
        if (!acceptsURL(url)) return null
        return jdbcProxy(Connection::class.java) { name, _ ->
            when (name) {
                "createStatement" -> statement()
                "close" -> null
                else -> error("Unexpected FE connection method: $name")
            }
        }
    }

    private fun statement(): Statement = jdbcProxy(Statement::class.java) { name, args ->
        when (name) {
            "execute" -> {
                val sql = (args?.first() as String).trim()
                commands += sql
                if (rejectCreate.get() && sql.startsWith("CREATE CATALOG ")) {
                    throw SQLException("injected CREATE refusal: catalog ownership not acquired")
                }
                false
            }
            "executeQuery" -> {
                check(args?.first() == "SELECT 1")
                val first = AtomicBoolean(true)
                jdbcProxy(ResultSet::class.java) { method, _ ->
                    when (method) {
                        "next" -> first.getAndSet(false)
                        "close" -> null
                        else -> error("Unexpected FE result method: $method")
                    }
                }
            }
            "close" -> null
            else -> error("Unexpected FE statement method: $name")
        }
    }

    private fun <T> jdbcProxy(type: Class<T>, call: (String, Array<out Any?>?) -> Any?): T = type.cast(
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(type)) { _, method, args -> call(method.name, args) },
    )

    override fun getPropertyInfo(url: String?, properties: Properties?): Array<DriverPropertyInfo> = emptyArray()
    override fun getMajorVersion(): Int = 1
    override fun getMinorVersion(): Int = 0
    override fun jdbcCompliant(): Boolean = false
    override fun getParentLogger(): Logger = Logger.getLogger(javaClass.name)

    companion object {
        val URL = "jdbc:f22-recording-fe:${UUID.randomUUID()}"
    }
}
