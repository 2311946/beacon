package me.rerere.rikkahub.data.datastore

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.GroupChat
import me.rerere.rikkahub.data.model.GroupChatDefaults
import me.rerere.rikkahub.data.model.mergeGroupDefaultsDraft
import me.rerere.rikkahub.data.model.mergeGroupSettingsDraft
import java.io.IOException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid

class SettingsStoreTest {
    @get:Rule
    val temp = TemporaryFolder()

    // 这些测试靠卡住读写来排时序，出问题时表现为一直挂着
    @get:Rule
    val timeout: Timeout = Timeout.seconds(30)

    private var opened: OpenedStore? = null

    @After
    fun tearDown() {
        runBlocking { opened?.close() }
    }

    // 同一个文件同一时间只能有一个 DataStore，重新打开前先关掉上一个
    private suspend fun open(loadGate: CompletableDeferred<Unit>? = null): OpenedStore {
        opened?.close()
        return OpenedStore(File(temp.root, "settings.preferences_pb"), loadGate).also { opened = it }
    }

    private suspend fun reopened(): Settings = open().store.awaitLoaded()

    @Test
    fun `typing faster than the disk can write loses no keystroke`() = runBlocking {
        val opened = open()
        val store = opened.store
        store.update { it.copy(titlePrompt = "") }
        opened.disk.writeDelayMillis = 20

        val typing = "hello world".map { char ->
            // 和输入框一样：在当前显示的值后面追加，不等上一次写盘
            val shown = store.settingsFlow.value.titlePrompt
            launch(start = CoroutineStart.UNDISPATCHED) {
                store.update { it.copy(titlePrompt = shown + char) }
            }.also { delay(5) }
        }
        typing.joinAll()

        assertEquals("hello world", store.settingsFlow.value.titlePrompt)
        assertEquals("hello world", reopened().titlePrompt)
    }

    @Test
    fun `concurrent updates are all applied`() = runBlocking {
        val store = open().store
        store.update { it.copy(webServerPort = 0) }

        (1..8).map {
            launch(Dispatchers.Default) {
                repeat(50) { store.update { it.copy(webServerPort = it.webServerPort + 1) } }
            }
        }.joinAll()

        assertEquals(400, store.settingsFlow.value.webServerPort)
        assertEquals(400, reopened().webServerPort)
    }

    @Test
    fun `changes made during a slow write are flushed in a single write`() = runBlocking {
        val opened = open()
        val store = opened.store
        store.awaitLoaded()
        val gate = CompletableDeferred<Unit>()
        opened.disk.writeGate = gate

        val first = launch(start = CoroutineStart.UNDISPATCHED) { store.update { it.copy(webServerPort = 9001) } }
        while (opened.disk.writes.get() == 0) delay(1)
        val rest = (9002..9050).map { port ->
            launch(start = CoroutineStart.UNDISPATCHED) { store.update { it.copy(webServerPort = port) } }
        }
        gate.complete(Unit)
        (rest + first).joinAll()

        assertEquals(2, opened.disk.writes.get())
        assertEquals(9050, store.settingsFlow.value.webServerPort)
        assertEquals(9050, reopened().webServerPort)
    }

    @Test
    fun `fields that did not change are not rewritten`() = runBlocking {
        val opened = open()
        val store = opened.store
        store.update { it.copy(titlePrompt = "first") }
        // 绕过 store 直接改盘上的值：之后的写入如果把没变的字段也重写一遍，它就会被内存里的值盖回去
        opened.disk.edit { it[SettingsStore.OCR_PROMPT] = "on disk" }

        store.update { it.copy(titlePrompt = "second") }

        val stored = opened.disk.data.first()
        assertEquals("second", stored[SettingsStore.TITLE_PROMPT])
        assertEquals("on disk", stored[SettingsStore.OCR_PROMPT])
    }

    @Test
    fun `values repaired while loading are written back by the next update`() = runBlocking {
        // 盘上留着一个越界的下标，读盘时会被收回 0。它必须跟着下一次写入落盘，
        // 否则以后搜索服务变多、这个下标重新落在范围内时，重启后选中的服务会悄悄变掉
        open().disk.edit { it[SettingsStore.SEARCH_SELECTED] = 3 }
        val opened = open()
        val store = opened.store
        assertEquals(0, store.awaitLoaded().searchServiceSelected)

        store.update { it.copy(titlePrompt = "anything") }

        assertEquals(0, opened.disk.data.first()[SettingsStore.SEARCH_SELECTED])
    }

    @Test
    fun `objects that an update did not touch keep their identity`() = runBlocking {
        val store = open().store
        val before = store.awaitLoaded()

        store.update { it.copy(titlePrompt = "anything") }

        val after = store.settingsFlow.value
        assertSame(before.providers, after.providers)
        assertSame(before.assistants, after.assistants)
    }

    @Test
    fun `update issued before settings are loaded is applied on top of the stored settings`() = runBlocking {
        open().store.update { it.copy(titlePrompt = "custom") }

        val gate = CompletableDeferred<Unit>()
        val store = open(loadGate = gate).store
        val assistantId = DEFAULT_ASSISTANTS.last().id
        val update = launch(start = CoroutineStart.UNDISPATCHED) { store.selectAssistant(assistantId) }
        val loadedBeforeGate = !store.settingsFlow.value.init
        gate.complete(Unit)
        update.join()

        assertFalse(loadedBeforeGate)
        assertEquals("custom", store.settingsFlow.value.titlePrompt)
        assertEquals(assistantId, store.settingsFlow.value.assistantId)
        val stored = reopened()
        assertEquals("custom", stored.titlePrompt)
        assertEquals(assistantId, stored.assistantId)
    }

    @Test
    fun `活动记录单字段更新仅作用于目标助手且保留其他设置`() = runBlocking {
        val store = open().store
        val first = Assistant(name = "第一个助手", enableCalendar = true, allowAiModifySettings = true)
        val second = Assistant(name = "第二个助手", enableMemory = true)
        store.update {
            it.copy(assistantId = second.id, assistants = listOf(first, second), titlePrompt = "保留设置")
        }
        val before = store.settingsFlow.value

        store.updateAssistantActivityRecording(first.id, false)

        assertEquals(
            before.copy(assistants = listOf(first.copy(enableActivityRecording = false), second)),
            store.settingsFlow.value,
        )
        assertSame(second, store.settingsFlow.value.assistants.last())
        store.updateAssistantActivityRecording(second.id, false)
        store.updateAssistantActivityRecording(first.id, true)
        assertEquals(
            before.copy(assistants = listOf(first, second.copy(enableActivityRecording = false))),
            store.settingsFlow.value,
        )
    }

    @Test
    fun `活动记录关闭和重新开启均在持久化重开后保留`() = runBlocking {
        val store = open().store
        val assistant = Assistant(name = "持久化助手", enableCalendar = true)
        store.update { it.copy(assistantId = assistant.id, assistants = listOf(assistant)) }

        store.updateAssistantActivityRecording(assistant.id, false)

        val disabled = reopened()
        assertEquals(listOf(assistant.copy(enableActivityRecording = false)), disabled.assistants)
        opened!!.store.updateAssistantActivityRecording(assistant.id, true)
        assertEquals(listOf(assistant), reopened().assistants)
    }

    @Test
    fun `加载前更新活动记录会等待真实设置且保留已存配置`() = runBlocking {
        val assistant = Assistant(name = "已存助手", enableCalendar = true, allowAiModifySettings = true)
        val other = Assistant(name = "不受影响")
        open().store.update {
            it.copy(assistantId = other.id, assistants = listOf(assistant, other), titlePrompt = "已存提示词")
        }
        val before = opened!!.store.settingsFlow.value
        val gate = CompletableDeferred<Unit>()
        val store = open(loadGate = gate).store
        val update = launch(start = CoroutineStart.UNDISPATCHED) {
            store.updateAssistantActivityRecording(assistant.id, false)
        }
        val loadedBeforeGate = !store.settingsFlow.value.init
        val completedBeforeGate = update.isCompleted
        gate.complete(Unit)
        update.join()

        assertFalse(loadedBeforeGate)
        assertFalse(completedBeforeGate)
        val expected = before.copy(assistants = listOf(assistant.copy(enableActivityRecording = false), other))
        assertEquals(expected, store.settingsFlow.value)
        assertEquals(expected, reopened())
    }

    @Test
    fun `群草稿落盘失败不发布覆盖且恢复继承重试不复活失败值`() = runBlocking {
        val opened = open()
        val store = opened.store
        val base = GroupChat(name = "原群")
        store.update { it.copy(groupChats = listOf(base)) }
        val before = store.settingsFlow.value
        val draft = base.copy(groupPrivateChatContextCountOverride = 50,
            privateGroupChatContextCountOverride = 49, groupMessageContextLimitOverride = 120)
        opened.disk.writeFailure = IOException("模拟磁盘写入失败")
        val failure = runCatching {
            store.updateCommitted { latest -> latest.copy(groupChats = listOf(
                mergeGroupSettingsDraft(latest.groupChats.single(), base, draft))) }
        }.exceptionOrNull()
        assertEquals("模拟磁盘写入失败", failure?.message)
        assertSame(before, store.settingsFlow.value)
        assertEquals(listOf(base), opened.disk.data.first().toSettings().groupChats)

        opened.disk.writeFailure = null
        // 失败后外部仍可更新其他字段；页面把数字改回继承后，用原 baseline 重试。
        store.update { it.copy(titlePrompt = "外部修改", groupChats = listOf(base.copy(conversationId = Uuid.random()))) }
        val latestGroup = store.settingsFlow.value.groupChats.single()
        val reset = draft.copy(groupPrivateChatContextCountOverride = null,
            privateGroupChatContextCountOverride = null, groupMessageContextLimitOverride = null)
        store.updateCommitted { latest -> latest.copy(groupChats = listOf(
            mergeGroupSettingsDraft(latest.groupChats.single(), base, reset))) }
        val restored = reopened()
        assertEquals(latestGroup, restored.groupChats.single())
        assertEquals("外部修改", restored.titlePrompt)
        assertEquals(GroupChatDefaults(), restored.groupChats.single().resolved(restored.groupChatDefaults))
    }

    @Test
    fun `全局草稿保存失败后改回原值或重新保存新值均正确`() = runBlocking {
        val opened = open()
        val store = opened.store
        store.update { it.copy(titlePrompt = "原提示词") }
        val base = store.settingsFlow.value.groupChatDefaults
        val draft = base.copy(groupPrivateChatContextCount = 50, privateGroupChatContextCount = 30,
            groupMessageContextLimit = 100)
        opened.disk.writeFailure = IOException("写入失败")
        assertEquals("写入失败", runCatching {
            store.updateCommitted { latest -> latest.copy(groupChatDefaults =
                mergeGroupDefaultsDraft(latest.groupChatDefaults, base, draft)) }
        }.exceptionOrNull()?.message)
        assertEquals(base, store.settingsFlow.value.groupChatDefaults)
        opened.disk.writeFailure = null
        store.updateCommitted { latest -> latest.copy(groupChatDefaults =
            mergeGroupDefaultsDraft(latest.groupChatDefaults, base, base)) }
        assertEquals(base, opened.disk.data.first().toSettings().groupChatDefaults)
        store.updateCommitted { latest -> latest.copy(groupChatDefaults =
            mergeGroupDefaultsDraft(latest.groupChatDefaults, base, draft)) }
        assertEquals(draft, store.settingsFlow.value.groupChatDefaults)
        assertEquals(draft, reopened().groupChatDefaults)
    }

    @Test
    fun `显式保存落盘前不发布并在成功后保留并发即时和显式修改`() = runBlocking {
        val opened = open()
        val store = opened.store
        store.update { it.copy(titlePrompt = "原值") }
        val before = store.settingsFlow.value
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        opened.disk.writeStarted = started
        opened.disk.writeGate = gate
        val commit = launch { store.updateCommitted { it.copy(titlePrompt = "已提交") } }
        started.await()
        assertSame(before, store.settingsFlow.value)
        val immediate = launch(start = CoroutineStart.UNDISPATCHED) {
            store.update { it.copy(webServerPort = it.webServerPort + 1) }
        }
        val secondCommit = launch(start = CoroutineStart.UNDISPATCHED) {
            store.updateCommitted { it.copy(ocrPrompt = it.titlePrompt + "第二次") }
        }
        assertFalse(immediate.isCompleted)
        assertFalse(secondCommit.isCompleted)
        gate.complete(Unit)
        joinAll(commit, immediate, secondCommit)
        val result = reopened()
        assertEquals("已提交", result.titlePrompt)
        assertEquals("已提交第二次", result.ocrPrompt)
        assertEquals(before.webServerPort + 1, result.webServerPort)
    }

    @Test
    fun `显式保存失败释放锁且排队更新不携带失败候选`() = runBlocking {
        val opened = open()
        val store = opened.store
        store.update { it.copy(titlePrompt = "原值") }
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        opened.disk.writeStarted = started
        opened.disk.writeGate = gate
        opened.disk.writeFailure = IOException("仅本次失败")
        var failed = false
        val commit = launch {
            failed = runCatching { store.updateCommitted { it.copy(titlePrompt = "不应发布") } }.isFailure
        }
        started.await()
        val queued = launch(start = CoroutineStart.UNDISPATCHED) {
            store.update { it.copy(ocrPrompt = "后续即时设置") }
        }
        gate.complete(Unit)
        joinAll(commit, queued)
        assertEquals(true, failed)
        val result = reopened()
        assertEquals("原值", result.titlePrompt)
        assertEquals("后续即时设置", result.ocrPrompt)
    }

    @Test
    fun `显式提交开始后调用者取消仍成对落盘与发布`() = runBlocking {
        val opened = open()
        val store = opened.store
        store.update { it.copy(titlePrompt = "原值") }
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        opened.disk.writeStarted = started
        opened.disk.writeGate = gate
        val commit = launch { store.updateCommitted { it.copy(titlePrompt = "提交完成") } }
        started.await()
        commit.cancel()
        assertEquals("原值", store.settingsFlow.value.titlePrompt)
        gate.complete(Unit)
        commit.join()
        assertEquals("提交完成", store.settingsFlow.value.titlePrompt)
        assertEquals("提交完成", reopened().titlePrompt)
    }

    @Test
    fun `即时设置正在落盘时显式提交保留两次修改`() = runBlocking {
        val opened = open()
        val store = opened.store
        store.update { it.copy(titlePrompt = "原值") }
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        opened.disk.writeStarted = started
        opened.disk.writeGate = gate
        val immediate = launch(start = CoroutineStart.UNDISPATCHED) {
            store.update { it.copy(titlePrompt = "即时修改") }
        }
        started.await()
        val commit = launch(start = CoroutineStart.UNDISPATCHED) {
            store.updateCommitted { it.copy(ocrPrompt = it.titlePrompt + "后提交") }
        }
        assertFalse(commit.isCompleted)
        gate.complete(Unit)
        joinAll(immediate, commit)
        val result = reopened()
        assertEquals("即时修改", result.titlePrompt)
        assertEquals("即时修改后提交", result.ocrPrompt)
    }

    @Test
    fun `等待修改锁时取消显式保存不发布排队草稿`() = runBlocking {
        val opened = open()
        val store = opened.store
        store.update { it.copy(titlePrompt = "原值", ocrPrompt = "保留原文") }
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        opened.disk.writeStarted = started
        opened.disk.writeGate = gate
        val first = launch { store.updateCommitted { it.copy(titlePrompt = "首个提交") } }
        started.await()
        var merged = false
        val queued = launch(start = CoroutineStart.UNDISPATCHED) {
            store.updateCommitted {
                merged = true
                it.copy(ocrPrompt = "已取消草稿")
            }
        }
        queued.cancelAndJoin()
        gate.complete(Unit)
        first.join()
        assertFalse(merged)
        val result = reopened()
        assertEquals("首个提交", result.titlePrompt)
        assertEquals("保留原文", result.ocrPrompt)
    }

    @Test
    fun `显式保存合并异常不发布也不阻塞后续保存`() = runBlocking {
        val store = open().store
        val before = store.awaitLoaded()
        assertEquals("群聊已删除", runCatching {
            store.updateCommitted { error("群聊已删除") }
        }.exceptionOrNull()?.message)
        assertSame(before, store.settingsFlow.value)
        store.updateCommitted { it.copy(titlePrompt = "可以继续") }
        assertEquals("可以继续", reopened().titlePrompt)
    }

    @Test
    fun `first launch offers the built-in mode injection until the user removes it`() = runBlocking {
        val store = open().store
        assertEquals(DEFAULT_MODE_INJECTIONS, store.awaitLoaded().modeInjections)

        store.update { it.copy(modeInjections = emptyList()) }

        assertEquals(emptyList<Any>(), reopened().modeInjections)
    }

    @Test
    fun `settings are normalized as soon as they are updated`() = runBlocking {
        val store = open().store

        store.update {
            it.copy(providers = emptyList(), favoriteModels = listOf(Uuid.random()), searchServiceSelected = 5)
        }

        val settings = store.settingsFlow.value
        assertEquals(DEFAULT_PROVIDERS.map { it.id }, settings.providers.map { it.id })
        assertEquals(emptyList<Uuid>(), settings.favoriteModels)
        assertEquals(0, settings.searchServiceSelected)
    }

    @Test
    fun `change is still written when its caller is cancelled`() = runBlocking {
        val opened = open()
        val store = opened.store
        store.awaitLoaded()
        val gate = CompletableDeferred<Unit>()
        opened.disk.writeGate = gate

        // 页面关闭时 viewModelScope 里还没写完的修改
        val update = launch(start = CoroutineStart.UNDISPATCHED) { store.update { it.copy(titlePrompt = "kept") } }
        update.cancel()
        gate.complete(Unit)
        update.join()

        assertEquals("kept", reopened().titlePrompt)
    }
}

private class OpenedStore(file: File, loadGate: CompletableDeferred<Unit>?) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val disk = GatedDataStore(PreferenceDataStoreFactory.create(scope = scope) { file }, loadGate)
    val store = SettingsStore(disk, scope)

    suspend fun close() = scope.coroutineContext.job.cancelAndJoin()
}

// 可以卡住或拖慢读写的磁盘，用来确定地制造「内存已经改了、盘还没写完」的时刻
private class GatedDataStore(
    private val delegate: DataStore<Preferences>,
    private val loadGate: CompletableDeferred<Unit>?,
) : DataStore<Preferences> {
    val writes = AtomicInteger()

    @Volatile
    var writeGate: CompletableDeferred<Unit>? = null

    @Volatile
    var writeDelayMillis = 0L

    @Volatile
    var writeFailure: IOException? = null

    @Volatile
    var writeStarted: CompletableDeferred<Unit>? = null

    override val data: Flow<Preferences> = flow {
        loadGate?.await()
        emitAll(delegate.data)
    }

    override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
        writes.incrementAndGet()
        val failure = writeFailure
        writeFailure = null
        writeStarted?.complete(Unit)
        writeGate?.await()
        delay(writeDelayMillis)
        if (failure != null) throw failure
        return delegate.updateData(transform)
    }
}
