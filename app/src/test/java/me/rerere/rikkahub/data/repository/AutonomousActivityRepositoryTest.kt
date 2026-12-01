package me.rerere.rikkahub.data.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.paging.PagingSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.dao.ActivityDayCount
import me.rerere.rikkahub.data.db.dao.AutonomousActivityDAO
import me.rerere.rikkahub.data.db.entity.AutonomousActivityEntity
import me.rerere.rikkahub.data.model.Assistant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import java.io.File
import kotlin.uuid.Uuid

class AutonomousActivityRepositoryTest {
    @get:Rule val temp = TemporaryFolder()
    @get:Rule val timeout: Timeout = Timeout.seconds(30)
    private val scopes = mutableListOf<CoroutineScope>()
    private val first = Assistant(name = "first")
    private val second = Assistant(name = "second")
    private val dao = ActivityDAOFake()

    @After
    fun close() = runBlocking {
        scopes.forEach { it.coroutineContext.job.cancelAndJoin() }
    }

    private fun open(loadGate: CompletableDeferred<Unit>? = null): SettingsStore {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { scopes += it }
        val disk = PreferenceDataStoreFactory.create(scope = scope) {
            File(temp.root, "settings.preferences_pb")
        }
        val gated = object : DataStore<Preferences> {
            override val data: Flow<Preferences> = flow {
                loadGate?.await()
                emitAll(disk.data)
            }
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                disk.updateData(transform)
        }
        return SettingsStore(gated, scope)
    }

    private suspend fun configured(): SettingsStore = open().also { store ->
        store.update { it.copy(assistants = listOf(first, second), assistantId = second.id) }
    }

    private suspend fun recordAll(repository: AutonomousActivityRepository, assistant: Assistant) {
        listOf("status_chat", "status_refresh", "status_manual").forEach { source ->
            repository.recordStatus(assistant.id, assistant.name, source, source, 100L)
        }
        repository.record(assistant.id, assistant.name, Uuid.random(), "wake", "message_sent")
    }

    @Test
    fun `both write paths obey latest per assistant setting not current selection`() = runBlocking {
        val store = configured()
        val repository = AutonomousActivityRepository(dao, store)
        // Repository 已创建后再关闭，不能持有启动时的助手快照。
        store.updateAssistantActivityRecording(first.id, false)
        recordAll(repository, first)
        recordAll(repository, second)
        assertEquals(4, dao.rows.size)
        assertEquals(setOf(second.id.toString()), dao.rows.map { it.assistantId }.toSet())
    }

    @Test
    fun `disabling preserves history and reopening records only new activities`() = runBlocking {
        val store = configured()
        val repository = AutonomousActivityRepository(dao, store)
        recordAll(repository, first)
        store.updateAssistantActivityRecording(first.id, false)
        recordAll(repository, first)
        assertEquals(4, dao.rows.size)
        assertEquals(4, repository.observeRange(first.id, 0L, Long.MAX_VALUE).first().size)
        store.updateAssistantActivityRecording(first.id, true)
        recordAll(repository, first)
        assertEquals(8, dao.rows.size)
    }

    @Test
    fun `all wakeup outcomes are suppressed without removing latest ordinary history`() = runBlocking {
        val store = configured()
        val repository = AutonomousActivityRepository(dao, store)
        repository.recordStatus(first.id, first.name, "reading", "status_manual", 100L)
        store.updateAssistantActivityRecording(first.id, false)
        listOf("sleep", "message_sent", "not_sent").forEach { outcome ->
            repository.record(first.id, first.name, Uuid.random(), "wake", outcome)
        }
        assertEquals(1, dao.rows.size)
        assertEquals("reading", repository.observeLatestOrdinaryActivities(listOf(first.id)).first()[first.id]?.content)
    }

    @Test
    fun `deleted and unknown assistants cannot receive late activity writes`() = runBlocking {
        val store = configured()
        val repository = AutonomousActivityRepository(dao, store)
        store.update { it.copy(assistants = listOf(second)) }
        recordAll(repository, first)
        recordAll(repository, Assistant())
        assertEquals(0, dao.rows.size)
    }

    @Test
    fun `writes wait for persisted settings instead of dummy defaults`() = runBlocking {
        val initial = configured()
        initial.updateAssistantActivityRecording(first.id, false)
        scopes.last().coroutineContext.job.cancelAndJoin()
        val gate = CompletableDeferred<Unit>()
        val store = open(gate)
        val repository = AutonomousActivityRepository(dao, store)
        val writing = launch(start = CoroutineStart.UNDISPATCHED) { recordAll(repository, first) }
        assertFalse(writing.isCompleted)
        assertEquals(0, dao.rows.size)
        gate.complete(Unit)
        writing.join()
        assertEquals(0, dao.rows.size)
    }

    @Test
    fun `blank status is skipped and message based deduplication remains stable`() = runBlocking {
        val store = configured()
        val repository = AutonomousActivityRepository(dao, store)
        repository.recordStatus(first.id, first.name, "  ", "status_chat", 100L)
        val message = Uuid.random()
        repeat(2) {
            repository.recordStatus(first.id, first.name, "reading", "status_chat", 100L, messageId = message)
        }
        assertEquals(1, dao.rows.size)
        assertEquals("status:${first.id}:$message", dao.rows.single().id)
    }
}

private class ActivityDAOFake : AutonomousActivityDAO {
    val rows = mutableListOf<AutonomousActivityEntity>()

    override suspend fun insert(entity: AutonomousActivityEntity) {
        if (rows.none { it.id == entity.id }) rows += entity
    }

    override fun observeRange(assistantId: String, startInclusive: Long, endExclusive: Long) =
        flowOf(rows.filter {
            it.assistantId == assistantId && it.createdAt >= startInclusive && it.createdAt < endExclusive
        })

    override fun observeLatestOrdinaryActivities(assistantIds: List<String>) = flowOf(
        rows.filter {
            it.assistantId in assistantIds && it.decision in setOf("status_chat", "status_refresh", "status_manual")
        }.groupBy { it.assistantId }.values.map { activities -> activities.maxBy { it.createdAt } }
    )

    override fun observeDayCounts(assistantId: String): Flow<List<ActivityDayCount>> = flowOf(emptyList())

    override fun pagingSource(assistantId: String): PagingSource<Int, AutonomousActivityEntity> =
        error("Paging is not used in these write-path tests")
}
