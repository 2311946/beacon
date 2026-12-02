package me.rerere.rikkahub.ui.pages.assistant.detail

import android.util.Log
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.ai.MemoryConsolidationScheduler
import me.rerere.rikkahub.data.ai.MemoryConsolidationStatus
import me.rerere.rikkahub.data.ai.validEmbeddingEndpoint
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.skills.SkillManager
import me.rerere.rikkahub.data.skills.SkillMetadata
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.MemoryFile
import me.rerere.rikkahub.data.model.MemoryEmbeddingSettings
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.Tag
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import kotlin.uuid.Uuid

private const val TAG = "AssistantDetailVM"

data class AssistantMemoryState(
    val namespace: String,
    val memories: List<MemoryFile> = emptyList(),
    val consolidation: MemoryConsolidationStatus = MemoryConsolidationStatus(),
) {
    val isGlobal: Boolean get() = namespace == MemoryRepository.GLOBAL_MEMORY_ID
}

class AssistantDetailVM(
    private val id: String,
    private val settingsStore: SettingsStore,
    private val memoryRepository: MemoryRepository,
    private val memoryConsolidationScheduler: MemoryConsolidationScheduler,
    private val filesManager: FilesManager,
    private val skillManager: SkillManager,
    private val workspaceRepository: WorkspaceRepository,
) : ViewModel() {
    private val assistantId = Uuid.parse(id)

    private val _skills = MutableStateFlow<List<SkillMetadata>>(emptyList())
    val skills = _skills.asStateFlow()

    init {
        viewModelScope.launch(Dispatchers.IO) {
            _skills.value = skillManager.listSkills()
        }
    }

    val settings: StateFlow<Settings> =
        settingsStore.settingsFlow.stateIn(viewModelScope, SharingStarted.Eagerly, Settings.dummy())

    val mcpServerConfigs = settingsStore
        .settingsFlow.map { settings ->
            settings.mcpServers
        }.stateIn(
            scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = emptyList()
        )

    val assistant: StateFlow<Assistant> = settingsStore
        .settingsFlow
        .map { settings ->
            settings.assistants.find { it.id == assistantId } ?: Assistant()
        }.stateIn(
            scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = Assistant()
        )

    // null 表示尚未手动切换，沿用助手当前的 useGlobalMemory；查看选择不写入设置。
    private val _selectedGlobalMemory = MutableStateFlow<Boolean?>(null)
    val selectedGlobalMemory = _selectedGlobalMemory.asStateFlow()

    private val memoryNamespace = combine(assistant, selectedGlobalMemory) { currentAssistant, selection ->
        memoryIdOf(currentAssistant, selection)
    }.distinctUntilChanged()

    // 文件、整理状态和所属库一起切换，避免旧文件被配上新库的 namespace。
    val memoryState: StateFlow<AssistantMemoryState> = memoryNamespace
        .flatMapLatest { namespace ->
            combine(
                memoryRepository.getFilesFlow(namespace),
                memoryConsolidationScheduler.statusOf(namespace),
            ) { memories, consolidation ->
                AssistantMemoryState(namespace, memories, consolidation)
            }.onStart { emit(AssistantMemoryState(namespace)) }
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = AssistantMemoryState(memoryIdOf(assistant.value)),
        )

    val providers = settingsStore
        .settingsFlow
        .map { settings ->
            settings.providers
        }.stateIn(
            scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = emptyList()
        )

    val tags = settingsStore
        .settingsFlow
        .map { settings ->
            settings.assistantTags
        }.stateIn(
            scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = emptyList()
        )

    val workspaces: StateFlow<List<WorkspaceEntity>> = workspaceRepository
        .listFlow()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = emptyList(),
        )

    fun updateTags(tagIds: List<Uuid>, tags: List<Tag>) {
        viewModelScope.launch {
            settingsStore.update { it.copy(assistantTags = tags) }
            update(
                assistant.value.copy(
                    tags = tagIds.toList()
                )
            )
            Log.d(TAG, "updateTags: ${tagIds.joinToString(",")}")
            cleanupUnusedTags()
        }
    }

    fun cleanupUnusedTags() {
        viewModelScope.launch {
            settingsStore.update { settings ->
                val validTagIds = settings.assistantTags.map { it.id }.toSet()

                // 清理 assistant 中的无效 tag id
                val cleanedAssistants = settings.assistants.map { assistant ->
                    val validTags = assistant.tags.filter { tagId ->
                        validTagIds.contains(tagId)
                    }
                    if (validTags.size != assistant.tags.size) {
                        assistant.copy(tags = validTags)
                    } else {
                        assistant
                    }
                }

                // 获取清理后的 assistant 中使用的 tag id
                val usedTagIds = cleanedAssistants.flatMap { it.tags }.toSet()

                // 清理未使用的 tags
                val cleanedTags = settings.assistantTags.filter { tag ->
                    usedTagIds.contains(tag.id)
                }

                // 检查是否需要更新
                val needUpdateAssistants = cleanedAssistants != settings.assistants
                val needUpdateTags = cleanedTags.size != settings.assistantTags.size

                if (needUpdateAssistants || needUpdateTags) {
                    settings.copy(
                        assistants = cleanedAssistants,
                        assistantTags = cleanedTags
                    )
                } else {
                    settings
                }
            }
        }
    }

    fun update(assistant: Assistant) {
        viewModelScope.launch {
            var replaced: Assistant? = null
            settingsStore.update { settings ->
                settings.copy(
                    assistants = settings.assistants.map {
                        if (it.id == assistant.id) {
                            replaced = it
                            // 专用开关只在最新助手上修改，其他页面的旧快照不能覆盖它们。
                            assistant.copy(
                                allowAiModifySettings = it.allowAiModifySettings,
                                enableActivityRecording = it.enableActivityRecording,
                            )
                        } else {
                            it
                        }
                    })
            }
            replaced?.let { old ->
                checkAvatarDelete(old = old, new = assistant) // 删除旧头像
                checkBackgroundDelete(old = old, new = assistant) // 删除旧背景
            }
        }
    }

    fun updateActivityRecording(enabled: Boolean) {
        viewModelScope.launch {
            settingsStore.updateAssistantActivityRecording(assistantId, enabled)
        }
    }

    /** 授权只在最新助手上更新，不用页面快照覆盖同期配置。 */
    fun updateAllowAiModifySettings(enabled: Boolean) {
        viewModelScope.launch {
            settingsStore.update { settings ->
                settings.copy(assistants = settings.assistants.map { latest ->
                    if (latest.id == assistantId) latest.copy(allowAiModifySettings = enabled) else latest
                })
            }
        }
    }

    /** 只更新本字段，不能用对话框打开时的助手快照覆盖同期的其他设置。 */
    fun updateMemoryRetrievalTopK(value: Int) {
        viewModelScope.launch {
            settingsStore.update { settings ->
                settings.copy(assistants = settings.assistants.map { latest ->
                    if (latest.id == assistantId) latest.copy(
                        memoryRetrievalTopK = me.rerere.rikkahub.data.model.normalizeMemoryRetrievalTopK(value),
                    ) else latest
                })
            }
        }
    }

    fun updateMemoryRecallMinScore(value: Double) {
        viewModelScope.launch {
            settingsStore.update { settings ->
                settings.copy(assistants = settings.assistants.map { latest ->
                    if (latest.id == assistantId) latest.copy(
                        memoryRecallMinScore = me.rerere.rikkahub.data.model.normalizeMemoryRecallMinScore(value),
                    ) else latest
                })
            }
        }
    }

    fun updateMemoryEmbedding(settings: MemoryEmbeddingSettings) {
        if (!validEmbeddingEndpoint(settings.endpoint) || settings.model.isBlank() ||
            !settings.semanticWeight.isFinite() || settings.semanticWeight !in 0.0..1.0
        ) return
        val updated = settings.copy(endpoint = settings.endpoint.trim(), model = settings.model.trim())
        viewModelScope.launch {
            settingsStore.update { it.copy(memoryEmbedding = updated) }
        }
    }

    // 助手还没加载出来时 assistant 是个占位对象，记忆库要按页面拿到的 assistantId 来定位
    private fun memoryIdOf(assistant: Assistant, selection: Boolean? = selectedGlobalMemory.value) =
        if (selection ?: assistant.useGlobalMemory) {
            MemoryRepository.GLOBAL_MEMORY_ID
        } else {
            assistantId.toString()
        }

    fun selectMemoryLibrary(global: Boolean) {
        _selectedGlobalMemory.value = global
    }

    /** 整理页面所显示库的所有待整理对话，并清理整个库。 */
    fun organizeMemory(namespace: String) {
        memoryConsolidationScheduler.organize(namespace)
    }

    fun deleteMemory(memory: MemoryFile, namespace: String) {
        viewModelScope.launch {
            memoryRepository.deleteFile(namespace, memory.path)
        }
    }

    fun checkAvatarDelete(old: Assistant, new: Assistant) {
        if (old.avatar is Avatar.Image && old.avatar != new.avatar) {
            filesManager.deleteChatFiles(listOf(old.avatar.url.toUri()))
        }
    }

    fun checkBackgroundDelete(old: Assistant, new: Assistant) {
        val oldBackground = old.background
        val newBackground = new.background

        if (oldBackground != null && oldBackground != newBackground) {
            try {
                val oldUri = oldBackground.toUri()
                if (oldUri.scheme == "content" || oldUri.scheme == "file") {
                    filesManager.deleteChatFiles(listOf(oldUri))
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to delete background file: $oldBackground", e)
            }
        }
    }
}
