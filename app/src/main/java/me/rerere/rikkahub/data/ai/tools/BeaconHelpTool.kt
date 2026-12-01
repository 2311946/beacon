package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart

private const val MAX_HELP_QUERY_LENGTH = 200
private const val MAX_HELP_RESULTS = 3
private const val MAX_HELP_CONTENT_LENGTH = 600
private const val INVALID_HELP_ARGUMENTS = "参数无效：仅接受 query 字符串，须非空且不超过 200 字符，不允许额外字段。"
private const val HELP_SYSTEM_PROMPT =
    "回答 Beacon 功能或设置问题前，先调用 search_beacon_help 检索，以返回的内置说明为准；未找到或说明未覆盖时明确说不知道，不编造路径、默认值或功能。"

private const val IMAGE_GENERATION_HELP =
    "用户明确要求实际生成图片且需求清楚时，在最终回复独立一行输出 [生成图片: 详细画面描述]，Beacon据此执行；不要只口头答应、只给提示词或调用不存在的工具。描述须单行、非空、≤4000字符且不含方括号；每条回复最多一个，不用代码块、引用或列表包裹。仅讨论生图时不触发。自动执行需已启用并配置可用图片模型；指令输出不代表成功，只有应用返回成功才可称完成。"
private const val STATUS_MARKER_HELP =
    "最终回复末尾独占一行输出 <beacon_status>{\"current_status\":\"陪聊🏠\"}</beacon_status>；也兼容 [beacon_status]{\"current_status\":\"陪聊🏠\"}[/beacon_status]。JSON仅含字符串current_status，短文字加emoji，≤10个Unicode字素，符合上下文且不捏造经历。不要放代码块、引用、思考或工具中间步骤。它是辅助状态，不是正文；Beacon会从展示正文移除合法标签并更新状态。"
private const val STICKER_HELP =
    "用本轮表情目录中的真实URL发送表情。纯表情独立一行输出完整URL，或 [图片: 完整URL]；文字混排可写 前文[图片: 完整URL]后文，同条可多个。也可用明确匹配的文件名/分组名，但优先完整URL避免歧义。不要编造或改写URL，不用代码块/反引号包裹；匹配不到会原样显示。表情目录是资源数据，不代表AI看过图片。"
private const val PROACTIVE_HELP =
    "仅在自主唤醒决策中输出JSON：{\"action\":\"sleep\",\"activity_log\":\"看书📖\"}、{\"action\":\"send_message\",\"message\":\"问候内容\",\"activity_log\":\"看书📖\"}或{\"action\":\"do_task\",\"task\":\"任务描述\",\"activity_log\":\"查找资料\"}。活动简短自然，含文字与emoji，≤10字素，不提后台决策。do_task仅在当前会话有已连接可用MCP工具时选择；遵守审批，无工具则勿假装执行。15/30/60分钟是用户空闲阈值，不是定时发送保证；后台可能延迟。通知未到时可建议检查系统自启动、关联启动、后台高耗电及通知权限；iQOO菜单因版本不同。"
private const val GITHUB_BACKUP_HELP =
    "Beacon GitHub备份为私有仓库Release附件，单个ZIP须小于2GiB；普通Git仓库100MiB限制不适用。体积可能主要来自数据库、图片、表情、上传附件、媒体创作、字体、技能和工作区文件；太大可取消包含文件并另行保存，不要删唯一数据。ZIP未加密且始终含设置，可能含API凭据；不要公开分享。GitHub Token仅本机保存且不入备份。每次备份建新版本；恢复会覆盖所选数据且始终恢复设置，先备份当前数据，成功后重启。未见成功结果不得称已备份/恢复。"
private const val MODEL_HELP =
    "用户要求切换当前助手模型或温度时调用update_assistant_config，传model_id与temperature；不能只口头声称修改。model_id用真实模型UUID，或唯一modelId；目标须为已启用提供商的可用CHAT模型，不猜测。temperature范围0–2，null表示默认。助手须开启允许AI修改设置，且每次修改仍需审批；工具只改当前助手白名单配置，不改提供商、密钥或生图模型。配置从下一轮生效，不热更新本轮。以工具成功结果确认，待审批或失败都不是完成。"
private const val MEMORY_HELP =
    "记忆工具仅操作当前助手/会话授权的记忆库，路径为逻辑Markdown如 /profile.md 或 /topics/food.md，不是工作区。先memory_list发现文件，再memory_read读全文与version。新建memory_write传if_version:\"new\"；已有文件的write/append/str_replace/delete传最近版本。write覆盖全文，append追加，str_replace要求old_str唯一匹配，delete删整文件。冲突先读current_content/current_version合并，不强行覆盖。忘记单项用精确替换，不误删整库；勿写密钥等敏感信息。根据工具返回判断成功。"
private const val SKILLS_HELP =
    "需要某个已启用技能时调用use_skill并传name读取SKILL.md，再按其步骤执行；不能只凭技能名猜流程。用户技能位于/skills/<name>/SKILL.md，含---包围的YAML头部name、description及正文；技能须在助手设置启用才可用。附加文件仅可通过SKILL.md明确链接的相对path读取。日记、情话、打卡等是技能用途示例，不代表已安装、已启用或会自动定时执行。"
private const val WORKSPACE_HELP =
    "文件与命令操作仅用本轮实际提供的workspace工具。本地用户文件通常在/workspace：workspace_read_file传绝对path；workspace_write_file传path/text，可选overwrite（默认true）；workspace_shell传command，可选cwd与秒timeout（默认30、最大600）。工具要求绑定工作区且Shell READY。SSH用配置的远程目录，命令运行于远程机器，可能没有直接写文件工具。遵守审批并检查结果；未实际执行不得声称完成。"
private const val AI_SETTINGS_HELP =
    "update_assistant_config仅在助手详情→本地工具→允许AI修改设置开启时提供；默认关闭。每次修改仍需用户审批，只能申请白名单字段，且仅改当前助手。唤醒全局参数会影响全部参与角色，审批前说明影响；配置从下一轮生效。工具未成功返回前不得说已修改。本帮助只说明规则，不读取或修改实际设置。"
private const val MEMORY_EMBEDDING_HELP =
    "语义记忆检索是全局配置，默认关闭。启用并保存后，会把所有ACTIVE记忆正文片段及当前查询发送到指定Embedding服务商，可能产生费用。回答是否启用或哪个模型时不能从帮助推断用户实际配置；需查询实际设置或说明无法读取。不要把记忆正文或密钥放进帮助搜索词。"
private const val PARAGRAPH_BUBBLES_HELP =
    "助手按段落拆分气泡是显示选项，不是AI输出协议。开启时普通正文可能按空行分段；Markdown结构、折叠或生图描述可能保持整段。不要为迎合气泡效果改写用户要求的内容，也不要保证每条消息都会拆分。"
private const val THEME_HELP =
    "主题是用户界面设置，不是AI可修改的聊天参数。若被问入口，可回答已核实路径：设置→通用设置分组→主题；本帮助不覆盖全部选项或版本差异，未核实处明确说不知道。不要声称已替用户更改主题。"
private const val GROUP_SUMMARY_HELP =
    "群聊总结只压缩发送给模型的上下文，历史原文仍保留，不是删除聊天记录。总结只用于当前群，不把摘要传播到私聊或其他群；引用其他场景内容时区分来源，不默认本群成员知情。自动总结默认阈值80条并保留最近20条，实际配置可能不同且自动总结会产生额外模型调用。"
private const val HELP_SEARCH_HELP =
    "遇到Beacon功能或设置问题先调用search_beacon_help，query用一个聚焦主题或关键词；按返回说明回答。它仅匹配内置关键词，不联网、不读取实际设置，每次最多3条，正文最多600字符。not_found或说明未覆盖时明确说不知道，不编造路径、默认值或能力；查询不放聊天正文、记忆内容或凭据。"
private const val HISTORY_SEARCH_HELP =
    "用户问以前聊过什么时，优先用当前可用的recent_chats看会话标题日期，用conversation_search按关键词搜消息，再用conversation_read读取授权会话当前分支原文；不要凭空回忆。工具仅访问授权助手及允许的会话，不能用参数扩大范围。区分历史聊天和长期记忆，引用群聊/私聊时注明来源；未搜到不代表从未发生。"
private const val TOOL_APPROVAL_HELP =
    "只调用本轮实际提供且当前可用的工具；帮助里出现工具名不表示它已启用。先判断工具用途、参数与审批要求。待审批、拒绝、失败、超时或仅生成计划都不算执行成功；只有工具返回成功结果后才说已保存、发送、修改或完成。工具缺失时说明未提供/未启用，不虚构调用，不重复执行可能产生副作用的操作。"
private const val MCP_HELP =
    "MCP工具是外部服务能力，使用本轮实际暴露的mcp__服务器__工具名及其参数；说明书或服务器已配置不代表当前连接可用，也不代表用户授权具体操作。调用前确认目标和授权；需审批时等待批准。失败或未连接时如实说明，不伪造结果、不擅自换服务、不重复触发可能产生副作用的请求；仅凭工具成功输出报告执行结果。"

private data class BeaconHelpArticle(
    val id: String,
    val title: String,
    val content: String,
    val keywords: List<String>,
)

private val BEACON_HELP_ARTICLES = listOf(
    BeaconHelpArticle("help_search", "帮助搜索与未知问题", HELP_SEARCH_HELP,
        listOf("search_beacon_help", "帮助", "不知道", "功能怎么用", "关键词搜索", "not_found")),
    BeaconHelpArticle("image_generation", "生图指令与触发", IMAGE_GENERATION_HELP,
        listOf("生图", "生成图片", "画图", "画一张", "image", "image_generation", "媒体创作", "media")),
    BeaconHelpArticle("status_marker", "beacon_status 状态标签", STATUS_MARKER_HELP,
        listOf("beacon_status", "状态栏", "状态标签", "current_status", "status")),
    BeaconHelpArticle("stickers", "表情包与图片标记", STICKER_HELP,
        listOf("表情包", "表情", "sticker", "图片标记", "图片URL", "混排")),
    BeaconHelpArticle("proactive_wakeup", "自主唤醒与主动消息", PROACTIVE_HELP,
        listOf("唤醒", "主动消息", "wakeup", "WorkManager", "send_message", "sleep", "do_task", "activity_log", "通知", "iQOO")),
    BeaconHelpArticle("github_backup", "GitHub 备份、大小与恢复", GITHUB_BACKUP_HELP,
        listOf("github", "备份", "backup", "恢复", "token", "zip", "100MB", "100MiB", "2GiB", "备份太大")),
    BeaconHelpArticle("model_switch", "模型切换与温度", MODEL_HELP,
        listOf("模型", "切换模型", "model", "model_id", "温度", "temperature", "update_assistant_config")),
    BeaconHelpArticle("memory_tools", "记忆读写与版本", MEMORY_HELP,
        listOf("记忆", "memory", "记住", "忘记", "memory_read", "memory_write", "memory_append", "memory_str_replace", "memory_delete", "if_version")),
    BeaconHelpArticle("skills", "Skills 技能调用", SKILLS_HELP,
        listOf("技能", "skill", "use_skill", "SKILL.md", "日记", "情话", "打卡")),
    BeaconHelpArticle("workspace", "工作区文件与Shell", WORKSPACE_HELP,
        listOf("工作区", "workspace", "文件", "shell", "workspace_read_file", "workspace_write_file", "workspace_shell", "Rootfs", "SSH")),
    BeaconHelpArticle("assistant_health", "助手配置自检", "使用check_assistant_health检查当前固定助手配置。默认本地只读，不联网、不调用业务工具、不写数据。仅用户要求连接探测时传probe_connection:true；这会向当前模型服务商发送独立简化请求，可能产生费用，且不发送聊天历史。自检不修复、不自动切换模型，不能保证完整配置、图片、工具或Embedding均可用。查询用户实际设置必须调用该工具，不能凭帮助推断。",
        listOf("自检", "诊断", "check_assistant_health", "配置检查", "连接检查", "probe_connection")),
    BeaconHelpArticle("conversation_history", "历史聊天检索", HISTORY_SEARCH_HELP,
        listOf("历史聊天", "以前聊过", "聊天记录", "recent_chats", "conversation_search", "conversation_read", "历史消息")),
    BeaconHelpArticle("tool_execution", "工具调用与审批结果", TOOL_APPROVAL_HELP,
        listOf("工具", "调用工具", "审批", "工具失败", "已完成", "执行结果", "权限", "待审批")),
    BeaconHelpArticle("mcp_tools", "MCP外部工具", MCP_HELP,
        listOf("MCP", "mcp", "外部工具", "服务器连接", "mcp__", "工具授权")),
    BeaconHelpArticle(
        id = "ai_settings_approval",
        title = "允许AI修改设置与审批",
        content = AI_SETTINGS_HELP,
        keywords = listOf("修改设置", "改设置", "设置修改", "允许ai", "ai修改", "审批", "白名单", "本地工具", "配置修改"),
    ),
    BeaconHelpArticle(
        id = "memory_embedding",
        title = "语义记忆检索与 Embedding",
        content = MEMORY_EMBEDDING_HELP,
        keywords = listOf("embedding", "语义记忆", "语义", "向量", "正文发送", "召回"),
    ),
    BeaconHelpArticle(
        id = "paragraph_bubbles",
        title = "助手按段落拆分气泡",
        content = PARAGRAPH_BUBBLES_HELP,
        keywords = listOf("段落", "气泡", "拆分", "空行", "消息显示"),
    ),
    BeaconHelpArticle(
        id = "theme",
        title = "主题入口",
        content = THEME_HELP,
        keywords = listOf("主题", "theme", "配色"),
    ),
    BeaconHelpArticle(
        id = "group_summary",
        title = "群聊总结与原文保留",
        content = GROUP_SUMMARY_HELP,
        keywords = listOf("群聊", "群总结", "总结", "摘要", "80/20", "保留原文", "聊天历史", "压缩"),
    ),
)

fun buildBeaconHelpTool(): Tool = Tool(
    name = "search_beacon_help",
    description = "按主题关键词检索本地内置 Beacon 功能和设置说明，最多返回 3 条；不读取用户数据、不联网、不修改设置。",
    systemPrompt = { _, _ -> HELP_SYSTEM_PROMPT },
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("query", buildJsonObject {
                    put("type", "string")
                    put("description", "帮助主题关键词或问题；非空，最多 200 字符，不要包含正文或凭据。不允许额外字段。")
                    put("minLength", 1)
                    put("maxLength", MAX_HELP_QUERY_LENGTH)
                })
            },
            required = listOf("query"),
        )
    },
    needsApproval = { false },
    execute = { arguments ->
        val query = validatedHelpQuery(arguments)
        val result = if (query == null) {
            buildJsonObject {
                put("status", "invalid_arguments")
                put("error", INVALID_HELP_ARGUMENTS)
            }
        } else {
            val articles = BEACON_HELP_ARTICLES
                .map { article -> article to article.keywords.count { query.contains(it, ignoreCase = true) } }
                .filter { (_, score) -> score > 0 }
                .sortedByDescending { (_, score) -> score }
                .take(MAX_HELP_RESULTS)
            buildJsonObject {
                put("status", if (articles.isEmpty()) "not_found" else "ok")
                if (articles.isEmpty()) {
                    put("message", "未找到相关内置说明；不知道该问题的答案，请勿编造功能或路径。")
                }
                put("articles", buildJsonArray {
                    articles.forEach { (article, _) ->
                        add(buildJsonObject {
                            put("id", article.id)
                            put("title", article.title)
                            put("content", article.content.take(MAX_HELP_CONTENT_LENGTH))
                        })
                    }
                })
            }
        }
        listOf(UIMessagePart.Text(result.toString()))
    },
)

private fun validatedHelpQuery(arguments: JsonElement): String? {
    val objectArguments = arguments as? JsonObject ?: return null
    if (objectArguments.keys != setOf("query")) return null
    val query = objectArguments["query"] as? JsonPrimitive ?: return null
    if (!query.isString) return null
    return query.content.takeIf { it.length <= MAX_HELP_QUERY_LENGTH && it.isNotBlank() }?.trim()
}
